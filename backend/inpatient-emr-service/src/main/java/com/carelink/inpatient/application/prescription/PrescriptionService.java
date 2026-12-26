package com.carelink.inpatient.application.prescription;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.carelink.inpatient.application.allergy.AllergyStatusText;
import com.carelink.inpatient.application.config.ConfigJson;
import com.carelink.inpatient.application.emr.EmrPdf;
import com.carelink.inpatient.application.emr.EmrTexts;
import com.carelink.inpatient.application.prescription.PrescriptionModels.ArchivePrescriptionEmrView;
import com.carelink.inpatient.application.prescription.PrescriptionModels.CancelPrescriptionRequest;
import com.carelink.inpatient.application.prescription.PrescriptionModels.CreatePrescriptionItem;
import com.carelink.inpatient.application.prescription.PrescriptionModels.CreatePrescriptionRequest;
import com.carelink.inpatient.application.prescription.PrescriptionModels.PharmacyCheckInView;
import com.carelink.inpatient.application.prescription.PrescriptionModels.PharmacyStatusRequest;
import com.carelink.inpatient.application.prescription.PrescriptionModels.PrescriptionItemView;
import com.carelink.inpatient.application.prescription.PrescriptionModels.PrescriptionView;
import com.carelink.inpatient.application.emr.TreatmentPlanSyncService;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.domain.exception.InpatientException;
import com.carelink.inpatient.infrastructure.idempotency.IdempotencyGuard;
import com.carelink.inpatient.infrastructure.integration.port.FilePort;
import com.carelink.inpatient.infrastructure.integration.port.LiDrugPort;
import com.carelink.inpatient.infrastructure.integration.port.LiDrugPort.InteractionWarning;
import com.carelink.inpatient.infrastructure.integration.port.NotificationPort;
import com.carelink.inpatient.infrastructure.integration.port.OutpatientPort;
import com.carelink.inpatient.infrastructure.integration.port.PatientPort;
import com.carelink.inpatient.infrastructure.integration.port.StaffPort;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrArchiveEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrRecordEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrRecordVersionEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.ExamOrderEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.PharmacyCheckInEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.PrescriptionEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.PrescriptionItemEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrArchiveMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrRecordMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrRecordVersionMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.ExamOrderMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.PharmacyCheckInMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.PrescriptionItemMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.PrescriptionMapper;
import com.carelink.inpatient.infrastructure.security.ActorContext;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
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
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 门诊处方/开方后归档/药房签到与李组回写闭环（SH-RX-01~07 + SH-CHK-03~04）。
 * 分段锁按 registrationId 串行化同挂号写操作；外部 RPC 全部在 DB 事务外调用。
 */
@Service
public class PrescriptionService {

    private static final Logger log = LoggerFactory.getLogger(PrescriptionService.class);

    // DOCTOR 为基础临床角色；职级角色保留既有演示兼容，实际门诊资格由 COM-07 outpatientOnly 严格校验。
    private static final RoleCode[] DOCTOR_ROLES = {
            RoleCode.DOCTOR, RoleCode.RESIDENT, RoleCode.ATTENDING, RoleCode.CHIEF
    };
    private static final Set<String> VALID_REGISTRATION_STATUSES = Set.of(
            "RESERVED", "CHECKED_IN", "IN_PROGRESS", "VISITED"
    );
    private static final Set<String> ACTIVE_PRESCRIPTION_STATUSES = Set.of(
            "CONFIRMED", "CHECKED_IN", "CALLED", "REVIEWED", "WAIT_PAY"
    );
    private static final Set<String> PHARMACY_WRITE_STATUSES = Set.of(
            "CHECKED_IN", "CALLED", "REVIEWED", "WAIT_PAY", "DISPENSED", "REJECTED", "RETURNED"
    );
    private static final Set<String> TERMINAL_PRESCRIPTION_STATUSES = Set.of(
            "LEGACY", "CANCELLED", "DISPENSED"
    );
    private static final Set<String> PAY_STATUSES = Set.of(
            "PENDING_PAYMENT", "PAID", "CLOSED", "REFUNDED"
    );
    private static final Set<String> REVIEW_RESULTS = Set.of("PASS", "REJECT");

    private static final String SCOPE_RX_READ = "shen.rx:read";
    private static final String SCOPE_EMR_READ = "inpatient.emr:read";
    private static final String SCOPE_RX_WRITE = "shen.rx:write";
    private static final int LOCK_STRIPES = 64;
    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter DAY_DATE = DateTimeFormatter.ofPattern("yyyyMMdd").withZone(SHANGHAI);
    private static final BigDecimal MAX_DRUG_NUMBER = new BigDecimal("999999");

    private final ReentrantLock[] registrationLocks = new ReentrantLock[LOCK_STRIPES];

    private final PrescriptionMapper prescriptionMapper;
    private final PrescriptionItemMapper prescriptionItemMapper;
    private final PharmacyCheckInMapper checkInMapper;
    private final EmrRecordMapper emrRecordMapper;
    private final EmrRecordVersionMapper emrVersionMapper;
    private final EmrArchiveMapper emrArchiveMapper;
    private final ExamOrderMapper examOrderMapper;
    private final LiDrugPort liDrugPort;
    private final OutpatientPort outpatientPort;
    private final StaffPort staffPort;
    private final PatientPort patientPort;
    private final FilePort filePort;
    private final NotificationPort notificationPort;
    private final IdempotencyGuard idempotencyGuard;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final TransactionTemplate transactionTemplate;
    private final TreatmentPlanSyncService treatmentPlanSync;

    public PrescriptionService(
            PrescriptionMapper prescriptionMapper,
            PrescriptionItemMapper prescriptionItemMapper,
            PharmacyCheckInMapper checkInMapper,
            EmrRecordMapper emrRecordMapper,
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
        this.emrRecordMapper = emrRecordMapper;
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

    private ReentrantLock lockForRegistration(long registrationId) {
        return registrationLocks[(int) Math.floorMod(registrationId, (long) LOCK_STRIPES)];
    }

    // ---------------------------------------------------------------------
    // SH-RX-01 创建处方
    // ---------------------------------------------------------------------

    public PrescriptionView createPrescription(
            String registrationId,
            String idempotencyKey,
            CreatePrescriptionRequest command
    ) {
        AuthenticatedActor actor = ActorContext.requireRole(DOCTOR_ROLES);
        String doctorId = requireCurrentDoctorId(actor);
        String body = idempotentBody("SH-RX-01|" + safeTrim(registrationId), command);
        return idempotencyGuard.execute(actor.userId(), "SH-RX-01", idempotencyKey, body, () -> {
            long regId = parsePositiveId(registrationId, "挂号单编号");
            ValidatedCreate valid = validateCreate(command);
            OutpatientPort.RegistrationSummary summary =
                    outpatientPort.getRegistrationSummary(Long.toString(regId), knownPatientId(regId));
            if (summary == null) {
                throw new DomainExceptions.ResourceNotFoundException("挂号单不存在");
            }
            if (summary.status() == null || !VALID_REGISTRATION_STATUSES.contains(summary.status())) {
                throw new DomainExceptions.StateConflictException("当前挂号状态不可开立处方");
            }
            if (summary.doctorId() == null || !summary.doctorId().trim().equals(doctorId)) {
                throw new DomainExceptions.AccessDeniedForResourceException("挂号单不属于当前医生，不能开立处方");
            }
            long patientId = parsePositiveId(summary.patientId(), "患者编号");
            long departmentId = parsePositiveId(summary.departmentId(), "科室编号");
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
            ReentrantLock lock = lockForRegistration(regId);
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

    private PrescriptionView createInTx(
            long registrationId,
            long patientId,
            long doctorId,
            long departmentId,
            ValidatedCreate valid,
            PricedResult priced
    ) {
        LocalDateTime now = now();
        List<PrescriptionEntity> existing = prescriptionMapper.selectList(
                new LambdaQueryWrapper<PrescriptionEntity>()
                        .eq(PrescriptionEntity::getRegistrationId, registrationId)
                        .last("FOR UPDATE"));
        for (PrescriptionEntity row : existing) {
            if (row.getPharmacyStatus() != null
                    && ACTIVE_PRESCRIPTION_STATUSES.contains(row.getPharmacyStatus())) {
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
        rx.setPrescriptionNo(generatePrescriptionNo());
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
        return readView(rx.getId(), priced.interactionUnchecked(), priced.warnings());
    }

    // ---------------------------------------------------------------------
    // SH-RX-02 / SH-RX-03 查询
    // ---------------------------------------------------------------------

    public PrescriptionView getPrescription(String prescriptionId) {
        AuthenticatedActor actor = ActorContext.requireActor();
        long id = parsePositiveId(prescriptionId, "处方编号");
        PrescriptionEntity rx = prescriptionMapper.selectById(id);
        if (rx == null) {
            throw new DomainExceptions.ResourceNotFoundException("处方不存在");
        }
        authorizePrescriptionRead(actor, rx);
        return readView(rx.getId(), false, List.of());
    }

    /** R035 patientId：本地已有处方/检查单时取其患者编号补传，未知才传空。 */
    private String knownPatientId(long registrationId) {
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

    public List<PrescriptionView> listByRegistration(String registrationId) {
        AuthenticatedActor actor = ActorContext.requireActor();
        long regId = parsePositiveId(registrationId, "挂号单编号");
        OutpatientPort.RegistrationSummary summary =
                outpatientPort.getRegistrationSummary(Long.toString(regId), knownPatientId(regId));
        if (summary == null) {
            throw new DomainExceptions.ResourceNotFoundException("挂号单不存在");
        }
        authorizeRegistrationRead(actor, summary);
        List<PrescriptionEntity> rows = prescriptionMapper.selectList(
                new LambdaQueryWrapper<PrescriptionEntity>()
                        .eq(PrescriptionEntity::getRegistrationId, regId)
                        .orderByDesc(PrescriptionEntity::getCreatedAt)
                        .orderByDesc(PrescriptionEntity::getId));
        List<PrescriptionView> result = new ArrayList<>();
        for (PrescriptionEntity row : rows) {
            result.add(readView(row.getId(), false, List.of()));
        }
        return List.copyOf(result);
    }

    // ---------------------------------------------------------------------
    // SH-RX-04 取消处方
    // ---------------------------------------------------------------------

    public PrescriptionView cancelPrescription(
            String prescriptionId,
            String idempotencyKey,
            CancelPrescriptionRequest command
    ) {
        AuthenticatedActor actor = ActorContext.requireRole(DOCTOR_ROLES);
        String doctorId = requireCurrentDoctorId(actor);
        String body = idempotentBody("SH-RX-04|" + safeTrim(prescriptionId), command);
        return idempotencyGuard.execute(actor.userId(), "SH-RX-04", idempotencyKey, body, () -> {
            long rxId = parsePositiveId(prescriptionId, "处方编号");
            ValidatedCancel valid = validateCancel(command);
            PrescriptionEntity snapshot = prescriptionMapper.selectById(rxId);
            if (snapshot == null) {
                throw new DomainExceptions.ResourceNotFoundException("处方不存在");
            }
            assertPrescriptionDoctor(snapshot, doctorId);
            ReentrantLock lock = lockForRegistration(snapshot.getRegistrationId());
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
        assertPrescriptionDoctor(rx, doctorId);
        if (!"CONFIRMED".equals(rx.getPharmacyStatus())) {
            throw new DomainExceptions.StateConflictException(
                    "仅 CONFIRMED 处方可以取消，当前状态: " + rx.getPharmacyStatus());
        }
        int orderVersion = rx.getVersion() == null ? 0 : rx.getVersion();
        if (valid.version() != null && valid.version() != orderVersion) {
            throw DomainExceptions.ConcurrencyConflictException.versionConflict("处方版本不一致，请刷新后重试");
        }
        LocalDateTime now = now();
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
        return readView(rxId, false, List.of());
    }

    // ---------------------------------------------------------------------
    // SH-RX-05 开方后归档门诊病历
    // ---------------------------------------------------------------------

    public ArchivePrescriptionEmrView archivePrescriptionEmr(String prescriptionId, String idempotencyKey) {
        AuthenticatedActor actor = ActorContext.requireRole(DOCTOR_ROLES);
        String doctorId = requireCurrentDoctorId(actor);
        String body = "SH-RX-05|" + safeTrim(prescriptionId);
        return idempotencyGuard.execute(actor.userId(), "SH-RX-05", idempotencyKey, body, () -> {
            long rxId = parsePositiveId(prescriptionId, "处方编号");
            PrescriptionEntity snapshot = prescriptionMapper.selectById(rxId);
            if (snapshot == null) {
                throw new DomainExceptions.ResourceNotFoundException("处方不存在");
            }
            assertPrescriptionDoctor(snapshot, doctorId);
            ReentrantLock lock = lockForRegistration(snapshot.getRegistrationId());
            lock.lock();
            try {
                return archivePrescriptionEmrLocked(actor, rxId, doctorId);
            } finally {
                lock.unlock();
            }
        });
    }

    private ArchivePrescriptionEmrView archivePrescriptionEmrLocked(
            AuthenticatedActor actor,
            long rxId,
            String doctorId
    ) {
        PrescriptionEntity rx = prescriptionMapper.selectById(rxId);
        if (rx == null) {
            throw new DomainExceptions.ResourceNotFoundException("处方不存在");
        }
        assertPrescriptionDoctor(rx, doctorId);
        String rxStatus = rx.getPharmacyStatus();
        if ("CANCELLED".equals(rxStatus) || "LEGACY".equals(rxStatus)) {
            throw new DomainExceptions.StateConflictException("已取消或已替换的处方不能归档病历");
        }
        EmrRecordEntity record = emrRecordMapper.selectOne(new LambdaQueryWrapper<EmrRecordEntity>()
                .eq(EmrRecordEntity::getRegistrationId, rx.getRegistrationId())
                .eq(EmrRecordEntity::getEmrCategory, "OUTPATIENT")
                .ne(EmrRecordEntity::getStatus, "VOID")
                .orderByDesc(EmrRecordEntity::getUpdatedAt)
                .orderByDesc(EmrRecordEntity::getId)
                .last("LIMIT 1"));
        if (record == null) {
            throw new DomainExceptions.ResourceNotFoundException("挂号下不存在可归档的门诊病历");
        }
        if (!"SIGNED".equals(record.getStatus()) && !"ARCHIVED".equals(record.getStatus())) {
            throw new DomainExceptions.StateConflictException("门诊病历未签名，不能归档");
        }
        Long versionId = record.getCurrentVersionId();
        if (versionId == null) {
            throw new DomainExceptions.StateConflictException("门诊病历缺少当前版本");
        }
        EmrRecordVersionEntity version = emrVersionMapper.selectById(versionId);
        if (version == null || !Objects.equals(version.getRecordId(), record.getId())) {
            throw new DomainExceptions.ResourceNotFoundException("病历版本不存在");
        }
        EmrArchiveEntity existingActive = emrArchiveMapper.selectOne(new LambdaQueryWrapper<EmrArchiveEntity>()
                .eq(EmrArchiveEntity::getRecordId, record.getId())
                .eq(EmrArchiveEntity::getVersionId, versionId)
                .eq(EmrArchiveEntity::getStatus, "ACTIVE")
                .orderByDesc(EmrArchiveEntity::getId)
                .last("LIMIT 1"));
        if (existingActive != null) {
            return archiveView(rx, record, existingActive);
        }
        long doctorKey = Long.parseLong(doctorId);
        EmrArchiveEntity pending = transactionTemplate.execute(status ->
                ensurePendingArchive(actor, rx, record, version, doctorKey));
        if (pending == null) {
            throw new IllegalStateException("归档准备事务返回为空");
        }
        FilePort.FileMeta uploaded = uploadArchive(record, version, pending);
        long fileId = numericFileId(uploaded);
        return transactionTemplate.execute(status ->
                activateArchive(actor, rx, record.getId(), versionId, pending.getId(), doctorKey, fileId));
    }

    private EmrArchiveEntity ensurePendingArchive(
            AuthenticatedActor actor,
            PrescriptionEntity rx,
            EmrRecordEntity record,
            EmrRecordVersionEntity version,
            long doctorId
    ) {
        EmrRecordEntity locked = lockRecord(record.getId());
        if (!Objects.equals(locked.getCurrentVersionId(), version.getId())) {
            throw new DomainExceptions.StateConflictException("门诊病历当前版本已变化，请刷新后重试");
        }
        if (!"SIGNED".equals(locked.getStatus()) && !"ARCHIVED".equals(locked.getStatus())) {
            throw new DomainExceptions.StateConflictException("门诊病历未签名，不能归档");
        }
        List<EmrArchiveEntity> pendingRows = emrArchiveMapper.selectList(new LambdaQueryWrapper<EmrArchiveEntity>()
                .eq(EmrArchiveEntity::getRecordId, record.getId())
                .eq(EmrArchiveEntity::getVersionId, version.getId())
                .eq(EmrArchiveEntity::getStatus, "PENDING_UPLOAD")
                .orderByDesc(EmrArchiveEntity::getId)
                .last("LIMIT 1"));
        if (!pendingRows.isEmpty()) {
            return pendingRows.get(0);
        }
        LocalDateTime now = now();
        Long actorId = tryLong(actor.userId());
        EmrArchiveEntity row = new EmrArchiveEntity();
        row.setArchiveNo("AR" + IdWorker.getIdStr());
        row.setRecordId(record.getId());
        row.setVersionId(version.getId());
        row.setArchiveType("PDF");
        row.setContentHash(contentHashOf(version));
        row.setArchiveScope("SINGLE");
        row.setStatus("PENDING_UPLOAD");
        row.setArchivedBy(doctorId);
        row.setArchivedAt(now);
        row.setQcRevisionNotice(0);
        row.setCreatedBy(actorId);
        row.setUpdatedBy(actorId);
        row.setVersion(0);
        emrArchiveMapper.insert(row);
        return row;
    }

    private FilePort.FileMeta uploadArchive(EmrRecordEntity record, EmrRecordVersionEntity version, EmrArchiveEntity archive) {
        List<String> lines = new ArrayList<>();
        lines.add("recordId=" + record.getId());
        lines.add("versionId=" + version.getId());
        lines.add("hash=" + contentHashOf(version));
        lines.add("archiveType=PDF");
        List<EmrTexts.SectionView> sections;
        try {
            sections = EmrTexts.read(objectMapper, version.getContentJson());
        } catch (RuntimeException ex) {
            sections = List.of();
        }
        for (EmrTexts.SectionView section : sections) {
            lines.add("section " + section.code() + " " + section.title());
            lines.add(section.content() == null ? "" : section.content());
        }
        String title = record.getTitle() == null || record.getTitle().isBlank() ? "门诊病历" : record.getTitle();
        byte[] payload = EmrPdf.render(title, lines);
        FilePort.FileUpload upload = new FilePort.FileUpload(
                archive.getArchiveNo() + ".pdf",
                "application/pdf",
                payload,
                FilePort.BIZ_EMR_ARCHIVE,
                Long.toString(archive.getId())
        );
        try {
            return filePort.uploadFile(upload, "EMR_ARCHIVE:" + archive.getId());
        } catch (DomainExceptions.ExternalServiceException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            throw new DomainExceptions.ExternalServiceException("COM-12 文件服务暂不可用", ex);
        }
    }

    private ArchivePrescriptionEmrView activateArchive(
            AuthenticatedActor actor,
            PrescriptionEntity rx,
            long recordId,
            long versionId,
            long archiveId,
            long doctorId,
            long fileId
    ) {
        EmrRecordEntity record = lockRecord(recordId);
        if (!Objects.equals(record.getCurrentVersionId(), versionId)) {
            throw new DomainExceptions.StateConflictException("门诊病历当前版本已变化，不能激活归档");
        }
        if (!"SIGNED".equals(record.getStatus()) && !"ARCHIVED".equals(record.getStatus())) {
            throw new DomainExceptions.StateConflictException("门诊病历状态不可归档");
        }
        EmrArchiveEntity pending = lockArchive(archiveId);
        if (!"PENDING_UPLOAD".equals(pending.getStatus())
                || !Objects.equals(pending.getRecordId(), recordId)
                || !Objects.equals(pending.getVersionId(), versionId)) {
            throw new DomainExceptions.StateConflictException("归档任务状态已变化");
        }
        LocalDateTime now = now();
        Long actorId = tryLong(actor.userId());
        List<EmrArchiveEntity> oldActives = emrArchiveMapper.selectList(new LambdaQueryWrapper<EmrArchiveEntity>()
                .eq(EmrArchiveEntity::getRecordId, recordId)
                .eq(EmrArchiveEntity::getStatus, "ACTIVE")
                .ne(EmrArchiveEntity::getId, archiveId));
        for (EmrArchiveEntity old : oldActives) {
            emrArchiveMapper.update(null, new LambdaUpdateWrapper<EmrArchiveEntity>()
                    .eq(EmrArchiveEntity::getId, old.getId())
                    .set(EmrArchiveEntity::getStatus, "SUPERSEDED")
                    .set(EmrArchiveEntity::getSupersededByArchiveId, archiveId)
                    .set(EmrArchiveEntity::getUpdatedBy, actorId)
                    .set(EmrArchiveEntity::getUpdatedAt, now));
        }
        int archiveUpdated = emrArchiveMapper.update(null, new LambdaUpdateWrapper<EmrArchiveEntity>()
                .eq(EmrArchiveEntity::getId, archiveId)
                .eq(EmrArchiveEntity::getStatus, "PENDING_UPLOAD")
                .set(EmrArchiveEntity::getStatus, "ACTIVE")
                .set(EmrArchiveEntity::getFileId, fileId)
                .set(EmrArchiveEntity::getArchivedBy, doctorId)
                .set(EmrArchiveEntity::getArchivedAt, now)
                .set(EmrArchiveEntity::getUpdatedBy, actorId)
                .set(EmrArchiveEntity::getUpdatedAt, now));
        if (archiveUpdated != 1) {
            throw new DomainExceptions.StateConflictException("归档任务状态已变化");
        }
        int recordVersion = record.getVersion() == null ? 0 : record.getVersion();
        int recordUpdated = emrRecordMapper.update(null, new LambdaUpdateWrapper<EmrRecordEntity>()
                .eq(EmrRecordEntity::getId, recordId)
                .eq(EmrRecordEntity::getVersion, recordVersion)
                .set(EmrRecordEntity::getStatus, "ARCHIVED")
                .set(EmrRecordEntity::getArchivedAt, now)
                .set(EmrRecordEntity::getUpdatedAt, now)
                .set(EmrRecordEntity::getVersion, recordVersion + 1));
        if (recordUpdated != 1) {
            throw DomainExceptions.ConcurrencyConflictException.versionConflict("病历状态冲突");
        }
        pending.setStatus("ACTIVE");
        pending.setFileId(fileId);
        pending.setArchivedBy(doctorId);
        pending.setArchivedAt(now);
        return archiveView(rx, record, pending);
    }

    private ArchivePrescriptionEmrView archiveView(
            PrescriptionEntity rx,
            EmrRecordEntity record,
            EmrArchiveEntity archive
    ) {
        return new ArchivePrescriptionEmrView(
                idText(rx.getId()),
                idText(rx.getRegistrationId()),
                idText(record.getId()),
                archive.getVersionId() == null ? idText(record.getCurrentVersionId()) : idText(archive.getVersionId()),
                idText(archive.getId()),
                archive.getArchiveNo(),
                archive.getFileId() == null ? null : Long.toString(archive.getFileId()),
                archive.getStatus(),
                toOffset(archive.getArchivedAt())
        );
    }

    // ---------------------------------------------------------------------
    // SH-CHK-03 / SH-CHK-04 药房签到
    // ---------------------------------------------------------------------

    public PharmacyCheckInView checkInPrescription(String prescriptionNo, String idempotencyKey) {
        AuthenticatedActor actor = ActorContext.requireActor();
        String body = "SH-CHK-03|" + safeTrim(prescriptionNo);
        return idempotencyGuard.execute(actor.userId(), "SH-CHK-03", idempotencyKey, body, () -> {
            String rxNo = requiredPrescriptionNo(prescriptionNo);
            PrescriptionEntity snapshot = findPrescriptionByNo(rxNo);
            if (snapshot == null) {
                throw new DomainExceptions.ResourceNotFoundException("处方不存在");
            }
            authorizePrescriptionCheckIn(actor, snapshot);
            ReentrantLock lock = lockForRegistration(snapshot.getRegistrationId());
            lock.lock();
            try {
                return transactionTemplate.execute(status -> checkInInTx(rxNo));
            } finally {
                lock.unlock();
            }
        });
    }

    private PharmacyCheckInView checkInInTx(String rxNo) {
        PrescriptionEntity rx = prescriptionMapper.selectByPrescriptionNoForUpdate(rxNo);
        if (rx == null) {
            throw new DomainExceptions.ResourceNotFoundException("处方不存在");
        }
        if (!"CONFIRMED".equals(rx.getPharmacyStatus())) {
            throw new DomainExceptions.StateConflictException(
                    "仅 CONFIRMED 处方可以签到，当前状态: " + rx.getPharmacyStatus());
        }
        LocalDateTime now = now();
        PharmacyCheckInEntity checkIn = new PharmacyCheckInEntity();
        checkIn.setRegistrationId(rx.getRegistrationId());
        checkIn.setPrescriptionId(rx.getId());
        checkIn.setPrescriptionNo(rx.getPrescriptionNo());
        checkIn.setPatientId(rx.getPatientId());
        checkIn.setCheckInStatus("CHECKED_IN");
        checkIn.setCheckedInAt(now);
        try {
            checkInMapper.insert(checkIn);
        } catch (DuplicateKeyException ex) {
            throw new DomainExceptions.StateConflictException("处方已签到");
        }
        int rxVersion = rx.getVersion() == null ? 0 : rx.getVersion();
        int updated = prescriptionMapper.update(null, new LambdaUpdateWrapper<PrescriptionEntity>()
                .eq(PrescriptionEntity::getId, rx.getId())
                .eq(PrescriptionEntity::getVersion, rxVersion)
                .set(PrescriptionEntity::getPharmacyStatus, "CHECKED_IN")
                .set(PrescriptionEntity::getCheckInTime, now)
                .set(PrescriptionEntity::getArriveTime, now)
                .set(PrescriptionEntity::getVersion, rxVersion + 1)
                .set(PrescriptionEntity::getUpdatedAt, now));
        if (updated != 1) {
            throw DomainExceptions.ConcurrencyConflictException.versionConflict("处方已被并发修改");
        }
        return new PharmacyCheckInView(
                idText(rx.getId()),
                rx.getPrescriptionNo(),
                idText(rx.getRegistrationId()),
                idText(rx.getPatientId()),
                "CHECKED_IN",
                toOffset(now),
                "CHECKED_IN"
        );
    }

    public PharmacyCheckInView internalGetCheckIn(String prescriptionNo) {
        AuthenticatedActor actor = ActorContext.requireStaff();
        requireInternalScope(actor, Set.of(SCOPE_RX_READ, SCOPE_EMR_READ));
        String rxNo = requiredPrescriptionNo(prescriptionNo);
        PrescriptionEntity rx = findPrescriptionByNo(rxNo);
        if (rx == null) {
            throw new DomainExceptions.ResourceNotFoundException("处方不存在");
        }
        PharmacyCheckInEntity checkIn = checkInMapper.selectOne(new LambdaQueryWrapper<PharmacyCheckInEntity>()
                .eq(PharmacyCheckInEntity::getPrescriptionNo, rxNo)
                .last("LIMIT 1"));
        if (checkIn == null) {
            return new PharmacyCheckInView(
                    idText(rx.getId()),
                    rx.getPrescriptionNo(),
                    idText(rx.getRegistrationId()),
                    idText(rx.getPatientId()),
                    "NOT_CHECKED_IN",
                    null,
                    rx.getPharmacyStatus()
            );
        }
        return new PharmacyCheckInView(
                idText(rx.getId()),
                rx.getPrescriptionNo(),
                idText(rx.getRegistrationId()),
                idText(rx.getPatientId()),
                checkIn.getCheckInStatus(),
                toOffset(checkIn.getCheckedInAt()),
                rx.getPharmacyStatus()
        );
    }

    // ---------------------------------------------------------------------
    // SH-RX-06 / SH-RX-07 对李组内部接口
    // ---------------------------------------------------------------------

    public PrescriptionView internalGetPrescription(String prescriptionNo) {
        AuthenticatedActor actor = ActorContext.requireStaff();
        requireInternalScope(actor, Set.of(SCOPE_RX_READ, SCOPE_EMR_READ));
        String rxNo = requiredPrescriptionNo(prescriptionNo);
        PrescriptionEntity rx = findPrescriptionByNo(rxNo);
        if (rx == null) {
            throw new DomainExceptions.ResourceNotFoundException("处方不存在");
        }
        return readView(rx.getId(), false, List.of());
    }

    public PrescriptionView updatePharmacyStatus(
            String prescriptionNo,
            String idempotencyKey,
            PharmacyStatusRequest command
    ) {
        AuthenticatedActor actor = ActorContext.requireStaff();
        requireInternalScope(actor, Set.of(SCOPE_RX_WRITE));
        String body = idempotentBody("SH-RX-07|" + safeTrim(prescriptionNo), command);
        return idempotencyGuard.execute(actor.userId(), "SH-RX-07", idempotencyKey, body, () -> {
            ValidatedPharmacyStatus valid = validatePharmacyStatus(command);
            String rxNo = requiredPrescriptionNo(prescriptionNo);
            PrescriptionEntity snapshot = findPrescriptionByNo(rxNo);
            if (snapshot == null) {
                throw new DomainExceptions.ResourceNotFoundException("处方不存在");
            }
            ReentrantLock lock = lockForRegistration(snapshot.getRegistrationId());
            lock.lock();
            try {
                PharmacyUpdateOutcome outcome = transactionTemplate.execute(status ->
                        applyPharmacyStatusInTx(rxNo, valid));
                if (outcome == null) {
                    throw new IllegalStateException("药房状态回写事务返回为空");
                }
                if ("REJECTED".equals(valid.pharmacyStatus()) || "RETURNED".equals(valid.pharmacyStatus())) {
                    notifyReturnOutcome(outcome, valid.returnReason());
                    // 病历草稿处理计划留痕：原处方被驳回/缺药，待医生按原方重开后以新方为准。
                    treatmentPlanSync.appendToDraft(snapshot.getRegistrationId(),
                            "处方 " + rxNo + ("REJECTED".equals(valid.pharmacyStatus()) ? " 已被药房驳回" : " 缺药退回")
                                    + (valid.returnReason() == null || valid.returnReason().isBlank()
                                            ? "" : "（" + valid.returnReason().trim() + "）")
                                    + "，待重开。",
                            Long.parseLong(actor.userId()));
                }
                return readView(outcome.prescriptionId(), false, List.of());
            } finally {
                lock.unlock();
            }
        });
    }

    private PharmacyUpdateOutcome applyPharmacyStatusInTx(String rxNo, ValidatedPharmacyStatus valid) {
        PrescriptionEntity rx = prescriptionMapper.selectByPrescriptionNoForUpdate(rxNo);
        if (rx == null) {
            throw new DomainExceptions.ResourceNotFoundException("处方不存在");
        }
        String current = rx.getPharmacyStatus();
        String target = valid.pharmacyStatus();
        if (current == null || TERMINAL_PRESCRIPTION_STATUSES.contains(current)) {
            throw new DomainExceptions.StateConflictException("处方已处于终态，禁止继续推进");
        }
        if (!allowedPharmacyTransition(current, target)) {
            throw new DomainExceptions.StateConflictException(
                    "非法处方状态转换: " + current + " -> " + target);
        }
        String effectivePayStatus = valid.payStatus() != null ? valid.payStatus() : rx.getPayStatus();
        if ("DISPENSED".equals(target) && !"PAID".equals(effectivePayStatus)) {
            throw new DomainExceptions.StateConflictException("处方未缴费，不得发药");
        }
        LocalDateTime now = now();
        if ("CHECKED_IN".equals(target)) {
            LocalDateTime checkInTime = valid.checkInTime() != null ? valid.checkInTime() : now;
            ensureCheckInRow(rx, checkInTime);
        }
        LambdaUpdateWrapper<PrescriptionEntity> update = new LambdaUpdateWrapper<PrescriptionEntity>()
                .eq(PrescriptionEntity::getId, rx.getId())
                .eq(PrescriptionEntity::getVersion, rx.getVersion() == null ? 0 : rx.getVersion())
                .set(PrescriptionEntity::getPharmacyStatus, target)
                .set(PrescriptionEntity::getVersion, (rx.getVersion() == null ? 0 : rx.getVersion()) + 1)
                .set(PrescriptionEntity::getUpdatedAt, now);
        if (valid.payOrderNo() != null) {
            update.set(PrescriptionEntity::getPayOrderNo, valid.payOrderNo());
        }
        if (valid.payStatus() != null) {
            update.set(PrescriptionEntity::getPayStatus, valid.payStatus());
        }
        if (valid.payerUserId() != null) {
            update.set(PrescriptionEntity::getPayerUserId, valid.payerUserId());
        }
        if (valid.refundNo() != null) {
            update.set(PrescriptionEntity::getRefundNo, valid.refundNo());
        }
        if (valid.shortages() != null) {
            update.set(PrescriptionEntity::getShortages, serializeJson(valid.shortages()));
        }
        if ("CHECKED_IN".equals(target)) {
            LocalDateTime checkInTime = valid.checkInTime() != null ? valid.checkInTime() : now;
            update.set(PrescriptionEntity::getCheckInTime, checkInTime)
                    .set(PrescriptionEntity::getArriveTime, checkInTime);
        } else if (valid.checkInTime() != null) {
            update.set(PrescriptionEntity::getCheckInTime, valid.checkInTime());
        }
        if (valid.callTime() != null) {
            update.set(PrescriptionEntity::getCallTime, valid.callTime());
        } else if ("CALLED".equals(target)) {
            update.set(PrescriptionEntity::getCallTime, now);
        }
        if (valid.reviewResult() != null) {
            update.set(PrescriptionEntity::getReviewResult, valid.reviewResult());
        }
        if (valid.reviewRemark() != null) {
            update.set(PrescriptionEntity::getReviewRemark, valid.reviewRemark());
        }
        if (valid.returnReason() != null) {
            update.set(PrescriptionEntity::getReturnReason, valid.returnReason());
        }
        if (valid.pharmacistId() != null) {
            update.set(PrescriptionEntity::getPharmacistId, valid.pharmacistId());
        }
        if ("DISPENSED".equals(target)) {
            update.set(PrescriptionEntity::getDispensedAt,
                    valid.dispensedAt() != null ? valid.dispensedAt() : now);
        } else if (valid.dispensedAt() != null) {
            update.set(PrescriptionEntity::getDispensedAt, valid.dispensedAt());
        }
        int updated = prescriptionMapper.update(null, update);
        if (updated != 1) {
            throw DomainExceptions.ConcurrencyConflictException.versionConflict("处方已被并发修改");
        }
        return new PharmacyUpdateOutcome(
                rx.getId(),
                rx.getDoctorId(),
                rx.getPrescriptionNo(),
                target
        );
    }

    private void ensureCheckInRow(PrescriptionEntity rx, LocalDateTime checkedInAt) {
        PharmacyCheckInEntity existing = checkInMapper.selectOne(new LambdaQueryWrapper<PharmacyCheckInEntity>()
                .eq(PharmacyCheckInEntity::getPrescriptionNo, rx.getPrescriptionNo())
                .last("LIMIT 1"));
        if (existing != null) {
            return;
        }
        PharmacyCheckInEntity row = new PharmacyCheckInEntity();
        row.setRegistrationId(rx.getRegistrationId());
        row.setPrescriptionId(rx.getId());
        row.setPrescriptionNo(rx.getPrescriptionNo());
        row.setPatientId(rx.getPatientId());
        row.setCheckInStatus("CHECKED_IN");
        row.setCheckedInAt(checkedInAt);
        try {
            checkInMapper.insert(row);
        } catch (DuplicateKeyException ignored) {
            // 并发下已有签到记录，保持幂等。
        }
    }

    private void notifyReturnOutcome(PharmacyUpdateOutcome outcome, String returnReason) {
        try {
            StaffPort.DoctorBrief doctor = staffPort.getDoctor(idText(outcome.doctorId()), null);
            if (doctor == null || doctor.userId() == null || doctor.userId().isBlank()) {
                log.warn("处方打回通知跳过：原医生缺少 userId prescriptionId={}", outcome.prescriptionId());
                return;
            }
            String template = "REJECTED".equals(outcome.targetStatus())
                    ? NotificationPort.TEMPLATE_RX_REJECTED
                    : NotificationPort.TEMPLATE_RX_RETURNED;
            Map<String, String> params = new LinkedHashMap<>();
            params.put("eventType", template);
            params.put("prescriptionNo", outcome.prescriptionNo());
            params.put("pharmacyStatus", outcome.targetStatus());
            params.put("returnReason", returnReason == null ? "" : returnReason);
            notificationPort.sendBatch(
                    List.of(doctor.userId()),
                    template,
                    params,
                    NotificationPort.BIZ_TYPE_PRESCRIPTION,
                    Long.toString(outcome.prescriptionId())
            );
        } catch (RuntimeException ex) {
            log.warn("处方打回通知原医生失败，不阻断主流程 prescriptionId={} status={}",
                    outcome.prescriptionId(), outcome.targetStatus(), ex);
        }
    }

    private static boolean allowedPharmacyTransition(String current, String target) {
        if (current == null || target == null) {
            return false;
        }
        return switch (current) {
            case "CONFIRMED" -> "CHECKED_IN".equals(target);
            case "CHECKED_IN" -> "CALLED".equals(target)
                    || "REJECTED".equals(target) || "RETURNED".equals(target);
            case "CALLED" -> "REVIEWED".equals(target)
                    || "REJECTED".equals(target) || "RETURNED".equals(target);
            case "REVIEWED" -> "WAIT_PAY".equals(target)
                    || "REJECTED".equals(target) || "RETURNED".equals(target);
            case "WAIT_PAY" -> "DISPENSED".equals(target)
                    || "RETURNED".equals(target) || "REJECTED".equals(target);
            default -> false;
        };
    }

    // ---------------------------------------------------------------------
    // 校验与权限
    // ---------------------------------------------------------------------

    private ValidatedCreate validateCreate(CreatePrescriptionRequest command) {
        if (command == null) {
            throw new DomainExceptions.ValidationException("处方请求不能为空");
        }
        String diagnosis = optionalTrim(command.diagnosis());
        if (diagnosis != null && diagnosis.length() > 1000) {
            throw new DomainExceptions.ValidationException("诊断不能超过 1000 字");
        }
        Long examOrderId = null;
        if (command.examOrderId() != null && !command.examOrderId().isBlank()) {
            examOrderId = parsePositiveId(command.examOrderId(), "检查申请编号");
        }
        String previousPrescriptionNo = optionalTrim(command.previousPrescriptionNo());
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
            long drugId = parsePositiveId(raw.drugId(), "药品编号");
            String drugUsage = required(raw.drugUsage(), "用法用量");
            if (drugUsage.length() > 255) {
                throw new DomainExceptions.ValidationException("用法用量不能超过 255 字");
            }
            if (raw.drugNumber() == null || raw.drugNumber().signum() <= 0) {
                throw new DomainExceptions.ValidationException("药品数量必须大于 0");
            }
            if (raw.drugNumber().scale() > 3) {
                throw new DomainExceptions.ValidationException("药品数量最多三位小数");
            }
            if (raw.drugNumber().compareTo(MAX_DRUG_NUMBER) > 0) {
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
        String reason = optionalTrim(command.reason());
        if (reason != null && reason.length() > 500) {
            throw new DomainExceptions.ValidationException("取消原因不能超过 500 字");
        }
        return new ValidatedCancel(command.version(), reason);
    }

    private ValidatedPharmacyStatus validatePharmacyStatus(PharmacyStatusRequest command) {
        if (command == null) {
            throw new DomainExceptions.ValidationException("药房状态回写请求不能为空");
        }
        String target = required(command.pharmacyStatus(), "pharmacyStatus");
        if (!PHARMACY_WRITE_STATUSES.contains(target)) {
            throw new DomainExceptions.ValidationException("非法回写状态");
        }
        String returnReason = optionalTrim(command.returnReason());
        if (("REJECTED".equals(target) || "RETURNED".equals(target))
                && (returnReason == null || returnReason.isBlank())) {
            throw new DomainExceptions.ValidationException("REJECTED/RETURNED 必须提供 returnReason");
        }
        if (returnReason != null && returnReason.length() > 500) {
            throw new DomainExceptions.ValidationException("returnReason 不能超过 500 字");
        }
        String reviewResult = optionalTrim(command.reviewResult());
        if (reviewResult != null && !REVIEW_RESULTS.contains(reviewResult)) {
            throw new DomainExceptions.ValidationException("reviewResult 仅允许 PASS 或 REJECT");
        }
        String reviewRemark = optionalTrim(command.reviewRemark());
        if (reviewRemark != null && reviewRemark.length() > 500) {
            throw new DomainExceptions.ValidationException("reviewRemark 不能超过 500 字");
        }
        String payStatus = optionalTrim(command.payStatus());
        if (payStatus != null && !PAY_STATUSES.contains(payStatus)) {
            throw new DomainExceptions.ValidationException("payStatus 不在允许范围内");
        }
        String payOrderNo = optionalTrim(command.payOrderNo());
        if (payOrderNo != null && payOrderNo.length() > 32) {
            throw new DomainExceptions.ValidationException("payOrderNo 不能超过 32 位");
        }
        String refundNo = optionalTrim(command.refundNo());
        if (refundNo != null && refundNo.length() > 32) {
            throw new DomainExceptions.ValidationException("refundNo 不能超过 32 位");
        }
        Long payerUserId = optionalPositiveLong(command.payerUserId(), "payerUserId");
        Long pharmacistId = optionalPositiveLong(command.pharmacistId(), "pharmacistId");
        JsonNode shortages = command.shortages();
        if (shortages != null && (shortages.isNull() || shortages.isMissingNode())) {
            shortages = null;
        }
        if (shortages != null && !shortages.isArray()) {
            throw new DomainExceptions.ValidationException("shortages 必须为 JSON 数组");
        }
        LocalDateTime checkInTime = parseOptionalTime(command.checkInTime(), "checkInTime");
        LocalDateTime callTime = parseOptionalTime(command.callTime(), "callTime");
        LocalDateTime dispensedAt = parseOptionalTime(command.dispensedAt(), "dispensedAt");
        return new ValidatedPharmacyStatus(
                target,
                payOrderNo,
                payStatus,
                payerUserId,
                refundNo,
                shortages,
                checkInTime,
                callTime,
                reviewResult,
                reviewRemark,
                returnReason,
                pharmacistId,
                dispensedAt
        );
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

    private void assertPrescriptionDoctor(PrescriptionEntity rx, String doctorId) {
        if (rx.getDoctorId() == null || !Long.toString(rx.getDoctorId()).equals(doctorId)) {
            throw new DomainExceptions.AccessDeniedForResourceException("仅原开单医生可以操作该处方");
        }
    }

    private void authorizePrescriptionRead(AuthenticatedActor actor, PrescriptionEntity rx) {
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

    private void authorizeRegistrationRead(AuthenticatedActor actor, OutpatientPort.RegistrationSummary summary) {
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
        long departmentId = parsePositiveId(summary.departmentId(), "科室编号");
        assertClinicalDepartmentAccess(actor, departmentId);
    }

    private void authorizePrescriptionCheckIn(AuthenticatedActor actor, PrescriptionEntity rx) {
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
        assertClinicalDepartmentAccess(actor, rx.getDepartmentId());
    }

    private void assertClinicalDepartmentAccess(AuthenticatedActor actor, Long departmentId) {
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

    private void assertDoctorInDepartment(String doctorId, Long departmentId) {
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

    private void assertNurseInDepartment(String userId, Long departmentId) {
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
            throw new DomainExceptions.AccessDeniedForResourceException("只能访问本人的处方");
        }
    }

    private static void requireInternalScope(AuthenticatedActor actor, Set<String> allowedScopes) {
        for (String scope : allowedScopes) {
            if (actor.hasScope(scope)) {
                return;
            }
        }
        throw new DomainExceptions.AccessDeniedForResourceException("缺少内部服务 scope");
    }

    private static boolean isDoctor(AuthenticatedActor actor) {
        return actor.roles().stream().anyMatch(RoleCode::isClinicalDoctor);
    }

    // ---------------------------------------------------------------------
    // 视图与基础工具
    // ---------------------------------------------------------------------

    private PrescriptionView readView(long prescriptionId, boolean interactionUnchecked, List<InteractionWarning> warnings) {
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
                items
        );
    }

    private PrescriptionItemView toItemView(PrescriptionItemEntity row) {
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

    private PrescriptionEntity findPrescriptionByNo(String prescriptionNo) {
        return prescriptionMapper.selectOne(new LambdaQueryWrapper<PrescriptionEntity>()
                .eq(PrescriptionEntity::getPrescriptionNo, prescriptionNo)
                .last("LIMIT 1"));
    }

    private EmrRecordEntity lockRecord(long recordId) {
        List<EmrRecordEntity> rows = emrRecordMapper.selectList(new LambdaQueryWrapper<EmrRecordEntity>()
                .eq(EmrRecordEntity::getId, recordId)
                .last("FOR UPDATE"));
        if (rows.isEmpty()) {
            throw new DomainExceptions.ResourceNotFoundException("病历不存在");
        }
        return rows.get(0);
    }

    private EmrArchiveEntity lockArchive(long archiveId) {
        List<EmrArchiveEntity> rows = emrArchiveMapper.selectList(new LambdaQueryWrapper<EmrArchiveEntity>()
                .eq(EmrArchiveEntity::getId, archiveId)
                .last("FOR UPDATE"));
        if (rows.isEmpty()) {
            throw new DomainExceptions.ResourceNotFoundException("归档记录不存在");
        }
        return rows.get(0);
    }

    private String contentHashOf(EmrRecordVersionEntity version) {
        String hash = version.getContentHash();
        if (hash != null && !hash.isBlank()) {
            return hash;
        }
        String raw = version.getContentJson();
        if (raw == null || raw.isBlank()) {
            raw = version.getPlainText() == null ? "" : version.getPlainText();
        }
        return EmrTexts.sha256(raw);
    }

    private static long numericFileId(FilePort.FileMeta meta) {
        if (meta == null || meta.fileId() == null || meta.fileId().isBlank()
                || !meta.fileId().chars().allMatch(Character::isDigit)) {
            throw new DomainExceptions.ExternalServiceException("COM-12 未返回数字文件编号");
        }
        try {
            return Long.parseLong(meta.fileId());
        } catch (NumberFormatException ex) {
            throw new DomainExceptions.ExternalServiceException("COM-12 未返回数字文件编号");
        }
    }

    private String generatePrescriptionNo() {
        return "CF" + DAY_DATE.format(clock.instant()) + IdWorker.getIdStr();
    }

    private String serializeJson(JsonNode node) {
        try {
            return objectMapper.writeValueAsString(node);
        } catch (JsonProcessingException ex) {
            throw new DomainExceptions.ValidationException("shortages JSON 序列化失败");
        }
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

    private static String safeTrim(String raw) {
        return raw == null ? "" : raw.trim();
    }

    private static String requiredPrescriptionNo(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new DomainExceptions.ValidationException("处方号不能为空");
        }
        String value = raw.trim();
        if (value.length() > 32) {
            throw new DomainExceptions.ValidationException("处方号不能超过 32 位");
        }
        return value;
    }

    private static long parsePositiveId(String raw, String label) {
        String text = required(raw, label);
        try {
            long value = Long.parseLong(text);
            if (value <= 0) {
                throw new NumberFormatException("non-positive");
            }
            return value;
        } catch (NumberFormatException ex) {
            throw new DomainExceptions.ValidationException(label + "必须为正整数");
        }
    }

    private static Long optionalPositiveLong(String raw, String label) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return parsePositiveId(raw, label);
    }

    private static LocalDateTime parseOptionalTime(String raw, String label) {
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
                throw new DomainExceptions.ValidationException(label + " 必须为 ISO 8601 时间");
            }
        }
    }

    private static Long tryLong(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException ex) {
            return null;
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

    // ---------------------------------------------------------------------
    // 内部记录
    // ---------------------------------------------------------------------

    private record ValidatedCreate(
            String diagnosis,
            Long examOrderId,
            String previousPrescriptionNo,
            List<ValidatedItem> items
    ) {
    }

    private record ValidatedItem(String drugId, String drugUsage, BigDecimal drugNumber) {
    }

    private record PricedItem(
            String drugId,
            String drugName,
            String substituteGroup,
            String drugUsage,
            BigDecimal drugNumber,
            BigDecimal drugPrice,
            BigDecimal amount
    ) {
    }

    private record PricedResult(
            List<PricedItem> items,
            BigDecimal totalAmount,
            boolean interactionUnchecked,
            List<InteractionWarning> warnings
    ) {
    }

    private record ValidatedCancel(Long version, String reason) {
    }

    private record ValidatedPharmacyStatus(
            String pharmacyStatus,
            String payOrderNo,
            String payStatus,
            Long payerUserId,
            String refundNo,
            JsonNode shortages,
            LocalDateTime checkInTime,
            LocalDateTime callTime,
            String reviewResult,
            String reviewRemark,
            String returnReason,
            Long pharmacistId,
            LocalDateTime dispensedAt
    ) {
    }

    private record PharmacyUpdateOutcome(
            long prescriptionId,
            Long doctorId,
            String prescriptionNo,
            String targetStatus
    ) {
    }
}
