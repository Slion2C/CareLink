package com.carelink.inpatient.application.prescription;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.carelink.inpatient.application.allergy.LocalAllergyLookup;
import com.carelink.inpatient.application.common.ClinicalIds;
import com.carelink.inpatient.application.emr.TreatmentPlanSyncService;
import com.carelink.inpatient.application.prescription.PrescriptionModels.ArchivePrescriptionEmrView;
import com.carelink.inpatient.application.prescription.PrescriptionModels.CancelPrescriptionRequest;
import com.carelink.inpatient.application.prescription.PrescriptionModels.CreatePrescriptionItem;
import com.carelink.inpatient.application.prescription.PrescriptionModels.CreatePrescriptionRequest;
import com.carelink.inpatient.application.prescription.PrescriptionModels.DrugCatalogItemView;
import com.carelink.inpatient.application.prescription.PrescriptionModels.PharmacyCheckInListItemView;
import com.carelink.inpatient.application.prescription.PrescriptionModels.PharmacyCheckInView;
import com.carelink.inpatient.application.prescription.PrescriptionModels.PharmacyStatusRequest;
import com.carelink.inpatient.application.prescription.PrescriptionDrugSafetyChecker.PricedItem;
import com.carelink.inpatient.application.prescription.PrescriptionDrugSafetyChecker.PricedResult;
import com.carelink.inpatient.application.prescription.PrescriptionDrugSafetyChecker.ValidatedItem;
import com.carelink.inpatient.application.prescription.PrescriptionModels.PrescriptionAdviceView;
import com.carelink.inpatient.application.prescription.PrescriptionModels.PrescriptionView;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.idempotency.IdempotencyGuard;
import com.carelink.inpatient.application.port.LiDrugPort;
import com.carelink.inpatient.application.port.OutpatientPort;
import com.carelink.inpatient.application.port.PatientPort;
import com.carelink.inpatient.application.port.StaffPort;
import com.carelink.inpatient.infrastructure.persistence.entity.ExamOrderEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.PrescriptionEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.PrescriptionItemEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.ExamOrderMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.PrescriptionItemMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.PrescriptionMapper;
import com.carelink.inpatient.infrastructure.security.ActorContext;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 门诊处方/开方后归档/药房签到与李组回写闭环（SH-RX-01~07 + SH-CHK-03~04）。
 * 分段锁按 registrationId 串行化同挂号写操作；外部 RPC 全部在 DB 事务外调用。
 */
@Service
public class PrescriptionService {

    private final PrescriptionDomainSupport support;
    private final PrescriptionDrugSafetyChecker drugSafety;
    private final PrescriptionArchiveService archiveService;
    private final PrescriptionPharmacyCallbackService pharmacyCallbackService;
    private final PrescriptionMapper prescriptionMapper;
    private final PrescriptionItemMapper prescriptionItemMapper;
    private final ExamOrderMapper examOrderMapper;
    private final OutpatientPort outpatientPort;
    private final StaffPort staffPort;
    private final IdempotencyGuard idempotencyGuard;
    private final TransactionTemplate transactionTemplate;
    private final TreatmentPlanSyncService treatmentPlanSync;

    /** 事务内过敏复检走本地档案（见 LocalAllergyLookup#recheck）；手工构造的测试可为空，回退预检结论。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private LocalAllergyLookup localAllergies;

    public PrescriptionService(PrescriptionDomainSupport support, PrescriptionArchiveService archiveService,
            PrescriptionPharmacyCallbackService pharmacyCallbackService) {
        this.support = support;
        this.drugSafety = new PrescriptionDrugSafetyChecker(
                support.liDrugPort, support.patientPort, () -> localAllergies);
        this.archiveService = archiveService;
        this.pharmacyCallbackService = pharmacyCallbackService;
        this.prescriptionMapper = support.prescriptionMapper;
        this.prescriptionItemMapper = support.prescriptionItemMapper;
        this.examOrderMapper = support.examOrderMapper;
        this.outpatientPort = support.outpatientPort;
        this.staffPort = support.staffPort;
        this.idempotencyGuard = support.idempotencyGuard;
        this.transactionTemplate = support.transactionTemplate;
        this.treatmentPlanSync = support.treatmentPlanSync;
    }

    public List<DrugCatalogItemView> listDrugCatalog(String keyword) {
        AuthenticatedActor actor = ActorContext.requireRole(PrescriptionDomainSupport.DOCTOR_ROLES);
        support.requireCurrentDoctorId(actor);
        String kw = PrescriptionDomainSupport.safeTrim(keyword);
        List<LiDrugPort.LiDrugItem> items = support.liDrugPort.listDrugs(kw.isEmpty() ? null : kw);
        if (items == null || items.isEmpty()) {
            return List.of();
        }
        return items.stream()
                .filter(Objects::nonNull)
                .filter(LiDrugPort.LiDrugItem::isEnabled)
                .map(item -> new DrugCatalogItemView(
                        item.drugId(),
                        item.drugName(),
                        item.drugFormat(),
                        item.drugPrice(),
                        item.stockQuantity(),
                        item.substituteGroup(),
                        item.isEnabled()))
                .toList();
    }

    public ArchivePrescriptionEmrView archivePrescriptionEmr(String prescriptionId, String idempotencyKey) {
        return archiveService.archivePrescriptionEmr(prescriptionId, idempotencyKey);
    }

    public PharmacyCheckInView checkInPrescription(String prescriptionNo, String idempotencyKey) {
        return pharmacyCallbackService.checkInPrescription(prescriptionNo, idempotencyKey);
    }

    public PharmacyCheckInView internalGetCheckIn(String prescriptionNo) {
        return pharmacyCallbackService.internalGetCheckIn(prescriptionNo);
    }

    public com.carelink.inpatient.application.common.PageResult<PharmacyCheckInListItemView> internalListPharmacyCheckIns(
            String checkInStatus,
            String pharmacyStatus,
            Integer page,
            Integer size,
            Integer limit
    ) {
        return pharmacyCallbackService.internalListPharmacyCheckIns(checkInStatus, pharmacyStatus, page, size, limit);
    }

    public PrescriptionView internalGetPrescription(String prescriptionNo) {
        return pharmacyCallbackService.internalGetPrescription(prescriptionNo);
    }

    public PrescriptionView updatePharmacyStatus(
            String prescriptionNo,
            String idempotencyKey,
            PharmacyStatusRequest command
    ) {
        return pharmacyCallbackService.updatePharmacyStatus(prescriptionNo, idempotencyKey, command);
    }

    /**
     * 保存前审核建议：医生选好拟开药品后、保存处方前调用李组内部接口
     * POST /internal/li/v1/prescription-advice（X-Service-Token）。
     * 只读建议：不建处方、不写药师决定、不改缴费/库存；医生看完仍自己保存。
     * 过敏史由李组以 purpose=PHARMACY_REVIEW 回查沈组（沈组已支持该 purpose）。
     */
    public PrescriptionAdviceView prescriptionAdvice(String registrationId, String idempotencyKey,
            CreatePrescriptionRequest command) {
        AuthenticatedActor actor = ActorContext.requireRole(PrescriptionDomainSupport.DOCTOR_ROLES);
        String doctorId = support.requireCurrentDoctorId(actor);
        long regId = ClinicalIds.parsePositiveId(registrationId, "挂号单编号");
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
            throw new DomainExceptions.AccessDeniedForResourceException("挂号单患者与提示不一致，不能获取审核建议");
        }
        if (summary.status() == null || !PrescriptionDomainSupport.VALID_REGISTRATION_STATUSES.contains(summary.status())) {
            throw new DomainExceptions.StateConflictException("当前挂号状态不可开立处方");
        }
        if (summary.doctorId() == null || !summary.doctorId().trim().equals(doctorId)) {
            throw new DomainExceptions.AccessDeniedForResourceException("挂号单不属于当前医生，不能获取审核建议");
        }
        long patientId = ClinicalIds.parsePositiveId(summary.patientId(), "患者编号");
        staffPort.requireOutpatientDoctor(doctorId, summary.departmentId());
        LiDrugPort.PrescriptionAdviceResult result = support.liDrugPort.prescriptionAdvice(
                new LiDrugPort.PrescriptionAdviceRequest(
                        Long.toString(regId),
                        Long.toString(patientId),
                        doctorId,
                        support.resolveDiagnosis(regId, valid.diagnosis()),
                        valid.previousPrescriptionNo(),
                        valid.items().stream()
                                .map(item -> new LiDrugPort.PrescriptionAdviceItem(
                                        item.drugId(), item.drugUsage(), item.drugNumber()))
                                .toList()),
                idempotencyKey);
        if (result == null) {
            result = LiDrugPort.PrescriptionAdviceResult.unchecked(
                    "审核建议暂不可用，请结合过敏史人工复核。");
        }
        return new PrescriptionAdviceView(
                result.adviceId(), result.aiSuggestion(), result.aiRemark(), result.warnings(),
                result.allergyStatus(), result.allergyFetched(), result.interactionUnchecked(),
                result.stockEnough(), adviceMessage(result));
    }

    private static String adviceMessage(LiDrugPort.PrescriptionAdviceResult result) {
        String suggestion = switch (result.aiSuggestion()) {
            case "PASS" -> "建议通过";
            case "REJECT" -> "建议驳回";
            default -> "未完全核查";
        };
        StringBuilder message = new StringBuilder("审核建议：").append(suggestion).append("。");
        if (result.aiRemark() != null && !result.aiRemark().isBlank()) {
            message.append(result.aiRemark().trim());
        }
        for (String warning : result.warnings()) {
            if (result.aiRemark() == null || !result.aiRemark().contains(warning)) {
                message.append(" ").append(warning);
            }
        }
        if (Boolean.FALSE.equals(result.allergyFetched())) {
            message.append(" 过敏史未取到，不能视为无过敏。");
        }
        if (Boolean.FALSE.equals(result.stockEnough())) {
            message.append(" 库存不足，请核对缺药明细。");
        }
        return message.toString();
    }

    public PrescriptionView createPrescription(String registrationId, String idempotencyKey,
            CreatePrescriptionRequest command) {
        AuthenticatedActor actor = ActorContext.requireRole(PrescriptionDomainSupport.DOCTOR_ROLES);
        String doctorId = support.requireCurrentDoctorId(actor);
        String body = support.idempotentBody("SH-RX-01|" + PrescriptionDomainSupport.safeTrim(registrationId), command);
        return idempotencyGuard.execute(actor.userId(), "SH-RX-01:" + registrationId, idempotencyKey, body, () -> {
            long regId = ClinicalIds.parsePositiveId(registrationId, "挂号单编号");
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
                throw new DomainExceptions.AccessDeniedForResourceException("挂号单患者与提示不一致，不能开立处方");
            }
            if (summary.status() == null || !PrescriptionDomainSupport.VALID_REGISTRATION_STATUSES.contains(summary.status())) {
                throw new DomainExceptions.StateConflictException("当前挂号状态不可开立处方");
            }
            if (summary.doctorId() == null || !summary.doctorId().trim().equals(doctorId)) {
                throw new DomainExceptions.AccessDeniedForResourceException("挂号单不属于当前医生，不能开立处方");
            }
            long patientId = ClinicalIds.parsePositiveId(summary.patientId(), "患者编号");
            long departmentId = ClinicalIds.parsePositiveId(summary.departmentId(), "科室编号");
            staffPort.requireOutpatientDoctor(doctorId, summary.departmentId());
            if (valid.examOrderId() != null) {
                ExamOrderEntity examOrder = examOrderMapper.selectById(valid.examOrderId());
                if (examOrder == null) {
                    throw new DomainExceptions.ResourceNotFoundException("检查申请不存在");
                }
                if (!Objects.equals(examOrder.getRegistrationId(), regId)) {
                    throw new DomainExceptions.StateConflictException("检查申请不属于当前挂号");
                }
            }
            // 诊断留空自动带入问诊初步诊断落库，李组药房 AI 审方才有前置数据。
            ValidatedCreate effectiveValid = new ValidatedCreate(
                    support.resolveDiagnosis(regId, valid.diagnosis()),
                    valid.examOrderId(), valid.previousPrescriptionNo(), valid.items());
            PricedResult priced = drugSafety.priceAndCheckDrugs(effectiveValid.items());
            PatientPort.AllergyProfile allergyPrecheck =
                    drugSafety.checkAllergySafety(Long.toString(patientId), Long.toString(regId), priced.items());
            long doctorKey = Long.parseLong(doctorId);
            ReentrantLock lock = support.lockForRegistration(regId);
            lock.lock();
            try {
                StringBuilder line = new StringBuilder("处方：");
                for (PricedItem item : priced.items()) {
                    line.append(item.drugName()).append(" ").append(item.drugUsage())
                            .append(" ×").append(item.drugNumber()).append("；");
                }
                long actorId = Long.parseLong(actor.userId());
                PrescriptionView created = transactionTemplate.execute(status -> {
                    // D-06 事务内复检（事务内 Feign 清零）：本地过敏档案最新事实为准，
                    // 无本地档案回退事务外远程预检结论，不在事务内调远程 Port。
                    drugSafety.checkAllergySafetyLocal(Long.toString(patientId), allergyPrecheck, priced.items());
                    PrescriptionView view = createInTx(
                        regId,
                        patientId,
                        doctorKey,
                        departmentId,
                        effectiveValid,
                        priced
                    );
                    // 处理计划同步补偿任务与开方同事务落单，同步失败不重复开方。
                    treatmentPlanSync.enqueue("RX:" + view.prescriptionId(), regId, line.toString(), actorId);
                    return view;
                });
                treatmentPlanSync.attempt("RX:" + created.prescriptionId());
                return created;
            } finally {
                lock.unlock();
            }
        });
    }

    private PrescriptionView createInTx(long registrationId, long patientId, long doctorId,
            long departmentId, ValidatedCreate valid, PricedResult priced) {
        LocalDateTime now = support.now();
        List<PrescriptionEntity> existing = prescriptionMapper.selectList(
                new LambdaQueryWrapper<PrescriptionEntity>()
                        .eq(PrescriptionEntity::getRegistrationId, registrationId)
                        .last("FOR UPDATE"));
        for (PrescriptionEntity row : existing) {
            if (row.getPharmacyStatus() != null
                    && PrescriptionDomainSupport.ACTIVE_PRESCRIPTION_STATUSES.contains(row.getPharmacyStatus())) {
                throw new DomainExceptions.StateConflictException("同一挂号已存在进行中的处方");
            }
        }
        if (valid.previousPrescriptionNo() != null) {
            PrescriptionEntity previous = prescriptionMapper.selectByPrescriptionNoForUpdate(
                    valid.previousPrescriptionNo());
            if (previous == null || !Objects.equals(previous.getRegistrationId(), registrationId)) {
                throw new DomainExceptions.StateConflictException("重开原处方不存在或不属于当前挂号");
            }
            String previousStatus = previous.getPharmacyStatus();
            if (!"REJECTED".equals(previousStatus) && !"RETURNED".equals(previousStatus)) {
                throw new DomainExceptions.StateConflictException("仅驳回或缺药处方可以重开");
            }
            int previousVersion = previous.getVersion() == null ? 0 : previous.getVersion();
            int legacyUpdated = prescriptionMapper.update(null, new LambdaUpdateWrapper<PrescriptionEntity>()
                    .eq(PrescriptionEntity::getId, previous.getId())
                    .eq(PrescriptionEntity::getVersion, previousVersion)
                    .set(PrescriptionEntity::getPharmacyStatus, "LEGACY")
                    .set(PrescriptionEntity::getVersion, previousVersion + 1)
                    .set(PrescriptionEntity::getUpdatedAt, now));
            if (legacyUpdated != 1) {
                throw DomainExceptions.ConcurrencyConflictException.versionConflict("原处方已被并发修改");
            }
        } else {
            boolean hasUnreplacedReturn = existing.stream().anyMatch(row ->
                    "REJECTED".equals(row.getPharmacyStatus()) || "RETURNED".equals(row.getPharmacyStatus()));
            if (hasUnreplacedReturn) {
                throw new DomainExceptions.StateConflictException(
                        "存在未替换的驳回或缺药处方，重开必须提供 previousPrescriptionNo");
            }
        }
        PrescriptionEntity rx = new PrescriptionEntity();
        rx.setPrescriptionNo(support.generatePrescriptionNo());
        rx.setRegistrationId(registrationId);
        rx.setPatientId(patientId);
        rx.setDoctorId(doctorId);
        rx.setDepartmentId(departmentId);
        rx.setDiagnosis(valid.diagnosis());
        rx.setExamOrderId(valid.examOrderId());
        rx.setPreviousPrescriptionNo(valid.previousPrescriptionNo());
        rx.setPharmacyStatus("CONFIRMED");
        rx.setVersion(0);
        prescriptionMapper.insert(rx);
        for (PricedItem item : priced.items()) {
            PrescriptionItemEntity row = new PrescriptionItemEntity();
            row.setPrescriptionId(rx.getId());
            row.setDrugId(Long.parseLong(item.drugId()));
            row.setDrugName(item.drugName());
            row.setDrugUsage(item.drugUsage());
            row.setDrugNumber(item.drugNumber());
            row.setDrugPrice(item.drugPrice());
            row.setAmount(item.amount());
            prescriptionItemMapper.insert(row);
        }
        return support.readView(rx.getId(), priced.interactionUnchecked(), priced.warnings(), priced.assistantMessage());
    }

    public PrescriptionView getPrescription(String prescriptionId) {
        AuthenticatedActor actor = ActorContext.requireActor();
        long id = ClinicalIds.parsePositiveId(prescriptionId, "处方编号");
        PrescriptionEntity rx = prescriptionMapper.selectById(id);
        if (rx == null) {
            throw new DomainExceptions.ResourceNotFoundException("处方不存在");
        }
        support.authorizePrescriptionRead(actor, rx);
        return support.readView(rx.getId(), false, List.of());
    }

    public List<PrescriptionView> listByRegistration(String registrationId) {
        AuthenticatedActor actor = ActorContext.requireActor();
        long regId = ClinicalIds.parsePositiveId(registrationId, "挂号单编号");
        OutpatientPort.RegistrationSummary summary =
                outpatientPort.getRegistrationSummary(Long.toString(regId), support.knownPatientId(regId));
        if (summary == null) {
            throw new DomainExceptions.ResourceNotFoundException("挂号单不存在");
        }
        support.authorizeRegistrationRead(actor, summary);
        List<PrescriptionEntity> rows = prescriptionMapper.selectList(
                new LambdaQueryWrapper<PrescriptionEntity>()
                        .eq(PrescriptionEntity::getRegistrationId, regId)
                        .orderByDesc(PrescriptionEntity::getCreatedAt)
                        .orderByDesc(PrescriptionEntity::getId));
        List<PrescriptionView> result = new ArrayList<>();
        for (PrescriptionEntity row : rows) {
            result.add(support.readView(row.getId(), false, List.of()));
        }
        return List.copyOf(result);
    }

    // ---------------------------------------------------------------------
    // SH-RX-04 取消处方
    // ---------------------------------------------------------------------

    public PrescriptionView cancelPrescription(String prescriptionId, String idempotencyKey,
            CancelPrescriptionRequest command) {
        AuthenticatedActor actor = ActorContext.requireRole(PrescriptionDomainSupport.DOCTOR_ROLES);
        String doctorId = support.requireCurrentDoctorId(actor);
        String body = support.idempotentBody("SH-RX-04|" + PrescriptionDomainSupport.safeTrim(prescriptionId), command);
        return idempotencyGuard.execute(actor.userId(), "SH-RX-04:" + PrescriptionDomainSupport.safeTrim(prescriptionId), idempotencyKey, body, () -> {
            long rxId = ClinicalIds.parsePositiveId(prescriptionId, "处方编号");
            ValidatedCancel valid = validateCancel(command);
            PrescriptionEntity snapshot = prescriptionMapper.selectById(rxId);
            if (snapshot == null) {
                throw new DomainExceptions.ResourceNotFoundException("处方不存在");
            }
            support.assertPrescriptionDoctor(snapshot, doctorId);
            ReentrantLock lock = support.lockForRegistration(snapshot.getRegistrationId());
            lock.lock();
            try {
                return transactionTemplate.execute(status -> cancelInTx(rxId, doctorId, valid));
            } finally {
                lock.unlock();
            }
        });
    }

    private PrescriptionView cancelInTx(long rxId, String doctorId, ValidatedCancel valid) {
        PrescriptionEntity rx = prescriptionMapper.selectByIdForUpdate(rxId);
        if (rx == null) {
            throw new DomainExceptions.ResourceNotFoundException("处方不存在");
        }
        support.assertPrescriptionDoctor(rx, doctorId);
        if (!"CONFIRMED".equals(rx.getPharmacyStatus())) {
            throw new DomainExceptions.StateConflictException(
                    "仅 CONFIRMED 处方可以取消，当前状态: " + rx.getPharmacyStatus());
        }
        int orderVersion = rx.getVersion() == null ? 0 : rx.getVersion();
        if (valid.version() != null && valid.version() != orderVersion) {
            throw DomainExceptions.ConcurrencyConflictException.versionConflict("处方版本不一致，请刷新后重试");
        }
        LocalDateTime now = support.now();
        LambdaUpdateWrapper<PrescriptionEntity> update = new LambdaUpdateWrapper<PrescriptionEntity>()
                .eq(PrescriptionEntity::getId, rxId)
                .eq(PrescriptionEntity::getVersion, orderVersion)
                .set(PrescriptionEntity::getPharmacyStatus, "CANCELLED")
                .set(PrescriptionEntity::getVersion, orderVersion + 1)
                .set(PrescriptionEntity::getUpdatedAt, now);
        if (valid.reason() != null) {
            update.set(PrescriptionEntity::getReturnReason, valid.reason());
        }
        int updated = prescriptionMapper.update(null, update);
        if (updated != 1) {
            throw DomainExceptions.ConcurrencyConflictException.versionConflict("处方已被并发修改");
        }
        return support.readView(rxId, false, List.of());
    }

    private ValidatedCreate validateCreate(CreatePrescriptionRequest command) {
        if (command == null) {
            throw new DomainExceptions.ValidationException("处方请求不能为空");
        }
        String diagnosis = PrescriptionDomainSupport.optionalTrim(command.diagnosis());
        if (diagnosis != null && diagnosis.length() > 1000) {
            throw new DomainExceptions.ValidationException("诊断不能超过 1000 字");
        }
        Long examOrderId = null;
        if (command.examOrderId() != null && !command.examOrderId().isBlank()) {
            examOrderId = ClinicalIds.parsePositiveId(command.examOrderId(), "检查申请编号");
        }
        String previousPrescriptionNo = PrescriptionDomainSupport.optionalTrim(command.previousPrescriptionNo());
        if (previousPrescriptionNo != null && previousPrescriptionNo.length() > 32) {
            throw new DomainExceptions.ValidationException("原处方号不能超过 32 位");
        }
        if (command.items() == null || command.items().isEmpty()) {
            throw new DomainExceptions.ValidationException("处方明细不能为空");
        }
        List<ValidatedItem> items = new ArrayList<>();
        for (CreatePrescriptionItem raw : command.items()) {
            if (raw == null) {
                throw new DomainExceptions.ValidationException("处方明细不能包含空行");
            }
            long drugId = ClinicalIds.parsePositiveId(raw.drugId(), "药品编号");
            String drugUsage = PrescriptionDomainSupport.required(raw.drugUsage(), "用法用量");
            if (drugUsage.length() > 255) {
                throw new DomainExceptions.ValidationException("用法用量不能超过 255 字");
            }
            if (raw.drugNumber() == null || raw.drugNumber().signum() <= 0) {
                throw new DomainExceptions.ValidationException("药品数量必须大于 0");
            }
            if (raw.drugNumber().scale() > 3) {
                throw new DomainExceptions.ValidationException("药品数量最多三位小数");
            }
            if (raw.drugNumber().compareTo(PrescriptionDomainSupport.MAX_DRUG_NUMBER) > 0) {
                throw new DomainExceptions.ValidationException("药品数量超出合理上限");
            }
            items.add(new ValidatedItem(Long.toString(drugId), drugUsage, raw.drugNumber()));
        }
        return new ValidatedCreate(diagnosis, examOrderId, previousPrescriptionNo, List.copyOf(items));
    }

    private ValidatedCancel validateCancel(CancelPrescriptionRequest command) {
        if (command == null) {
            return new ValidatedCancel(null, null);
        }
        if (command.version() != null && command.version() < 0) {
            throw new DomainExceptions.ValidationException("version 不能为负");
        }
        String reason = PrescriptionDomainSupport.optionalTrim(command.reason());
        if (reason != null && reason.length() > 500) {
            throw new DomainExceptions.ValidationException("取消原因不能超过 500 字");
        }
        return new ValidatedCancel(command.version(), reason);
    }

    private record ValidatedCreate(String diagnosis, Long examOrderId, String previousPrescriptionNo,
            List<ValidatedItem> items) {
    }

    private record ValidatedCancel(Long version, String reason) {
    }
}
