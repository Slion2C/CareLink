package com.carelink.inpatient.application.exam;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.carelink.inpatient.application.common.ClinicalIds;
import com.carelink.inpatient.application.emr.TreatmentPlanSyncService;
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
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.domain.exception.InpatientException;
import com.carelink.inpatient.infrastructure.idempotency.IdempotencyGuard;
import com.carelink.inpatient.application.port.LiExamPort;
import com.carelink.inpatient.application.port.OutpatientPort;
import com.carelink.inpatient.application.port.StaffPort;
import com.carelink.inpatient.infrastructure.persistence.entity.ExamOrderEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.ExamRequestEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.ExamOrderMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.ExamRequestMapper;
import com.carelink.inpatient.infrastructure.security.ActorContext;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;

/**
 * 门诊检查检验全闭环：SH-EXAM-01～06 Web 接口与 SH-CHK-01/02、SH-EXAM-05 对内接口。
 * 所有检查写操作统一先锁 exam_order，再读取/更新 exam_request 与 exam_check_in。
 */
@Service
public class ExamService {

    private final ExamDomainSupport support;
    private final ExamPaymentSyncService paymentSyncService;
    private final ExamCancelService cancelService;
    private final ExamExecutionCallbackService executionCallbackService;
    private final ExamOrderMapper orderMapper;
    private final ExamRequestMapper requestMapper;
    private final LiExamPort liExamPort;
    private final OutpatientPort outpatientPort;
    private final StaffPort staffPort;
    private final IdempotencyGuard idempotencyGuard;
    private final TransactionTemplate transactionTemplate;
    private final TreatmentPlanSyncService treatmentPlanSync;

    public ExamService(
            ExamDomainSupport support,
            ExamPaymentSyncService paymentSyncService,
            ExamCancelService cancelService,
            ExamExecutionCallbackService executionCallbackService
    ) {
        this.support = support;
        this.paymentSyncService = paymentSyncService;
        this.cancelService = cancelService;
        this.executionCallbackService = executionCallbackService;
        this.orderMapper = support.orderMapper;
        this.requestMapper = support.requestMapper;
        this.liExamPort = support.liExamPort;
        this.outpatientPort = support.outpatientPort;
        this.staffPort = support.staffPort;
        this.idempotencyGuard = support.idempotencyGuard;
        this.transactionTemplate = support.transactionTemplate;
        this.treatmentPlanSync = support.treatmentPlanSync;
    }

    public ExamOrderView submitExamOrder(
            String examOrderId,
            String idempotencyKey,
            ExamSubmitRequest command
    ) {
        return paymentSyncService.submitExamOrder(examOrderId, idempotencyKey, command);
    }

    public ExamOrderView syncPayment(String examOrderId, String idempotencyKey) {
        return paymentSyncService.syncPayment(examOrderId, idempotencyKey);
    }

    public ExamOrderView cancelExamOrder(
            String examOrderId,
            String idempotencyKey,
            ExamCancelRequest command
    ) {
        return cancelService.cancelExamOrder(examOrderId, idempotencyKey, command);
    }

    public ExamCheckInView checkInExamRequest(String examRequestId, String idempotencyKey) {
        return executionCallbackService.checkInExamRequest(examRequestId, idempotencyKey);
    }

    public ExamCheckInView internalGetCheckIn(String examRequestId) {
        return executionCallbackService.internalGetCheckIn(examRequestId);
    }

    public ExamRequestView internalExecution(
            String examRequestId,
            String idempotencyKey,
            ExamExecutionRequest command
    ) {
        return executionCallbackService.internalExecution(examRequestId, idempotencyKey, command);
    }

    public ExamCatalogPageView listExamCatalog(
            String techType,
            String keyword,
            Boolean enabled,
            Integer page,
            Integer size
    ) {
        AuthenticatedActor actor = ActorContext.requireRole(ExamDomainSupport.DOCTOR_ROLES);
        support.requireCurrentDoctorId(actor);
        String normalizedType = ExamDomainSupport.trimToNull(techType);
        if (normalizedType != null && !ExamDomainSupport.EXAM_TYPES.contains(normalizedType)) {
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
                    ExamDomainSupport.trimToNull(keyword),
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
        AuthenticatedActor actor = ActorContext.requireRole(ExamDomainSupport.DOCTOR_ROLES);
        String doctorId = support.requireCurrentDoctorId(actor);
        long regId = ClinicalIds.parsePositiveId(registrationId, "挂号单编号");
        String body = support.idempotentBody("SH-EXAM-01|" + regId, command);
        return idempotencyGuard.execute(actor.userId(), "SH-EXAM-01:" + regId, idempotencyKey, body, () -> {
            ValidatedCreate valid = validateCreate(command);
            String patientHint = command.patientId() == null || command.patientId().isBlank()
                    ? null : command.patientId().trim();
            OutpatientPort.RegistrationSummary summary = outpatientPort.getRegistrationSummary(
                    Long.toString(regId), patientHint == null ? support.knownPatientId(regId) : patientHint);
            if (summary == null) {
                throw new DomainExceptions.ResourceNotFoundException("挂号单不存在");
            }
            if (patientHint != null
                    && (summary.patientId() == null || !summary.patientId().trim().equals(patientHint))) {
                throw new DomainExceptions.AccessDeniedForResourceException("挂号单患者与提示不一致，不能开立检查申请");
            }
            if (summary.status() == null || !ExamDomainSupport.REGISTRATION_VALID_STATUSES.contains(summary.status())) {
                throw new DomainExceptions.StateConflictException("当前挂号状态不可开立检查申请");
            }
            if (summary.doctorId() == null || !summary.doctorId().trim().equals(doctorId)) {
                throw new DomainExceptions.AccessDeniedForResourceException("挂号单不属于当前医生，不能开立检查申请");
            }
            long patientId = ClinicalIds.parsePositiveId(summary.patientId(), "患者编号");
            long departmentId = ClinicalIds.parsePositiveId(summary.departmentId(), "科室编号");
            staffPort.requireOutpatientDoctor(doctorId, summary.departmentId());
            List<PricedItem> priced = priceItems(valid.items());
            BigDecimal totalAmount = BigDecimal.ZERO.setScale(2);
            for (PricedItem item : priced) {
                totalAmount = totalAmount.add(item.amount());
            }
            BigDecimal finalTotal = totalAmount;
            StringBuilder line = new StringBuilder("检查检验：");
            for (PricedItem item : priced) {
                line.append(item.itemName()).append("（").append(item.requestInfo()).append("）；");
            }
            long actorId = Long.parseLong(actor.userId());
            ExamOrderView created = transactionTemplate.execute(status -> {
                ExamOrderView view = createOrderInTx(
                        regId,
                        patientId,
                        Long.parseLong(doctorId),
                        departmentId,
                        valid.clinicalDiagnosis(),
                        priced,
                        finalTotal
                );
                // 处理计划同步补偿任务与开立同事务落单，同步失败不重复开单。
                treatmentPlanSync.enqueue("EXAM:" + view.examOrderId(), regId, line.toString(), actorId);
                return view;
            });
            treatmentPlanSync.attempt("EXAM:" + created.examOrderId());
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
            String techName = tech.techName() == null ? "" : tech.techName().trim();
            if (!tech.enabled() || "DISABLED".equals(tech.effectiveUnavailableReason())) {
                throw new DomainExceptions.ValidationException("检查项目已停用: " + techName + "(" + techId + ")");
            }
            if (!tech.isOrderable()) {
                String reason = tech.effectiveUnavailableReason();
                if ("ALL_EQUIPMENT_MAINTENANCE".equals(reason)) {
                    throw new DomainExceptions.StateConflictException(
                            "检查项目当前关联仪器全部在维修，暂不可开: " + techName + "(" + techId + ")");
                }
                if ("NO_EQUIPMENT".equals(reason)) {
                    throw new DomainExceptions.StateConflictException(
                            "检查项目暂无可用关联仪器，暂不可开: " + techName + "(" + techId + ")");
                }
                throw new DomainExceptions.StateConflictException(
                        "检查项目当前暂不可开: " + techName + "(" + techId + ")");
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
        order.setExamOrderNo(support.generateExamOrderNo());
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
        return support.readOrderView(order.getId());
    }

    public ExamOrderView getExamOrder(String examOrderId) {
        AuthenticatedActor actor = ActorContext.requireActor();
        long orderId = ClinicalIds.parsePositiveId(examOrderId, "检查申请单编号");
        ExamOrderEntity order = orderMapper.selectById(orderId);
        if (order == null) {
            throw new DomainExceptions.ResourceNotFoundException("检查申请不存在");
        }
        support.authorizeRead(actor, order);
        LiExamPort.LiDiagnosisAdvice advice = executionCallbackService.fetchAndSyncAdviceIfAllDone(order, actor);
        return support.readOrderView(orderId, advice);
    }

    public List<ExamOrderView> listByRegistration(String registrationId) {
        AuthenticatedActor actor = ActorContext.requireActor();
        long regId = ClinicalIds.parsePositiveId(registrationId, "挂号单编号");
        OutpatientPort.RegistrationSummary summary =
                outpatientPort.getRegistrationSummary(Long.toString(regId), support.knownPatientId(regId));
        if (summary == null) {
            throw new DomainExceptions.ResourceNotFoundException("挂号单不存在");
        }
        support.authorizeRegistrationRead(actor, summary);
        List<ExamOrderEntity> rows = orderMapper.selectList(new LambdaQueryWrapper<ExamOrderEntity>()
                .eq(ExamOrderEntity::getRegistrationId, regId)
                .orderByDesc(ExamOrderEntity::getCreatedAt)
                .orderByDesc(ExamOrderEntity::getId));
        List<ExamOrderView> result = new ArrayList<>();
        for (ExamOrderEntity row : rows) {
            support.authorizeRead(actor, row);
            LiExamPort.LiDiagnosisAdvice advice = executionCallbackService.fetchAndSyncAdviceIfAllDone(row, actor);
            result.add(support.readOrderView(row.getId(), advice));
        }
        return List.copyOf(result);
    }

    private ValidatedCreate validateCreate(ExamOrderCreateRequest command) {
        if (command == null) {
            throw new DomainExceptions.ValidationException("检查申请请求不能为空");
        }
        String clinicalDiagnosis = ExamDomainSupport.optionalTrim(command.clinicalDiagnosis());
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
            String techId = Long.toString(ClinicalIds.parsePositiveId(raw.medicalTechnologyId(), "检查项目编号"));
            String examType = ClinicalIds.requiredText(raw.examType(), "检查类型");
            if (!ExamDomainSupport.EXAM_TYPES.contains(examType)) {
                throw new DomainExceptions.ValidationException("检查类型必须为 CHECK 或 INSPECTION");
            }
            String requestInfo = ClinicalIds.requiredText(raw.requestInfo(), "检查目的");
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
}
