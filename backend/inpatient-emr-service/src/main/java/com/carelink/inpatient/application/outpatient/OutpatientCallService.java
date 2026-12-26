package com.carelink.inpatient.application.outpatient;

import com.carelink.inpatient.application.common.DisplayNameResolver;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.integration.port.PatientPort;
import com.carelink.inpatient.infrastructure.idempotency.IdempotencyGuard;
import com.carelink.inpatient.infrastructure.integration.port.OutpatientPort;
import com.carelink.inpatient.infrastructure.integration.port.OutpatientPort.OutpatientCallQueueView;
import com.carelink.inpatient.infrastructure.integration.port.OutpatientPort.OutpatientCallView;
import com.carelink.inpatient.infrastructure.integration.port.OutpatientPort.OutpatientCheckInView;
import com.carelink.inpatient.infrastructure.integration.port.StaffPort;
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

    @Autowired
    public OutpatientCallService(
            OutpatientPort outpatientPort,
            StaffPort staffPort,
            IdempotencyGuard idempotencyGuard,
            Clock clock,
            DisplayNameResolver displayNames,
            ConsultationRecordMapper consultationMapper,
            ExamOrderMapper examOrderMapper,
            PrescriptionMapper prescriptionMapper
    ) {
        this.outpatientPort = outpatientPort;
        this.staffPort = staffPort;
        this.idempotencyGuard = idempotencyGuard;
        this.clock = clock;
        this.displayNames = displayNames;
        this.consultationMapper = consultationMapper;
        this.examOrderMapper = examOrderMapper;
        this.prescriptionMapper = prescriptionMapper;
    }

    /** 兼容既有单元测试直接构造：无姓名解析器时展示姓名为空，前端以编号副行兜底。 */
    public OutpatientCallService(
            OutpatientPort outpatientPort,
            StaffPort staffPort,
            IdempotencyGuard idempotencyGuard,
            Clock clock
    ) {
        this(outpatientPort, staffPort, idempotencyGuard, clock, null, null, null, null);
    }

    public OutpatientCheckInView checkIn(String registrationId, String idempotencyKey) {
        AuthenticatedActor actor = ActorContext.requireRole(DOCTOR_ROLES);
        String doctorId = requireDoctorId(actor);
        String body = canonical("N-01", doctorId, registrationId == null ? "" : registrationId.trim());
        OutpatientCheckInView view = idempotencyGuard.execute(actor.userId(), "N-01", idempotencyKey, body, () -> {
            String regId = required(registrationId, "挂号单编号");
            requireRegistrationEligibility(regId, doctorId);
            return outpatientPort.checkIn(regId, doctorId, idempotencyKey);
        });
        return withPatientName(view);
    }

    public OutpatientCallQueueView getCallQueue(String visitDate) {
        AuthenticatedActor actor = ActorContext.requireRole(DOCTOR_ROLES);
        String doctorId = requireDoctorId(actor);
        LocalDate date = parseVisitDate(visitDate);
        staffPort.requireAnyOutpatientDoctor(doctorId);
        return withPatientNames(outpatientPort.getCallQueue(doctorId, date));
    }

    public OutpatientPort.RegistrationSummary findTodayRegistrationByPatient(String patientId) {
        return outpatientPort.findTodayRegistrationByPatient(patientId);
    }

    public OutpatientCallView callNext(String visitDate, String idempotencyKey) {
        AuthenticatedActor actor = ActorContext.requireRole(DOCTOR_ROLES);
        String doctorId = requireDoctorId(actor);
        String rawDate = visitDate == null ? "" : visitDate.trim();
        String body = canonical("N-03", doctorId, rawDate);
        return withPatientName(idempotencyGuard.execute(actor.userId(), "N-03", idempotencyKey, body, () -> {
            LocalDate date = parseVisitDate(visitDate);
            staffPort.requireAnyOutpatientDoctor(doctorId);
            return outpatientPort.callNext(doctorId, date, idempotencyKey);
        }));
    }

    public OutpatientCallView callPatient(String registrationId, String idempotencyKey) {
        AuthenticatedActor actor = ActorContext.requireRole(DOCTOR_ROLES);
        String doctorId = requireDoctorId(actor);
        String body = canonical("N-04", doctorId, registrationId == null ? "" : registrationId.trim());
        return withPatientName(idempotencyGuard.execute(actor.userId(), "N-04", idempotencyKey, body, () -> {
            String regId = required(registrationId, "挂号单编号");
            requireRegistrationEligibility(regId, doctorId);
            return outpatientPort.callPatient(regId, doctorId, idempotencyKey);
        }));
    }

    public OutpatientCallView skipPatient(String registrationId, String reason, String idempotencyKey) {
        AuthenticatedActor actor = ActorContext.requireRole(DOCTOR_ROLES);
        String doctorId = requireDoctorId(actor);
        String rawReason = reason == null ? "" : reason.trim();
        String body = canonical("N-05", doctorId,
                registrationId == null ? "" : registrationId.trim(), rawReason);
        return withPatientName(idempotencyGuard.execute(actor.userId(), "N-05", idempotencyKey, body, () -> {
            String regId = required(registrationId, "挂号单编号");
            requireRegistrationEligibility(regId, doctorId);
            return outpatientPort.skipPatient(regId, doctorId, rawReason.isEmpty() ? null : rawReason, idempotencyKey);
        }));
    }

    /** N-07 过号恢复：SKIPPED 回到候诊队列尾部，恢复后可叫号/重呼。 */
    public OutpatientCallView restoreSkipped(String registrationId, String idempotencyKey) {
        AuthenticatedActor actor = ActorContext.requireRole(DOCTOR_ROLES);
        String doctorId = requireDoctorId(actor);
        String body = canonical("N-07", doctorId, registrationId == null ? "" : registrationId.trim());
        return withPatientName(idempotencyGuard.execute(actor.userId(), "N-07", idempotencyKey, body, () -> {
            String regId = required(registrationId, "挂号单编号");
            requireRegistrationEligibility(regId, doctorId);
            return outpatientPort.restoreSkipped(regId, doctorId, idempotencyKey);
        }));
    }

    /** N-08 确认到诊：落本地队列表，重登录经队列恢复当前叫号与到诊状态。 */
    public OutpatientCallView confirmArrival(String registrationId, String idempotencyKey) {
        AuthenticatedActor actor = ActorContext.requireRole(DOCTOR_ROLES);
        String doctorId = requireDoctorId(actor);
        String body = canonical("N-08", doctorId, registrationId == null ? "" : registrationId.trim());
        return withPatientName(idempotencyGuard.execute(actor.userId(), "N-08", idempotencyKey, body, () -> {
            String regId = required(registrationId, "挂号单编号");
            requireRegistrationEligibility(regId, doctorId);
            return outpatientPort.confirmArrival(regId, doctorId, idempotencyKey);
        }));
    }

    /** N-06 完成接诊：置 VISITED 释放叫号位（joint 同步 R021，失败降级不阻断）。 */
    public OutpatientCallView completeVisit(String registrationId, String idempotencyKey) {
        AuthenticatedActor actor = ActorContext.requireRole(DOCTOR_ROLES);
        String doctorId = requireDoctorId(actor);
        String body = canonical("N-06", doctorId, registrationId == null ? "" : registrationId.trim());
        return withPatientName(idempotencyGuard.execute(actor.userId(), "N-06", idempotencyKey, body, () -> {
            String regId = required(registrationId, "挂号单编号");
            requireRegistrationEligibility(regId, doctorId);
            return outpatientPort.completeVisit(regId, doctorId, idempotencyKey);
        }));
    }

    /** 补患者展示姓名（purpose=OUTPATIENT + 挂号单号）；解析失败保留 null，不阻断叫号。 */
    private OutpatientCallView withPatientName(OutpatientCallView view) {
        if (view == null || displayNames == null || view.patientName() != null) {
            return view;
        }
        String name = displayNames.patientName(view.patientId(),
                new PatientPort.PatientAccessContext(
                        PatientPort.PatientAccessContext.PURPOSE_OUTPATIENT, null, null,
                        view.registrationId()));
        return name == null ? view : view.withPatientName(name);
    }

    private OutpatientCheckInView withPatientName(OutpatientCheckInView view) {
        if (view == null || displayNames == null || view.patientName() != null) {
            return view;
        }
        String name = displayNames.patientName(view.patientId(),
                new PatientPort.PatientAccessContext(
                        PatientPort.PatientAccessContext.PURPOSE_OUTPATIENT, null, null,
                        view.registrationId()));
        return name == null ? view : new OutpatientCheckInView(
                view.registrationId(), view.patientId(), view.doctorId(), view.departmentId(),
                view.visitDate(), view.queueNo(), view.status(), view.checkedInAt(), name);
    }

    private OutpatientCallQueueView withPatientNames(OutpatientCallQueueView queue) {
        if (queue == null || displayNames == null) {
            return queue;
        }
        List<OutpatientCallView> all = new ArrayList<>();
        if (queue.currentCall() != null) {
            all.add(queue.currentCall());
        }
        all.addAll(queue.waiting());
        all.addAll(queue.skipped());
        Map<String, String> names = displayNames.patientNames(
                PatientPort.PatientAccessContext.PURPOSE_OUTPATIENT,
                all.stream().map(row -> new PatientPort.PatientBatchItem(
                        row.patientId(), row.registrationId(), null, null)).toList());
        java.util.function.Function<OutpatientCallView, OutpatientCallView> enrich = row -> {
            if (row == null || row.patientName() != null) {
                return row;
            }
            String name = names.get(row.patientId());
            return name == null ? row : row.withPatientName(name);
        };
        return new OutpatientCallQueueView(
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
        OutpatientPort.RegistrationSummary summary = outpatientPort.getRegistrationSummary(
                registrationId, knownPatientId(registrationId));
        if (summary == null || summary.registrationId() == null || summary.registrationId().isBlank()) {
            throw new DomainExceptions.ResourceNotFoundException("挂号单不存在");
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
