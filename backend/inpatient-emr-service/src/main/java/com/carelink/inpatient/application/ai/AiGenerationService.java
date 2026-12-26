package com.carelink.inpatient.application.ai;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.carelink.inpatient.application.ai.AiModels.GenerateEmrRequest;
import com.carelink.inpatient.application.ai.AiModels.GenerationTask;
import com.carelink.inpatient.application.ai.RagRanking.GuidelineHit;
import com.carelink.inpatient.application.ai.RagRanking.HistoryHit;
import com.carelink.inpatient.application.ai.RagRanking.Retrieval;
import com.carelink.inpatient.application.allergy.AllergyStatusText;
import com.carelink.inpatient.application.config.ConfigJson;
import com.carelink.inpatient.application.config.PersistenceFailures;
import com.carelink.inpatient.application.consultation.ConsultationAccess;
import com.carelink.inpatient.application.consultation.ConsultationRules;
import com.carelink.inpatient.application.emr.ClinicalAccess;
import com.carelink.inpatient.application.emr.EmrIds;
import com.carelink.inpatient.application.emr.EmrRedactor;
import com.carelink.inpatient.application.emr.EmrTexts;
import com.carelink.inpatient.application.emr.EmrTexts.SectionView;
import com.carelink.inpatient.application.emr.EmrTexts.StoredView;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.domain.exception.InpatientException;
import com.carelink.inpatient.infrastructure.idempotency.IdempotencyGuard;
import com.carelink.inpatient.infrastructure.integration.port.AiPort;
import com.carelink.inpatient.infrastructure.integration.port.AiPort.AiStructuredRequest;
import com.carelink.inpatient.infrastructure.integration.port.AiPort.AiStructuredResponse;
import com.carelink.inpatient.infrastructure.integration.port.AiPort.InpatientAiScene;
import com.carelink.inpatient.infrastructure.integration.port.DiagnosticPort;
import com.carelink.inpatient.infrastructure.integration.port.PatientPort;
import com.carelink.inpatient.infrastructure.integration.port.PatientPort.PatientAccessContext;
import com.carelink.inpatient.infrastructure.integration.port.StaffPort;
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
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrRecordMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrRecordVersionMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrTemplateMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientEncounterMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.WardMapper;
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
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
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
    private final EmrRecordMapper recordMapper;
    private final EmrRecordVersionMapper versionMapper;
    private final EmrEvidenceMapper evidenceMapper;
    private final EmrTemplateMapper templateMapper;
    private final InpatientEncounterMapper encounterMapper;
    private final WardMapper wardMapper;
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
    public AiGenerationService( AiGenerationSectionBuilder sectionBuilder, AiConsultationGenerationService consultationGenerationService, @Qualifier("aiGenerationExecutor") Executor executor, InpatientEncounterMapper encounterMapper, WardMapper wardMapper ) {
        this.sectionBuilder = sectionBuilder;
        this.consultationGenerationService = consultationGenerationService;
        this.executor = executor;
        this.encounterMapper = encounterMapper;
        this.wardMapper = wardMapper;
        this.generationMapper = consultationGenerationService.generationMapper;
        this.snapshotMapper = consultationGenerationService.snapshotMapper;
        this.recordMapper = consultationGenerationService.recordMapper;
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
        long encounterIdValue = EmrIds.parse(encounterId, "住院编号");
        String recordType = AiGenerationSectionBuilder.oneOf(command.recordType(), AiGenerationSectionBuilder.TYPES, "文书类型");
        if (command.templateCode() == null || command.templateCode().isBlank()) { throw new DomainExceptions.ValidationException("模板编码不能为空"); }
        if (command.recordDate() == null) { throw new DomainExceptions.ValidationException("病历日期不能为空"); }
        InpatientEncounterEntity encounter = requireEncounter(encounterIdValue);
        assertOpen(encounter);
        assertScope(actor, encounter);
        StaffPort.DoctorBrief doctor = requireDoctor(actor, encounter.getAdmittingDepartmentId());
        long doctorId = EmrIds.parse(doctor.doctorId(), "医生编号");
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
                : EmrIds.parse(command.existingRecordId(), "病历编号");
        ActorSnapshot snapshot = ActorSnapshot.from(actor, doctorId, TraceContext.currentTraceId());
        AtomicBoolean created = new AtomicBoolean(false);
        GenerationTask queued = idempotencyGuard.execute( actor.userId(), "G-01:" + encounterIdValue, idempotencyKey, writes.json(command), () -> {
                    GenerationTask task = writes.write(() -> insertQueued( snapshot, encounter, template, recordType, command.recordDate(), instruction, idempotencyKey));
                    created.set(true);
                    return task;
                });
        if (created.get()) {
            long generationId = EmrIds.parse(queued.generationId(), "生成任务编号");
            dispatch(new Job( generationId, encounterIdValue, template.getId(), recordType, command.recordDate(), instruction, existing, List.copyOf(additionalSourceIds), snapshot, null, null, ConsultationRules.INPATIENT, encounter.getPatientId(), encounter.getAdmittingDepartmentId()));
        }
        return queued;
    }
    public GenerationTask get(String generationId) {
        AuthenticatedActor actor = ActorContext.requireRole( RoleCode.DOCTOR, RoleCode.RESIDENT, RoleCode.ATTENDING, RoleCode.CHIEF, RoleCode.NURSE, RoleCode.HEAD_NURSE, RoleCode.QC_OFFICER, RoleCode.ADMIN);
        EmrAiGenerationEntity row = requireGeneration(EmrIds.parse(generationId, "生成任务编号"));
        authorize(actor, row);
        return AiGenerationSectionBuilder.toTask(row);
    }
    public GenerationTask cancel(String generationId, String idempotencyKey, AiModels.VersionedActionRequest command) {
        AuthenticatedActor actor = ActorContext.requireRole(RoleCode.DOCTOR, RoleCode.RESIDENT, RoleCode.ATTENDING, RoleCode.CHIEF);
        if (command == null || command.version() == null) { throw new DomainExceptions.ValidationException("version 不能为空"); }
        long id = EmrIds.parse(generationId, "生成任务编号");
        return idempotencyGuard.execute(actor.userId(), "G-03:" + id, idempotencyKey, writes.json(command), () ->
                writes.write(() -> {
                    writes.refresh();
                    EmrAiGenerationEntity row = lockGeneration(id);
                    authorize(actor, row);
                    if (!Objects.equals(row.getVersion(), command.version().intValue())) { throw DomainExceptions.ConcurrencyConflictException.versionConflict(PersistenceFailures.VERSION_CONFLICT_MESSAGE); }
                    if (!CANCELABLE.contains(row.getStatus())) { throw new DomainExceptions.StateConflictException("生成任务已结束，不能取消"); }
                    row.setStatus("CANCELLED");
                    row.setFinishedAt(writes.now());
                    row.setErrorMessage(AiGenerationSectionBuilder.clip(command.comment(), 500));
                    row.setUpdatedBy(EmrIds.actorId(actor));
                    PersistenceFailures.update(() -> generationMapper.updateById(row), "生成任务冲突");
                    return AiGenerationSectionBuilder.toTask(row);
                }));
    }
    private void dispatch(Job job) {
        // 测试或外层事务中异步线程无法看到未提交的生成任务，同步执行确保同一事务可见；生产无外层事务时保持异步。
        if (TransactionSynchronizationManager.isActualTransactionActive()) { run(job); } else {
            executor.execute(() -> run(job));
        }
    }
    private void run(Job job) {
        long started = System.nanoTime();
        try {
            if (!markRunning(job.generationId())) { return; }
            DraftContext context = job.consultationId() == null ? collect(job) : consultationGenerationService.collectConsultation(job);
            if (job.consultationId() == null) { writes.write(() -> save(job, context, started)); } else {
                writes.write(() -> consultationGenerationService.saveConsultation(job, context, started));
            }
        } catch (RuntimeException ex) {
            markFailed(job.generationId(), ex);
        }
    }
    private boolean markRunning(long generationId) {
        return Boolean.TRUE.equals(writes.write(() -> {
            writes.refresh();
            EmrAiGenerationEntity row = lockGeneration(generationId);
            if ("CANCELLED".equals(row.getStatus())) { return Boolean.FALSE; }
            if (!"QUEUED".equals(row.getStatus()) && !"RUNNING".equals(row.getStatus())) { return Boolean.FALSE; }
            row.setStatus("RUNNING");
            row.setProgressStage("MODEL");
            row.setProgressPercent(40);
            row.setStartedAt(writes.now());
            row.setUpdatedBy(AiGenerationSectionBuilder.userId(row));
            PersistenceFailures.update(() -> generationMapper.updateById(row), "生成任务冲突");
            return Boolean.TRUE;
        }));
    }
    private DraftContext collect(Job job) {
        InpatientEncounterEntity encounter = requireEncounter(job.encounterId());
        String patientId = EmrIds.text(encounter.getPatientId());
        PatientAccessContext access = new PatientAccessContext( PatientAccessContext.PURPOSE_INPATIENT_RECORD, null, EmrIds.text(encounter.getId()), null);
        PatientPort.PatientBasic patient = patientPort.getPatientBasic(patientId, access);
        PatientPort.AllergyProfile allergies = patientPort.getAllergies(patientId, access);
        List<String> secrets = new ArrayList<>();
        if (patient.patientName() != null) { secrets.add(patient.patientName()); }
        StaffPort.DoctorBrief doctor = staffPort.getDoctor(Long.toString(job.actor().doctorId()), EmrIds.text(encounter.getAdmittingDepartmentId()));
        if (doctor.doctorName() != null) { secrets.add(doctor.doctorName()); }
        if (doctor.employeeNo() != null) { secrets.add(doctor.employeeNo()); }
        String instruction = EmrRedactor.redact(job.instruction(), secrets);
        String diagnosis = EmrRedactor.redact(encounter.getAdmissionDiagnosisName(), secrets);
        Retrieval retrieval = ragKnowledgeService.retrieve(instruction, encounter.getPatientId(), encounter.getId());
        List<HistoryHit> history = AiGenerationSectionBuilder.redactHistory(retrieval.history(), secrets);
        List<DiagnosticPort.LabResult> labs = diagnosticPort.getLabResults(EmrIds.text(encounter.getId()));
        List<DiagnosticPort.ExamReport> exams = diagnosticPort.getExamReports(EmrIds.text(encounter.getId()));
        ObjectNode input = writes.objectMapper.createObjectNode();
        input.put("encounterId", EmrIds.text(encounter.getId()));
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
        AiGenerationSectionBuilder.addGenerationTools(input);
        AiStructuredResponse ai = aiPort.structured(new AiStructuredRequest( job.actor().traceId() + "-" + job.generationId(), InpatientAiScene.EMR_GENERATION, "1", input
        ));
        String warning = ai.output() == null ? "" : ai.output().path("warnings").toString();
        String draftText = ai.output() == null ? "" : ai.output().path("draftText").asText("");
        EmrTemplateEntity template = templateMapper.selectById(job.templateId());
        List<SectionView> sections = sectionBuilder.sectionsFrom(template, diagnosis, instruction, EmrRedactor.redact(draftText, secrets));
        ObjectNode manifest = writes.objectMapper.createObjectNode();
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
        return new DraftContext(sections, manifestJson, retrieval, warning, secrets, instruction, AiGenerationSectionBuilder.modelNameOf(ai));
    }
    private Boolean save(Job job, DraftContext context, long startedNanos) {
        writes.refresh();
        EmrAiGenerationEntity generation = lockGeneration(job.generationId());
        if ("CANCELLED".equals(generation.getStatus())) { return Boolean.TRUE; }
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
        PersistenceFailures.update(() -> recordMapper.updateById(record), "病历状态冲突");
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
        return Boolean.TRUE;
    }
    private void insertEvidence(long versionId, DraftContext context, long userId) {
        EmrEvidenceEntity doctor = evidence(versionId, "chiefComplaint", "DOCTOR_INPUT", context.instruction(), null, userId);
        AiWrites.insert(() -> evidenceMapper.insert(doctor), "病历证据已存在");
        for (GuidelineHit hit : context.retrieval().guidelines()) {
            EmrEvidenceEntity row = evidence(versionId, "presentIllness", "AI_INFERENCE", hit.title(), hit.version(), userId);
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
        Long existing = recordMapper.selectCount(new LambdaQueryWrapper<EmrRecordEntity>()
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
        AiWrites.insert(() -> recordMapper.insert(record), "病历已存在");
        return record;
    }
    private List<String> generationSecrets(InpatientEncounterEntity encounter, StaffPort.DoctorBrief doctor) {
        List<String> secrets = new ArrayList<>();
        PatientAccessContext access = new PatientAccessContext( PatientAccessContext.PURPOSE_INPATIENT_RECORD, null, EmrIds.text(encounter.getId()), null);
        PatientPort.PatientBasic patient = patientPort.getPatientBasic(EmrIds.text(encounter.getPatientId()), access);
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
    private GenerationTask insertQueued( ActorSnapshot actor, InpatientEncounterEntity encounter, EmrTemplateEntity template, String recordType, LocalDate recordDate, String instruction, String idempotencyKey ) {
        EmrAiGenerationEntity row = new EmrAiGenerationEntity();
        row.setVersion(0);
        row.setGenerationNo("G" + IdWorker.getIdStr());
        row.setEncounterId(encounter.getId());
        row.setEmrCategory(ConsultationRules.INPATIENT);
        row.setTemplateId(template.getId());
        row.setRecordType(recordType);
        row.setInstruction(AiGenerationSectionBuilder.clip(instruction, 4000));
        row.setRequestedBy(actor.doctorId());
        row.setPromptVersion("1");
        row.setModelName(null); // 排队中模型未定，完成后以响应 modelVersion 回填，不预标模拟
        row.setStatus("QUEUED");
        row.setProgressStage("CONTEXT");
        row.setProgressPercent(10);
        row.setIdempotencyKey(idempotencyKey);
        row.setCreatedBy(EmrIds.parse(actor.userId(), "操作者编号"));
        row.setUpdatedBy(row.getCreatedBy());
        AiWrites.insert(() -> generationMapper.insert(row), "生成任务已存在");
        return AiGenerationSectionBuilder.toTask(row);
    }
    private void markFailed(long generationId, RuntimeException ex) {
        try {
            writes.write(() -> {
                writes.refresh();
                EmrAiGenerationEntity row = lockGeneration(generationId);
                if ("SUCCEEDED".equals(row.getStatus()) || "CANCELLED".equals(row.getStatus())) { return Boolean.TRUE; }
                row.setStatus("FAILED");
                row.setErrorCode(ex instanceof InpatientException inpatient ? Integer.toString(inpatient.getErrorCode().getCode()) : "GENERATION_FAILED");
                row.setErrorMessage(AiGenerationSectionBuilder.clip(ex.getMessage(), 500));
                row.setFinishedAt(writes.now());
                row.setUpdatedBy(AiGenerationSectionBuilder.userId(row));
                PersistenceFailures.update(() -> generationMapper.updateById(row), "生成任务冲突");
                return Boolean.TRUE;
            });
        } catch (RuntimeException ignored) {
            // 失败回写不能覆盖已成功的任务，也不再向外抛。
        }
    }
    private void assertScope(AuthenticatedActor actor, InpatientEncounterEntity encounter) {
        String wardCode = null;
        if (encounter.getWardId() != null) {
            WardEntity ward = wardMapper.selectById(encounter.getWardId());
            wardCode = ward == null ? null : ward.getWardCode();
        }
        ClinicalAccess.assertCanRead(actor, encounter.getAdmittingDepartmentId(), encounter.getWardId(), wardCode);
    }
    private InpatientEncounterEntity requireEncounter(long id) {
        InpatientEncounterEntity encounter = encounterMapper.selectById(id);
        if (encounter == null) { throw new DomainExceptions.ResourceNotFoundException("住院记录不存在"); }
        return encounter;
    }
    private EmrAiGenerationEntity requireGeneration(long id) {
        EmrAiGenerationEntity row = generationMapper.selectById(id);
        if (row == null) { throw new DomainExceptions.ResourceNotFoundException("生成任务不存在"); }
        return row;
    }
    private EmrAiGenerationEntity lockGeneration(long id) {
        List<EmrAiGenerationEntity> rows = generationMapper.selectList(new LambdaQueryWrapper<EmrAiGenerationEntity>()
                .eq(EmrAiGenerationEntity::getId, id)
                .last("FOR UPDATE"));
        if (rows.isEmpty()) { throw new DomainExceptions.ResourceNotFoundException("生成任务不存在"); }
        return rows.get(0);
    }
    private EmrRecordEntity lockRecord(long id) {
        List<EmrRecordEntity> rows = recordMapper.selectList(new LambdaQueryWrapper<EmrRecordEntity>()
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
            return staffPort.getDoctor(identity.doctorId(), departmentId == null ? null : Long.toString(departmentId));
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
