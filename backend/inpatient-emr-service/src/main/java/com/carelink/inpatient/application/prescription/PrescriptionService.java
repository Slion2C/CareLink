package com.carelink.inpatient.application.prescription;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.carelink.inpatient.application.allergy.AllergyStatusText;
import com.carelink.inpatient.application.common.ClinicalIds;
import com.carelink.inpatient.application.emr.TreatmentPlanSyncService;
import com.carelink.inpatient.application.prescription.PrescriptionModels.ArchivePrescriptionEmrView;
import com.carelink.inpatient.application.prescription.PrescriptionModels.CancelPrescriptionRequest;
import com.carelink.inpatient.application.prescription.PrescriptionModels.CreatePrescriptionItem;
import com.carelink.inpatient.application.prescription.PrescriptionModels.CreatePrescriptionRequest;
import com.carelink.inpatient.application.prescription.PrescriptionModels.PharmacyCheckInView;
import com.carelink.inpatient.application.prescription.PrescriptionModels.PharmacyStatusRequest;
import com.carelink.inpatient.application.prescription.PrescriptionModels.PrescriptionView;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.domain.exception.InpatientException;
import com.carelink.inpatient.infrastructure.idempotency.IdempotencyGuard;
import com.carelink.inpatient.infrastructure.integration.port.LiDrugPort;
import com.carelink.inpatient.infrastructure.integration.port.LiDrugPort.InteractionWarning;
import com.carelink.inpatient.infrastructure.integration.port.OutpatientPort;
import com.carelink.inpatient.infrastructure.integration.port.PatientPort;
import com.carelink.inpatient.infrastructure.integration.port.StaffPort;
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

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 门诊处方/开方后归档/药房签到与李组回写闭环（SH-RX-01~07 + SH-CHK-03~04）。
 * 分段锁按 registrationId 串行化同挂号写操作；外部 RPC 全部在 DB 事务外调用。
 */
@Service
public class PrescriptionService {

    private final PrescriptionDomainSupport support;
    private final PrescriptionArchiveService archiveService;
    private final PrescriptionPharmacyCallbackService pharmacyCallbackService;
    private final PrescriptionMapper prescriptionMapper;
    private final PrescriptionItemMapper prescriptionItemMapper;
    private final ExamOrderMapper examOrderMapper;
    private final LiDrugPort liDrugPort;
    private final OutpatientPort outpatientPort;
    private final StaffPort staffPort;
    private final PatientPort patientPort;
    private final IdempotencyGuard idempotencyGuard;
    private final TransactionTemplate transactionTemplate;
    private final TreatmentPlanSyncService treatmentPlanSync;

    public PrescriptionService(PrescriptionDomainSupport support, PrescriptionArchiveService archiveService,
            PrescriptionPharmacyCallbackService pharmacyCallbackService) {
        this.support = support;
        this.archiveService = archiveService;
        this.pharmacyCallbackService = pharmacyCallbackService;
        this.prescriptionMapper = support.prescriptionMapper;
        this.prescriptionItemMapper = support.prescriptionItemMapper;
        this.examOrderMapper = support.examOrderMapper;
        this.liDrugPort = support.liDrugPort;
        this.outpatientPort = support.outpatientPort;
        this.staffPort = support.staffPort;
        this.patientPort = support.patientPort;
        this.idempotencyGuard = support.idempotencyGuard;
        this.transactionTemplate = support.transactionTemplate;
        this.treatmentPlanSync = support.treatmentPlanSync;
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

    public PrescriptionView createPrescription(String registrationId, String idempotencyKey,
            CreatePrescriptionRequest command) {
        AuthenticatedActor actor = ActorContext.requireRole(PrescriptionDomainSupport.DOCTOR_ROLES);
        String doctorId = support.requireCurrentDoctorId(actor);
        String body = support.idempotentBody("SH-RX-01|" + PrescriptionDomainSupport.safeTrim(registrationId), command);
        return idempotencyGuard.execute(actor.userId(), "SH-RX-01", idempotencyKey, body, () -> {
            long regId = ClinicalIds.parsePositiveId(registrationId, "挂号单编号");
            ValidatedCreate valid = validateCreate(command);
            OutpatientPort.RegistrationSummary summary =
                    outpatientPort.getRegistrationSummary(Long.toString(regId), support.knownPatientId(regId));
            if (summary == null) {
                throw new DomainExceptions.ResourceNotFoundException("挂号单不存在");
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
            PricedResult priced = priceAndCheckDrugs(valid.items());
            checkAllergySafety(Long.toString(patientId), Long.toString(regId), priced.items());
            long doctorKey = Long.parseLong(doctorId);
            ReentrantLock lock = support.lockForRegistration(regId);
            lock.lock();
            try {
                PrescriptionView created = transactionTemplate.execute(status -> {
                    // D-06：过敏校验移入事务内复检（事务外预检后过敏事实可能已变化，
                    // 以事务内复检结论为准才落处方）。
                    checkAllergySafety(Long.toString(patientId), Long.toString(regId), priced.items());
                    return createInTx(
                        regId,
                        patientId,
                        doctorKey,
                        departmentId,
                        valid,
                        priced
                    );
                });
                StringBuilder line = new StringBuilder("处方：");
                for (PricedItem item : priced.items()) {
                    line.append(item.drugName()).append(" ").append(item.drugUsage())
                            .append(" ×").append(item.drugNumber()).append("；");
                }
                treatmentPlanSync.appendToDraft(regId, line.toString(), Long.parseLong(actor.userId()));
                return created;
            } finally {
                lock.unlock();
            }
        });
    }

    private PricedResult priceAndCheckDrugs(List<ValidatedItem> items) {
        List<PricedItem> priced = new ArrayList<>();
        BigDecimal total = BigDecimal.ZERO.setScale(2);
        List<LiDrugPort.StockCheckItem> stockItems = new ArrayList<>();
        List<LiDrugPort.InteractionCheckItem> interactionItems = new ArrayList<>();
        for (ValidatedItem item : items) {
            LiDrugPort.LiDrugItem drug;
            try {
                drug = liDrugPort.getDrug(item.drugId());
            } catch (InpatientException ex) {
                throw ex;
            } catch (RuntimeException ex) {
                throw new DomainExceptions.ExternalServiceException("药品服务暂不可用", ex);
            }
            if (drug == null) {
                throw new DomainExceptions.ExternalServiceException("药品目录返回为空");
            }
            // LI-DRUG-02 enabled 缺失（07 文档无此字段）按启用，仅明确 false 拒绝开方。
            if (!drug.isEnabled()) {
                throw new DomainExceptions.StateConflictException("药品已停用");
            }
            if (drug.drugName() == null || drug.drugName().isBlank()) {
                throw new DomainExceptions.ValidationException("药品名称缺失");
            }
            if (drug.drugPrice() == null || drug.drugPrice().signum() < 0) {
                throw new DomainExceptions.ValidationException("药品价格异常");
            }
            BigDecimal unitPrice = drug.drugPrice().setScale(2, RoundingMode.HALF_UP);
            BigDecimal amount = unitPrice.multiply(item.drugNumber()).setScale(2, RoundingMode.HALF_UP);
            total = total.add(amount);
            priced.add(new PricedItem(
                    item.drugId(),
                    drug.drugName().trim(),
                    drug.substituteGroup(),
                    item.drugUsage(),
                    item.drugNumber(),
                    unitPrice,
                    amount
            ));
            stockItems.add(new LiDrugPort.StockCheckItem(item.drugId(), item.drugNumber()));
            interactionItems.add(new LiDrugPort.InteractionCheckItem(item.drugId(), drug.drugName().trim()));
        }
        LiDrugPort.StockCheckResult stock;
        try {
            stock = liDrugPort.checkStock(stockItems);
        } catch (InpatientException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            throw new DomainExceptions.ExternalServiceException("库存预检失败", ex);
        }
        if (stock == null) {
            throw new DomainExceptions.ExternalServiceException("库存预检返回为空");
        }
        if (!stock.enough()) {
            throw new DomainExceptions.StateConflictException("药品库存不足，不能开立处方");
        }
        LiDrugPort.InteractionCheckResult interactions;
        try {
            interactions = liDrugPort.checkInteractions(interactionItems);
        } catch (InpatientException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            throw new DomainExceptions.ExternalServiceException("相互作用检查失败", ex);
        }
        if (interactions == null) {
            throw new DomainExceptions.ExternalServiceException("相互作用检查返回为空");
        }
        // blocked 缺失已按 HIGH 等阻断级警告推导；unchecked 缺失默认 true 透传标记。
        if (interactions.isBlocked()) {
            throw new DomainExceptions.StateConflictException("存在禁忌药物相互作用，禁止开方");
        }
        return new PricedResult(
                List.copyOf(priced),
                total,
                interactions.isUnchecked(),
                interactions.warnings()
        );
    }

    private void checkAllergySafety(String patientId, String registrationId, List<PricedItem> pricedItems) {
        PatientPort.AllergyProfile profile;
        try {
            profile = patientPort.getAllergies(
                    patientId,
                    new PatientPort.PatientAccessContext(
                            PatientPort.PatientAccessContext.PURPOSE_OUTPATIENT,
                            null,
                            null,
                            registrationId
                    )
            );
        } catch (DomainExceptions.ExternalServiceException ex) {
            throw ex;
        } catch (DomainExceptions.AccessDeniedForResourceException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            throw new DomainExceptions.ExternalServiceException("患者过敏史查询失败", ex);
        }
        // D-06 条目事实优先：状态非 HAS_ALLERGY 但有确诊条目也拦截；
        // 状态异常/未知/仅待核条目按 UNKNOWN 拦截，绝不因状态码异常放行。
        AllergyStatusText.Conclusion conclusion = AllergyStatusText.conclude(
                profile == null ? null : profile.allergyStatus(),
                profile == null || profile.items() == null ? List.of() : profile.items().stream()
                        .filter(java.util.Objects::nonNull)
                        .map(item -> new AllergyStatusText.Item(item.allergenName(), item.status()))
                        .toList());
        if (conclusion.state() == AllergyStatusText.ConclusionState.UNKNOWN_PENDING) {
            throw new DomainExceptions.StateConflictException("患者过敏史未知，禁止开立处方");
        }
        if (conclusion.state() == AllergyStatusText.ConclusionState.VERIFIED_NO_ALLERGY) {
            return;
        }
        for (PatientPort.AllergyItem allergy : profile.items()) {
            if (allergy == null || allergy.allergenName() == null || allergy.allergenName().isBlank()) {
                continue;
            }
            String itemStatus = allergy.status();
            if (itemStatus == null
                    || (!"CONFIRMED".equalsIgnoreCase(itemStatus) && !"ACTIVE".equalsIgnoreCase(itemStatus))) {
                continue;
            }
            for (PricedItem drug : pricedItems) {
                if (allergenConflicts(allergy.allergenName(), drug)) {
                    throw new DomainExceptions.StateConflictException(
                            "患者过敏史命中禁用药: " + allergy.allergenName());
                }
            }
        }
    }

    private static boolean allergenConflicts(String allergenName, PricedItem drug) {
        String allergen = allergenName.trim().toLowerCase(Locale.ROOT);
        String name = drug.drugName().trim().toLowerCase(Locale.ROOT);
        String group = drug.substituteGroup() == null
                ? ""
                : drug.substituteGroup().trim().toLowerCase(Locale.ROOT);
        if (name.contains(allergen) || allergen.contains(name)) {
            return true;
        }
        boolean penicillinAllergen = allergen.contains("青霉素")
                || allergen.contains("penicillin")
                || allergen.contains("阿莫西林");
        if (penicillinAllergen) {
            if ("beta_lactam".equals(group)
                    || name.contains("阿莫西林")
                    || name.contains("青霉素")
                    || name.contains("氨苄西林")) {
                return true;
            }
        }
        boolean nsaidAllergen = allergen.contains("阿司匹林")
                || allergen.contains("布洛芬")
                || allergen.contains("nsaid");
        return nsaidAllergen && "nsaid".equals(group);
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
        return support.readView(rx.getId(), priced.interactionUnchecked(), priced.warnings());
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
        return idempotencyGuard.execute(actor.userId(), "SH-RX-04", idempotencyKey, body, () -> {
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

    private record ValidatedItem(String drugId, String drugUsage, BigDecimal drugNumber) {
    }

    private record PricedItem(String drugId, String drugName, String substituteGroup, String drugUsage,
            BigDecimal drugNumber, BigDecimal drugPrice, BigDecimal amount) {
    }

    private record PricedResult(List<PricedItem> items, BigDecimal totalAmount,
            boolean interactionUnchecked, List<InteractionWarning> warnings) {
    }

    private record ValidatedCancel(Long version, String reason) {
    }
}
