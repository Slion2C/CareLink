package com.carelink.inpatient.application.outpatient;

import com.carelink.inpatient.application.common.DisplayNameResolver;
import com.carelink.inpatient.application.outpatient.OutpatientCallModels.OutpatientCallDto;
import com.carelink.inpatient.application.outpatient.OutpatientCallModels.OutpatientCallQueueDto;
import com.carelink.inpatient.application.outpatient.OutpatientCallModels.OutpatientCheckInDto;
import com.carelink.inpatient.application.outpatient.OutpatientCallModels.PayerAccountDto;
import com.carelink.inpatient.application.outpatient.OutpatientCallModels.RegistrationSummaryDto;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.application.port.PatientPort;
import com.carelink.inpatient.infrastructure.idempotency.IdempotencyGuard;
import com.carelink.inpatient.application.port.OutpatientPort;
import com.carelink.inpatient.application.port.StaffPort;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.carelink.inpatient.infrastructure.persistence.entity.ConsultationRecordEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.ExamOrderEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.PrescriptionEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.ConsultationRecordMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.ExamOrderMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.PrescriptionMapper;
import com.carelink.inpatient.infrastructure.security.ActorContext;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;

/**
 * 门诊签到与候诊叫号 N-01～N-07（N-07 过号恢复为沈组本地增量）。
 */
@Service
public class OutpatientCallService {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    // DOCTOR 为基础临床角色；职级角色保留既有演示兼容，实际门诊资格由 COM-07 outpatientOnly 严格校验。
    private static final RoleCode[] DOCTOR_ROLES = {
            RoleCode.DOCTOR, RoleCode.RESIDENT, RoleCode.ATTENDING, RoleCode.CHIEF
    };

    private final OutpatientPort outpatientPort;
    private final StaffPort staffPort;
    private final IdempotencyGuard idempotencyGuard;
    private final Clock clock;
    private final DisplayNameResolver displayNames;
    private final ConsultationRecordMapper consultationMapper;
    private final ExamOrderMapper examOrderMapper;
    private final PrescriptionMapper prescriptionMapper;
    private final PatientPort patientPort;

    @Autowired
    public OutpatientCallService(
            OutpatientPort outpatientPort,
            StaffPort staffPort,
            IdempotencyGuard idempotencyGuard,
            Clock clock,
            DisplayNameResolver displayNames,
            ConsultationRecordMapper consultationMapper,
            ExamOrderMapper examOrderMapper,
            PrescriptionMapper prescriptionMapper,
            PatientPort patientPort
    ) {
        this.outpatientPort = outpatientPort;
        this.staffPort = staffPort;
        this.idempotencyGuard = idempotencyGuard;
        this.clock = clock;
        this.displayNames = displayNames;
        this.consultationMapper = consultationMapper;
        this.examOrderMapper = examOrderMapper;
        this.prescriptionMapper = prescriptionMapper;
        this.patientPort = patientPort;
    }

    /** 兼容既有单元测试直接构造：无姓名解析器时展示姓名为空，前端以编号副行兜底。 */
    public OutpatientCallService(
            OutpatientPort outpatientPort,
            StaffPort staffPort,
            IdempotencyGuard idempotencyGuard,
            Clock clock
    ) {
        this(outpatientPort, staffPort, idempotencyGuard, clock, null, null, null, null, null);
    }

    public OutpatientCheckInDto checkIn(String registrationId, String idempotencyKey) {
        return checkIn(registrationId, null, idempotencyKey);
    }

    /**
     * N-01 签到双通道：患者本人自助签到（PATIENT + 本人 patientId，经 COM-18
     * verifySelf 校验且挂号归属本人）与接诊医生代签（原口径不变）。
     * R020 同步的操作人身份由适配器从登录上下文带出（X-Actor-User-Id +
     * operatorId/remark 区分患者/医生），此处只决定队列归属医生。
     */
    public OutpatientCheckInDto checkIn(String registrationId, String patientId, String idempotencyKey) {
        AuthenticatedActor actor = ActorContext.requireActor();
        if (actor.hasRole(RoleCode.PATIENT)) {
            String pid = required(patientId, "患者编号");
            String body = canonical("N-01-PATIENT", pid, registrationId == null ? "" : registrationId.trim());
            OutpatientCheckInDto view = OutpatientCheckInDto.from(idempotencyGuard.execute(
                    actor.userId(), "N-01:" + (registrationId == null ? "" : registrationId.trim()),
                    idempotencyKey, body, () -> {
                        String regId = required(registrationId, "挂号单编号");
                        String doctorId = requirePatientSelfRegistration(actor, regId, pid);
                        return outpatientPort.checkIn(regId, doctorId, idempotencyKey);
                    }));
            return withPatientName(view);
        }
        ActorContext.requireRole(DOCTOR_ROLES);
        String doctorId = requireDoctorId(actor);
        // 医生代签可带 patientId 提示（明日单/本地无记录时 R024 今日订单解析不到患者）：
        // 提示只用于查余组摘要，摘要 patientId 与提示一致且 doctorId 为本人后才放行。
        String hint = patientId == null || patientId.isBlank() ? null : patientId.trim();
        String body = canonical("N-01", doctorId, registrationId == null ? "" : registrationId.trim(),
                hint == null ? "" : hint);
        OutpatientCheckInDto view = OutpatientCheckInDto.from(idempotencyGuard.execute(
                actor.userId(), "N-01:" + (registrationId == null ? "" : registrationId.trim()), idempotencyKey, body, () -> {
                    String regId = required(registrationId, "挂号单编号");
                    requireRegistrationEligibility(regId, doctorId, hint);
                    return outpatientPort.checkIn(regId, doctorId, idempotencyKey);
                }));
        return withPatientName(view);
    }

    /** 患者自助签到校验：本人关系 + 挂号归属本人，返回接诊医生编号（队列归属）。 */
    private String requirePatientSelfRegistration(AuthenticatedActor actor, String registrationId, String patientId) {
        if (patientPort == null) {
            throw new DomainExceptions.AccessDeniedForResourceException("患者本人关系校验不可用");
        }
        PatientPort.SelfCheckResult self;
        try {
            self = patientPort.verifySelf(patientId, actor.userId());
        } catch (DomainExceptions.ExternalServiceException | DomainExceptions.AccessDeniedForResourceException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            throw new DomainExceptions.ExternalServiceException("患者本人关系校验失败", ex);
        }
        if (self == null || !self.isSelf()) {
            throw new DomainExceptions.AccessDeniedForResourceException("只能签到本人的挂号单");
        }
        OutpatientPort.RegistrationSummary summary =
                outpatientPort.getRegistrationSummary(registrationId, patientId);
        if (summary == null || summary.registrationId() == null || summary.registrationId().isBlank()) {
            throw new DomainExceptions.ResourceNotFoundException("挂号单不存在");
        }
        if (summary.patientId() == null || !summary.patientId().trim().equals(patientId)) {
            throw new DomainExceptions.AccessDeniedForResourceException("挂号单不属于当前患者");
        }
        if (summary.doctorId() == null || summary.doctorId().isBlank()) {
            throw new DomainExceptions.ResourceNotFoundException("挂号单缺少接诊医生");
        }
        return summary.doctorId().trim();
    }

    public OutpatientCallQueueDto getCallQueue(String visitDate) {
        AuthenticatedActor actor = ActorContext.requireRole(DOCTOR_ROLES);
        String doctorId = requireDoctorId(actor);
        LocalDate date = parseVisitDate(visitDate);
        staffPort.requireAnyOutpatientDoctor(doctorId);
        return withPatientNames(OutpatientCallQueueDto.from(outpatientPort.getCallQueue(doctorId, date)));
    }

    public RegistrationSummaryDto findTodayRegistrationByPatient(String patientId) {
        // 门诊 by-patient 读范围：先鉴权再查远端，避免未授权角色探测患者今日是否挂号；
        // 仅接诊医生本人或管理员/质控可查，挂号不存在返回 null。
        AuthenticatedActor actor = ActorContext.requireStaff();
        boolean privileged = actor.hasRole(RoleCode.ADMIN) || actor.hasRole(RoleCode.QC_OFFICER);
        String doctorId = null;
        if (!privileged) {
            ActorContext.requireRole(DOCTOR_ROLES);
            doctorId = requireDoctorId(actor);
        }
        OutpatientPort.RegistrationSummary summary =
                outpatientPort.findTodayRegistrationByPatient(patientId);
        if (summary == null) {
            return null;
        }
        if (privileged) {
            return RegistrationSummaryDto.from(summary);
        }
        if (summary.doctorId() == null || !summary.doctorId().trim().equals(doctorId)) {
            throw new DomainExceptions.AccessDeniedForResourceException("该患者今日挂号不属于当前医生");
        }
        staffPort.requireOutpatientDoctor(doctorId, summary.departmentId());
        return RegistrationSummaryDto.from(summary);
    }

    /**
     * 付款账号自动填入：优先余组挂号摘要/患者基本信息返回的 userId（现接口未返回，
     * 字段已兼容解析，余组补返后自动生效）；其次同患者最近一次检查/处方已用付款账号。
     * 均无则返回空，前端保留手填。仅接诊医生本人可查，挂号归属严格核对。
     */
    public PayerAccountDto resolvePayerAccount(String registrationId, String patientId) {
        AuthenticatedActor actor = ActorContext.requireRole(DOCTOR_ROLES);
        String doctorId = requireDoctorId(actor);
        String regId = required(registrationId, "挂号单编号");
        String pid = required(patientId, "患者编号");
        OutpatientPort.RegistrationSummary summary = outpatientPort.getRegistrationSummary(regId, pid, doctorId);
        if (summary == null || summary.patientId() == null || !summary.patientId().trim().equals(pid)) {
            throw new DomainExceptions.AccessDeniedForResourceException("挂号单患者不一致");
        }
        if (summary.doctorId() == null || !summary.doctorId().trim().equals(doctorId)) {
            throw new DomainExceptions.AccessDeniedForResourceException("挂号单不属于当前医生");
        }
        String fromYu = validPayer(summary.userId(), pid, actor.userId());
        if (fromYu != null) return new PayerAccountDto(pid, regId, fromYu, "REGISTRATION");
        if (patientPort != null) {
            try {
                PatientPort.PatientBasic basic = patientPort.getPatientBasic(pid,
                        PatientPort.PatientAccessContext.outpatient(regId));
                String fromBasic = basic == null ? null : validPayer(basic.userId(), pid, actor.userId());
                if (fromBasic != null) return new PayerAccountDto(pid, regId, fromBasic, "PATIENT");
            } catch (RuntimeException ignored) {
                // 基本信息查不到不阻断自动填入，继续走历史记录兜底。
            }
        }
        String history = historyPayer(pid, actor.userId());
        return new PayerAccountDto(pid, regId, history, history == null ? null : "HISTORY");
    }

    private String historyPayer(String patientId, String actorUserId) {
        long pid;
        try { pid = Long.parseLong(patientId); } catch (NumberFormatException ex) { return null; }
        try {
            if (examOrderMapper != null) {
                ExamOrderEntity exam = examOrderMapper.selectOne(new LambdaQueryWrapper<ExamOrderEntity>()
                        .eq(ExamOrderEntity::getPatientId, pid)
                        .isNotNull(ExamOrderEntity::getPayerUserId)
                        .orderByDesc(ExamOrderEntity::getId).last("LIMIT 1"));
                String v = exam == null || exam.getPayerUserId() == null ? null
                        : validPayer(Long.toString(exam.getPayerUserId()), patientId, actorUserId);
                if (v != null) return v;
            }
            if (prescriptionMapper != null) {
                PrescriptionEntity rx = prescriptionMapper.selectOne(new LambdaQueryWrapper<PrescriptionEntity>()
                        .eq(PrescriptionEntity::getPatientId, pid)
                        .isNotNull(PrescriptionEntity::getPayerUserId)
                        .orderByDesc(PrescriptionEntity::getId).last("LIMIT 1"));
                if (rx != null && rx.getPayerUserId() != null) {
                    return validPayer(Long.toString(rx.getPayerUserId()), patientId, actorUserId);
                }
            }
        } catch (RuntimeException ignored) {
            return null;
        }
        return null;
    }

    private static String validPayer(String value, String patientId, String actorUserId) {
        if (value == null) return null;
        String v = value.trim();
        if (!v.matches("[1-9][0-9]*") || v.equals(patientId) || v.equals(actorUserId)) return null;
        return v;
    }

    public OutpatientCallDto callNext(String visitDate, String idempotencyKey) {
        AuthenticatedActor actor = ActorContext.requireRole(DOCTOR_ROLES);
        String doctorId = requireDoctorId(actor);
        String rawDate = visitDate == null ? "" : visitDate.trim();
        String body = canonical("N-03", doctorId, rawDate);
        return withPatientName(OutpatientCallDto.from(idempotencyGuard.execute(
                actor.userId(), "N-03:" + doctorId + ":" + rawDate, idempotencyKey, body, () -> {
                    LocalDate date = parseVisitDate(visitDate);
                    staffPort.requireAnyOutpatientDoctor(doctorId);
                    return outpatientPort.callNext(doctorId, date, idempotencyKey);
                })));
    }

    public OutpatientCallDto callPatient(String registrationId, String idempotencyKey) {
        AuthenticatedActor actor = ActorContext.requireRole(DOCTOR_ROLES);
        String doctorId = requireDoctorId(actor);
        String body = canonical("N-04", doctorId, registrationId == null ? "" : registrationId.trim());
        return withPatientName(OutpatientCallDto.from(idempotencyGuard.execute(
                actor.userId(), "N-04:" + (registrationId == null ? "" : registrationId.trim()), idempotencyKey, body, () -> {
                    String regId = required(registrationId, "挂号单编号");
                    requireRegistrationEligibility(regId, doctorId);
                    return outpatientPort.callPatient(regId, doctorId, idempotencyKey);
                })));
    }

    public OutpatientCallDto skipPatient(String registrationId, String reason, String idempotencyKey) {
        AuthenticatedActor actor = ActorContext.requireRole(DOCTOR_ROLES);
        String doctorId = requireDoctorId(actor);
        String rawReason = reason == null ? "" : reason.trim();
        String body = canonical("N-05", doctorId,
                registrationId == null ? "" : registrationId.trim(), rawReason);
        return withPatientName(OutpatientCallDto.from(idempotencyGuard.execute(
                actor.userId(), "N-05:" + (registrationId == null ? "" : registrationId.trim()), idempotencyKey, body, () -> {
                    String regId = required(registrationId, "挂号单编号");
                    requireRegistrationEligibility(regId, doctorId);
                    return outpatientPort.skipPatient(
                            regId, doctorId, rawReason.isEmpty() ? null : rawReason, idempotencyKey);
                })));
    }

    /** N-07 过号恢复：SKIPPED 回到候诊队列尾部，恢复后可叫号/重呼。 */
    public OutpatientCallDto restoreSkipped(String registrationId, String idempotencyKey) {
        AuthenticatedActor actor = ActorContext.requireRole(DOCTOR_ROLES);
        String doctorId = requireDoctorId(actor);
        String body = canonical("N-07", doctorId, registrationId == null ? "" : registrationId.trim());
        return withPatientName(OutpatientCallDto.from(idempotencyGuard.execute(
                actor.userId(), "N-07:" + (registrationId == null ? "" : registrationId.trim()), idempotencyKey, body, () -> {
                    String regId = required(registrationId, "挂号单编号");
                    requireRegistrationEligibility(regId, doctorId);
                    return outpatientPort.restoreSkipped(regId, doctorId, idempotencyKey);
                })));
    }

    /** N-08 确认到诊：落本地队列表，重登录经队列恢复当前叫号与到诊状态。 */
    public OutpatientCallDto confirmArrival(String registrationId, String idempotencyKey) {
        AuthenticatedActor actor = ActorContext.requireRole(DOCTOR_ROLES);
        String doctorId = requireDoctorId(actor);
        String body = canonical("N-08", doctorId, registrationId == null ? "" : registrationId.trim());
        return withPatientName(OutpatientCallDto.from(idempotencyGuard.execute(
                actor.userId(), "N-08:" + (registrationId == null ? "" : registrationId.trim()), idempotencyKey, body, () -> {
                    String regId = required(registrationId, "挂号单编号");
                    requireRegistrationEligibility(regId, doctorId);
                    return outpatientPort.confirmArrival(regId, doctorId, idempotencyKey);
                })));
    }

    /** N-06 完成接诊：置 VISITED 释放叫号位（joint 同步 R021，失败降级不阻断）。 */
    public OutpatientCallDto completeVisit(String registrationId, String idempotencyKey) {
        AuthenticatedActor actor = ActorContext.requireRole(DOCTOR_ROLES);
        String doctorId = requireDoctorId(actor);
        String body = canonical("N-06", doctorId, registrationId == null ? "" : registrationId.trim());
        return withPatientName(OutpatientCallDto.from(idempotencyGuard.execute(
                actor.userId(), "N-06:" + (registrationId == null ? "" : registrationId.trim()), idempotencyKey, body, () -> {
                    String regId = required(registrationId, "挂号单编号");
                    requireRegistrationEligibility(regId, doctorId);
                    return outpatientPort.completeVisit(regId, doctorId, idempotencyKey);
                })));
    }

    /** 补患者展示姓名（purpose=OUTPATIENT + 挂号单号）；解析失败保留 null，不阻断叫号。 */
    private OutpatientCallDto withPatientName(OutpatientCallDto view) {
        if (view == null || displayNames == null || view.patientName() != null) {
            return view;
        }
        String name = displayNames.patientName(view.patientId(),
                new PatientPort.PatientAccessContext(
                        PatientPort.PatientAccessContext.PURPOSE_OUTPATIENT, null, null,
                        view.registrationId()));
        return name == null ? view : view.withPatientName(name);
    }

    private OutpatientCheckInDto withPatientName(OutpatientCheckInDto view) {
        if (view == null || displayNames == null || view.patientName() != null) {
            return view;
        }
        String name = displayNames.patientName(view.patientId(),
                new PatientPort.PatientAccessContext(
                        PatientPort.PatientAccessContext.PURPOSE_OUTPATIENT, null, null,
                        view.registrationId()));
        return name == null ? view : view.withPatientName(name);
    }

    private OutpatientCallQueueDto withPatientNames(OutpatientCallQueueDto queue) {
        if (queue == null || displayNames == null) {
            return queue;
        }
        List<OutpatientCallDto> all = new ArrayList<>();
        if (queue.currentCall() != null) {
            all.add(queue.currentCall());
        }
        all.addAll(queue.waiting());
        all.addAll(queue.skipped());
        Map<String, String> names = displayNames.patientNames(
                PatientPort.PatientAccessContext.PURPOSE_OUTPATIENT,
                all.stream().map(row -> new PatientPort.PatientBatchItem(
                        row.patientId(), row.registrationId(), null, null)).toList());
        java.util.function.Function<OutpatientCallDto, OutpatientCallDto> enrich = row -> {
            if (row == null || row.patientName() != null) {
                return row;
            }
            String name = names.get(row.patientId());
            return name == null ? row : row.withPatientName(name);
        };
        return new OutpatientCallQueueDto(
                queue.doctorId(), queue.visitDate(),
                enrich.apply(queue.currentCall()),
                queue.waiting().stream().map(enrich).toList(),
                queue.skipped().stream().map(enrich).toList());
    }

    /** R035 patientId：本地问诊/检查/处方记录已有患者编号时补传，未知才传空。 */
    private String knownPatientId(String registrationId) {
        if (consultationMapper == null || registrationId == null) {
            return null;
        }
        try {
            long regId = Long.parseLong(registrationId.trim());
            ConsultationRecordEntity consultation = consultationMapper.selectOne(
                    new LambdaQueryWrapper<ConsultationRecordEntity>()
                            .eq(ConsultationRecordEntity::getRegistrationId, regId)
                            .isNotNull(ConsultationRecordEntity::getPatientId)
                            .last("LIMIT 1"));
            if (consultation != null && consultation.getPatientId() != null) {
                return Long.toString(consultation.getPatientId());
            }
            ExamOrderEntity exam = examOrderMapper.selectOne(new LambdaQueryWrapper<ExamOrderEntity>()
                    .eq(ExamOrderEntity::getRegistrationId, regId)
                    .isNotNull(ExamOrderEntity::getPatientId)
                    .last("LIMIT 1"));
            if (exam != null && exam.getPatientId() != null) {
                return Long.toString(exam.getPatientId());
            }
            PrescriptionEntity prescription = prescriptionMapper.selectOne(
                    new LambdaQueryWrapper<PrescriptionEntity>()
                            .eq(PrescriptionEntity::getRegistrationId, regId)
                            .isNotNull(PrescriptionEntity::getPatientId)
                            .last("LIMIT 1"));
            return prescription == null || prescription.getPatientId() == null
                    ? null : Long.toString(prescription.getPatientId());
        } catch (RuntimeException ex) {
            return null;
        }
    }

    private void requireRegistrationEligibility(String registrationId, String doctorId) {
        requireRegistrationEligibility(registrationId, doctorId, null);
    }

    private void requireRegistrationEligibility(String registrationId, String doctorId, String patientIdHint) {
        // 首次签到本地无问诊/检查/处方记录时 patientId 未知：带当前医生提示，
        // joint 经 R024 今日订单解析患者，避免 R035 patientId 必传死结。
        // 医生带 patientId 提示时直接按提示查摘要（明日单亦可），并严格核对
        // 摘要 patientId 与提示一致、doctorId 为接诊医生本人，提示本身不构成授权。
        OutpatientPort.RegistrationSummary summary = outpatientPort.getRegistrationSummary(
                registrationId,
                patientIdHint == null ? knownPatientId(registrationId) : patientIdHint,
                doctorId);
        if (summary == null || summary.registrationId() == null || summary.registrationId().isBlank()) {
            throw new DomainExceptions.ResourceNotFoundException("挂号单不存在");
        }
        if (patientIdHint != null
                && (summary.patientId() == null || !summary.patientId().trim().equals(patientIdHint))) {
            throw new DomainExceptions.AccessDeniedForResourceException("挂号单患者与提示不一致");
        }
        if (summary.doctorId() == null || !summary.doctorId().trim().equals(doctorId)) {
            throw new DomainExceptions.AccessDeniedForResourceException("挂号单不属于当前医生");
        }
        staffPort.requireOutpatientDoctor(doctorId, summary.departmentId());
    }

    private String requireDoctorId(AuthenticatedActor actor) {
        StaffPort.DoctorIdentity identity;
        try {
            identity = staffPort.getDoctorByUser(actor.userId());
        } catch (DomainExceptions.ResourceNotFoundException
                 | DomainExceptions.AccessDeniedForResourceException ex) {
            throw new DomainExceptions.AccessDeniedForResourceException("当前账号没有可用的医生档案");
        } catch (DomainExceptions.ExternalServiceException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            throw new DomainExceptions.AccessDeniedForResourceException("当前账号没有可用的医生档案");
        }
        if (identity == null || identity.doctorId() == null || identity.doctorId().isBlank()
                || !"ACTIVE".equals(identity.status())) {
            throw new DomainExceptions.AccessDeniedForResourceException("当前医生未启用");
        }
        return identity.doctorId().trim();
    }

    private LocalDate parseVisitDate(String visitDate) {
        if (visitDate == null || visitDate.isBlank()) {
            return LocalDate.now(clock.withZone(SHANGHAI));
        }
        try {
            return LocalDate.parse(visitDate.trim());
        } catch (DateTimeParseException ex) {
            throw new DomainExceptions.ValidationException("visitDate 格式必须为 YYYY-MM-DD");
        }
    }

    private static String required(String value, String label) {
        if (value == null || value.isBlank()) {
            throw new DomainExceptions.ValidationException(label + "不能为空");
        }
        return value.trim();
    }

    private static String canonical(String operation, String doctorId, String... parts) {
        StringBuilder builder = new StringBuilder(operation).append('|').append(doctorId);
        for (String part : parts) {
            builder.append('|').append(part == null ? "" : part);
        }
        return builder.toString();
    }
}
