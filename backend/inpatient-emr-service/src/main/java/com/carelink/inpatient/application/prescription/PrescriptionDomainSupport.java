package com.carelink.inpatient.application.prescription;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.carelink.inpatient.application.common.ClinicalIds;
import com.carelink.inpatient.application.common.ConfigJson;
import com.carelink.inpatient.application.emr.TreatmentPlanSyncService;
import com.carelink.inpatient.application.prescription.PrescriptionModels.PrescriptionItemView;
import com.carelink.inpatient.application.prescription.PrescriptionModels.PrescriptionView;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.idempotency.IdempotencyGuard;
import com.carelink.inpatient.application.port.FilePort;
import com.carelink.inpatient.application.port.LiDrugPort;
import com.carelink.inpatient.application.port.LiDrugPort.InteractionWarning;
import com.carelink.inpatient.application.port.NotificationPort;
import com.carelink.inpatient.application.port.OutpatientPort;
import com.carelink.inpatient.application.port.PatientPort;
import com.carelink.inpatient.application.port.StaffPort;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrArchiveEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrRecordEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrRecordVersionEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.ExamOrderEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.PrescriptionEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.PrescriptionItemEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrArchiveMapper;
import com.carelink.inpatient.application.port.EmrRecordRepository;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrRecordVersionMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.ExamOrderMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.PharmacyCheckInMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.PrescriptionItemMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.PrescriptionMapper;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;

@Component
public class PrescriptionDomainSupport {

    static final RoleCode[] DOCTOR_ROLES = {
            RoleCode.DOCTOR, RoleCode.RESIDENT, RoleCode.ATTENDING, RoleCode.CHIEF
    };
    static final Set<String> VALID_REGISTRATION_STATUSES = Set.of(
            "RESERVED", "CHECKED_IN", "IN_PROGRESS", "VISITED"
    );
    static final Set<String> ACTIVE_PRESCRIPTION_STATUSES = Set.of(
            "CONFIRMED", "CHECKED_IN", "CALLED", "REVIEWED", "WAIT_PAY"
    );
    static final Set<String> PHARMACY_WRITE_STATUSES = Set.of(
            "CHECKED_IN", "CALLED", "REVIEWED", "WAIT_PAY", "DISPENSED", "REJECTED", "RETURNED"
    );
    static final Set<String> TERMINAL_PRESCRIPTION_STATUSES = Set.of(
            "LEGACY", "CANCELLED", "DISPENSED"
    );
    static final Set<String> PAY_STATUSES = Set.of(
            "PENDING_PAYMENT", "PAID", "CLOSED", "REFUNDED"
    );
    static final Set<String> REVIEW_RESULTS = Set.of("PASS", "REJECT");
    static final String SCOPE_RX_READ = "shen.rx:read";
    static final String SCOPE_EMR_READ = "inpatient.emr:read";
    static final String SCOPE_RX_WRITE = "shen.rx:write";
    static final int LOCK_STRIPES = 64;
    static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    static final DateTimeFormatter DAY_DATE = DateTimeFormatter.ofPattern("yyyyMMdd").withZone(SHANGHAI);
    static final BigDecimal MAX_DRUG_NUMBER = new BigDecimal("999999");

    private final ReentrantLock[] registrationLocks = new ReentrantLock[LOCK_STRIPES];

    final PrescriptionMapper prescriptionMapper;
    final PrescriptionItemMapper prescriptionItemMapper;
    final PharmacyCheckInMapper checkInMapper;
    final EmrRecordRepository emrRecordRepository;
    final EmrRecordVersionMapper emrVersionMapper;
    final EmrArchiveMapper emrArchiveMapper;
    final ExamOrderMapper examOrderMapper;
    final LiDrugPort liDrugPort;
    final OutpatientPort outpatientPort;
    final StaffPort staffPort;
    final PatientPort patientPort;
    final FilePort filePort;
    final NotificationPort notificationPort;
    final IdempotencyGuard idempotencyGuard;
    final ObjectMapper objectMapper;
    final Clock clock;
    final TransactionTemplate transactionTemplate;
    final TreatmentPlanSyncService treatmentPlanSync;

    public PrescriptionDomainSupport(
            PrescriptionMapper prescriptionMapper,
            PrescriptionItemMapper prescriptionItemMapper,
            PharmacyCheckInMapper checkInMapper,
            EmrRecordRepository emrRecordRepository,
            EmrRecordVersionMapper emrVersionMapper,
            EmrArchiveMapper emrArchiveMapper,
            ExamOrderMapper examOrderMapper,
            LiDrugPort liDrugPort,
            OutpatientPort outpatientPort,
            StaffPort staffPort,
            PatientPort patientPort,
            FilePort filePort,
            NotificationPort notificationPort,
            IdempotencyGuard idempotencyGuard,
            ObjectMapper objectMapper,
            Clock clock,
            PlatformTransactionManager transactionManager,
            TreatmentPlanSyncService treatmentPlanSync
    ) {
        this.prescriptionMapper = prescriptionMapper;
        this.prescriptionItemMapper = prescriptionItemMapper;
        this.checkInMapper = checkInMapper;
        this.emrRecordRepository = emrRecordRepository;
        this.emrVersionMapper = emrVersionMapper;
        this.emrArchiveMapper = emrArchiveMapper;
        this.examOrderMapper = examOrderMapper;
        this.liDrugPort = liDrugPort;
        this.outpatientPort = outpatientPort;
        this.staffPort = staffPort;
        this.patientPort = patientPort;
        this.filePort = filePort;
        this.notificationPort = notificationPort;
        this.idempotencyGuard = idempotencyGuard;
        this.objectMapper = objectMapper;
        this.clock = clock;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.treatmentPlanSync = treatmentPlanSync;
        for (int i = 0; i < LOCK_STRIPES; i++) {
            this.registrationLocks[i] = new ReentrantLock();
        }
    }

    /** 诊断带入查问诊初步诊断；手工构造的测试可为空，此时不带入。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.carelink.inpatient.infrastructure.persistence.mapper.ConsultationRecordMapper consultationMapper;

    /**
     * 诊断带入：已填以填写为准；留空取本挂号最新问诊初步诊断。
     * 保存落库、保存前审核、内部处方查询共用，避免 diagnosis 为空导致李组 AI 无前置数据。
     * 无问诊或初步诊断为空仍返回 null（不编造诊断）。
     */
    String resolveDiagnosis(long registrationId, String diagnosis) {
        if (diagnosis != null && !diagnosis.isBlank()) {
            return diagnosis.trim();
        }
        if (consultationMapper == null) {
            return null;
        }
        try {
            var row = consultationMapper.selectOne(
                    new LambdaQueryWrapper<com.carelink.inpatient.infrastructure.persistence.entity.ConsultationRecordEntity>()
                            .eq(com.carelink.inpatient.infrastructure.persistence.entity.ConsultationRecordEntity::getRegistrationId,
                                    registrationId)
                            .isNotNull(com.carelink.inpatient.infrastructure.persistence.entity.ConsultationRecordEntity::getInitialDiagnosis)
                            .orderByDesc(com.carelink.inpatient.infrastructure.persistence.entity.ConsultationRecordEntity::getCreatedAt)
                            .orderByDesc(com.carelink.inpatient.infrastructure.persistence.entity.ConsultationRecordEntity::getId)
                            .last("LIMIT 1"));
            String initial = row == null ? null : optionalTrim(row.getInitialDiagnosis());
            if (initial == null) {
                return null;
            }
            return initial.length() > 1000 ? initial.substring(0, 1000) : initial;
        } catch (RuntimeException ex) {
            return null;
        }
    }

    ReentrantLock lockForRegistration(long registrationId) {
        return registrationLocks[(int) Math.floorMod(registrationId, (long) LOCK_STRIPES)];
    }

    String requireCurrentDoctorId(AuthenticatedActor actor) {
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

    void assertPrescriptionDoctor(PrescriptionEntity rx, String doctorId) {
        if (rx.getDoctorId() == null || !Long.toString(rx.getDoctorId()).equals(doctorId)) {
            throw new DomainExceptions.AccessDeniedForResourceException("仅原开单医生可以操作该处方");
        }
    }

    void authorizePrescriptionRead(AuthenticatedActor actor, PrescriptionEntity rx) {
        if (actor.hasRole(RoleCode.PATIENT)) {
            requireSelf(idText(rx.getPatientId()), actor.userId());
            return;
        }
        if (!actor.isStaff()) {
            throw new DomainExceptions.AccessDeniedForResourceException("无权访问该处方");
        }
        if (actor.hasRole(RoleCode.ADMIN)) {
            throw new DomainExceptions.AccessDeniedForResourceException("管理员无权访问处方");
        }
        if (actor.hasRole(RoleCode.QC_OFFICER)) {
            return;
        }
        assertClinicalDepartmentAccess(actor, rx.getDepartmentId());
    }

    void authorizeRegistrationRead(AuthenticatedActor actor, OutpatientPort.RegistrationSummary summary) {
        if (actor.hasRole(RoleCode.PATIENT)) {
            requireSelf(summary.patientId(), actor.userId());
            return;
        }
        if (!actor.isStaff()) {
            throw new DomainExceptions.AccessDeniedForResourceException("无权访问挂号处方");
        }
        if (actor.hasRole(RoleCode.ADMIN)) {
            throw new DomainExceptions.AccessDeniedForResourceException("管理员无权访问挂号处方");
        }
        if (actor.hasRole(RoleCode.QC_OFFICER)) {
            return;
        }
        long departmentId = ClinicalIds.parsePositiveId(summary.departmentId(), "科室编号");
        assertClinicalDepartmentAccess(actor, departmentId);
    }

    void authorizePrescriptionCheckIn(AuthenticatedActor actor, PrescriptionEntity rx) {
        if (actor.hasRole(RoleCode.PATIENT)) {
            requireSelf(idText(rx.getPatientId()), actor.userId());
            return;
        }
        if (!actor.isStaff()) {
            throw new DomainExceptions.AccessDeniedForResourceException("无权办理药房签到");
        }
        if (actor.hasRole(RoleCode.ADMIN) || actor.hasRole(RoleCode.QC_OFFICER)) {
            throw new DomainExceptions.AccessDeniedForResourceException("当前角色无权办理药房签到");
        }
        if (actor.hasRole(RoleCode.PHARMACIST)) {
            requireCurrentDoctorId(actor);
            return;
        }
        assertClinicalDepartmentAccess(actor, rx.getDepartmentId());
    }

    void assertClinicalDepartmentAccess(AuthenticatedActor actor, Long departmentId) {
        if (isDoctor(actor)) {
            String doctorId = requireCurrentDoctorId(actor);
            assertDoctorInDepartment(doctorId, departmentId);
            return;
        }
        if (actor.hasRole(RoleCode.NURSE) || actor.hasRole(RoleCode.HEAD_NURSE)) {
            assertNurseInDepartment(actor.userId(), departmentId);
            return;
        }
        throw new DomainExceptions.AccessDeniedForResourceException("当前角色无权访问该处方");
    }

    void assertDoctorInDepartment(String doctorId, Long departmentId) {
        if (departmentId == null) {
            throw new DomainExceptions.AccessDeniedForResourceException("处方缺少科室归属");
        }
        try {
            StaffPort.DoctorBrief doctor = staffPort.getDoctor(doctorId, Long.toString(departmentId));
            if (doctor == null) {
                throw new DomainExceptions.AccessDeniedForResourceException("医生不属于处方科室");
            }
        } catch (DomainExceptions.ResourceNotFoundException
                 | DomainExceptions.AccessDeniedForResourceException ex) {
            throw new DomainExceptions.AccessDeniedForResourceException("医生不属于处方科室");
        }
    }

    void assertNurseInDepartment(String userId, Long departmentId) {
        StaffPort.NurseIdentity identity;
        try {
            identity = staffPort.getNurseByUser(userId);
        } catch (DomainExceptions.ResourceNotFoundException
                 | DomainExceptions.AccessDeniedForResourceException ex) {
            throw new DomainExceptions.AccessDeniedForResourceException("当前账号没有可用的护士档案");
        }
        if (identity == null
                || identity.departmentId() == null
                || departmentId == null
                || !identity.departmentId().equals(Long.toString(departmentId))
                || !"ACTIVE".equals(identity.status())) {
            throw new DomainExceptions.AccessDeniedForResourceException("护士不属于处方科室");
        }
    }

    void requireSelf(String patientId, String userId) {
        PatientPort.SelfCheckResult result;
        try {
            result = patientPort.verifySelf(patientId, userId);
        } catch (DomainExceptions.ExternalServiceException
                 | DomainExceptions.AccessDeniedForResourceException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            throw new DomainExceptions.ExternalServiceException("患者本人关系校验失败", ex);
        }
        if (result == null || !result.isSelf()) {
            throw new DomainExceptions.AccessDeniedForResourceException("只能访问本人的处方");
        }
    }

    static void requireInternalScope(AuthenticatedActor actor, Set<String> allowedScopes) {
        for (String scope : allowedScopes) {
            if (actor.hasScope(scope)) {
                return;
            }
        }
        throw new DomainExceptions.AccessDeniedForResourceException("缺少内部服务 scope");
    }

    static boolean isDoctor(AuthenticatedActor actor) {
        return actor.roles().stream().anyMatch(RoleCode::isClinicalDoctor);
    }

    PrescriptionView readView(long prescriptionId, boolean interactionUnchecked, List<InteractionWarning> warnings) {
        return readView(prescriptionId, interactionUnchecked, warnings, null);
    }

    PrescriptionView readView(long prescriptionId, boolean interactionUnchecked,
            List<InteractionWarning> warnings, String assistantMessage) {
        PrescriptionEntity rx = prescriptionMapper.selectById(prescriptionId);
        if (rx == null) {
            throw new DomainExceptions.ResourceNotFoundException("处方不存在");
        }
        List<PrescriptionItemEntity> rows = prescriptionItemMapper.selectList(
                new LambdaQueryWrapper<PrescriptionItemEntity>()
                        .eq(PrescriptionItemEntity::getPrescriptionId, prescriptionId)
                        .orderByAsc(PrescriptionItemEntity::getId));
        List<PrescriptionItemView> items = rows.stream().map(this::toItemView).toList();
        BigDecimal totalAmount = BigDecimal.ZERO.setScale(2);
        for (PrescriptionItemEntity row : rows) {
            if (row.getAmount() != null) {
                totalAmount = totalAmount.add(row.getAmount());
            }
        }
        totalAmount = totalAmount.setScale(2, RoundingMode.HALF_UP);
        JsonNode shortages = null;
        if (rx.getShortages() != null && !rx.getShortages().isBlank()) {
            shortages = ConfigJson.read(objectMapper, rx.getShortages());
        }
        return new PrescriptionView(
                idText(rx.getId()),
                rx.getPrescriptionNo(),
                idText(rx.getRegistrationId()),
                idText(rx.getPatientId()),
                idText(rx.getDoctorId()),
                idText(rx.getDepartmentId()),
                rx.getDiagnosis(),
                idText(rx.getExamOrderId()),
                rx.getPreviousPrescriptionNo(),
                rx.getPharmacyStatus(),
                rx.getPayOrderNo(),
                rx.getPayStatus(),
                idText(rx.getPayerUserId()),
                rx.getRefundNo(),
                shortages,
                toOffset(rx.getCheckInTime()),
                toOffset(rx.getCallTime()),
                toOffset(rx.getArriveTime()),
                rx.getReviewResult(),
                rx.getReviewRemark(),
                rx.getReturnReason(),
                idText(rx.getPharmacistId()),
                toOffset(rx.getDispensedAt()),
                toOffset(rx.getCreatedAt()),
                toOffset(rx.getUpdatedAt()),
                rx.getVersion(),
                totalAmount,
                interactionUnchecked,
                warnings,
                assistantMessage,
                items
        );
    }

    /**
     * 对李组开放的处方视图（SH-RX-06 查询 / SH-RX-07 回写响应）：明细 drugId
     * 翻译为李组目录 ID。落库恒为沈组 ID（沈组 10 头孢克肟、6 布洛芬），
     * 直接透传李组查不到药甚至串药（李组 6 是头孢克肟、7 是布洛芬）；
     * joint 无对应药品明确失败，local-stub 恒等不变。
     */
    PrescriptionView readInternalView(long prescriptionId) {
        PrescriptionView view = readView(prescriptionId, false, List.of());
        List<PrescriptionItemView> items = view.items().stream()
                .map(item -> new PrescriptionItemView(
                        item.prescriptionItemId(),
                        liDrugPort.externalDrugId(item.drugId()),
                        item.drugName(),
                        item.drugUsage(),
                        item.drugNumber(),
                        item.drugPrice(),
                        item.amount()))
                .toList();
        return new PrescriptionView(
                view.prescriptionId(), view.prescriptionNo(), view.registrationId(),
                view.patientId(), view.doctorId(), view.departmentId(),
                // 存量处方诊断为空时带入问诊初步诊断，李组审方才有前置数据。
                resolveDiagnosis(Long.parseLong(view.registrationId()), view.diagnosis()),
                view.examOrderId(), view.previousPrescriptionNo(), view.pharmacyStatus(),
                view.payOrderNo(), view.payStatus(), view.payerUserId(), view.refundNo(),
                view.shortages(), view.checkInTime(), view.callTime(), view.arriveTime(),
                view.reviewResult(), view.reviewRemark(), view.returnReason(),
                view.pharmacistId(), view.dispensedAt(), view.createdAt(), view.updatedAt(),
                view.version(), view.totalAmount(), view.interactionUnchecked(),
                view.interactionWarnings(), view.assistantMessage(), items);
    }

    PrescriptionItemView toItemView(PrescriptionItemEntity row) {
        return new PrescriptionItemView(
                idText(row.getId()),
                idText(row.getDrugId()),
                row.getDrugName(),
                row.getDrugUsage(),
                row.getDrugNumber(),
                row.getDrugPrice(),
                row.getAmount()
        );
    }

    PrescriptionEntity findPrescriptionByNo(String prescriptionNo) {
        return prescriptionMapper.selectOne(new LambdaQueryWrapper<PrescriptionEntity>()
                .eq(PrescriptionEntity::getPrescriptionNo, prescriptionNo)
                .last("LIMIT 1"));
    }

    String knownPatientId(long registrationId) {
        try {
            PrescriptionEntity row = prescriptionMapper.selectOne(
                    new LambdaQueryWrapper<PrescriptionEntity>()
                            .eq(PrescriptionEntity::getRegistrationId, registrationId)
                            .isNotNull(PrescriptionEntity::getPatientId)
                            .last("LIMIT 1"));
            if (row != null && row.getPatientId() != null) {
                return Long.toString(row.getPatientId());
            }
            ExamOrderEntity exam = examOrderMapper.selectOne(new LambdaQueryWrapper<ExamOrderEntity>()
                    .eq(ExamOrderEntity::getRegistrationId, registrationId)
                    .isNotNull(ExamOrderEntity::getPatientId)
                    .last("LIMIT 1"));
            return exam == null || exam.getPatientId() == null ? null : Long.toString(exam.getPatientId());
        } catch (RuntimeException ex) {
            return null;
        }
    }

    String generatePrescriptionNo() {
        return "CF" + DAY_DATE.format(clock.instant()) + IdWorker.getIdStr();
    }

    String serializeJson(JsonNode node) {
        try {
            return objectMapper.writeValueAsString(node);
        } catch (JsonProcessingException ex) {
            throw new DomainExceptions.ValidationException("shortages JSON 序列化失败");
        }
    }

    String idempotentBody(String prefix, Object command) {
        try {
            return prefix + "|" + objectMapper.writeValueAsString(command);
        } catch (JsonProcessingException ex) {
            throw new DomainExceptions.ValidationException("请求体无法序列化");
        }
    }

    LocalDateTime now() {
        return LocalDateTime.ofInstant(clock.instant().truncatedTo(ChronoUnit.MILLIS), ZoneOffset.UTC);
    }

    static OffsetDateTime toOffset(LocalDateTime time) {
        return time == null ? null : time.atOffset(ZoneOffset.UTC);
    }

    static String idText(Long id) {
        return id == null ? null : Long.toString(id);
    }

    static String safeTrim(String raw) {
        return raw == null ? "" : raw.trim();
    }

    static String requiredPrescriptionNo(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new DomainExceptions.ValidationException("处方号不能为空");
        }
        String value = raw.trim();
        if (value.length() > 32) {
            throw new DomainExceptions.ValidationException("处方号不能超过 32 位");
        }
        return value;
    }

    static Long optionalPositiveLong(String raw, String label) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return ClinicalIds.parsePositiveId(raw, label);
    }

    static LocalDateTime parseOptionalTime(String raw, String label) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String text = raw.trim();
        try {
            return OffsetDateTime.parse(text)
                    .withOffsetSameInstant(ZoneOffset.UTC)
                    .toLocalDateTime()
                    .truncatedTo(ChronoUnit.MILLIS);
        } catch (DateTimeParseException ignored) {
            // 跨组宽容解析：李组回写时间可能是空格分隔的墙钟时间
            // （yyyy-MM-dd HH:mm:ss）或毫秒时间戳，与无偏移 ISO 同口径按墙钟落库，
            // 不因格式差异整单回写失败（2026-12-30 药房签到回写实测）。
            String normalized = text.replace(' ', 'T').replace('/', '-');
            try {
                return LocalDateTime.parse(normalized).truncatedTo(ChronoUnit.MILLIS);
            } catch (DateTimeParseException ignoredAgain) {
                if (text.matches("\\d{10}(\\.\\d{1,9})?")) {
                    // 李组 Instant 经 RestClient 默认转换器序列化为小数纪元秒
                    // （如 1798604962.123456789），按 UTC 解析。
                    int dot = text.indexOf('.');
                    long epochSecond = Long.parseLong(dot < 0 ? text : text.substring(0, dot));
                    long nanos = dot < 0 ? 0 : Long.parseLong((text.substring(dot + 1) + "000000000").substring(0, 9));
                    return LocalDateTime.ofInstant(java.time.Instant.ofEpochSecond(epochSecond, nanos), ZoneOffset.UTC)
                            .truncatedTo(ChronoUnit.MILLIS);
                }
                if (text.matches("\\d{13}")) {
                    return LocalDateTime.ofInstant(
                            java.time.Instant.ofEpochMilli(Long.parseLong(text)), ZoneOffset.UTC)
                            .truncatedTo(ChronoUnit.MILLIS);
                }
                throw new DomainExceptions.ValidationException(label + " 必须为 ISO 8601 时间");
            }
        }
    }

    static Long tryLong(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    static String required(String value, String label) {
        if (value == null || value.isBlank()) {
            throw new DomainExceptions.ValidationException(label + "不能为空");
        }
        return value.trim();
    }

    static String optionalTrim(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return value.trim();
    }
}
