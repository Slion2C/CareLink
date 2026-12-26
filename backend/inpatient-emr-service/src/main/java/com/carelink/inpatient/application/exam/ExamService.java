package com.carelink.inpatient.application.exam;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.carelink.inpatient.application.exam.ExamModels.ExamCancelRequest;
import com.carelink.inpatient.application.exam.ExamModels.ExamCatalogItemView;
import com.carelink.inpatient.application.exam.ExamModels.ExamCatalogPageView;
import com.carelink.inpatient.application.exam.ExamModels.ExamCheckInView;
import com.carelink.inpatient.application.exam.ExamModels.ExamExecutionRequest;
import com.carelink.inpatient.application.exam.ExamModels.ExamItemCreate;
import com.carelink.inpatient.application.exam.ExamModels.ExamOrderCreateRequest;
import com.carelink.inpatient.application.exam.ExamModels.ExamOrderView;
import com.carelink.inpatient.application.exam.ExamModels.ExamRequestView;
import com.carelink.inpatient.application.exam.ExamModels.ExamSubmitRequest;
import com.carelink.inpatient.application.emr.TreatmentPlanSyncService;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.domain.exception.InpatientException;
import com.carelink.inpatient.infrastructure.idempotency.IdempotencyGuard;
import com.carelink.inpatient.infrastructure.integration.port.BillingPort;
import com.carelink.inpatient.infrastructure.integration.port.IdempotencyKeys;
import com.carelink.inpatient.infrastructure.integration.port.LiExamPort;
import com.carelink.inpatient.infrastructure.integration.port.OutpatientPort;
import com.carelink.inpatient.infrastructure.integration.port.PatientPort;
import com.carelink.inpatient.infrastructure.integration.port.StaffPort;
import com.carelink.inpatient.infrastructure.persistence.entity.ExamCheckInEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.ExamOrderEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.ExamRequestEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.ExamCheckInMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.ExamOrderMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.ExamRequestMapper;
import com.carelink.inpatient.infrastructure.security.ActorContext;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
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
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 门诊检查检验全闭环：SH-EXAM-01～06 Web 接口与 SH-CHK-01/02、SH-EXAM-05 对内接口。
 * 所有检查写操作统一先锁 exam_order，再读取/更新 exam_request 与 exam_check_in。
 */
@Service
public class ExamService {

    private static final Logger log = LoggerFactory.getLogger(ExamService.class);

    // DOCTOR 为基础临床角色；职级角色保留既有演示兼容，实际门诊资格由 COM-07 outpatientOnly 严格校验。
    private static final RoleCode[] DOCTOR_ROLES = {
            RoleCode.DOCTOR, RoleCode.RESIDENT, RoleCode.ATTENDING, RoleCode.CHIEF
    };
    private static final Set<String> EXAM_TYPES = Set.of("CHECK", "INSPECTION");
    private static final Set<String> REGISTRATION_VALID_STATUSES = Set.of(
            "RESERVED", "CHECKED_IN", "IN_PROGRESS", "VISITED"
    );
    private static final Set<String> EXECUTION_TARGET_STATES = Set.of("ASSIGNED", "EXECUTING", "DONE");
    private static final Set<String> EXECUTION_FORBIDDEN_PRECONDITIONS = Set.of(
            "OPENED", "PENDING_PAY", "PAID", "CANCELLED"
    );
    private static final String SCOPE_SHEN_EXAM_READ = "shen.exam:read";
    private static final String SCOPE_INPATIENT_EMR_READ = "inpatient.emr:read";
    private static final String SCOPE_SHEN_EXAM_WRITE = "shen.exam:write";
    private static final DateTimeFormatter ORDER_NO_TIME = DateTimeFormatter
            .ofPattern("yyyyMMddHHmmssSSS")
            .withZone(ZoneOffset.UTC);
    private static final int ORDER_LOCK_STRIPES = 64;

    private final ReentrantLock[] orderLocks = new ReentrantLock[ORDER_LOCK_STRIPES];
    private final ExamOrderMapper orderMapper;
    private final ExamRequestMapper requestMapper;
    private final ExamCheckInMapper checkInMapper;
    private final LiExamPort liExamPort;
    private final BillingPort billingPort;
    private final OutpatientPort outpatientPort;
    private final PatientPort patientPort;
    private final StaffPort staffPort;
    private final IdempotencyGuard idempotencyGuard;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final TransactionTemplate transactionTemplate;
    private final TreatmentPlanSyncService treatmentPlanSync;

    public ExamService(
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

    private ReentrantLock orderLock(long orderId) {
        return orderLocks[(int) Math.floorMod(orderId, (long) ORDER_LOCK_STRIPES)];
    }

    // ---------------------------------------------------------------------
    // LI-CAT-01 检查项目目录透传（含 orderable / unavailableReason）
    // ---------------------------------------------------------------------

    public ExamCatalogPageView listExamCatalog(
            String techType,
            String keyword,
            Boolean enabled,
            Integer page,
            Integer size
    ) {
        AuthenticatedActor actor = ActorContext.requireRole(DOCTOR_ROLES);
        requireCurrentDoctorId(actor);
        String normalizedType = trimToNull(techType);
        if (normalizedType != null && !EXAM_TYPES.contains(normalizedType)) {
            throw new DomainExceptions.ValidationException("techType 必须为 CHECK 或 INSPECTION");
        }
        Boolean effectiveEnabled = enabled == null ? Boolean.TRUE : enabled;
        int effectivePage = page == null ? 1 : page;
        if (effectivePage < 1) {
            throw new DomainExceptions.ValidationException("page 必须大于等于 1");
        }
        int effectiveSize = size == null ? 50 : size;
        if (effectiveSize < 1 || effectiveSize > 100) {
            throw new DomainExceptions.ValidationException("size 必须在 1～100 之间");
        }
        LiExamPort.PortPage<LiExamPort.MedicalTechItem> portPage;
        try {
            portPage = liExamPort.listMedicalTechnologies(
                    normalizedType,
                    trimToNull(keyword),
                    effectiveEnabled,
                    effectivePage,
                    effectiveSize
            );
        } catch (InpatientException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            throw new DomainExceptions.ExternalServiceException("检查项目目录查询失败", ex);
        }
        if (portPage == null) {
            throw new DomainExceptions.ExternalServiceException("检查项目目录查询失败");
        }
        List<ExamCatalogItemView> items = new ArrayList<>();
        if (portPage.items() != null) {
            for (LiExamPort.MedicalTechItem item : portPage.items()) {
                if (item == null) {
                    continue;
                }
                items.add(new ExamCatalogItemView(
                        item.medicalTechnologyId(),
                        item.techName(),
                        item.techType(),
                        item.techPrice(),
                        item.requiredEquipType(),
                        item.departmentId(),
                        item.enabled(),
                        item.isOrderable(),
                        item.effectiveUnavailableReason()
                ));
            }
        }
        return new ExamCatalogPageView(items, portPage.page(), portPage.size(), portPage.total());
    }

    // ---------------------------------------------------------------------
    // SH-EXAM-01 创建检查/检验申请
    // ---------------------------------------------------------------------

    public ExamOrderView createExamOrder(
            String registrationId,
            String idempotencyKey,
            ExamOrderCreateRequest command
    ) {
        AuthenticatedActor actor = ActorContext.requireRole(DOCTOR_ROLES);
        String doctorId = requireCurrentDoctorId(actor);
        long regId = parseId(registrationId, "挂号单编号");
        String body = idempotentBody("SH-EXAM-01|" + regId, command);
        return idempotencyGuard.execute(actor.userId(), "SH-EXAM-01", idempotencyKey, body, () -> {
            ValidatedCreate valid = validateCreate(command);
            OutpatientPort.RegistrationSummary summary =
                    outpatientPort.getRegistrationSummary(Long.toString(regId), knownPatientId(regId));
            if (summary == null) {
                throw new DomainExceptions.ResourceNotFoundException("挂号单不存在");
            }
            if (summary.status() == null || !REGISTRATION_VALID_STATUSES.contains(summary.status())) {
                throw new DomainExceptions.StateConflictException("当前挂号状态不可开立检查申请");
            }
            if (summary.doctorId() == null || !summary.doctorId().trim().equals(doctorId)) {
                throw new DomainExceptions.AccessDeniedForResourceException("挂号单不属于当前医生，不能开立检查申请");
            }
            long patientId = parseId(summary.patientId(), "患者编号");
            long departmentId = parseId(summary.departmentId(), "科室编号");
            staffPort.requireOutpatientDoctor(doctorId, summary.departmentId());
            List<PricedItem> priced = priceItems(valid.items());
            BigDecimal totalAmount = BigDecimal.ZERO.setScale(2);
            for (PricedItem item : priced) {
                totalAmount = totalAmount.add(item.amount());
            }
            BigDecimal finalTotal = totalAmount;
            ExamOrderView created = transactionTemplate.execute(status -> createOrderInTx(
                    regId,
                    patientId,
                    Long.parseLong(doctorId),
                    departmentId,
                    valid.clinicalDiagnosis(),
                    priced,
                    finalTotal
            ));
            StringBuilder line = new StringBuilder("检查检验：");
            for (PricedItem item : priced) {
                line.append(item.itemName()).append("（").append(item.requestInfo()).append("）；");
            }
            treatmentPlanSync.appendToDraft(regId, line.toString(), Long.parseLong(actor.userId()));
            return created;
        });
    }

    private List<PricedItem> priceItems(List<ValidatedItem> items) {
        List<PricedItem> priced = new ArrayList<>();
        for (ValidatedItem item : items) {
            LiExamPort.MedicalTechItem tech;
            try {
                tech = liExamPort.getMedicalTechnology(item.medicalTechnologyId());
            } catch (InpatientException ex) {
                throw ex;
            } catch (RuntimeException ex) {
                throw new DomainExceptions.ExternalServiceException("检查项目字典查询失败", ex);
            }
            if (tech == null) {
                throw new DomainExceptions.ExternalServiceException("检查项目字典返回为空");
            }
            String techId = item.medicalTechnologyId();
            if (!tech.enabled() || "DISABLED".equals(tech.effectiveUnavailableReason())) {
                throw new DomainExceptions.ValidationException("检查项目已停用");
            }
            if (!tech.isOrderable()) {
                String reason = tech.effectiveUnavailableReason();
                String techName = tech.techName() == null ? "" : tech.techName().trim();
                if ("ALL_EQUIPMENT_MAINTENANCE".equals(reason)) {
                    throw new DomainExceptions.StateConflictException(
                            "检查项目当前关联仪器全部在维修，暂不可开: " + techName + "(" + techId + ")");
                }
                if ("NO_EQUIPMENT".equals(reason)) {
                    throw new DomainExceptions.StateConflictException(
                            "检查项目暂无可用关联仪器，暂不可开: " + techName + "(" + techId + ")");
                }
                throw new DomainExceptions.StateConflictException(
                        "检查项目当前不可开(" + reason + "): " + techName + "(" + techId + ")");
            }
            if (!item.examType().equals(tech.techType())) {
                throw new DomainExceptions.ValidationException("检查类型与项目字典不一致");
            }
            if (tech.techPrice() == null || tech.techPrice().signum() < 0) {
                throw new DomainExceptions.ValidationException("检查项目价格异常");
            }
            if (tech.techName() == null || tech.techName().isBlank()) {
                throw new DomainExceptions.ValidationException("检查项目名称缺失");
            }
            BigDecimal unitPrice = tech.techPrice().setScale(2, RoundingMode.HALF_UP);
            BigDecimal amount = unitPrice.multiply(item.quantity()).setScale(2, RoundingMode.HALF_UP);
            priced.add(new PricedItem(
                    item.medicalTechnologyId(),
                    item.examType(),
                    item.requestInfo(),
                    tech.techName().trim(),
                    unitPrice,
                    item.quantity(),
                    amount
            ));
        }
        return priced;
    }

    private ExamOrderView createOrderInTx(
            long registrationId,
            long patientId,
            long doctorId,
            long departmentId,
            String clinicalDiagnosis,
            List<PricedItem> priced,
            BigDecimal totalAmount
    ) {
        ExamOrderEntity order = new ExamOrderEntity();
        order.setExamOrderNo(generateExamOrderNo());
        order.setRegistrationId(registrationId);
        order.setPatientId(patientId);
        order.setDoctorId(doctorId);
        order.setDepartmentId(departmentId);
        order.setClinicalDiagnosis(clinicalDiagnosis);
        order.setTotalAmount(totalAmount);
        order.setItemCount(priced.size());
        order.setAllDone(0);
        order.setAdviceStatus("NONE");
        order.setVersion(0);
        order.setCancelState("NONE");
        orderMapper.insert(order);
        for (PricedItem item : priced) {
            ExamRequestEntity request = new ExamRequestEntity();
            request.setExamOrderId(order.getId());
            request.setMedicalTechnologyId(Long.parseLong(item.medicalTechnologyId()));
            request.setExamType(item.examType());
            request.setRequestInfo(item.requestInfo());
            request.setItemName(item.itemName());
            request.setItemPrice(item.itemPrice());
            request.setQuantity(item.quantity());
            request.setExamState("OPENED");
            request.setCheckInStatus("NOT_CHECKED_IN");
            request.setVersion(0);
            requestMapper.insert(request);
        }
        return readOrderView(order.getId());
    }

    // ---------------------------------------------------------------------
    // SH-EXAM-02 提交并创建缴费单 PAY-C01
    // ---------------------------------------------------------------------

    public ExamOrderView submitExamOrder(
            String examOrderId,
            String idempotencyKey,
            ExamSubmitRequest command
    ) {
        AuthenticatedActor actor = ActorContext.requireRole(DOCTOR_ROLES);
        String doctorId = requireCurrentDoctorId(actor);
        long orderId = parseId(examOrderId, "检查申请单编号");
        String body = idempotentBody("SH-EXAM-02|" + orderId, command);
        return idempotencyGuard.execute(actor.userId(), "SH-EXAM-02", idempotencyKey, body, () -> {
            ValidatedSubmit valid = validateSubmit(command);
            ExamOrderEntity snapshot = orderMapper.selectById(orderId);
            if (snapshot == null) {
                throw new DomainExceptions.ResourceNotFoundException("检查申请不存在");
            }
            assertOrderDoctor(snapshot, doctorId);
            staffPort.requireOutpatientDoctor(doctorId, Long.toString(snapshot.getDepartmentId()));
            ReentrantLock lock = orderLock(orderId);
            lock.lock();
            try {
                return doSubmit(orderId, doctorId, valid);
            } finally {
                lock.unlock();
            }
        });
    }

    private ExamOrderView doSubmit(long orderId, String doctorId, ValidatedSubmit valid) {
        // 阶段 1：短事务锁单落盘/复用 SUBMITTING 提交意图，释放行锁后再调用 PAY-C01。
        SubmitPreparation preparation = transactionTemplate.execute(status -> prepareSubmitInTx(orderId, doctorId, valid));
        if (preparation == null) {
            throw new IllegalStateException("提交准备事务返回为空");
        }
        // 阶段 2：事务外调用 PAY-C01（确定性幂等键），避免持有数据库行锁等待跨组网络。
        BillingPort.PayOrderView payOrder;
        try {
            payOrder = billingPort.createPayOrder(
                    preparation.payRequest(),
                    IdempotencyKeys.fit("exam-pay:" + preparation.examOrderNo())
            );
        } catch (RuntimeException ex) {
            if (isDeterministicPayCreateRejection(ex)) {
                rollbackSubmitting(orderId, preparation);
                throw ex;
            }
            if (ex instanceof DomainExceptions.ExternalServiceException external) {
                throw external;
            }
            throw new DomainExceptions.ExternalServiceException("缴费建单失败，可重试提交", ex);
        }
        validatePayOrderCreatedView(payOrder, preparation.examOrderNo(), preparation.payRequest().amount());
        // 阶段 3：短事务校验并落盘 PENDING_PAYMENT 与分项 PENDING_PAY。
        return transactionTemplate.execute(status -> finalizeSubmitInTx(orderId, doctorId, valid, preparation, payOrder));
    }

    private SubmitPreparation prepareSubmitInTx(long orderId, String doctorId, ValidatedSubmit valid) {
        ExamOrderEntity order = orderMapper.selectForUpdate(orderId);
        if (order == null) {
            throw new DomainExceptions.ResourceNotFoundException("检查申请不存在");
        }
        assertOrderDoctor(order, doctorId);
        if (!"NONE".equals(order.getCancelState())) {
            throw new DomainExceptions.StateConflictException("检查申请撤销中或已取消，不能提交缴费");
        }
        if (!Objects.equals(order.getVersion(), valid.version())) {
            throw DomainExceptions.ConcurrencyConflictException.versionConflict(
                    "检查申请版本不一致，请刷新后重试");
        }
        List<ExamRequestEntity> requests = loadRequests(orderId);
        if (requests.isEmpty()) {
            throw new DomainExceptions.StateConflictException("检查申请没有可提交的分项");
        }
        for (ExamRequestEntity request : requests) {
            if (!"OPENED".equals(request.getExamState())) {
                throw new DomainExceptions.StateConflictException("仅全部待提交分项可以提交缴费");
            }
        }
        String payOrderNo = order.getPayOrderNo();
        String payStatus = order.getPayStatus();
        if (payOrderNo == null || payOrderNo.isBlank()) {
            if (payStatus == null) {
                // 首次提交：落盘 payerUserId + SUBMITTING，version 暂不递增，释放行锁。
                LocalDateTime now = now();
                int updated = orderMapper.update(null, new LambdaUpdateWrapper<ExamOrderEntity>()
                        .eq(ExamOrderEntity::getId, orderId)
                        .eq(ExamOrderEntity::getVersion, order.getVersion())
                        .eq(ExamOrderEntity::getCancelState, "NONE")
                        .set(ExamOrderEntity::getPayerUserId, valid.payerUserIdLong())
                        .set(ExamOrderEntity::getPayStatus, "SUBMITTING")
                        .set(ExamOrderEntity::getUpdatedAt, now));
                if (updated != 1) {
                    throw DomainExceptions.ConcurrencyConflictException.versionConflict("检查申请已被并发修改");
                }
            } else if ("SUBMITTING".equals(payStatus)) {
                // 异常恢复重入：必须与首次提交付款账号一致，复用原提交意图。
                if (order.getPayerUserId() == null
                        || !Objects.equals(order.getPayerUserId(), valid.payerUserIdLong())) {
                    throw new DomainExceptions.StateConflictException("提交缴费恢复时 payerUserId 与首次提交不一致");
                }
            } else {
                throw new DomainExceptions.StateConflictException(
                        "当前检查申请缴费状态不可提交: " + payStatus);
            }
        } else {
            throw new DomainExceptions.StateConflictException("检查申请已提交缴费，不能重复提交");
        }
        BillingPort.PaymentCreateRequest payRequest = buildPayCreateRequest(
                order, requests, valid.payerUserId(), order.getTotalAmount());
        return new SubmitPreparation(order.getExamOrderNo(), payRequest);
    }

    private BillingPort.PaymentCreateRequest buildPayCreateRequest(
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

    private void rollbackSubmitting(long orderId, SubmitPreparation preparation) {
        try {
            transactionTemplate.executeWithoutResult(status -> {
                ExamOrderEntity order = orderMapper.selectForUpdate(orderId);
                if (order == null
                        || (order.getPayOrderNo() != null && !order.getPayOrderNo().isBlank())
                        || !"SUBMITTING".equals(order.getPayStatus())
                        || !"NONE".equals(order.getCancelState())
                        || !preparation.payRequest().userId().equals(idText(order.getPayerUserId()))) {
                    return;
                }
                orderMapper.update(null, new LambdaUpdateWrapper<ExamOrderEntity>()
                        .eq(ExamOrderEntity::getId, orderId)
                        .eq(ExamOrderEntity::getCancelState, "NONE")
                        .eq(ExamOrderEntity::getPayStatus, "SUBMITTING")
                        .set(ExamOrderEntity::getPayStatus, null)
                        .set(ExamOrderEntity::getPayerUserId, null)
                        .set(ExamOrderEntity::getUpdatedAt, now()));
            });
        } catch (RuntimeException ex) {
            log.warn("回滚 SUBMITTING 失败 orderId={}", orderId, ex);
        }
    }

    private ExamOrderView finalizeSubmitInTx(
            long orderId,
            String doctorId,
            ValidatedSubmit valid,
            SubmitPreparation preparation,
            BillingPort.PayOrderView payOrder
    ) {
        validatePayOrderCreatedView(payOrder, preparation.examOrderNo(), preparation.payRequest().amount());
        ExamOrderEntity order = orderMapper.selectForUpdate(orderId);
        if (order == null) {
            throw new DomainExceptions.ResourceNotFoundException("检查申请不存在");
        }
        assertOrderDoctor(order, doctorId);
        if (!"NONE".equals(order.getCancelState())) {
            throw new DomainExceptions.StateConflictException("检查申请撤销中或已取消，不能完成提交缴费");
        }
        if (!Objects.equals(order.getVersion(), valid.version())) {
            throw DomainExceptions.ConcurrencyConflictException.versionConflict(
                    "检查申请版本不一致，请刷新后重试");
        }
        if (order.getPayOrderNo() != null && !order.getPayOrderNo().isBlank()) {
            throw new DomainExceptions.StateConflictException("检查申请已存在缴费单，不能重复落盘");
        }
        if (!"SUBMITTING".equals(order.getPayStatus())) {
            throw new DomainExceptions.StateConflictException("检查申请提交状态已变化，不能完成落盘");
        }
        List<ExamRequestEntity> requests = loadRequests(orderId);
        if (requests.isEmpty()) {
            throw new DomainExceptions.StateConflictException("检查申请没有可提交的分项");
        }
        for (ExamRequestEntity request : requests) {
            if (!"OPENED".equals(request.getExamState())) {
                throw new DomainExceptions.StateConflictException("仅全部待提交分项可以提交缴费");
            }
        }
        LocalDateTime now = now();
        int orderVersion = order.getVersion() == null ? 0 : order.getVersion();
        int updated = orderMapper.update(null, new LambdaUpdateWrapper<ExamOrderEntity>()
                .eq(ExamOrderEntity::getId, orderId)
                .eq(ExamOrderEntity::getVersion, orderVersion)
                .set(ExamOrderEntity::getPayOrderNo, payOrder.payOrderNo())
                .set(ExamOrderEntity::getPayStatus, "PENDING_PAYMENT")
                .set(ExamOrderEntity::getVersion, orderVersion + 1)
                .set(ExamOrderEntity::getUpdatedAt, now));
        if (updated != 1) {
            throw DomainExceptions.ConcurrencyConflictException.versionConflict("检查申请已被并发修改");
        }
        for (ExamRequestEntity request : requests) {
            int requestVersion = request.getVersion() == null ? 0 : request.getVersion();
            int requestUpdated = requestMapper.update(null, new LambdaUpdateWrapper<ExamRequestEntity>()
                    .eq(ExamRequestEntity::getId, request.getId())
                    .eq(ExamRequestEntity::getVersion, requestVersion)
                    .set(ExamRequestEntity::getExamState, "PENDING_PAY")
                    .set(ExamRequestEntity::getVersion, requestVersion + 1)
                    .set(ExamRequestEntity::getUpdatedAt, now));
            if (requestUpdated != 1) {
                throw DomainExceptions.ConcurrencyConflictException.versionConflict("检查分项已被并发修改");
            }
        }
        return readOrderView(orderId);
    }

    private static boolean isDeterministicPayCreateRejection(RuntimeException ex) {
        return ex instanceof DomainExceptions.ValidationException
                || ex instanceof DomainExceptions.AccessDeniedForResourceException
                || ex instanceof DomainExceptions.ResourceNotFoundException;
    }

    private static void validatePayOrderCreatedView(
            BillingPort.PayOrderView view,
            String examOrderNo,
            BigDecimal expectedAmount
    ) {
        if (view == null
                || view.payOrderNo() == null
                || view.payOrderNo().isBlank()
                || !examOrderNo.equals(view.bizOrderNo())
                || view.amount() == null
                || expectedAmount == null
                || view.amount().compareTo(expectedAmount) != 0) {
            throw new DomainExceptions.ExternalServiceException("缴费建单返回校验失败");
        }
    }

    // ---------------------------------------------------------------------
    // SH-EXAM-03 核验实付并推送 LI-EXAM-01
    // ---------------------------------------------------------------------

    public ExamOrderView syncPayment(String examOrderId, String idempotencyKey) {
        AuthenticatedActor actor = ActorContext.requireRole(DOCTOR_ROLES);
        String doctorId = requireCurrentDoctorId(actor);
        long orderId = parseId(examOrderId, "检查申请单编号");
        String body = "SH-EXAM-03|" + orderId;
        return idempotencyGuard.execute(actor.userId(), "SH-EXAM-03", idempotencyKey, body, () -> {
            ReentrantLock lock = orderLock(orderId);
            lock.lock();
            try {
                ExamOrderEntity snapshot = orderMapper.selectById(orderId);
                if (snapshot == null) {
                    throw new DomainExceptions.ResourceNotFoundException("检查申请不存在");
                }
                assertSyncAuthorized(actor, snapshot, doctorId);
                if (!"NONE".equals(snapshot.getCancelState())) {
                    throw new DomainExceptions.StateConflictException("检查申请撤销中或已取消，不能同步缴费");
                }
                if (snapshot.getPayOrderNo() == null || snapshot.getPayOrderNo().isBlank()) {
                    throw new DomainExceptions.StateConflictException("检查申请尚未提交缴费");
                }
                BillingPort.PayOrderStatusView payStatus = billingPort.queryPayOrder(snapshot.getPayOrderNo());
                if (payStatus == null) {
                    throw new DomainExceptions.ExternalServiceException("缴费查询返回为空");
                }
                if (!"PAID".equals(payStatus.status())) {
                    // 不信任前端，未支付时保持本地真实状态，不伪造 PAID。
                    return readOrderView(orderId);
                }
                verifyPaidOrder(snapshot, payStatus);
                transactionTemplate.execute(status -> markPaidInTx(orderId, actor, doctorId));
                // 推送前从 DB 复核，已进入撤销或非 PAID 立即中止不推送。
                ExamOrderEntity beforePush = orderMapper.selectById(orderId);
                if (beforePush == null
                        || !"NONE".equals(beforePush.getCancelState())
                        || !"PAID".equals(beforePush.getPayStatus())) {
                    throw new DomainExceptions.StateConflictException("检查申请已进入撤销或非已支付状态，终止推送执行任务");
                }
                ExamOrderView paidView = readOrderView(orderId);
                pushExecution(paidView);
                // 推送后复核（多实例场景下若撤销已抢先进入），立即补偿 LI-EXAM-05 停止执行。
                ExamOrderEntity afterPush = orderMapper.selectById(orderId);
                if (afterPush != null && !"NONE".equals(afterPush.getCancelState())) {
                    compensateLiCancelAfterPush(afterPush);
                }
                return readOrderView(orderId);
            } finally {
                lock.unlock();
            }
        });
    }

    private ExamOrderView markPaidInTx(long orderId, AuthenticatedActor actor, String doctorId) {
        ExamOrderEntity order = orderMapper.selectForUpdate(orderId);
        if (order == null) {
            throw new DomainExceptions.ResourceNotFoundException("检查申请不存在");
        }
        assertSyncAuthorized(actor, order, doctorId);
        if (!"NONE".equals(order.getCancelState())) {
            throw new DomainExceptions.StateConflictException("检查申请撤销中或已取消，不能同步缴费");
        }
        if (order.getPayOrderNo() == null || order.getPayOrderNo().isBlank()) {
            throw new DomainExceptions.StateConflictException("检查申请尚未提交缴费");
        }
        List<ExamRequestEntity> requests = loadRequests(orderId);
        boolean needsUpdate = !"PAID".equals(order.getPayStatus())
                || requests.stream().anyMatch(request -> !"PAID".equals(request.getExamState()));
        if (!needsUpdate) {
            return readOrderView(orderId);
        }
        if (!"PAID".equals(order.getPayStatus()) && !"PENDING_PAYMENT".equals(order.getPayStatus())) {
            throw new DomainExceptions.StateConflictException("当前缴费状态不可同步为已支付");
        }
        LocalDateTime now = now();
        int orderVersion = order.getVersion() == null ? 0 : order.getVersion();
        int updated = orderMapper.update(null, new LambdaUpdateWrapper<ExamOrderEntity>()
                .eq(ExamOrderEntity::getId, orderId)
                .eq(ExamOrderEntity::getVersion, orderVersion)
                .set(ExamOrderEntity::getPayStatus, "PAID")
                .set(ExamOrderEntity::getVersion, orderVersion + 1)
                .set(ExamOrderEntity::getUpdatedAt, now));
        if (updated != 1) {
            throw DomainExceptions.ConcurrencyConflictException.versionConflict("检查申请已被并发修改");
        }
        for (ExamRequestEntity request : requests) {
            if ("PAID".equals(request.getExamState())) {
                continue;
            }
            if (!"PENDING_PAY".equals(request.getExamState())) {
                throw new DomainExceptions.StateConflictException("分项状态不可同步为已支付");
            }
            int requestVersion = request.getVersion() == null ? 0 : request.getVersion();
            int requestUpdated = requestMapper.update(null, new LambdaUpdateWrapper<ExamRequestEntity>()
                    .eq(ExamRequestEntity::getId, request.getId())
                    .eq(ExamRequestEntity::getVersion, requestVersion)
                    .set(ExamRequestEntity::getExamState, "PAID")
                    .set(ExamRequestEntity::getVersion, requestVersion + 1)
                    .set(ExamRequestEntity::getUpdatedAt, now));
            if (requestUpdated != 1) {
                throw DomainExceptions.ConcurrencyConflictException.versionConflict("检查分项已被并发修改");
            }
        }
        return readOrderView(orderId);
    }

    private void verifyPaidOrder(ExamOrderEntity order, BillingPort.PayOrderStatusView payStatus) {
        if (payStatus == null || payStatus.status() == null || !"PAID".equals(payStatus.status())) {
            throw new DomainExceptions.StateConflictException("缴费单状态不是已支付");
        }
        if (payStatus.payOrderNo() == null || !order.getPayOrderNo().equals(payStatus.payOrderNo())) {
            throw new DomainExceptions.StateConflictException("缴费单号与检查申请不匹配");
        }
        if (!BillingPort.BIZ_TYPE_EXAM_ORDER.equals(payStatus.bizType())) {
            throw new DomainExceptions.StateConflictException("缴费单业务类型不匹配");
        }
        if (payStatus.bizOrderNo() == null || !order.getExamOrderNo().equals(payStatus.bizOrderNo())) {
            throw new DomainExceptions.StateConflictException("缴费单批次号与检查申请不匹配");
        }
        if (payStatus.patientId() == null
                || !String.valueOf(order.getPatientId()).equals(payStatus.patientId())) {
            throw new DomainExceptions.StateConflictException("缴费单患者与检查申请不匹配");
        }
        if (payStatus.amount() == null || payStatus.amount().compareTo(order.getTotalAmount()) != 0) {
            throw new DomainExceptions.StateConflictException("缴费单金额与检查申请不一致");
        }
        if (payStatus.paidAmount() == null || payStatus.paidAmount().compareTo(order.getTotalAmount()) < 0) {
            throw new DomainExceptions.StateConflictException("缴费实付金额不足");
        }
        if (payStatus.refundedAmount() == null || payStatus.refundedAmount().compareTo(BigDecimal.ZERO) != 0) {
            throw new DomainExceptions.StateConflictException("缴费单存在退款金额，不能同步为已支付");
        }
        if (payStatus.refundNo() != null && !payStatus.refundNo().isBlank()) {
            throw new DomainExceptions.StateConflictException("缴费单已存在退款单号，不能同步为已支付");
        }
    }

    private void compensateLiCancelAfterPush(ExamOrderEntity order) {
        try {
            List<String> requestIds = loadRequests(order.getId()).stream()
                    .map(row -> Long.toString(row.getId()))
                    .toList();
            LiExamPort.ExamExecutionCancelResult result = liExamPort.cancelExamExecution(
                    Long.toString(order.getId()),
                    requestIds,
                    "sync-payment补偿撤销",
                    IdempotencyKeys.fit("li-cancel-comp:" + order.getExamOrderNo())
            );
            if (result == null || !result.isCancelledFor(requestIds)) {
                log.warn("LI-EXAM-01 推送后补偿撤销未确认 orderId={}", order.getId());
            }
        } catch (RuntimeException ex) {
            log.warn("LI-EXAM-01 推送后补偿撤销调用异常 orderId={}", order.getId(), ex);
        }
    }

    private void pushExecution(ExamOrderView view) {
        List<LiExamPort.ExamExecutionItem> items = new ArrayList<>();
        for (ExamRequestView item : view.items()) {
            items.add(new LiExamPort.ExamExecutionItem(
                    item.examRequestId(),
                    item.medicalTechnologyId(),
                    item.examType(),
                    item.requestInfo(),
                    item.itemName(),
                    item.itemPrice(),
                    item.quantity()
            ));
        }
        LiExamPort.ExamExecutionPushRequest request = new LiExamPort.ExamExecutionPushRequest(
                view.examOrderId(),
                view.examOrderNo(),
                view.registrationId(),
                view.patientId(),
                view.doctorId(),
                view.payOrderNo(),
                "PAID",
                items
        );
        liExamPort.pushExamExecution(request, IdempotencyKeys.fit("li-push:" + view.examOrderNo()));
    }

    // ---------------------------------------------------------------------
    // SH-EXAM-04 查询检查申请
    // ---------------------------------------------------------------------

    public ExamOrderView getExamOrder(String examOrderId) {
        AuthenticatedActor actor = ActorContext.requireActor();
        long orderId = parseId(examOrderId, "检查申请单编号");
        ExamOrderEntity order = orderMapper.selectById(orderId);
        if (order == null) {
            throw new DomainExceptions.ResourceNotFoundException("检查申请不存在");
        }
        authorizeRead(actor, order);
        return readOrderView(orderId);
    }

    /**
     * 按挂号恢复检查单列表（刷新/重登后 UI 恢复）：与处方 listByRegistration 同口径，
     * 先核挂号归属再返回该挂号全部检查单（含缴费/签到状态），最新在前。
     */
    /** R035 patientId：本地已有检查单时取其患者编号补传，未知才传空。 */
    private String knownPatientId(long registrationId) {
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

    public List<ExamOrderView> listByRegistration(String registrationId) {
        AuthenticatedActor actor = ActorContext.requireActor();
        long regId = parseId(registrationId, "挂号单编号");
        OutpatientPort.RegistrationSummary summary =
                outpatientPort.getRegistrationSummary(Long.toString(regId), knownPatientId(regId));
        if (summary == null) {
            throw new DomainExceptions.ResourceNotFoundException("挂号单不存在");
        }
        authorizeRegistrationRead(actor, summary);
        List<ExamOrderEntity> rows = orderMapper.selectList(new LambdaQueryWrapper<ExamOrderEntity>()
                .eq(ExamOrderEntity::getRegistrationId, regId)
                .orderByDesc(ExamOrderEntity::getCreatedAt)
                .orderByDesc(ExamOrderEntity::getId));
        List<ExamOrderView> result = new ArrayList<>();
        for (ExamOrderEntity row : rows) {
            authorizeRead(actor, row);
            result.add(readOrderView(row.getId()));
        }
        return List.copyOf(result);
    }

    // ---------------------------------------------------------------------
    // SH-EXAM-06 撤销
    // ---------------------------------------------------------------------

    public ExamOrderView cancelExamOrder(
            String examOrderId,
            String idempotencyKey,
            ExamCancelRequest command
    ) {
        AuthenticatedActor actor = ActorContext.requireRole(DOCTOR_ROLES);
        String doctorId = requireCurrentDoctorId(actor);
        long orderId = parseId(examOrderId, "检查申请单编号");
        String body = idempotentBody("SH-EXAM-06|" + orderId, command);
        return idempotencyGuard.execute(actor.userId(), "SH-EXAM-06", idempotencyKey, body, () -> {
            ValidatedCancel valid = validateCancel(command);
            ReentrantLock lock = orderLock(orderId);
            lock.lock();
            try {
                return doCancel(orderId, doctorId, valid);
            } finally {
                lock.unlock();
            }
        });
    }

    private ExamOrderView doCancel(long orderId, String doctorId, ValidatedCancel valid) {
        CancelStart start = transactionTemplate.execute(status -> prepareCancel(orderId, doctorId, valid));
        if (start == null) {
            throw new IllegalStateException("撤销准备事务返回为空");
        }
        if (start.finished()) {
            return start.view();
        }
        int expectedVersion = start.expectedVersion();
        String payOrderNo = start.payOrderNo();
        CancelPhase phase = start.phase();
        if (phase == CancelPhase.RECOVER_SUBMIT) {
            // SUBMITTING 孤儿单回收：用提交阶段相同确定性键向 PAY-C01 核实/取回远端缴费单。
            BillingPort.PayOrderView recovered;
            try {
                recovered = billingPort.createPayOrder(
                        start.payCreateRequest(),
                        IdempotencyKeys.fit("exam-pay:" + start.examOrderNo())
                );
                validatePayOrderCreatedView(recovered, start.examOrderNo(), start.payCreateRequest().amount());
            } catch (RuntimeException ex) {
                RuntimeException normalized = isDeterministicPayCreateRejection(ex)
                        ? ex
                        : normalizeCancelExternalFailure(ex, "缴费建单核实失败，不能取消");
                restoreCancelState(orderId, "REQUESTED", "NONE", expectedVersion,
                        start.requestedByThisAttempt(), normalized);
                throw normalized;
            }
            try {
                Integer recoveredVersion = transactionTemplate.execute(status -> persistRecoveredPayOrder(
                        orderId, start.expectedVersion(), start.examOrderNo(), recovered.payOrderNo()));
                expectedVersion = recoveredVersion == null ? start.expectedVersion() : recoveredVersion;
                payOrderNo = recovered.payOrderNo();
            } catch (RuntimeException ex) {
                RuntimeException normalized = normalizeCancelExternalFailure(ex, "回收提交缴费单落盘失败");
                restoreCancelState(orderId, "REQUESTED", "NONE", start.expectedVersion(),
                        start.requestedByThisAttempt(), normalized);
                throw normalized;
            }
            phase = CancelPhase.CLOSE_PAY;
        }
        if (phase == CancelPhase.CLOSE_PAY) {
            final String closePayOrderNo = payOrderNo;
            try {
                BillingPort.ClosePayOrderView closed = billingPort.closePayOrder(
                        new BillingPort.ClosePayOrderRequest(
                                closePayOrderNo,
                                BillingPort.BIZ_TYPE_EXAM_ORDER,
                                start.examOrderNo(),
                                BillingPort.CLOSE_REASON_EXAM_CANCEL
                        ),
                        IdempotencyKeys.fit("pay-close:" + start.examOrderNo())
                );
                if (closed == null
                        || !"CLOSED".equals(closed.status())
                        || closePayOrderNo == null
                        || !closePayOrderNo.equals(closed.payOrderNo())) {
                    throw new DomainExceptions.ExternalServiceException("关单响应校验失败");
                }
            } catch (RuntimeException ex) {
                RuntimeException normalized = normalizeCancelExternalFailure(ex, "关闭缴费单失败");
                restoreCancelState(orderId, "REQUESTED", "NONE", expectedVersion,
                        start.requestedByThisAttempt(), normalized);
                throw normalized;
            }
            return finalizeCancel(orderId, expectedVersion, true, "CLOSED");
        }
        if (phase == CancelPhase.LI_CANCEL) {
            try {
                // LI-EXAM-05 按 07 文档传全部分项 ID；stoppedRequestIds 须覆盖全部请求 ID
                // （兼容旧 cancelled=true），未确认全停不进入退款。
                LiExamPort.ExamExecutionCancelResult result = liExamPort.cancelExamExecution(
                        Long.toString(orderId),
                        start.examRequestIds(),
                        valid.reason() == null ? "" : valid.reason(),
                        IdempotencyKeys.fit("li-cancel:" + start.examOrderNo())
                );
                if (result == null || !result.isCancelledFor(start.examRequestIds())) {
                    throw new DomainExceptions.StateConflictException("检查系统拒绝停止检查执行");
                }
            } catch (RuntimeException ex) {
                RuntimeException normalized = normalizeCancelExternalFailure(ex, "停止检查执行失败");
                restoreCancelState(orderId, "REQUESTED", "NONE", expectedVersion,
                        start.requestedByThisAttempt(), normalized);
                throw normalized;
            }
            markStopped(orderId, expectedVersion);
            return refundAndFinalize(
                    orderId,
                    start.examOrderNo(),
                    payOrderNo,
                    valid.reason(),
                    expectedVersion,
                    start.totalAmount()
            );
        }
        if (phase == CancelPhase.REFUND) {
            return refundAndFinalize(
                    orderId,
                    start.examOrderNo(),
                    payOrderNo,
                    valid.reason(),
                    expectedVersion,
                    start.totalAmount()
            );
        }
        throw new IllegalStateException("未知撤销阶段");
    }

    private CancelStart prepareCancel(long orderId, String doctorId, ValidatedCancel valid) {
        ExamOrderEntity order = orderMapper.selectForUpdate(orderId);
        if (order == null) {
            throw new DomainExceptions.ResourceNotFoundException("检查申请不存在");
        }
        assertOrderDoctor(order, doctorId);
        if ("REQUESTED".equals(order.getCancelState())) {
            throw new DomainExceptions.StateConflictException("该检查申请正在撤销处理中，请稍后查询");
        }
        if (!Objects.equals(order.getVersion(), valid.version())) {
            throw DomainExceptions.ConcurrencyConflictException.versionConflict(
                    "检查申请版本不一致，请刷新后重试");
        }
        if ("CANCELLED".equals(order.getCancelState())) {
            return CancelStart.finished(readOrderView(orderId));
        }
        List<ExamRequestEntity> requests = loadRequests(orderId);
        for (ExamRequestEntity request : requests) {
            if ("ASSIGNED".equals(request.getExamState())
                    || "EXECUTING".equals(request.getExamState())
                    || "DONE".equals(request.getExamState())) {
                throw new DomainExceptions.StateConflictException("检查分项已进入执行或完成，不能撤销");
            }
        }
        LocalDateTime now = now();
        String payOrderNo = order.getPayOrderNo();
        String payStatus = order.getPayStatus();
        String cancelState = order.getCancelState();
        boolean payOrderMissing = payOrderNo == null || payOrderNo.isBlank();
        if (payOrderMissing && "SUBMITTING".equals(payStatus)) {
            // 提交意图不确定：不得直接本地取消，先置 REQUESTED 并回收/关闭远端缴费单。
            if (!"NONE".equals(cancelState)) {
                throw new DomainExceptions.StateConflictException(
                        "当前检查申请撤销状态不可回收缴费单: " + cancelState);
            }
            if (order.getPayerUserId() == null) {
                throw new DomainExceptions.StateConflictException("检查申请提交状态异常：缺少付款账号");
            }
            BillingPort.PaymentCreateRequest payCreate = buildPayCreateRequest(
                    order, requests, idText(order.getPayerUserId()), order.getTotalAmount());
            setCancelRequested(orderId, valid.version(), now);
            return CancelStart.phase(
                    CancelPhase.RECOVER_SUBMIT,
                    order.getExamOrderNo(),
                    null,
                    valid.version(),
                    true,
                    order.getTotalAmount(),
                    payCreate
            );
        }
        if (payOrderMissing) {
            if (payStatus != null) {
                throw new DomainExceptions.StateConflictException(
                        "当前检查申请缴费状态异常，不能直接取消: " + payStatus);
            }
            if (!"NONE".equals(cancelState)) {
                throw new DomainExceptions.StateConflictException(
                        "当前检查申请撤销状态不可直接取消: " + cancelState);
            }
            // 分支 1：OPENED / 无缴费单，直接撤销。
            markCancelled(order, requests, null, now, valid.version());
            return CancelStart.finished(readOrderView(orderId));
        }
        if ("PENDING_PAYMENT".equals(payStatus)) {
            if (!"NONE".equals(cancelState)) {
                throw new DomainExceptions.StateConflictException(
                        "当前检查申请撤销状态不可进入关单流程: " + cancelState);
            }
            setCancelRequested(orderId, valid.version(), now);
            return CancelStart.phase(
                    CancelPhase.CLOSE_PAY,
                    order.getExamOrderNo(),
                    payOrderNo,
                    valid.version(),
                    true,
                    order.getTotalAmount(),
                    null
            );
        }
        if ("PAID".equals(payStatus)) {
            if ("STOPPED".equals(cancelState)) {
                return CancelStart.phase(
                        CancelPhase.REFUND,
                        order.getExamOrderNo(),
                        payOrderNo,
                        valid.version(),
                        false,
                        order.getTotalAmount(),
                        null
                );
            }
            if (!"NONE".equals(cancelState)) {
                throw new DomainExceptions.StateConflictException(
                        "当前检查申请撤销状态不可进入撤销流程: " + cancelState);
            }
            setCancelRequested(orderId, valid.version(), now);
            return CancelStart.phase(
                    CancelPhase.LI_CANCEL,
                    order.getExamOrderNo(),
                    payOrderNo,
                    valid.version(),
                    true,
                    order.getTotalAmount(),
                    null,
                    requests.stream().map(row -> Long.toString(row.getId())).toList()
            );
        }
        throw new DomainExceptions.StateConflictException(
                "当前检查申请状态不可撤销: payStatus=" + payStatus
                        + ", cancelState=" + cancelState);
    }

    private void setCancelRequested(long orderId, int expectedVersion, LocalDateTime now) {
        int updated = orderMapper.update(null, new LambdaUpdateWrapper<ExamOrderEntity>()
                .eq(ExamOrderEntity::getId, orderId)
                .eq(ExamOrderEntity::getVersion, expectedVersion)
                .eq(ExamOrderEntity::getCancelState, "NONE")
                .set(ExamOrderEntity::getCancelState, "REQUESTED")
                .set(ExamOrderEntity::getUpdatedAt, now));
        if (updated != 1) {
            throw DomainExceptions.ConcurrencyConflictException.versionConflict("检查申请已被并发修改");
        }
    }

    private int persistRecoveredPayOrder(
            long orderId,
            int expectedVersion,
            String examOrderNo,
            String payOrderNo
    ) {
        ExamOrderEntity order = orderMapper.selectForUpdate(orderId);
        if (order == null) {
            throw new DomainExceptions.ResourceNotFoundException("检查申请不存在");
        }
        if (!"REQUESTED".equals(order.getCancelState())) {
            throw new DomainExceptions.StateConflictException("检查申请撤销状态已变化，不能落盘回收缴费单");
        }
        if (!Objects.equals(order.getVersion(), expectedVersion)) {
            throw DomainExceptions.ConcurrencyConflictException.versionConflict("检查申请已被并发修改");
        }
        if (!examOrderNo.equals(order.getExamOrderNo())) {
            throw new DomainExceptions.StateConflictException("检查申请单号不一致");
        }
        if (order.getPayOrderNo() != null && !order.getPayOrderNo().isBlank()) {
            throw new DomainExceptions.StateConflictException("检查申请已存在缴费单");
        }
        if (!"SUBMITTING".equals(order.getPayStatus())) {
            throw new DomainExceptions.StateConflictException("检查申请缴费状态已变化");
        }
        List<ExamRequestEntity> requests = loadRequests(orderId);
        if (requests.isEmpty()) {
            throw new DomainExceptions.StateConflictException("检查申请没有分项");
        }
        for (ExamRequestEntity request : requests) {
            if (!"OPENED".equals(request.getExamState())) {
                throw new DomainExceptions.StateConflictException("检查申请分项状态已变化，不能落盘回收缴费单");
            }
        }
        LocalDateTime now = now();
        int newVersion = expectedVersion + 1;
        int updated = orderMapper.update(null, new LambdaUpdateWrapper<ExamOrderEntity>()
                .eq(ExamOrderEntity::getId, orderId)
                .eq(ExamOrderEntity::getVersion, expectedVersion)
                .eq(ExamOrderEntity::getCancelState, "REQUESTED")
                .set(ExamOrderEntity::getPayOrderNo, payOrderNo)
                .set(ExamOrderEntity::getPayStatus, "PENDING_PAYMENT")
                .set(ExamOrderEntity::getVersion, newVersion)
                .set(ExamOrderEntity::getUpdatedAt, now));
        if (updated != 1) {
            throw DomainExceptions.ConcurrencyConflictException.versionConflict("检查申请已被并发修改");
        }
        for (ExamRequestEntity request : requests) {
            int requestVersion = request.getVersion() == null ? 0 : request.getVersion();
            int requestUpdated = requestMapper.update(null, new LambdaUpdateWrapper<ExamRequestEntity>()
                    .eq(ExamRequestEntity::getId, request.getId())
                    .eq(ExamRequestEntity::getVersion, requestVersion)
                    .set(ExamRequestEntity::getExamState, "PENDING_PAY")
                    .set(ExamRequestEntity::getVersion, requestVersion + 1)
                    .set(ExamRequestEntity::getUpdatedAt, now));
            if (requestUpdated != 1) {
                throw DomainExceptions.ConcurrencyConflictException.versionConflict("检查分项已被并发修改");
            }
        }
        return newVersion;
    }

    private void markStopped(long orderId, int expectedVersion) {
        transactionTemplate.executeWithoutResult(status -> {
            ExamOrderEntity order = orderMapper.selectForUpdate(orderId);
            if (order == null) {
                throw new DomainExceptions.ResourceNotFoundException("检查申请不存在");
            }
            if ("CANCELLED".equals(order.getCancelState())) {
                return;
            }
            if (!Objects.equals(order.getVersion(), expectedVersion)) {
                throw DomainExceptions.ConcurrencyConflictException.versionConflict("检查申请已被并发修改");
            }
            if ("STOPPED".equals(order.getCancelState())) {
                return;
            }
            if (!"REQUESTED".equals(order.getCancelState())) {
                throw new DomainExceptions.StateConflictException("检查申请撤销状态异常，不能落盘 STOPPED");
            }
            int updated = orderMapper.update(null, new LambdaUpdateWrapper<ExamOrderEntity>()
                    .eq(ExamOrderEntity::getId, orderId)
                    .eq(ExamOrderEntity::getVersion, expectedVersion)
                    .eq(ExamOrderEntity::getCancelState, "REQUESTED")
                    .set(ExamOrderEntity::getCancelState, "STOPPED")
                    .set(ExamOrderEntity::getUpdatedAt, now()));
            if (updated != 1) {
                throw DomainExceptions.ConcurrencyConflictException.versionConflict("检查申请已被并发修改");
            }
        });
    }

    private ExamOrderView refundAndFinalize(
            long orderId,
            String examOrderNo,
            String payOrderNo,
            String reason,
            int expectedVersion,
            BigDecimal totalAmount
    ) {
        try {
            BillingPort.RefundView refund = billingPort.refundPayOrder(
                    new BillingPort.RefundRequest(
                            payOrderNo,
                            BillingPort.BIZ_TYPE_EXAM_ORDER,
                            examOrderNo,
                            BillingPort.REFUND_REASON_EXAM_CANCEL,
                            reason
                    ),
                    IdempotencyKeys.fit("pay-refund:" + examOrderNo)
            );
            boolean valid = refund != null
                    && "SUCCESS".equals(refund.status())
                    && refund.payOrderNo() != null
                    && payOrderNo.equals(refund.payOrderNo())
                    && refund.refundNo() != null
                    && !refund.refundNo().isBlank()
                    && refund.refundAmount() != null
                    && totalAmount != null
                    && refund.refundAmount().compareTo(totalAmount) == 0;
            if (!valid) {
                throw new DomainExceptions.ExternalServiceException("退款响应校验失败，保留撤销停止状态");
            }
        } catch (RuntimeException ex) {
            // 退款失败或响应不合法保留 cancelState=STOPPED，允许后续重试。
            if (ex instanceof DomainExceptions.ExternalServiceException external) {
                throw external;
            }
            throw new DomainExceptions.ExternalServiceException("退款失败，可重试撤销", ex);
        }
        return finalizeCancel(orderId, expectedVersion, true, "REFUNDED");
    }

    private ExamOrderView finalizeCancel(
            long orderId,
            int expectedVersion,
            boolean setPayStatus,
            String payStatusValue
    ) {
        return transactionTemplate.execute(status -> {
            ExamOrderEntity order = orderMapper.selectForUpdate(orderId);
            if (order == null) {
                throw new DomainExceptions.ResourceNotFoundException("检查申请不存在");
            }
            if ("CANCELLED".equals(order.getCancelState())) {
                return readOrderView(orderId);
            }
            if (!"REQUESTED".equals(order.getCancelState())
                    && !"STOPPED".equals(order.getCancelState())) {
                throw new DomainExceptions.StateConflictException(
                        "检查申请撤销状态异常，不能完成撤销: " + order.getCancelState());
            }
            if (!Objects.equals(order.getVersion(), expectedVersion)) {
                throw DomainExceptions.ConcurrencyConflictException.versionConflict("检查申请已被并发修改");
            }
            LocalDateTime now = now();
            List<ExamRequestEntity> requests = loadRequests(orderId);
            markCancelled(order, requests, setPayStatus ? payStatusValue : null, now, expectedVersion);
            return readOrderView(orderId);
        });
    }

    private void markCancelled(
            ExamOrderEntity order,
            List<ExamRequestEntity> requests,
            String payStatusToSet,
            LocalDateTime now,
            int expectedVersion
    ) {
        LambdaUpdateWrapper<ExamOrderEntity> update = new LambdaUpdateWrapper<ExamOrderEntity>()
                .eq(ExamOrderEntity::getId, order.getId())
                .eq(ExamOrderEntity::getVersion, expectedVersion)
                .set(ExamOrderEntity::getCancelState, "CANCELLED")
                .set(ExamOrderEntity::getVersion, expectedVersion + 1)
                .set(ExamOrderEntity::getUpdatedAt, now);
        if (payStatusToSet != null) {
            update.set(ExamOrderEntity::getPayStatus, payStatusToSet);
        }
        int updated = orderMapper.update(null, update);
        if (updated != 1) {
            throw DomainExceptions.ConcurrencyConflictException.versionConflict("检查申请已被并发修改");
        }
        for (ExamRequestEntity request : requests) {
            if ("CANCELLED".equals(request.getExamState())) {
                continue;
            }
            int requestVersion = request.getVersion() == null ? 0 : request.getVersion();
            int requestUpdated = requestMapper.update(null, new LambdaUpdateWrapper<ExamRequestEntity>()
                    .eq(ExamRequestEntity::getId, request.getId())
                    .eq(ExamRequestEntity::getVersion, requestVersion)
                    .set(ExamRequestEntity::getExamState, "CANCELLED")
                    .set(ExamRequestEntity::getVersion, requestVersion + 1)
                    .set(ExamRequestEntity::getUpdatedAt, now));
            if (requestUpdated != 1) {
                throw DomainExceptions.ConcurrencyConflictException.versionConflict("检查分项已被并发修改");
            }
        }
    }

    private void restoreCancelState(
            long orderId,
            String expectedState,
            String targetState,
            int expectedVersion,
            boolean requestedByThisAttempt,
            RuntimeException cause
    ) {
        if (!requestedByThisAttempt) {
            return;
        }
        try {
            transactionTemplate.executeWithoutResult(status -> {
                ExamOrderEntity order = orderMapper.selectForUpdate(orderId);
                if (order == null
                        || !expectedState.equals(order.getCancelState())
                        || !Objects.equals(order.getVersion(), expectedVersion)) {
                    return;
                }
                orderMapper.update(null, new LambdaUpdateWrapper<ExamOrderEntity>()
                        .eq(ExamOrderEntity::getId, orderId)
                        .eq(ExamOrderEntity::getVersion, expectedVersion)
                        .eq(ExamOrderEntity::getCancelState, expectedState)
                        .set(ExamOrderEntity::getCancelState, targetState)
                        .set(ExamOrderEntity::getUpdatedAt, now()));
            });
        } catch (RuntimeException restoreEx) {
            cause.addSuppressed(restoreEx);
        }
    }

    private static RuntimeException normalizeCancelExternalFailure(RuntimeException ex, String label) {
        if (ex instanceof DomainExceptions.StateConflictException) {
            return ex;
        }
        if (ex instanceof DomainExceptions.IdempotencyConflictException) {
            // joint 模式远端 409 会映射为 50008；撤销中的业务状态拒绝统一归一化为 409/50005。
            return new DomainExceptions.StateConflictException(label + ": " + ex.getMessage());
        }
        if (ex instanceof DomainExceptions.ExternalServiceException) {
            return ex;
        }
        return new DomainExceptions.ExternalServiceException(label, ex);
    }

    // ---------------------------------------------------------------------
    // SH-CHK-01 分项签到 / SH-CHK-02 对李组查询签到
    // ---------------------------------------------------------------------

    public ExamCheckInView checkInExamRequest(String examRequestId, String idempotencyKey) {
        AuthenticatedActor actor = ActorContext.requireActor();
        long requestId = parseId(examRequestId, "检查分项编号");
        String body = "SH-CHK-01|" + requestId;
        return idempotencyGuard.execute(actor.userId(), "SH-CHK-01", idempotencyKey, body, () -> {
            ExamRequestEntity preRequest = requestMapper.selectById(requestId);
            if (preRequest == null) {
                throw new DomainExceptions.ResourceNotFoundException("检查分项不存在");
            }
            ExamOrderEntity preOrder = orderMapper.selectById(preRequest.getExamOrderId());
            if (preOrder == null) {
                throw new DomainExceptions.ResourceNotFoundException("检查申请不存在");
            }
            Long operatorDoctorId = authorizeCheckIn(actor, preOrder);
            return transactionTemplate.execute(status -> checkInInTx(requestId, preOrder.getId(), operatorDoctorId));
        });
    }

    private ExamCheckInView checkInInTx(long requestId, long orderId, Long operatorDoctorId) {
        ExamOrderEntity order = orderMapper.selectForUpdate(orderId);
        if (order == null) {
            throw new DomainExceptions.ResourceNotFoundException("检查申请不存在");
        }
        ExamRequestEntity request = requestMapper.selectById(requestId);
        if (request == null || !orderIdEquals(request.getExamOrderId(), orderId)) {
            throw new DomainExceptions.ResourceNotFoundException("检查分项不存在");
        }
        if (!"PAID".equals(order.getPayStatus())) {
            throw new DomainExceptions.StateConflictException("检查申请未支付，不能签到");
        }
        if (!"NONE".equals(order.getCancelState())) {
            throw new DomainExceptions.StateConflictException("检查申请撤销中或已取消，不能签到");
        }
        if (!"PAID".equals(request.getExamState())) {
            throw new DomainExceptions.StateConflictException("当前分项状态不可签到");
        }
        LocalDateTime now = now();
        ExamCheckInEntity checkIn = new ExamCheckInEntity();
        checkIn.setRegistrationId(order.getRegistrationId());
        checkIn.setExamOrderId(order.getId());
        checkIn.setExamRequestId(request.getId());
        checkIn.setPatientId(order.getPatientId());
        checkIn.setCheckInStatus("CHECKED_IN");
        checkIn.setCheckedInAt(now);
        checkIn.setOperatorDoctorId(operatorDoctorId);
        try {
            checkInMapper.insert(checkIn);
        } catch (DuplicateKeyException ex) {
            throw new DomainExceptions.StateConflictException("该检查分项已签到");
        }
        int requestVersion = request.getVersion() == null ? 0 : request.getVersion();
        int updated = requestMapper.update(null, new LambdaUpdateWrapper<ExamRequestEntity>()
                .eq(ExamRequestEntity::getId, requestId)
                .eq(ExamRequestEntity::getVersion, requestVersion)
                .set(ExamRequestEntity::getExamState, "CHECKED_IN")
                .set(ExamRequestEntity::getCheckInStatus, "CHECKED_IN")
                .set(ExamRequestEntity::getVersion, requestVersion + 1)
                .set(ExamRequestEntity::getUpdatedAt, now));
        if (updated != 1) {
            throw DomainExceptions.ConcurrencyConflictException.versionConflict("检查分项已被并发修改");
        }
        return new ExamCheckInView(
                Long.toString(requestId),
                Long.toString(order.getRegistrationId()),
                "CHECKED_IN",
                toOffset(now),
                order.getPayStatus(),
                "CHECKED_IN"
        );
    }

    public ExamCheckInView internalGetCheckIn(String examRequestId) {
        AuthenticatedActor actor = ActorContext.requireActor();
        requireInternalScope(actor, Set.of(SCOPE_SHEN_EXAM_READ, SCOPE_INPATIENT_EMR_READ));
        long requestId = parseId(examRequestId, "检查分项编号");
        ExamRequestEntity request = requestMapper.selectById(requestId);
        if (request == null) {
            throw new DomainExceptions.ResourceNotFoundException("检查分项不存在");
        }
        ExamOrderEntity order = orderMapper.selectById(request.getExamOrderId());
        if (order == null) {
            throw new DomainExceptions.ResourceNotFoundException("检查申请不存在");
        }
        ExamCheckInEntity checkIn = checkInMapper.selectOne(new LambdaQueryWrapper<ExamCheckInEntity>()
                .eq(ExamCheckInEntity::getExamRequestId, requestId));
        if (checkIn == null) {
            return new ExamCheckInView(
                    Long.toString(requestId),
                    Long.toString(order.getRegistrationId()),
                    "NOT_CHECKED_IN",
                    null,
                    order.getPayStatus(),
                    request.getExamState()
            );
        }
        return new ExamCheckInView(
                Long.toString(requestId),
                Long.toString(checkIn.getRegistrationId()),
                checkIn.getCheckInStatus(),
                toOffset(checkIn.getCheckedInAt()),
                order.getPayStatus(),
                request.getExamState()
        );
    }

    // ---------------------------------------------------------------------
    // SH-EXAM-05 李组回写执行与结果
    // ---------------------------------------------------------------------

    public ExamRequestView internalExecution(
            String examRequestId,
            String idempotencyKey,
            ExamExecutionRequest command
    ) {
        AuthenticatedActor actor = ActorContext.requireActor();
        requireInternalScope(actor, Set.of(SCOPE_SHEN_EXAM_WRITE));
        long requestId = parseId(examRequestId, "检查分项编号");
        String body = idempotentBody("SH-EXAM-05|" + requestId, command);
        return idempotencyGuard.execute(actor.userId(), "SH-EXAM-05", idempotencyKey, body, () -> {
            ValidatedExecution valid = validateExecution(command);
            ExamRequestEntity preRequest = requestMapper.selectById(requestId);
            if (preRequest == null) {
                throw new DomainExceptions.ResourceNotFoundException("检查分项不存在");
            }
            long orderId = preRequest.getExamOrderId();
            ExecutionResult result = transactionTemplate.execute(status -> applyExecutionInTx(requestId, orderId, valid));
            if (result != null && result.allDone()) {
                String adviceStatus = resolveAdviceStatus(result.orderId());
                updateAdviceStatus(result.orderId(), adviceStatus);
            }
            return readRequestView(requestId);
        });
    }

    private ExecutionResult applyExecutionInTx(long requestId, long orderId, ValidatedExecution valid) {
        ExamOrderEntity order = orderMapper.selectForUpdate(orderId);
        if (order == null) {
            throw new DomainExceptions.ResourceNotFoundException("检查申请不存在");
        }
        if (!"NONE".equals(order.getCancelState())) {
            throw new DomainExceptions.StateConflictException("检查申请撤销中或已取消，不能回写执行");
        }
        if (!"PAID".equals(order.getPayStatus())) {
            throw new DomainExceptions.StateConflictException("检查申请未支付，不能回写执行");
        }
        ExamRequestEntity request = requestMapper.selectById(requestId);
        if (request == null || !orderIdEquals(request.getExamOrderId(), orderId)) {
            throw new DomainExceptions.ResourceNotFoundException("检查分项不存在");
        }
        if (!"CHECKED_IN".equals(request.getCheckInStatus())) {
            throw new DomainExceptions.StateConflictException("检查分项尚未签到，不能回写执行");
        }
        String currentState = request.getExamState();
        if (EXECUTION_FORBIDDEN_PRECONDITIONS.contains(currentState) || !allowedTransition(currentState, valid.examState())) {
            throw new DomainExceptions.StateConflictException(
                    "非法执行状态转换: " + currentState + " -> " + valid.examState());
        }
        LocalDateTime now = now();
        int requestVersion = request.getVersion() == null ? 0 : request.getVersion();
        LambdaUpdateWrapper<ExamRequestEntity> update = new LambdaUpdateWrapper<ExamRequestEntity>()
                .eq(ExamRequestEntity::getId, requestId)
                .eq(ExamRequestEntity::getVersion, requestVersion)
                .set(ExamRequestEntity::getExamState, valid.examState())
                .set(ExamRequestEntity::getVersion, requestVersion + 1)
                .set(ExamRequestEntity::getUpdatedAt, now);
        if (valid.equipmentId() != null) {
            update.set(ExamRequestEntity::getEquipmentId, valid.equipmentId());
        }
        if (valid.assignReason() != null) {
            update.set(ExamRequestEntity::getAssignReason, valid.assignReason());
        }
        if (valid.examResult() != null) {
            update.set(ExamRequestEntity::getExamResult, valid.examResult());
        }
        if (valid.resultFileId() != null) {
            update.set(ExamRequestEntity::getResultFileId, valid.resultFileId());
        }
        if (valid.finishTime() != null) {
            update.set(ExamRequestEntity::getFinishTime, valid.finishTime());
        }
        if (valid.executorDoctorId() != null) {
            update.set(ExamRequestEntity::getExecutorDoctorId, valid.executorDoctorId());
        }
        int updated = requestMapper.update(null, update);
        if (updated != 1) {
            throw DomainExceptions.ConcurrencyConflictException.versionConflict("检查分项已被并发修改");
        }
        List<ExamRequestEntity> requests = loadRequests(orderId);
        boolean allDone = !requests.isEmpty()
                && requests.stream().allMatch(row -> "DONE".equals(row.getExamState()));
        if (allDone && !Integer.valueOf(1).equals(order.getAllDone())) {
            int orderVersion = order.getVersion() == null ? 0 : order.getVersion();
            int orderUpdated = orderMapper.update(null, new LambdaUpdateWrapper<ExamOrderEntity>()
                    .eq(ExamOrderEntity::getId, orderId)
                    .eq(ExamOrderEntity::getVersion, orderVersion)
                    .set(ExamOrderEntity::getAllDone, 1)
                    .set(ExamOrderEntity::getVersion, orderVersion + 1)
                    .set(ExamOrderEntity::getUpdatedAt, now));
            if (orderUpdated != 1) {
                throw DomainExceptions.ConcurrencyConflictException.versionConflict("检查申请已被并发修改");
            }
        }
        return new ExecutionResult(orderId, allDone);
    }

    private String resolveAdviceStatus(long orderId) {
        try {
            LiExamPort.LiDiagnosisAdvice advice = liExamPort.getDiagnosisAdvice(Long.toString(orderId));
            if (advice != null && "READY".equals(advice.status())) {
                return "READY";
            }
            return "FAILED";
        } catch (RuntimeException ex) {
            log.warn("LI-AI-01 降级置 FAILED orderId={} error={}", orderId, ex.getClass().getSimpleName());
            return "FAILED";
        }
    }

    private void updateAdviceStatus(long orderId, String adviceStatus) {
        try {
            transactionTemplate.executeWithoutResult(status -> {
                ExamOrderEntity order = orderMapper.selectForUpdate(orderId);
                if (order == null) {
                    return;
                }
                orderMapper.update(null, new LambdaUpdateWrapper<ExamOrderEntity>()
                        .eq(ExamOrderEntity::getId, orderId)
                        .set(ExamOrderEntity::getAdviceStatus, adviceStatus)
                        .set(ExamOrderEntity::getUpdatedAt, now()));
            });
        } catch (RuntimeException ex) {
            // AI 建议状态更新失败也必须保证 SH-EXAM-05 返回 200。
            log.warn("AI 建议状态更新失败 orderId={} adviceStatus={}", orderId, adviceStatus, ex);
        }
    }

    // ---------------------------------------------------------------------
    // 校验与权限
    // ---------------------------------------------------------------------

    private ValidatedCreate validateCreate(ExamOrderCreateRequest command) {
        if (command == null) {
            throw new DomainExceptions.ValidationException("检查申请请求不能为空");
        }
        String clinicalDiagnosis = optionalTrim(command.clinicalDiagnosis());
        if (clinicalDiagnosis != null && clinicalDiagnosis.length() > 1000) {
            throw new DomainExceptions.ValidationException("临床诊断不能超过 1000 字");
        }
        if (command.items() == null || command.items().isEmpty()) {
            throw new DomainExceptions.ValidationException("检查申请明细不能为空");
        }
        List<ValidatedItem> items = new ArrayList<>();
        for (ExamItemCreate raw : command.items()) {
            if (raw == null) {
                throw new DomainExceptions.ValidationException("检查申请明细不能包含空行");
            }
            String techId = Long.toString(parseId(raw.medicalTechnologyId(), "检查项目编号"));
            String examType = required(raw.examType(), "检查类型");
            if (!EXAM_TYPES.contains(examType)) {
                throw new DomainExceptions.ValidationException("检查类型必须为 CHECK 或 INSPECTION");
            }
            String requestInfo = required(raw.requestInfo(), "检查目的");
            if (requestInfo.length() > 500) {
                throw new DomainExceptions.ValidationException("检查目的不能超过 500 字");
            }
            BigDecimal quantity = raw.quantity() == null ? BigDecimal.ONE : raw.quantity();
            if (quantity.signum() <= 0) {
                throw new DomainExceptions.ValidationException("检查项目数量必须大于 0");
            }
            if (quantity.scale() > 3) {
                throw new DomainExceptions.ValidationException("检查项目数量最多三位小数");
            }
            items.add(new ValidatedItem(techId, examType, requestInfo, quantity));
        }
        return new ValidatedCreate(clinicalDiagnosis, items);
    }

    private ValidatedSubmit validateSubmit(ExamSubmitRequest command) {
        if (command == null) {
            throw new DomainExceptions.ValidationException("提交缴费请求不能为空");
        }
        if (command.version() == null || command.version() < 0) {
            throw new DomainExceptions.ValidationException("version 必填且不能为负");
        }
        long payerUserId = parseId(command.payerUserId(), "payerUserId");
        return new ValidatedSubmit(command.version(), Long.toString(payerUserId), payerUserId);
    }

    private ValidatedCancel validateCancel(ExamCancelRequest command) {
        if (command == null) {
            throw new DomainExceptions.ValidationException("撤销请求不能为空");
        }
        if (command.version() == null || command.version() < 0) {
            throw new DomainExceptions.ValidationException("version 必填且不能为负");
        }
        String reason = optionalTrim(command.reason());
        if (reason != null && reason.length() > 255) {
            throw new DomainExceptions.ValidationException("撤销原因不能超过 255 字");
        }
        return new ValidatedCancel(command.version(), reason);
    }

    private ValidatedExecution validateExecution(ExamExecutionRequest command) {
        if (command == null) {
            throw new DomainExceptions.ValidationException("执行回写请求不能为空");
        }
        String examState = required(command.examState(), "examState");
        if (!EXECUTION_TARGET_STATES.contains(examState)) {
            throw new DomainExceptions.ValidationException("examState 必须为 ASSIGNED、EXECUTING 或 DONE");
        }
        Long equipmentId = optionalPositiveLong(command.equipmentId(), "equipmentId");
        String assignReason = optionalTrim(command.assignReason());
        if (assignReason != null && assignReason.length() > 500) {
            throw new DomainExceptions.ValidationException("assignReason 不能超过 500 字");
        }
        String examResult = command.examResult();
        Long resultFileId = optionalPositiveLong(command.resultFileId(), "resultFileId");
        LocalDateTime finishTime = parseFinishTime(command.finishTime());
        Long executorDoctorId = optionalPositiveLong(command.executorDoctorId(), "executorDoctorId");
        return new ValidatedExecution(
                examState,
                equipmentId,
                assignReason,
                examResult,
                resultFileId,
                finishTime,
                executorDoctorId
        );
    }

    private static boolean allowedTransition(String from, String to) {
        if (from == null) {
            return false;
        }
        return switch (from) {
            case "CHECKED_IN" -> "ASSIGNED".equals(to) || "EXECUTING".equals(to) || "DONE".equals(to);
            case "ASSIGNED" -> "EXECUTING".equals(to) || "DONE".equals(to);
            case "EXECUTING" -> "DONE".equals(to);
            default -> false;
        };
    }

    private void authorizeRead(AuthenticatedActor actor, ExamOrderEntity order) {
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

    private void authorizeRegistrationRead(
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
        long departmentId = parseId(summary.departmentId(), "科室编号");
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

    private Long authorizeCheckIn(AuthenticatedActor actor, ExamOrderEntity order) {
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

    private void assertSyncAuthorized(AuthenticatedActor actor, ExamOrderEntity order, String doctorId) {
        if (doctorId.equals(Long.toString(order.getDoctorId()))) {
            return;
        }
        if (sameDepartment(actor, order) || doctorBelongsToDepartment(doctorId, order.getDepartmentId())) {
            return;
        }
        throw new DomainExceptions.AccessDeniedForResourceException("无权同步该检查申请缴费状态");
    }

    private void assertOrderDoctor(ExamOrderEntity order, String doctorId) {
        if (order.getDoctorId() == null || !Long.toString(order.getDoctorId()).equals(doctorId)) {
            throw new DomainExceptions.AccessDeniedForResourceException("仅原开单医生可以操作该检查申请");
        }
    }

    private boolean sameDepartment(AuthenticatedActor actor, ExamOrderEntity order) {
        String departmentId = actor.departmentId();
        return departmentId != null
                && !departmentId.isBlank()
                && order.getDepartmentId() != null
                && departmentId.trim().equals(Long.toString(order.getDepartmentId()));
    }

    private boolean doctorBelongsToDepartment(String doctorId, Long departmentId) {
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

    private void requireSelf(String patientId, String userId) {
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

    private static void requireInternalScope(AuthenticatedActor actor, Set<String> allowedScopes) {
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

    private String requireCurrentDoctorId(AuthenticatedActor actor) {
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

    private static boolean isDoctor(AuthenticatedActor actor) {
        return actor.roles().stream().anyMatch(RoleCode::isClinicalDoctor);
    }

    // ---------------------------------------------------------------------
    // 视图与基础工具
    // ---------------------------------------------------------------------

    private ExamOrderView readOrderView(long orderId) {
        ExamOrderEntity order = orderMapper.selectById(orderId);
        if (order == null) {
            throw new DomainExceptions.ResourceNotFoundException("检查申请不存在");
        }
        List<ExamRequestView> items = loadRequests(orderId).stream()
                .map(this::toRequestView)
                .toList();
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
                items
        );
    }

    private ExamRequestEntity requireRequest(long requestId) {
        ExamRequestEntity request = requestMapper.selectById(requestId);
        if (request == null) {
            throw new DomainExceptions.ResourceNotFoundException("检查分项不存在");
        }
        return request;
    }

    private ExamRequestView readRequestView(long requestId) {
        return toRequestView(requireRequest(requestId));
    }

    private List<ExamRequestEntity> loadRequests(long orderId) {
        return requestMapper.selectList(new LambdaQueryWrapper<ExamRequestEntity>()
                .eq(ExamRequestEntity::getExamOrderId, orderId)
                .orderByAsc(ExamRequestEntity::getId));
    }

    private ExamRequestView toRequestView(ExamRequestEntity row) {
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

    private String generateExamOrderNo() {
        String time = ORDER_NO_TIME.format(clock.instant());
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 6).toUpperCase();
        return "EO" + time + suffix;
    }

    private String idempotentBody(String prefix, Object command) {
        try {
            return prefix + "|" + objectMapper.writeValueAsString(command);
        } catch (JsonProcessingException ex) {
            throw new DomainExceptions.ValidationException("请求体无法序列化");
        }
    }

    private LocalDateTime now() {
        return LocalDateTime.ofInstant(clock.instant().truncatedTo(ChronoUnit.MILLIS), ZoneOffset.UTC);
    }

    private static OffsetDateTime toOffset(LocalDateTime time) {
        return time == null ? null : time.atOffset(ZoneOffset.UTC);
    }

    private static String idText(Long id) {
        return id == null ? null : Long.toString(id);
    }

    private static boolean orderIdEquals(Long left, long right) {
        return left != null && left == right;
    }

    private static long parseId(String raw, String label) {
        String text = required(raw, label);
        try {
            long value = Long.parseLong(text);
            if (value <= 0) {
                throw new NumberFormatException("non-positive");
            }
            return value;
        } catch (NumberFormatException ex) {
            throw new DomainExceptions.ValidationException(label + "格式错误");
        }
    }

    private static Long optionalPositiveLong(String raw, String label) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return parseId(raw, label);
    }

    private static LocalDateTime parseFinishTime(String raw) {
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
            try {
                return LocalDateTime.parse(text).truncatedTo(ChronoUnit.MILLIS);
            } catch (DateTimeParseException ex) {
                throw new DomainExceptions.ValidationException("finishTime 必须为 ISO 8601 时间");
            }
        }
    }

    private static String required(String value, String label) {
        if (value == null || value.isBlank()) {
            throw new DomainExceptions.ValidationException(label + "不能为空");
        }
        return value.trim();
    }

    private static String optionalTrim(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return value.trim();
    }

    private static String trimToNull(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return value.trim();
    }

    // ---------------------------------------------------------------------
    // 内部记录
    // ---------------------------------------------------------------------

    private record ValidatedCreate(String clinicalDiagnosis, List<ValidatedItem> items) {
    }

    private record ValidatedItem(
            String medicalTechnologyId,
            String examType,
            String requestInfo,
            BigDecimal quantity
    ) {
    }

    private record PricedItem(
            String medicalTechnologyId,
            String examType,
            String requestInfo,
            String itemName,
            BigDecimal itemPrice,
            BigDecimal quantity,
            BigDecimal amount
    ) {
    }

    private record ValidatedSubmit(int version, String payerUserId, long payerUserIdLong) {
    }

    private record SubmitPreparation(String examOrderNo, BillingPort.PaymentCreateRequest payRequest) {
    }

    private record ValidatedCancel(int version, String reason) {
    }

    private record ValidatedExecution(
            String examState,
            Long equipmentId,
            String assignReason,
            String examResult,
            Long resultFileId,
            LocalDateTime finishTime,
            Long executorDoctorId
    ) {
    }

    private record ExecutionResult(long orderId, boolean allDone) {
    }

    private enum CancelPhase {
        RECOVER_SUBMIT,
        CLOSE_PAY,
        LI_CANCEL,
        REFUND
    }

    private record CancelStart(
            boolean finished,
            ExamOrderView view,
            CancelPhase phase,
            String examOrderNo,
            String payOrderNo,
            int expectedVersion,
            boolean requestedByThisAttempt,
            BigDecimal totalAmount,
            BillingPort.PaymentCreateRequest payCreateRequest,
            List<String> examRequestIds
    ) {
        private static CancelStart finished(ExamOrderView view) {
            return new CancelStart(true, view, null, null, null, 0, false, null, null, List.of());
        }

        private static CancelStart phase(
                CancelPhase phase,
                String examOrderNo,
                String payOrderNo,
                int expectedVersion,
                boolean requestedByThisAttempt,
                BigDecimal totalAmount,
                BillingPort.PaymentCreateRequest payCreateRequest
        ) {
            return phase(phase, examOrderNo, payOrderNo, expectedVersion,
                    requestedByThisAttempt, totalAmount, payCreateRequest, List.of());
        }

        private static CancelStart phase(
                CancelPhase phase,
                String examOrderNo,
                String payOrderNo,
                int expectedVersion,
                boolean requestedByThisAttempt,
                BigDecimal totalAmount,
                BillingPort.PaymentCreateRequest payCreateRequest,
                List<String> examRequestIds
        ) {
            return new CancelStart(
                    false,
                    null,
                    phase,
                    examOrderNo,
                    payOrderNo,
                    expectedVersion,
                    requestedByThisAttempt,
                    totalAmount,
                    payCreateRequest,
                    examRequestIds == null ? List.of() : List.copyOf(examRequestIds)
            );
        }
    }
}
