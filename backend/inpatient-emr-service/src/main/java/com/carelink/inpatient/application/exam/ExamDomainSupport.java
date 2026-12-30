package com.carelink.inpatient.application.exam;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.carelink.inpatient.application.common.ClinicalIds;
import com.carelink.inpatient.application.emr.TreatmentPlanSyncService;
import com.carelink.inpatient.application.exam.ExamModels.ExamOrderView;
import com.carelink.inpatient.application.exam.ExamModels.ExamRequestView;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.domain.exception.InpatientException;
import com.carelink.inpatient.infrastructure.idempotency.IdempotencyGuard;
import com.carelink.inpatient.application.port.BillingPort;
import com.carelink.inpatient.application.port.LiExamPort;
import com.carelink.inpatient.application.port.OutpatientPort;
import com.carelink.inpatient.application.port.PatientPort;
import com.carelink.inpatient.application.port.StaffPort;
import com.carelink.inpatient.infrastructure.persistence.entity.ExamOrderEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.ExamRequestEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.ExamCheckInMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.ExamOrderMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.ExamRequestMapper;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;

@Component
public class ExamDomainSupport {

    static final RoleCode[] DOCTOR_ROLES = {
            RoleCode.DOCTOR, RoleCode.RESIDENT, RoleCode.ATTENDING, RoleCode.CHIEF
    };
    static final Set<String> EXAM_TYPES = Set.of("CHECK", "INSPECTION");
    static final Set<String> REGISTRATION_VALID_STATUSES = Set.of(
            "RESERVED", "CHECKED_IN", "IN_PROGRESS", "VISITED"
    );
    static final Set<String> EXECUTION_TARGET_STATES = Set.of("ASSIGNED", "EXECUTING", "DONE");
    static final Set<String> EXECUTION_FORBIDDEN_PRECONDITIONS = Set.of(
            "OPENED", "PENDING_PAY", "PAID", "CANCELLED"
    );
    static final String SCOPE_SHEN_EXAM_READ = "shen.exam:read";
    static final String SCOPE_INPATIENT_EMR_READ = "inpatient.emr:read";
    static final String SCOPE_SHEN_EXAM_WRITE = "shen.exam:write";
    static final DateTimeFormatter ORDER_NO_TIME = DateTimeFormatter
            .ofPattern("yyyyMMddHHmmssSSS")
            .withZone(ZoneOffset.UTC);
    static final int ORDER_LOCK_STRIPES = 64;

    private final ReentrantLock[] orderLocks = new ReentrantLock[ORDER_LOCK_STRIPES];

    final ExamOrderMapper orderMapper;
    final ExamRequestMapper requestMapper;
    final ExamCheckInMapper checkInMapper;
    final LiExamPort liExamPort;
    final BillingPort billingPort;
    final OutpatientPort outpatientPort;
    final PatientPort patientPort;
    final StaffPort staffPort;
    final IdempotencyGuard idempotencyGuard;
    final ObjectMapper objectMapper;
    final Clock clock;
    final TransactionTemplate transactionTemplate;
    final TreatmentPlanSyncService treatmentPlanSync;

    public ExamDomainSupport(
            ExamOrderMapper orderMapper,
            ExamRequestMapper requestMapper,
            ExamCheckInMapper checkInMapper,
            LiExamPort liExamPort,
            BillingPort billingPort,
            OutpatientPort outpatientPort,
            PatientPort patientPort,
            StaffPort staffPort,
            IdempotencyGuard idempotencyGuard,
            ObjectMapper objectMapper,
            Clock clock,
            PlatformTransactionManager transactionManager,
            TreatmentPlanSyncService treatmentPlanSync
    ) {
        this.orderMapper = orderMapper;
        this.requestMapper = requestMapper;
        this.checkInMapper = checkInMapper;
        this.liExamPort = liExamPort;
        this.billingPort = billingPort;
        this.outpatientPort = outpatientPort;
        this.patientPort = patientPort;
        this.staffPort = staffPort;
        this.idempotencyGuard = idempotencyGuard;
        this.objectMapper = objectMapper;
        this.clock = clock;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.treatmentPlanSync = treatmentPlanSync;
        for (int i = 0; i < ORDER_LOCK_STRIPES; i++) {
            this.orderLocks[i] = new ReentrantLock();
        }
    }

    ReentrantLock orderLock(long orderId) {
        return orderLocks[(int) Math.floorMod(orderId, (long) ORDER_LOCK_STRIPES)];
    }

    String knownPatientId(long registrationId) {
        try {
            ExamOrderEntity row = orderMapper.selectOne(new LambdaQueryWrapper<ExamOrderEntity>()
                    .eq(ExamOrderEntity::getRegistrationId, registrationId)
                    .isNotNull(ExamOrderEntity::getPatientId)
                    .last("LIMIT 1"));
            return row == null || row.getPatientId() == null ? null : Long.toString(row.getPatientId());
        } catch (RuntimeException ex) {
            return null;
        }
    }

    BillingPort.PaymentCreateRequest buildPayCreateRequest(
            ExamOrderEntity order,
            List<ExamRequestEntity> requests,
            String payerUserId,
            BigDecimal totalAmount
    ) {
        List<BillingPort.PaymentItem> payItems = new ArrayList<>();
        for (ExamRequestEntity request : requests) {
            String itemType = "CHECK".equals(request.getExamType()) ? "EXAM_FEE" : "LAB_FEE";
            BigDecimal amount = request.getItemPrice()
                    .multiply(request.getQuantity())
                    .setScale(2, RoundingMode.HALF_UP);
            payItems.add(new BillingPort.PaymentItem(
                    Long.toString(request.getId()),
                    itemType,
                    request.getItemName(),
                    request.getItemPrice(),
                    request.getQuantity(),
                    amount
            ));
        }
        return new BillingPort.PaymentCreateRequest(
                BillingPort.BIZ_TYPE_EXAM_ORDER,
                order.getExamOrderNo(),
                payerUserId,
                Long.toString(order.getPatientId()),
                "门诊检查检验费用",
                totalAmount,
                payItems
        );
    }

    void authorizeRead(AuthenticatedActor actor, ExamOrderEntity order) {
        if (actor.hasRole(RoleCode.PATIENT)) {
            requireSelf(Long.toString(order.getPatientId()), actor.userId());
            return;
        }
        if (!actor.isStaff()) {
            throw new DomainExceptions.AccessDeniedForResourceException("无权访问该检查申请");
        }
        if (actor.hasRole(RoleCode.ADMIN)) {
            throw new DomainExceptions.AccessDeniedForResourceException("管理员无权访问检查申请");
        }
        if (actor.hasRole(RoleCode.QC_OFFICER)) {
            return;
        }
        if (isDoctor(actor)) {
            String doctorId = requireCurrentDoctorId(actor);
            if (doctorId.equals(Long.toString(order.getDoctorId()))
                    || sameDepartment(actor, order)
                    || doctorBelongsToDepartment(doctorId, order.getDepartmentId())) {
                return;
            }
            throw new DomainExceptions.AccessDeniedForResourceException("无权访问该检查申请");
        }
        if (actor.hasRole(RoleCode.NURSE) || actor.hasRole(RoleCode.HEAD_NURSE)) {
            if (sameDepartment(actor, order)) {
                return;
            }
            throw new DomainExceptions.AccessDeniedForResourceException("无权访问该检查申请");
        }
        throw new DomainExceptions.AccessDeniedForResourceException("无权访问该检查申请");
    }

    void authorizeRegistrationRead(
            AuthenticatedActor actor, OutpatientPort.RegistrationSummary summary) {
        if (actor.hasRole(RoleCode.PATIENT)) {
            requireSelf(summary.patientId(), actor.userId());
            return;
        }
        if (!actor.isStaff()) {
            throw new DomainExceptions.AccessDeniedForResourceException("无权访问该挂号检查单");
        }
        if (actor.hasRole(RoleCode.ADMIN)) {
            throw new DomainExceptions.AccessDeniedForResourceException("管理员无权访问检查申请");
        }
        if (actor.hasRole(RoleCode.QC_OFFICER)) {
            return;
        }
        long departmentId = ClinicalIds.parsePositiveId(summary.departmentId(), "科室编号");
        if (isDoctor(actor)) {
            String doctorId = requireCurrentDoctorId(actor);
            if (doctorId.equals(summary.doctorId() == null ? "" : summary.doctorId().trim())
                    || (actor.departmentId() != null
                        && actor.departmentId().trim().equals(Long.toString(departmentId)))
                    || doctorBelongsToDepartment(doctorId, departmentId)) {
                return;
            }
            throw new DomainExceptions.AccessDeniedForResourceException("无权访问该挂号检查单");
        }
        if (actor.hasRole(RoleCode.NURSE) || actor.hasRole(RoleCode.HEAD_NURSE)) {
            if (actor.departmentId() != null
                    && actor.departmentId().trim().equals(Long.toString(departmentId))) {
                return;
            }
            throw new DomainExceptions.AccessDeniedForResourceException("无权访问该挂号检查单");
        }
        throw new DomainExceptions.AccessDeniedForResourceException("无权访问该挂号检查单");
    }

    Long authorizeCheckIn(AuthenticatedActor actor, ExamOrderEntity order) {
        if (actor.hasRole(RoleCode.PATIENT)) {
            requireSelf(Long.toString(order.getPatientId()), actor.userId());
            return null;
        }
        if (!actor.isStaff()) {
            throw new DomainExceptions.AccessDeniedForResourceException("无权办理检查签到");
        }
        if (actor.hasRole(RoleCode.ADMIN)) {
            throw new DomainExceptions.AccessDeniedForResourceException("管理员无权办理检查签到");
        }
        if (actor.hasRole(RoleCode.QC_OFFICER)) {
            throw new DomainExceptions.AccessDeniedForResourceException("质控人员无权办理检查签到");
        }
        if (isDoctor(actor)) {
            String doctorId = requireCurrentDoctorId(actor);
            if (doctorId.equals(Long.toString(order.getDoctorId()))
                    || sameDepartment(actor, order)
                    || doctorBelongsToDepartment(doctorId, order.getDepartmentId())) {
                return Long.parseLong(doctorId);
            }
            throw new DomainExceptions.AccessDeniedForResourceException("无权办理该检查申请签到");
        }
        if (actor.hasRole(RoleCode.NURSE) || actor.hasRole(RoleCode.HEAD_NURSE)) {
            if (sameDepartment(actor, order)) {
                return null;
            }
            throw new DomainExceptions.AccessDeniedForResourceException("无权办理该检查申请签到");
        }
        throw new DomainExceptions.AccessDeniedForResourceException("无权办理检查签到");
    }

    void assertSyncAuthorized(AuthenticatedActor actor, ExamOrderEntity order, String doctorId) {
        if (doctorId.equals(Long.toString(order.getDoctorId()))) {
            return;
        }
        if (sameDepartment(actor, order) || doctorBelongsToDepartment(doctorId, order.getDepartmentId())) {
            return;
        }
        throw new DomainExceptions.AccessDeniedForResourceException("无权同步该检查申请缴费状态");
    }

    void assertOrderDoctor(ExamOrderEntity order, String doctorId) {
        if (order.getDoctorId() == null || !Long.toString(order.getDoctorId()).equals(doctorId)) {
            throw new DomainExceptions.AccessDeniedForResourceException("仅原开单医生可以操作该检查申请");
        }
    }

    boolean sameDepartment(AuthenticatedActor actor, ExamOrderEntity order) {
        String departmentId = actor.departmentId();
        return departmentId != null
                && !departmentId.isBlank()
                && order.getDepartmentId() != null
                && departmentId.trim().equals(Long.toString(order.getDepartmentId()));
    }

    boolean doctorBelongsToDepartment(String doctorId, Long departmentId) {
        if (departmentId == null) {
            return false;
        }
        try {
            StaffPort.DoctorBrief doctor = staffPort.getDoctor(doctorId, Long.toString(departmentId));
            return doctor != null;
        } catch (DomainExceptions.ResourceNotFoundException
                 | DomainExceptions.AccessDeniedForResourceException ex) {
            return false;
        } catch (DomainExceptions.ExternalServiceException ex) {
            throw ex;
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
            throw new DomainExceptions.AccessDeniedForResourceException("只能访问本人的检查申请");
        }
    }

    static void requireInternalScope(AuthenticatedActor actor, Set<String> allowedScopes) {
        if (!actor.isStaff()) {
            throw new DomainExceptions.AccessDeniedForResourceException("患者角色不能访问内部检查接口");
        }
        for (String scope : allowedScopes) {
            if (actor.hasScope(scope)) {
                return;
            }
        }
        throw new DomainExceptions.AccessDeniedForResourceException("缺少内部服务 scope");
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

    static boolean isDoctor(AuthenticatedActor actor) {
        return actor.roles().stream().anyMatch(RoleCode::isClinicalDoctor);
    }

    ExamOrderView readOrderView(long orderId) {
        return readOrderView(orderId, null);
    }

    ExamOrderView readOrderView(long orderId, LiExamPort.LiDiagnosisAdvice advice) {
        ExamOrderEntity order = orderMapper.selectById(orderId);
        if (order == null) {
            throw new DomainExceptions.ResourceNotFoundException("检查申请不存在");
        }
        List<ExamRequestView> items = loadRequests(orderId).stream()
                .map(this::toRequestView)
                .toList();
        boolean readyAdvice = advice != null && "READY".equals(advice.status());
        return new ExamOrderView(
                Long.toString(order.getId()),
                order.getExamOrderNo(),
                idText(order.getRegistrationId()),
                idText(order.getPatientId()),
                idText(order.getDoctorId()),
                idText(order.getDepartmentId()),
                order.getClinicalDiagnosis(),
                order.getPayOrderNo(),
                order.getPayStatus(),
                idText(order.getPayerUserId()),
                order.getTotalAmount(),
                order.getItemCount(),
                Integer.valueOf(1).equals(order.getAllDone()),
                order.getAdviceStatus(),
                order.getCancelState(),
                order.getVersion(),
                toOffset(order.getCreatedAt()),
                toOffset(order.getUpdatedAt()),
                items,
                readyAdvice ? advice.adviceId() : null,
                readyAdvice ? advice.diagnosisAdvice() : null,
                readyAdvice ? advice.evidence() : null,
                readyAdvice ? advice.allergyStatus() : null
        );
    }

    ExamRequestEntity requireRequest(long requestId) {
        ExamRequestEntity request = requestMapper.selectById(requestId);
        if (request == null) {
            throw new DomainExceptions.ResourceNotFoundException("检查分项不存在");
        }
        return request;
    }

    ExamRequestView readRequestView(long requestId) {
        return toRequestView(requireRequest(requestId));
    }

    List<ExamRequestEntity> loadRequests(long orderId) {
        return requestMapper.selectList(new LambdaQueryWrapper<ExamRequestEntity>()
                .eq(ExamRequestEntity::getExamOrderId, orderId)
                .orderByAsc(ExamRequestEntity::getId));
    }

    ExamRequestView toRequestView(ExamRequestEntity row) {
        return new ExamRequestView(
                Long.toString(row.getId()),
                idText(row.getMedicalTechnologyId()),
                row.getExamType(),
                row.getRequestInfo(),
                row.getItemName(),
                row.getItemPrice(),
                row.getQuantity(),
                row.getExamState(),
                row.getCheckInStatus(),
                idText(row.getEquipmentId()),
                row.getAssignReason(),
                row.getExamResult(),
                idText(row.getResultFileId()),
                toOffset(row.getFinishTime()),
                idText(row.getExecutorDoctorId())
        );
    }

    String generateExamOrderNo() {
        String time = ORDER_NO_TIME.format(clock.instant());
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 6).toUpperCase();
        return "EO" + time + suffix;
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

    static boolean orderIdEquals(Long left, long right) {
        return left != null && left == right;
    }

    static Long optionalPositiveLong(String raw, String label) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return ClinicalIds.parsePositiveId(raw, label);
    }

    static LocalDateTime parseFinishTime(String raw) {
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
            // 与药房回写同口径宽容解析空格分隔墙钟时间/毫秒时间戳，防格式差异整单失败。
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
                throw new DomainExceptions.ValidationException("finishTime 必须为 ISO 8601 时间");
            }
        }
    }

    static String optionalTrim(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return value.trim();
    }

    static String trimToNull(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return value.trim();
    }
}
