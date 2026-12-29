package com.carelink.inpatient.application.ai;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.carelink.inpatient.application.ai.AiModels.GenerateEmrRequest;
import com.carelink.inpatient.application.ai.AiModels.GenerationTask;
import com.carelink.inpatient.application.ai.RagRanking.GuidelineHit;
import com.carelink.inpatient.application.ai.RagRanking.HistoryHit;
import com.carelink.inpatient.application.ai.RagRanking.Retrieval;
import com.carelink.inpatient.application.allergy.AllergyStatusText;
import com.carelink.inpatient.application.common.PersistenceFailures;
import com.carelink.inpatient.application.consultation.ConsultationAccess;
import com.carelink.inpatient.application.consultation.ConsultationRules;
import com.carelink.inpatient.application.emr.ClinicalAccess;
import com.carelink.inpatient.application.common.ClinicalIds;
import com.carelink.inpatient.application.emr.EmrRedactor;
import com.carelink.inpatient.application.emr.EmrTexts;
import com.carelink.inpatient.application.emr.EmrTexts.SectionView;
import com.carelink.inpatient.application.emr.EmrTexts.StoredView;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.idempotency.IdempotencyGuard;
import com.carelink.inpatient.application.port.AiPort;
import com.carelink.inpatient.application.port.AiPort.AiStructuredRequest;
import com.carelink.inpatient.application.port.AiPort.AiStructuredResponse;
import com.carelink.inpatient.application.port.AiPort.InpatientAiScene;
import com.carelink.inpatient.application.port.DiagnosticPort;
import com.carelink.inpatient.application.port.PatientPort;
import com.carelink.inpatient.application.port.PatientPort.PatientAccessContext;
import com.carelink.inpatient.application.port.StaffPort;
import com.carelink.inpatient.infrastructure.persistence.entity.AiContextSnapshotEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.ConsultationRecordEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrAiGenerationEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrEvidenceEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrRecordEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrRecordVersionEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrTemplateEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientEncounterEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.WardEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.AiContextSnapshotMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrAiGenerationMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrEvidenceMapper;
import com.carelink.inpatient.application.port.EmrRecordRepository;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrRecordVersionMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrTemplateMapper;
import com.carelink.inpatient.application.port.InpatientEncounterRepository;
import com.carelink.inpatient.application.port.WardRepository;
import com.carelink.inpatient.infrastructure.security.ActorContext;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.carelink.inpatient.infrastructure.security.TraceContext;
import com.carelink.inpatient.infrastructure.security.WorkstationGuard;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
@Service
public class AiGenerationService {
    private static final Set<String> OPEN = Set.of("PRE_ADMISSION", "IN_HOSPITAL", "PENDING_DISCHARGE");
    private static final Set<String> CANCELABLE = Set.of("QUEUED", "RUNNING");
    private final EmrAiGenerationMapper generationMapper;
    private final AiContextSnapshotMapper snapshotMapper;
    private final EmrRecordRepository emrRecordRepository;
    private final EmrRecordVersionMapper versionMapper;
    private final EmrEvidenceMapper evidenceMapper;
    private final EmrTemplateMapper templateMapper;
    private final InpatientEncounterRepository encounterRepository;
    private final WardRepository wardRepository;
    private final PatientPort patientPort;
    private final StaffPort staffPort;
    private final DiagnosticPort diagnosticPort;
    private final AiPort aiPort;
    private final RagKnowledgeService ragKnowledgeService;
    private final IdempotencyGuard idempotencyGuard;
    private final AiWrites writes;
    private final Executor executor;
    private final ConsultationAccess consultationAccess;
    private final AiGenerationSectionBuilder sectionBuilder;
    private final AiConsultationGenerationService consultationGenerationService;
    private final AiGenerationQueueSupport queue;
    public AiGenerationService( AiGenerationSectionBuilder sectionBuilder, AiConsultationGenerationService consultationGenerationService, @Qualifier("aiGenerationExecutor") Executor executor, InpatientEncounterRepository encounterRepository, WardRepository wardRepository ) {
        this.sectionBuilder = sectionBuilder;
        this.consultationGenerationService = consultationGenerationService;
        this.executor = executor;
        this.encounterRepository = encounterRepository;
        this.wardRepository = wardRepository;
        this.generationMapper = consultationGenerationService.generationMapper;
        this.snapshotMapper = consultationGenerationService.snapshotMapper;
        this.emrRecordRepository = consultationGenerationService.emrRecordRepository;
        this.versionMapper = consultationGenerationService.versionMapper;
        this.evidenceMapper = consultationGenerationService.evidenceMapper;
        this.templateMapper = consultationGenerationService.templateMapper;
        this.patientPort = consultationGenerationService.patientPort;
        this.staffPort = consultationGenerationService.staffPort;
        this.diagnosticPort = consultationGenerationService.diagnosticPort;
        this.aiPort = consultationGenerationService.aiPort;
        this.ragKnowledgeService = consultationGenerationService.ragKnowledgeService;
        this.consultationAccess = consultationGenerationService.consultationAccess;
        this.idempotencyGuard = consultationGenerationService.idempotencyGuard;
        this.writes = consultationGenerationService.writes;
        this.queue = new AiGenerationQueueSupport(generationMapper, encounterRepository,
                consultationGenerationService.consultationMapper, writes);
    }
    public GenerationTask startFromConsultation(String consultationId, String idempotencyKey, GenerateEmrRequest command) {
        ConsultationPreparation prepared = consultationGenerationService.prepareQueuedConsultation( consultationId, idempotencyKey, command);
        if (prepared.job() != null) { dispatch(prepared.job()); } return prepared.task();
    }
    public static String resolveSectionTitle(JsonNode node, String code) { return AiGenerationSectionBuilder.resolveSectionTitle(node, code); }
    private String consultationSectionContent( String code, ConsultationRecordEntity row, List<String> secrets, String draftText, JsonNode aiSections, String allergyStatus ) { return AiGenerationSectionBuilder.consultationSectionContent( code, row, secrets, draftText, aiSections, allergyStatus); }
    public GenerationTask start(String encounterId, String idempotencyKey, GenerateEmrRequest command) {
        AuthenticatedActor actor = ActorContext.requireRole(RoleCode.RESIDENT, RoleCode.ATTENDING, RoleCode.CHIEF);
        WorkstationGuard.assertEmrCategoryAllowed(actor, ConsultationRules.INPATIENT);
        if (command == null) { throw new DomainExceptions.ValidationException("请求体不能为空"); }
        long encounterIdValue = ClinicalIds.parseId(encounterId, "住院编号");
        String recordType = AiGenerationSectionBuilder.oneOf(command.recordType(), AiGenerationSectionBuilder.TYPES, "文书类型");
        if (command.templateCode() == null || command.templateCode().isBlank()) { throw new DomainExceptions.ValidationException("模板编码不能为空"); }
        if (command.recordDate() == null) { throw new DomainExceptions.ValidationException("病历日期不能为空"); }
        InpatientEncounterEntity encounter = requireEncounter(encounterIdValue);
        assertOpen(encounter);
        assertScope(actor, encounter);
        StaffPort.DoctorBrief doctor = requireDoctor(actor, encounter.getAdmittingDepartmentId());
        long doctorId = ClinicalIds.parseId(doctor.doctorId(), "医生编号");
        List<String> secrets = generationSecrets(encounter, doctor);
        String instruction = EmrRedactor.redact(command.instruction(), secrets);
        List<String> additionalSourceIds = new ArrayList<>();
        if (command.additionalSourceIds() != null) {
            for (String sourceId : command.additionalSourceIds()) {
                if (sourceId != null && !sourceId.isBlank()) { additionalSourceIds.add(EmrRedactor.redact(sourceId, secrets)); }
            }
        }
        EmrTemplateEntity template = requireTemplate(command.templateCode().trim(), recordType);
        Long existing = command.existingRecordId() == null || command.existingRecordId().isBlank()
                ? null
                : ClinicalIds.parseId(command.existingRecordId(), "病历编号");
        ActorSnapshot snapshot = ActorSnapshot.from(actor, doctorId, TraceContext.currentTraceId());
        AtomicBoolean created = new AtomicBoolean(false);
        GenerationTask queued = idempotencyGuard.execute( actor.userId(), "G-01:" + encounterIdValue, idempotencyKey, writes.json(command), () -> {
                    GenerationTask task = writes.write(() -> queue.insertQueued( snapshot, encounter, template, recordType, command.recordDate(), instruction, idempotencyKey, existing, additionalSourceIds));
                    created.set(true);
                    return task;
                });
        if (created.get()) {
            long generationId = ClinicalIds.parseId(queued.generationId(), "生成任务编号");
            dispatch(new Job( generationId, encounterIdValue, template.getId(), recordType, command.recordDate(), instruction, existing, List.copyOf(additionalSourceIds), snapshot, null, null, ConsultationRules.INPATIENT, encounter.getPatientId(), encounter.getAdmittingDepartmentId()));
        }
        return queued;
    }
    public GenerationTask get(String generationId) {
        AuthenticatedActor actor = ActorContext.requireRole( RoleCode.DOCTOR, RoleCode.RESIDENT, RoleCode.ATTENDING, RoleCode.CHIEF, RoleCode.NURSE, RoleCode.HEAD_NURSE, RoleCode.QC_OFFICER, RoleCode.ADMIN);
        EmrAiGenerationEntity row = requireGeneration(ClinicalIds.parseId(generationId, "生成任务编号"));
        authorize(actor, row);
        return AiGenerationSectionBuilder.toTask(row);
    }
    public GenerationTask cancel(String generationId, String idempotencyKey, AiModels.VersionedActionRequest command) {
        AuthenticatedActor actor = ActorContext.requireRole(RoleCode.DOCTOR, RoleCode.RESIDENT, RoleCode.ATTENDING, RoleCode.CHIEF);
        if (command == null || command.version() == null) { throw new DomainExceptions.ValidationException("version 不能为空"); }
        long id = ClinicalIds.parseId(generationId, "生成任务编号");
        // 事务外预查授权（问诊类含远程校验）；事务内只复核任务归属字段未变，不在事务内调远程 Port。
        EmrAiGenerationEntity preview = requireGeneration(id);
        authorize(actor, preview);
        return idempotencyGuard.execute(actor.userId(), "G-03:" + id, idempotencyKey, writes.json(command), () ->
                writes.write(() -> {
                    writes.refresh();
                    EmrAiGenerationEntity row = lockGeneration(id);
                    if (!Objects.equals(row.getEncounterId(), preview.getEncounterId())
                            || !Objects.equals(row.getConsultationId(), preview.getConsultationId())
                            || !Objects.equals(row.getRegistrationId(), preview.getRegistrationId())
                            || !Objects.equals(row.getRequestedBy(), preview.getRequestedBy())) {
                        throw new DomainExceptions.StateConflictException("生成任务归属已变化，请刷新后重试");
                    }
                    if (!Objects.equals(row.getVersion(), command.version().intValue())) { throw DomainExceptions.ConcurrencyConflictException.versionConflict(PersistenceFailures.VERSION_CONFLICT_MESSAGE); }
                    if (!CANCELABLE.contains(row.getStatus())) { throw new DomainExceptions.StateConflictException("生成任务已结束，不能取消"); }
                    row.setStatus("CANCELLED");
                    row.setFinishedAt(writes.now());
                    row.setErrorMessage(AiGenerationSectionBuilder.clip(command.comment(), 500));
                    row.setUpdatedBy(ClinicalIds.actorId(actor));
                    PersistenceFailures.update(() -> generationMapper.updateById(row), "生成任务冲突");
                    queue.clearOwner(row.getId());
                    return AiGenerationSectionBuilder.toTask(row);
                }));
    }
    /** AI 生成队列重启恢复扫描，见 {@link AiGenerationQueueSupport#recoverStale}。 */
    public int recoverStaleGenerations(java.time.Duration queuedTimeout, java.time.Duration runningTimeout, int limit) {
        return queue.recoverStale(queuedTimeout, runningTimeout, limit, this::dispatch);
    }

    private void dispatch(Job job) {
        // 事务内 Feign 清零：生成执行含远程收集与模型调用，绝不在调用方事务内同步 run；
        // 外层事务活跃时等提交后（afterCommit）再异步派发，任务行已落库可见；无事务直接异步。
        if (TransactionSynchronizationManager.isActualTransactionActive()
                && TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(
                    new org.springframework.transaction.support.TransactionSynchronization() {
                        @Override
                        public void afterCommit() {
                            executor.execute(() -> run(job));
                        }
                    });
        } else {
            executor.execute(() -> run(job));
        }
    }
    private void run(Job job) {
        long started = System.nanoTime();
        // 所有权 claim：恢复重建的 Job 已带令牌；正常派发的 Job 在此 CAS 认领，
        // 认领失败说明已有其他实例持有（或任务已终态），放弃执行防双跑。
        Job owned = job;
        if (owned.ownerToken() == null) {
            String token = queue.claimForDispatch(owned.generationId());
            if (token == null) { return; }
            owned = owned.withOwnerToken(token);
        }
        try {
            if (!markRunning(owned)) { return; }
            DraftContext context = owned.consultationId() == null ? collect(owned) : consultationGenerationService.collectConsultation(owned);
            Job executing = owned;
            if (executing.consultationId() == null) { writes.write(() -> save(executing, context, started)); } else {
                writes.write(() -> consultationGenerationService.saveConsultation(executing, context, started));
            }
        } catch (RuntimeException ex) {
            queue.markFailed(owned.generationId(), owned.ownerToken(), ex);
        }
    }
    private boolean markRunning(Job job) {
        return Boolean.TRUE.equals(writes.write(() -> {
            writes.refresh();
            EmrAiGenerationEntity row = lockGeneration(job.generationId());
            if ("CANCELLED".equals(row.getStatus())) { return Boolean.FALSE; }
            if (!"QUEUED".equals(row.getStatus()) && !"RUNNING".equals(row.getStatus())) { return Boolean.FALSE; }
            // 令牌不匹配说明已被其他实例接管，本执行放弃（租约过期但令牌仍为自己时续租继续）。
            if (!AiGenerationQueueSupport.owns(row, job.ownerToken())) { return Boolean.FALSE; }
            row.setStatus("RUNNING");
            row.setProgressStage("MODEL");
            row.setProgressPercent(40);
            row.setStartedAt(writes.now());
            row.setLeaseExpiresAt(writes.now().plus(AiGenerationQueueSupport.OWNER_LEASE));
            row.setUpdatedBy(AiGenerationSectionBuilder.userId(row));
            PersistenceFailures.update(() -> generationMapper.updateById(row), "生成任务冲突");
            return Boolean.TRUE;
        }));
    }
    private DraftContext collect(Job job) {
        InpatientEncounterEntity encounter = requireEncounter(job.encounterId());
        String patientId = ClinicalIds.text(encounter.getPatientId());
        PatientAccessContext access = new PatientAccessContext( PatientAccessContext.PURPOSE_INPATIENT_RECORD, null, ClinicalIds.text(encounter.getId()), null);
        // 异步线程无 actor，本地责任回落不触发；基本信息仅作脱敏姓名、过敏失败按未知，
        // 余组未同步本地患者时占位继续生成，不让整单失败（与问诊生成同口径）。
        PatientPort.PatientBasic patient = patientBasicOrPlaceholder(patientId, access);
        PatientPort.AllergyProfile allergies;
        try {
            allergies = patientPort.getAllergies(patientId, access);
            if (allergies == null) { allergies = new PatientPort.AllergyProfile("UNKNOWN", List.of()); }
        } catch (RuntimeException ex) {
            allergies = new PatientPort.AllergyProfile("UNKNOWN", List.of());
        }
        List<String> secrets = new ArrayList<>();
        if (patient.patientName() != null) { secrets.add(patient.patientName()); }
        StaffPort.DoctorBrief doctor = staffPort.getDoctor(Long.toString(job.actor().doctorId()), null);
        if (doctor.doctorName() != null) { secrets.add(doctor.doctorName()); }
        if (doctor.employeeNo() != null) { secrets.add(doctor.employeeNo()); }
        String instruction = EmrRedactor.redact(job.instruction(), secrets);
        String diagnosis = EmrRedactor.redact(encounter.getAdmissionDiagnosisName(), secrets);
        Retrieval retrieval = ragKnowledgeService.retrieve(instruction, encounter.getPatientId(), encounter.getId());
        List<HistoryHit> history = AiGenerationSectionBuilder.redactHistory(retrieval.history(), secrets);
        List<DiagnosticPort.LabResult> labs = diagnosticPort.getLabResults(ClinicalIds.text(encounter.getId()));
        List<DiagnosticPort.ExamReport> exams = diagnosticPort.getExamReports(ClinicalIds.text(encounter.getId()));
        ObjectNode input = writes.objectMapper.createObjectNode();
        input.put("encounterId", ClinicalIds.text(encounter.getId()));
        input.put("recordType", job.recordType());
        input.put("diagnosis", diagnosis);
        input.put("instruction", instruction);
        // 过敏三态统一判定：喂模型与 manifest 都用结论口径，不用原始状态码
        var allergyConclusion = AllergyStatusText.conclude(allergies.allergyStatus(), allergies.items().stream()
                        .map(item -> new AllergyStatusText.Item(item.allergenName(), item.status()))
                        .toList());
        input.put("allergyStatus", allergyConclusion.statusCode());
        input.put("allergyConclusion", allergyConclusion.headline());
        input.put("ragDegraded", retrieval.degraded());
        input.put("ragStatus", retrieval.status().name());
        input.put("hasHistory", retrieval.hasHistory());
        var allergyInput = input.putArray("allergies");
        for (PatientPort.AllergyItem item : allergies.items()) {
            ObjectNode row = allergyInput.addObject();
            row.put("allergen", EmrRedactor.redact(item.allergenName(), secrets));
            row.put("severity", item.severity());
            row.put("status", item.status());
            row.put("statusLabel", AllergyStatusText.label(item.status()));
        }
        var guidelineNode = input.putArray("guidelineHits");
        for (GuidelineHit hit : retrieval.guidelines()) {
            ObjectNode item = guidelineNode.addObject();
            item.put("docCode", hit.docCode());
            item.put("version", hit.version());
            item.put("title", EmrRedactor.redact(hit.title(), secrets));
            item.put("score", hit.score());
        }
        var historyInput = input.putArray("history");
        for (HistoryHit hit : history) {
            ObjectNode item = historyInput.addObject();
            item.put("kind", hit.kind());
            item.put("ref", hit.ref());
            item.put("excerpt", hit.excerpt());
        }
        var labNode = input.putArray("labs");
        for (DiagnosticPort.LabResult lab : labs) {
            ObjectNode item = labNode.addObject();
            item.put("itemName", EmrRedactor.redact(lab.itemName(), secrets));
            item.put("sourceLabel", lab.sourceLabel());
            item.put("verified", lab.verified());
        }
        var examNode = input.putArray("exams");
        for (DiagnosticPort.ExamReport exam : exams) {
            ObjectNode item = examNode.addObject();
            item.put("itemName", EmrRedactor.redact(exam.itemName(), secrets));
            item.put("sourceLabel", exam.sourceLabel());
            item.put("verified", exam.verified());
        }
        var sourceNode = input.putArray("additionalSourceIds");
        for (String sourceId : job.additionalSourceIds()) {
            sourceNode.add(sourceId);
        }
        ObjectNode manifest = writes.objectMapper.createObjectNode();
        var medContext = AiMedicationContextSupport.append(input, manifest,
                consultationGenerationService.medicationContextPort.findOutpatientPrescriptions(encounter.getSourceRegistrationId(), encounter.getPatientId(), 5),
                consultationGenerationService.medicationContextPort.findInpatientMedicationOrders(encounter.getId(), 10), secrets);
        AiGenerationSectionBuilder.addGenerationSections(input, new String[][]{
                {"diagnosis", "诊断", diagnosis}, {"instruction", "生成要求", instruction}});
        AiGenerationSectionBuilder.addGenerationTools(input);
        AiStructuredResponse ai = aiPort.structured(new AiStructuredRequest( job.actor().traceId() + "-" + job.generationId(), InpatientAiScene.EMR_GENERATION, "1", input ));
        String warning = ai.output() == null ? "" : ai.output().path("warnings").toString();
        String draftText = AiGenerationSectionBuilder.draftTextOf(ai);
        EmrTemplateEntity template = templateMapper.selectById(job.templateId());
        List<SectionView> sections = sectionBuilder.sectionsFrom(template, diagnosis, instruction, EmrRedactor.redact(draftText, secrets), medContext.summaryText());
        manifest.put("ragDegraded", retrieval.degraded());
        manifest.put("ragStatus", retrieval.status().name());
        manifest.put("hasHistory", retrieval.hasHistory());
        manifest.put("degraded", retrieval.degraded());
        if (retrieval.degradeReason() != null) { manifest.put("degradeReason", retrieval.degradeReason()); }
        manifest.put("allergyStatus", allergyConclusion.statusCode());
        manifest.put("allergyConclusion", allergyConclusion.headline());
        manifest.put("diagnosis", diagnosis);
        var guidelines = manifest.putArray("guidelineHits");
        for (GuidelineHit hit : retrieval.guidelines()) {
            ObjectNode item = guidelines.addObject();
            item.put("docCode", hit.docCode());
            item.put("version", hit.version());
            item.put("title", EmrRedactor.redact(hit.title(), secrets));
            item.put("score", hit.score());
        }
        var historyNode = manifest.putArray("historyHits");
        for (HistoryHit hit : history) {
            ObjectNode item = historyNode.addObject();
            item.put("kind", hit.kind());
            item.put("ref", hit.ref());
            item.put("excerpt", hit.excerpt());
        }
        manifest.put("diagnosticSource", DiagnosticPort.class.getSimpleName());
        manifest.put("verified", false);
        var labManifest = manifest.putArray("labs");
        for (DiagnosticPort.LabResult lab : labs) {
            ObjectNode item = labManifest.addObject();
            item.put("itemName", EmrRedactor.redact(lab.itemName(), secrets));
            item.put("sourceLabel", lab.sourceLabel());
            item.put("verified", lab.verified());
        }
        var examManifest = manifest.putArray("exams");
        for (DiagnosticPort.ExamReport exam : exams) {
            ObjectNode item = examManifest.addObject();
            item.put("itemName", EmrRedactor.redact(exam.itemName(), secrets));
            item.put("sourceLabel", exam.sourceLabel());
            item.put("verified", exam.verified());
        }
        var sourceManifest = manifest.putArray("additionalSourceIds");
        for (String sourceId : job.additionalSourceIds()) {
            sourceManifest.add(EmrRedactor.redact(sourceId, secrets));
        }
        if (warning != null && !warning.isBlank()) { manifest.put("warning", EmrRedactor.redact(warning, secrets)); }
        String manifestJson = EmrRedactor.redact(writes.json(manifest), secrets);
        return new DraftContext(sections, manifestJson, retrieval, warning, secrets, instruction, AiGenerationSectionBuilder.modelNameOf(ai), medContext.evidences());
    }
    private Boolean save(Job job, DraftContext context, long startedNanos) {
        writes.refresh();
        EmrAiGenerationEntity generation = lockGeneration(job.generationId());
        if ("CANCELLED".equals(generation.getStatus())) { return Boolean.TRUE; }
        // 写回校验所有权令牌：已被接管的旧执行不落草稿、不覆盖新所有者结果。
        if (!AiGenerationQueueSupport.owns(generation, job.ownerToken())) { return Boolean.FALSE; }
        InpatientEncounterEntity encounter = requireEncounter(job.encounterId());
        assertOpen(encounter);
        EmrTemplateEntity template = templateMapper.selectById(job.templateId());
        if (template == null) { throw new DomainExceptions.ResourceNotFoundException("病历模板不存在"); }
        StoredView stored = EmrTexts.store(writes.objectMapper, context.sections());
        long userId = AiGenerationSectionBuilder.userId(generation);
        EmrRecordEntity record;
        int versionNo;
        if (job.existingRecordId() == null) {
            record = newRecord(job, encounter, template, userId);
            versionNo = 1;
        } else {
            record = lockRecord(job.existingRecordId());
            if (!Objects.equals(record.getEncounterId(), encounter.getId())) { throw new DomainExceptions.ValidationException("病历不属于当前住院记录"); }
            if (!"DRAFT".equals(record.getStatus())) { throw new DomainExceptions.StateConflictException("只能向未签名草稿追加 AI 版本"); }
            Integer max = versionMapper.selectList(new LambdaQueryWrapper<EmrRecordVersionEntity>()
                    .eq(EmrRecordVersionEntity::getRecordId, record.getId())).stream()
                    .map(EmrRecordVersionEntity::getVersionNo)
                    .max(Integer::compareTo)
                    .orElse(0);
            versionNo = max + 1;
        }
        EmrRecordVersionEntity version = new EmrRecordVersionEntity();
        version.setRecordId(record.getId());
        version.setVersionNo(versionNo);
        version.setContentJson(stored.json());
        version.setPlainText(EmrRedactor.redact(stored.plain(), context.secrets()));
        version.setContentHash(stored.hash());
        version.setSource("AI_GENERATED");
        version.setChangeReason("AI 起草初稿，需医生审阅");
        version.setAiGenerationId(generation.getId());
        version.setVersionStatus("DRAFT");
        version.setCreatedBy(userId);
        AiWrites.insert(() -> versionMapper.insert(version), "病历版本已存在");
        record.setCurrentVersionId(version.getId());
        record.setUpdatedBy(userId);
        PersistenceFailures.update(() -> emrRecordRepository.updateById(record), "病历状态冲突");
        insertEvidence(version.getId(), context, userId);
        AiContextSnapshotEntity snapshot = new AiContextSnapshotEntity();
        snapshot.setGenerationId(generation.getId());
        snapshot.setEncounterId(encounter.getId());
        snapshot.setSnapshotHash(EmrTexts.sha256(context.manifestJson()));
        snapshot.setSourceManifestJson(context.manifestJson());
        snapshot.setTokenCount(context.manifestJson().length());
        snapshot.setRedactionPolicy("CLINICAL_REDACTION_V1");
        snapshot.setExpiresAt(writes.now().plusHours(24));
        snapshot.setCreatedBy(userId);
        AiWrites.insert(() -> snapshotMapper.insert(snapshot), "上下文快照已存在");
        int duration = (int) Math.min(Integer.MAX_VALUE, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos));
        generation.setStatus("SUCCEEDED");
        generation.setProgressStage("SAVING");
        generation.setProgressPercent(100);
        generation.setRecordId(record.getId());
        generation.setResultVersionId(version.getId());
        generation.setContextSnapshotId(snapshot.getId());
        generation.setModelName(AiGenerationSectionBuilder.normalizeModelName(context.modelName()));
        generation.setPromptVersion("1");
        generation.setTokenIn(Math.max(1, context.instruction().length()));
        generation.setTokenOut(Math.max(1, stored.plain().length()));
        generation.setDurationMs(duration);
        generation.setFinishedAt(writes.now());
        generation.setUpdatedBy(userId);
        PersistenceFailures.update(() -> generationMapper.updateById(generation), "生成任务冲突");
        queue.clearOwner(generation.getId());
        return Boolean.TRUE;
    }
    private void insertEvidence(long versionId, DraftContext context, long userId) {
        EmrEvidenceEntity doctor = evidence(versionId, "chiefComplaint", "DOCTOR_INPUT", context.instruction(), null, userId);
        AiWrites.insert(() -> evidenceMapper.insert(doctor), "病历证据已存在");
        for (GuidelineHit hit : context.retrieval().guidelines()) {
            EmrEvidenceEntity row = evidence(versionId, "presentIllness", "AI_INFERENCE", hit.title(), hit.version(), userId);
            AiWrites.insert(() -> evidenceMapper.insert(row), "病历证据已存在");
        }
        for (var med : context.medicationEvidences()) {
            EmrEvidenceEntity row = evidence(versionId, "treatmentPlan", "ORDER", med.summary(), null, userId);
            row.setSourceId(med.sourceId());
            AiWrites.insert(() -> evidenceMapper.insert(row), "病历证据已存在");
        }
    }
    private EmrEvidenceEntity evidence(long versionId, String section, String source, String excerpt, String ragVersion, long userId) {
        EmrEvidenceEntity row = new EmrEvidenceEntity();
        row.setVersionId(versionId);
        row.setSectionCode(section);
        row.setSourceType(source);
        row.setExcerpt(AiGenerationSectionBuilder.clip(excerpt, 1000));
        row.setRagDocVersion(AiGenerationSectionBuilder.clip(ragVersion, 32));
        row.setConfidence(BigDecimal.valueOf(0.500));
        row.setSupportStatus("DIRECTLY_SUPPORTED");
        row.setReviewStatus("PENDING");
        row.setCreatedBy(userId);
        return row;
    }
    private EmrRecordEntity newRecord(Job job, InpatientEncounterEntity encounter, EmrTemplateEntity template, long userId) {
        Long existing = emrRecordRepository.selectCount(new LambdaQueryWrapper<EmrRecordEntity>()
                .eq(EmrRecordEntity::getEncounterId, encounter.getId())
                .eq(EmrRecordEntity::getRecordType, job.recordType())
                .eq(EmrRecordEntity::getRecordDate, job.recordDate()));
        int seq = existing == null ? 1 : existing.intValue() + 1;
        EmrRecordEntity record = new EmrRecordEntity();
        record.setVersion(0);
        record.setRecordNo("EMR" + IdWorker.getIdStr());
        record.setEncounterId(encounter.getId());
        record.setPatientId(encounter.getPatientId());
        record.setEmrCategory("INPATIENT");
        record.setRecordType(job.recordType());
        record.setTitle(template.getName());
        record.setRecordDate(job.recordDate());
        record.setRecordSeq(seq);
        record.setTemplateId(template.getId());
        record.setTemplateVersion(template.getTemplateVersion());
        record.setAuthorDoctorId(job.actor().doctorId());
        record.setDepartmentId(encounter.getAdmittingDepartmentId());
        record.setStatus("DRAFT");
        record.setCreationSource("AI_ASSISTED");
        record.setReviewStage("RESIDENT_DRAFT");
        record.setQcStatus("ON_TIME");
        record.setCreatedBy(userId);
        record.setUpdatedBy(userId);
        AiWrites.insert(() -> emrRecordRepository.insert(record), "病历已存在");
        return record;
    }
    private PatientPort.PatientBasic patientBasicOrPlaceholder(String patientId, PatientAccessContext access) {
        try {
            PatientPort.PatientBasic patient = patientPort.getPatientBasic(patientId, access);
            return patient == null
                    ? new PatientPort.PatientBasic(patientId, null, null, "UNKNOWN", null, null, null, null)
                    : patient;
        } catch (RuntimeException ex) {
            return new PatientPort.PatientBasic(patientId, null, null, "UNKNOWN", null, null, null, null);
        }
    }
    private List<String> generationSecrets(InpatientEncounterEntity encounter, StaffPort.DoctorBrief doctor) {
        List<String> secrets = new ArrayList<>();
        PatientAccessContext access = new PatientAccessContext( PatientAccessContext.PURPOSE_INPATIENT_RECORD, null, ClinicalIds.text(encounter.getId()), null);
        PatientPort.PatientBasic patient = patientBasicOrPlaceholder(ClinicalIds.text(encounter.getPatientId()), access);
        if (patient != null && patient.patientName() != null) { secrets.add(patient.patientName()); }
        if (doctor.doctorName() != null) { secrets.add(doctor.doctorName()); }
        if (doctor.employeeNo() != null) { secrets.add(doctor.employeeNo()); }
        return secrets;
    }
    private void authorize(AuthenticatedActor actor, EmrAiGenerationEntity row) {
        WorkstationGuard.assertEmrCategoryAllowed(actor, generationCategory(row));
        if (row.getEncounterId() != null) {
            assertScope(actor, requireEncounter(row.getEncounterId()));
            return;
        }
        consultationAccess.assertGenerationVisible(actor, row.getRegistrationId(), row.getRequestedBy());
    }
    private void assertScope(AuthenticatedActor actor, InpatientEncounterEntity encounter) {
        String wardCode = null;
        if (encounter.getWardId() != null) {
            WardEntity ward = wardRepository.selectById(encounter.getWardId());
            wardCode = ward == null ? null : ward.getWardCode();
        }
        ClinicalAccess.assertEncounterRead(actor, encounter, wardCode, staffPort, "无权访问该患者的住院数据");
    }
    private InpatientEncounterEntity requireEncounter(long id) {
        InpatientEncounterEntity encounter = encounterRepository.selectById(id);
        if (encounter == null) { throw new DomainExceptions.ResourceNotFoundException("住院记录不存在"); }
        return encounter;
    }
    private EmrAiGenerationEntity requireGeneration(long id) {
        EmrAiGenerationEntity row = generationMapper.selectById(id);
        if (row == null) { throw new DomainExceptions.ResourceNotFoundException("生成任务不存在"); }
        return row;
    }
    private EmrAiGenerationEntity lockGeneration(long id) { return queue.lockGeneration(id); }
    private EmrRecordEntity lockRecord(long id) {
        List<EmrRecordEntity> rows = emrRecordRepository.selectList(new LambdaQueryWrapper<EmrRecordEntity>()
                .eq(EmrRecordEntity::getId, id)
                .last("FOR UPDATE"));
        if (rows.isEmpty()) { throw new DomainExceptions.ResourceNotFoundException("病历不存在"); }
        return rows.get(0);
    }
    private EmrTemplateEntity requireTemplate(String code, String recordType) {
        List<EmrTemplateEntity> rows = templateMapper.selectList(new LambdaQueryWrapper<EmrTemplateEntity>()
                .eq(EmrTemplateEntity::getCode, code)
                .eq(EmrTemplateEntity::getStatus, "ACTIVE")
                .eq(EmrTemplateEntity::getRecordType, recordType));
        if (rows.isEmpty()) { throw new DomainExceptions.ResourceNotFoundException("病历模板不存在或未启用"); }
        return rows.get(0);
    }
    private StaffPort.DoctorBrief requireDoctor(AuthenticatedActor actor, Long departmentId) {
        StaffPort.DoctorIdentity identity;
        try {
            identity = staffPort.getDoctorByUser(actor.userId());
        } catch (DomainExceptions.ResourceNotFoundException ex) {
            throw new DomainExceptions.AccessDeniedForResourceException("当前账号没有可用的医生档案");
        }
        if (identity == null || identity.doctorId() == null || !"ACTIVE".equals(identity.status())) { throw new DomainExceptions.AccessDeniedForResourceException("医生未启用"); }
        try {
            return staffPort.getDoctor(identity.doctorId(), null);
        } catch (DomainExceptions.ResourceNotFoundException ex) {
            throw new DomainExceptions.AccessDeniedForResourceException("当前账号没有可用的医生档案");
        }
    }
    private static void assertOpen(InpatientEncounterEntity encounter) {
        if (!OPEN.contains(encounter.getStatus())) { throw new DomainExceptions.StateConflictException("当前住院状态不能生成病历"); }
    }
    private static String generationCategory(EmrAiGenerationEntity row) {
        if (row.getEmrCategory() != null && !row.getEmrCategory().isBlank()) { return row.getEmrCategory(); }
        return row.getEncounterId() != null ? ConsultationRules.INPATIENT : ConsultationRules.OUTPATIENT;
    }
}
