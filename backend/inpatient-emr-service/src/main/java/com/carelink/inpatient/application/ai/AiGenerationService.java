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
import com.carelink.inpatient.infrastructure.persistence.entity.ConsultationRecordEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.ConsultationRecordMapper;
import com.carelink.inpatient.infrastructure.integration.port.PatientPort;
import com.carelink.inpatient.infrastructure.integration.port.PatientPort.PatientAccessContext;
import com.carelink.inpatient.infrastructure.integration.port.StaffPort;
import com.carelink.inpatient.infrastructure.persistence.entity.AiContextSnapshotEntity;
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
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

@Service
public class AiGenerationService {

    private static final Set<String> TYPES = Set.of(
            "ADMISSION", "FIRST_COURSE", "WARD_ROUND", "DAILY_COURSE", "RESCUE", "DISCHARGE", "SUMMARY");
    private static final Set<String> OUTPATIENT_TYPES = Set.of(
            "OUTPATIENT_INITIAL", "OUTPATIENT_FOLLOWUP", "EMERGENCY_NOTE");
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
    private final ConsultationRecordMapper consultationMapper;
    private final ConsultationAccess consultationAccess;

    public AiGenerationService(
            EmrAiGenerationMapper generationMapper,
            AiContextSnapshotMapper snapshotMapper,
            EmrRecordMapper recordMapper,
            EmrRecordVersionMapper versionMapper,
            EmrEvidenceMapper evidenceMapper,
            EmrTemplateMapper templateMapper,
            InpatientEncounterMapper encounterMapper,
            WardMapper wardMapper,
            PatientPort patientPort,
            StaffPort staffPort,
            DiagnosticPort diagnosticPort,
            AiPort aiPort,
            RagKnowledgeService ragKnowledgeService,
            IdempotencyGuard idempotencyGuard,
            AiWrites writes,
            @Qualifier("aiGenerationExecutor") Executor executor,
            ConsultationRecordMapper consultationMapper,
            ConsultationAccess consultationAccess
    ) {
        this.generationMapper = generationMapper;
        this.snapshotMapper = snapshotMapper;
        this.recordMapper = recordMapper;
        this.versionMapper = versionMapper;
        this.evidenceMapper = evidenceMapper;
        this.templateMapper = templateMapper;
        this.encounterMapper = encounterMapper;
        this.wardMapper = wardMapper;
        this.patientPort = patientPort;
        this.staffPort = staffPort;
        this.diagnosticPort = diagnosticPort;
        this.aiPort = aiPort;
        this.ragKnowledgeService = ragKnowledgeService;
        this.idempotencyGuard = idempotencyGuard;
        this.writes = writes;
        this.executor = executor;
        this.consultationMapper = consultationMapper;
        this.consultationAccess = consultationAccess;
    }

    public GenerationTask start(String encounterId, String idempotencyKey, GenerateEmrRequest command) {
        AuthenticatedActor actor = ActorContext.requireRole(RoleCode.RESIDENT, RoleCode.ATTENDING, RoleCode.CHIEF);
        WorkstationGuard.assertEmrCategoryAllowed(actor, ConsultationRules.INPATIENT);
        if (command == null) {
            throw new DomainExceptions.ValidationException("请求体不能为空");
        }
        long encounterIdValue = EmrIds.parse(encounterId, "住院编号");
        String recordType = oneOf(command.recordType(), TYPES, "文书类型");
        if (command.templateCode() == null || command.templateCode().isBlank()) {
            throw new DomainExceptions.ValidationException("模板编码不能为空");
        }
        if (command.recordDate() == null) {
            throw new DomainExceptions.ValidationException("病历日期不能为空");
        }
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
                if (sourceId != null && !sourceId.isBlank()) {
                    additionalSourceIds.add(EmrRedactor.redact(sourceId, secrets));
                }
            }
        }
        EmrTemplateEntity template = requireTemplate(command.templateCode().trim(), recordType);
        Long existing = command.existingRecordId() == null || command.existingRecordId().isBlank()
                ? null
                : EmrIds.parse(command.existingRecordId(), "病历编号");
        ActorSnapshot snapshot = ActorSnapshot.from(actor, doctorId, TraceContext.currentTraceId());
        AtomicBoolean created = new AtomicBoolean(false);
        GenerationTask queued = idempotencyGuard.execute(
                actor.userId(),
                "G-01:" + encounterIdValue,
                idempotencyKey,
                writes.json(command),
                () -> {
                    GenerationTask task = writes.write(() -> insertQueued(
                            snapshot, encounter, template, recordType, command.recordDate(), instruction, idempotencyKey));
                    created.set(true);
                    return task;
                });
        if (created.get()) {
            long generationId = EmrIds.parse(queued.generationId(), "生成任务编号");
            dispatch(new Job(
                    generationId, encounterIdValue, template.getId(), recordType, command.recordDate(),
                    instruction, existing, List.copyOf(additionalSourceIds), snapshot,
                    null, null, ConsultationRules.INPATIENT, encounter.getPatientId(), encounter.getAdmittingDepartmentId()));
        }
        return queued;
    }

    public GenerationTask startFromConsultation(String consultationId, String idempotencyKey, GenerateEmrRequest command) {
        AuthenticatedActor actor = ActorContext.requireRole(RoleCode.DOCTOR, RoleCode.RESIDENT, RoleCode.ATTENDING, RoleCode.CHIEF);
        if (command == null) {
            throw new DomainExceptions.ValidationException("请求体不能为空");
        }
        long consultationKey = EmrIds.parse(consultationId, "问诊编号");
        ConsultationRecordEntity located = requireConsultation(consultationKey);
        WorkstationGuard.assertEmrCategoryAllowed(actor, located.getEmrCategory());
        if (command.templateCode() == null || command.templateCode().isBlank()) {
            throw new DomainExceptions.ValidationException("模板编码不能为空");
        }
        if (command.recordDate() == null) {
            throw new DomainExceptions.ValidationException("病历日期不能为空");
        }
        Long existing = command.existingRecordId() == null || command.existingRecordId().isBlank()
                ? null
                : EmrIds.parse(command.existingRecordId(), "病历编号");
        if (existing != null) {
            EmrRecordEntity existingRecord = recordMapper.selectById(existing);
            if (existingRecord != null) {
                WorkstationGuard.assertEmrCategoryAllowed(actor, existingRecord.getEmrCategory());
            }
        }
        AtomicBoolean created = new AtomicBoolean(false);
        long[] doctorIdHolder = new long[1];
        String[] instructionHolder = new String[1];
        String[] recordTypeHolder = new String[1];
        EmrTemplateEntity[] templateHolder = new EmrTemplateEntity[1];
        List<String>[] sourcesHolder = new List[]{List.of()};
        GenerationTask queued = idempotencyGuard.execute(
                actor.userId(),
                "G-09:" + consultationKey,
                idempotencyKey,
                writes.json(command),
                () -> {
                    writes.refresh();
                    ConsultationRecordEntity fresh = requireConsultation(consultationKey);
                    StaffPort.DoctorBrief doctor = consultationAccess.assertCanWrite(actor, fresh);
                    if (ConsultationRules.RECORD_SIGNED.equals(fresh.getStatus())) {
                        throw new DomainExceptions.StateConflictException("问诊已签名，不能再次生成病历");
                    }
                    requireComplete(fresh);
                    String recordType = recordTypeFor(fresh.getEmrCategory(), command.recordType());
                    EmrTemplateEntity template = requireTemplate(command.templateCode().trim(), recordType);
                    long doctorId = EmrIds.parse(doctor.doctorId(), "医生编号");
                    List<String> secrets = consultationSecrets(fresh, doctor);
                    recordTypeHolder[0] = recordType;
                    templateHolder[0] = template;
                    String instruction = EmrRedactor.redact(command.instruction(), secrets);
                    List<String> additionalSourceIds = new ArrayList<>();
                    if (command.additionalSourceIds() != null) {
                        for (String sourceId : command.additionalSourceIds()) {
                            if (sourceId != null && !sourceId.isBlank()) {
                                additionalSourceIds.add(EmrRedactor.redact(sourceId, secrets));
                            }
                        }
                    }
                    ActorSnapshot snapshot = ActorSnapshot.from(actor, doctorId, TraceContext.currentTraceId());
                    doctorIdHolder[0] = doctorId;
                    instructionHolder[0] = instruction;
                    sourcesHolder[0] = List.copyOf(additionalSourceIds);
                    GenerationTask task = writes.write(() -> insertQueuedConsultation(
                            snapshot, fresh, template, recordType, instruction, idempotencyKey));
                    created.set(true);
                    return task;
                });
        if (created.get()) {
            long generationId = EmrIds.parse(queued.generationId(), "生成任务编号");
            dispatch(new Job(
                    generationId,
                    located.getEncounterId(),
                    templateHolder[0].getId(),
                    recordTypeHolder[0],
                    command.recordDate(),
                    instructionHolder[0],
                    existing,
                    sourcesHolder[0],
                    ActorSnapshot.from(actor, doctorIdHolder[0], TraceContext.currentTraceId()),
                    located.getId(),
                    located.getRegistrationId(),
                    located.getEmrCategory(),
                    located.getPatientId(),
                    located.getDepartmentId()
            ));
        }
        return queued;
    }

    public GenerationTask get(String generationId) {
        AuthenticatedActor actor = ActorContext.requireRole(
                RoleCode.DOCTOR, RoleCode.RESIDENT, RoleCode.ATTENDING, RoleCode.CHIEF,
                RoleCode.NURSE, RoleCode.HEAD_NURSE, RoleCode.QC_OFFICER, RoleCode.ADMIN);
        EmrAiGenerationEntity row = requireGeneration(EmrIds.parse(generationId, "生成任务编号"));
        authorize(actor, row);
        return toTask(row);
    }

    public GenerationTask cancel(String generationId, String idempotencyKey, AiModels.VersionedActionRequest command) {
        AuthenticatedActor actor = ActorContext.requireRole(RoleCode.DOCTOR, RoleCode.RESIDENT, RoleCode.ATTENDING, RoleCode.CHIEF);
        if (command == null || command.version() == null) {
            throw new DomainExceptions.ValidationException("version 不能为空");
        }
        long id = EmrIds.parse(generationId, "生成任务编号");
        return idempotencyGuard.execute(actor.userId(), "G-03:" + id, idempotencyKey, writes.json(command), () ->
                writes.write(() -> {
                    writes.refresh();
                    EmrAiGenerationEntity row = lockGeneration(id);
                    authorize(actor, row);
                    if (!Objects.equals(row.getVersion(), command.version().intValue())) {
                        throw DomainExceptions.ConcurrencyConflictException.versionConflict(PersistenceFailures.VERSION_CONFLICT_MESSAGE);
                    }
                    if (!CANCELABLE.contains(row.getStatus())) {
                        throw new DomainExceptions.StateConflictException("生成任务已结束，不能取消");
                    }
                    row.setStatus("CANCELLED");
                    row.setFinishedAt(writes.now());
                    row.setErrorMessage(clip(command.comment(), 500));
                    row.setUpdatedBy(EmrIds.actorId(actor));
                    PersistenceFailures.update(() -> generationMapper.updateById(row), "生成任务冲突");
                    return toTask(row);
                }));
    }

    private void dispatch(Job job) {
        // 测试或外层事务中异步线程无法看到未提交的生成任务，同步执行确保同一事务可见；生产无外层事务时保持异步。
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            run(job);
        } else {
            executor.execute(() -> run(job));
        }
    }

    private void run(Job job) {
        long started = System.nanoTime();
        try {
            if (!markRunning(job.generationId())) {
                return;
            }
            DraftContext context = job.consultationId() == null ? collect(job) : collectConsultation(job);
            writes.write(() -> job.consultationId() == null ? save(job, context, started) : saveConsultation(job, context, started));
        } catch (RuntimeException ex) {
            markFailed(job.generationId(), ex);
        }
    }

    private boolean markRunning(long generationId) {
        return Boolean.TRUE.equals(writes.write(() -> {
            writes.refresh();
            EmrAiGenerationEntity row = lockGeneration(generationId);
            if ("CANCELLED".equals(row.getStatus())) {
                return Boolean.FALSE;
            }
            if (!"QUEUED".equals(row.getStatus()) && !"RUNNING".equals(row.getStatus())) {
                return Boolean.FALSE;
            }
            row.setStatus("RUNNING");
            row.setProgressStage("MODEL");
            row.setProgressPercent(40);
            row.setStartedAt(writes.now());
            row.setUpdatedBy(userId(row));
            PersistenceFailures.update(() -> generationMapper.updateById(row), "生成任务冲突");
            return Boolean.TRUE;
        }));
    }

    private DraftContext collect(Job job) {
        InpatientEncounterEntity encounter = requireEncounter(job.encounterId());
        String patientId = EmrIds.text(encounter.getPatientId());
        PatientAccessContext access = new PatientAccessContext(
                PatientAccessContext.PURPOSE_INPATIENT_RECORD, null, EmrIds.text(encounter.getId()), null);
        PatientPort.PatientBasic patient = patientPort.getPatientBasic(patientId, access);
        PatientPort.AllergyProfile allergies = patientPort.getAllergies(patientId, access);
        List<String> secrets = new ArrayList<>();
        if (patient.patientName() != null) {
            secrets.add(patient.patientName());
        }
        StaffPort.DoctorBrief doctor = staffPort.getDoctor(Long.toString(job.actor().doctorId()), EmrIds.text(encounter.getAdmittingDepartmentId()));
        if (doctor.doctorName() != null) {
            secrets.add(doctor.doctorName());
        }
        if (doctor.employeeNo() != null) {
            secrets.add(doctor.employeeNo());
        }
        String instruction = EmrRedactor.redact(job.instruction(), secrets);
        String diagnosis = EmrRedactor.redact(encounter.getAdmissionDiagnosisName(), secrets);
        Retrieval retrieval = ragKnowledgeService.retrieve(instruction, encounter.getPatientId(), encounter.getId());
        List<HistoryHit> history = redactHistory(retrieval.history(), secrets);
        List<DiagnosticPort.LabResult> labs = diagnosticPort.getLabResults(EmrIds.text(encounter.getId()));
        List<DiagnosticPort.ExamReport> exams = diagnosticPort.getExamReports(EmrIds.text(encounter.getId()));
        ObjectNode input = writes.objectMapper.createObjectNode();
        input.put("encounterId", EmrIds.text(encounter.getId()));
        input.put("recordType", job.recordType());
        input.put("diagnosis", diagnosis);
        input.put("instruction", instruction);
        // 过敏三态统一判定：喂模型与 manifest 都用结论口径，不用原始状态码
        var allergyConclusion = AllergyStatusText.conclude(allergies.allergyStatus(),
                allergies.items().stream()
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
        addGenerationTools(input);
        AiStructuredResponse ai = aiPort.structured(new AiStructuredRequest(
                job.actor().traceId() + "-" + job.generationId(),
                InpatientAiScene.EMR_GENERATION,
                "1",
                input
        ));
        String warning = ai.output() == null ? "" : ai.output().path("warnings").toString();
        String draftText = ai.output() == null ? "" : ai.output().path("draftText").asText("");
        EmrTemplateEntity template = templateMapper.selectById(job.templateId());
        List<SectionView> sections = sectionsFrom(template, diagnosis, instruction, EmrRedactor.redact(draftText, secrets));
        ObjectNode manifest = writes.objectMapper.createObjectNode();
        manifest.put("ragDegraded", retrieval.degraded());
        manifest.put("ragStatus", retrieval.status().name());
        manifest.put("hasHistory", retrieval.hasHistory());
        manifest.put("degraded", retrieval.degraded());
        if (retrieval.degradeReason() != null) {
            manifest.put("degradeReason", retrieval.degradeReason());
        }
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
        if (warning != null && !warning.isBlank()) {
            manifest.put("warning", EmrRedactor.redact(warning, secrets));
        }
        String manifestJson = EmrRedactor.redact(writes.json(manifest), secrets);
        return new DraftContext(sections, manifestJson, retrieval, warning, secrets, instruction, modelNameOf(ai));
    }

    private Boolean save(Job job, DraftContext context, long startedNanos) {
        writes.refresh();
        EmrAiGenerationEntity generation = lockGeneration(job.generationId());
        if ("CANCELLED".equals(generation.getStatus())) {
            return Boolean.TRUE;
        }
        InpatientEncounterEntity encounter = requireEncounter(job.encounterId());
        assertOpen(encounter);
        EmrTemplateEntity template = templateMapper.selectById(job.templateId());
        if (template == null) {
            throw new DomainExceptions.ResourceNotFoundException("病历模板不存在");
        }
        StoredView stored = EmrTexts.store(writes.objectMapper, context.sections());
        long userId = userId(generation);
        EmrRecordEntity record;
        int versionNo;
        if (job.existingRecordId() == null) {
            record = newRecord(job, encounter, template, userId);
            versionNo = 1;
        } else {
            record = lockRecord(job.existingRecordId());
            if (!Objects.equals(record.getEncounterId(), encounter.getId())) {
                throw new DomainExceptions.ValidationException("病历不属于当前住院记录");
            }
            if (!"DRAFT".equals(record.getStatus())) {
                throw new DomainExceptions.StateConflictException("只能向未签名草稿追加 AI 版本");
            }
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
        generation.setModelName(normalizeModelName(context.modelName()));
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
        row.setExcerpt(clip(excerpt, 1000));
        row.setRagDocVersion(clip(ragVersion, 32));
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
        PatientAccessContext access = new PatientAccessContext(
                PatientAccessContext.PURPOSE_INPATIENT_RECORD, null, EmrIds.text(encounter.getId()), null);
        PatientPort.PatientBasic patient = patientPort.getPatientBasic(EmrIds.text(encounter.getPatientId()), access);
        if (patient != null && patient.patientName() != null) {
            secrets.add(patient.patientName());
        }
        if (doctor.doctorName() != null) {
            secrets.add(doctor.doctorName());
        }
        if (doctor.employeeNo() != null) {
            secrets.add(doctor.employeeNo());
        }
        return secrets;
    }

    public static String resolveSectionTitle(JsonNode node, String code) {
        String rawTitle = node == null ? "" : node.path("title").asText("").trim();
        String normalizedCode = code == null ? "" : code.trim();
        boolean hasChinese = rawTitle.matches(".*[\\u4e00-\\u9fa5].*");
        boolean englishIdentifier = rawTitle.matches("[A-Za-z][A-Za-z0-9_]*");
        if (!rawTitle.isEmpty() && !rawTitle.equals(normalizedCode)
                && (hasChinese || !englishIdentifier)) {
            return rawTitle;
        }
        return switch (normalizedCode) {
            case "chiefComplaint" -> "主诉";
            case "presentIllness" -> "现病史";
            case "pastHistory" -> "既往史";
            case "physicalExam" -> "体格检查";
            case "diagnosis", "initialDiagnosis" -> "初步诊断";
            case "admissionDiagnosis" -> "入院诊断";
            case "dischargeDiagnosis" -> "出院诊断";
            case "treatmentPlan" -> "处理计划";
            case "auxiliaryExam" -> "辅助检查";
            case "allergyHistory" -> "过敏史";
            case "diagnosticBasis" -> "诊断依据";
            case "qcSupplement" -> "质控补充说明";
            case "note" -> "病程记录";
            default -> "病历章节";
        };
    }

    private List<SectionView> sectionsFrom(EmrTemplateEntity template, String diagnosis, String instruction, String draftText) {
        List<SectionView> sections = new ArrayList<>();
        JsonNode schema = ConfigJson.read(writes.objectMapper, template.getSectionSchemaJson());
        JsonNode nodes = schema == null ? null : schema.get("sections");
        if (nodes != null && nodes.isArray() && !nodes.isEmpty()) {
            for (JsonNode node : nodes) {
                String code = node.path("code").asText("section");
                String title = resolveSectionTitle(node, code);
                sections.add(new SectionView(code, title, body(code, diagnosis, instruction)));
            }
        } else {
            for (SectionView section : EmrTexts.read(writes.objectMapper, template.getDefaultContentJson())) {
                sections.add(new SectionView(section.code(), section.title(), body(section.code(), diagnosis, instruction)));
            }
        }
        if (sections.isEmpty()) {
            sections.add(new SectionView("chiefComplaint", "主诉", body("chiefComplaint", diagnosis, instruction)));
        }
        if (draftText != null && !draftText.isBlank()) {
            List<SectionView> withDraft = new ArrayList<>();
            boolean replaced = false;
            for (SectionView section : sections) {
                if (!replaced && "presentIllness".equals(section.code())) {
                    withDraft.add(new SectionView(section.code(), section.title(), clip(draftText, 300)));
                    replaced = true;
                } else {
                    withDraft.add(section);
                }
            }
            if (!replaced) {
                withDraft.add(new SectionView("presentIllness", "现病史", clip(draftText, 300)));
            }
            return withDraft;
        }
        return sections;
    }

    private static String body(String code, String diagnosis, String instruction) {
        String safeDiagnosis = diagnosis == null || diagnosis.isBlank() ? "未提供" : diagnosis;
        if ("presentIllness".equals(code) && instruction != null && !instruction.isBlank()) {
            return "参考诊断：" + safeDiagnosis + "。医生补充：" + clip(instruction, 300);
        }
        if ("allergyHistory".equals(code)) {
            return "过敏信息以患者档案状态为准，模型未补充临床事实。";
        }
        return "参考诊断：" + safeDiagnosis + "。正文待医生确认，模型未返回可引用事实。";
    }

    private DraftContext collectConsultation(Job job) {
        ConsultationRecordEntity consultation = requireConsultation(job.consultationId());
        boolean outpatient = ConsultationRules.OUTPATIENT.equals(consultation.getEmrCategory());
        PatientAccessContext access = outpatient
                ? new PatientAccessContext(
                PatientAccessContext.PURPOSE_OUTPATIENT, null, null, EmrIds.text(consultation.getRegistrationId()))
                : new PatientAccessContext(
                PatientAccessContext.PURPOSE_INPATIENT_RECORD, null, EmrIds.text(consultation.getEncounterId()), null);
        String patientId = EmrIds.text(consultation.getPatientId());
        PatientPort.PatientBasic patient = patientPort.getPatientBasic(patientId, access);
        PatientPort.AllergyProfile allergies;
        try {
            allergies = patientPort.getAllergies(patientId, access);
            if (allergies == null) {
                allergies = new PatientPort.AllergyProfile("UNKNOWN", List.of());
            }
        } catch (RuntimeException ex) {
            allergies = new PatientPort.AllergyProfile("UNKNOWN", List.of());
        }
        // 过敏三态统一判定：状态码与明细不一致时以明细为准（如 NONE_KNOWN+待核明细按未知处理）
        var allergyConclusion = AllergyStatusText.conclude(allergies.allergyStatus(),
                allergies.items().stream()
                        .map(item -> new AllergyStatusText.Item(item.allergenName(), item.status()))
                        .toList());
        String allergyStatus = allergyConclusion.statusCode();
        List<String> secrets = new ArrayList<>();
        if (patient.patientName() != null) {
            secrets.add(patient.patientName());
        }
        String departmentId = consultation.getDepartmentId() == null ? null : Long.toString(consultation.getDepartmentId());
        StaffPort.DoctorBrief doctor = staffPort.getDoctor(Long.toString(job.actor().doctorId()), departmentId);
        if (doctor.doctorName() != null) {
            secrets.add(doctor.doctorName());
        }
        if (doctor.employeeNo() != null) {
            secrets.add(doctor.employeeNo());
        }
        String chief = redactField(consultation.getChiefComplaint(), secrets);
        String present = redactField(consultation.getPresentIllness(), secrets);
        String past = redactField(consultation.getPastHistory(), secrets);
        String exam = redactField(consultation.getPhysicalExam(), secrets);
        String diagnosis = redactField(consultation.getInitialDiagnosis(), secrets);
        String note = redactField(consultation.getNote(), secrets);
        String instruction = EmrRedactor.redact(job.instruction(), secrets);
        String retrievalQuery = chief + " " + present + " " + diagnosis + " " + instruction;
        Retrieval retrieval = ragKnowledgeService.retrieve(retrievalQuery, consultation.getPatientId(), consultation.getEncounterId());
        List<HistoryHit> history = redactHistory(retrieval.history(), secrets);
        ObjectNode input = writes.objectMapper.createObjectNode();
        input.put("consultationId", EmrIds.text(consultation.getId()));
        input.put("emrCategory", consultation.getEmrCategory());
        input.put("recordType", job.recordType());
        input.put("chiefComplaint", chief);
        input.put("presentIllness", present);
        input.put("pastHistory", past);
        input.put("physicalExam", exam);
        input.put("initialDiagnosis", diagnosis);
        input.put("note", note);
        input.put("instruction", instruction);
        input.put("allergyStatus", allergyStatus);
        input.put("allergyConclusion", allergyConclusion.headline());
        input.put("ragDegraded", retrieval.degraded());
        input.put("ragStatus", retrieval.status().name());
        input.put("hasHistory", retrieval.hasHistory());
        if (retrieval.degradeReason() != null) {
            input.put("degradeReason", retrieval.degradeReason());
        }
        var allergyItems = input.putArray("allergies");
        for (PatientPort.AllergyItem item : allergies.items()) {
            ObjectNode row = allergyItems.addObject();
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
        boolean diagnosticMissing = consultation.getEncounterId() == null;
        input.put("diagnosticMissing", diagnosticMissing);
        var labNode = input.putArray("labs");
        var examNode = input.putArray("exams");
        if (!diagnosticMissing) {
            String encounterText = EmrIds.text(consultation.getEncounterId());
            for (DiagnosticPort.LabResult lab : diagnosticPort.getLabResults(encounterText)) {
                ObjectNode item = labNode.addObject();
                item.put("itemName", EmrRedactor.redact(lab.itemName(), secrets));
                item.put("sourceLabel", lab.sourceLabel());
                item.put("verified", lab.verified());
            }
            for (DiagnosticPort.ExamReport report : diagnosticPort.getExamReports(encounterText)) {
                ObjectNode item = examNode.addObject();
                item.put("itemName", EmrRedactor.redact(report.itemName(), secrets));
                item.put("sourceLabel", report.sourceLabel());
                item.put("verified", report.verified());
            }
        }
        addGenerationTools(input);
        AiStructuredResponse ai = aiPort.structured(new AiStructuredRequest(
                job.actor().traceId() + "-" + job.generationId(),
                InpatientAiScene.EMR_GENERATION,
                "1",
                input
        ));
        String warning = ai.output() == null ? "" : ai.output().path("warnings").toString();
        String draftText = ai.output() == null ? "" : ai.output().path("draftText").asText("");
        JsonNode aiSections = aiSections(ai);
        EmrTemplateEntity template = templateMapper.selectById(job.templateId());
        List<SectionView> sections = consultationSections(
                template, consultation, secrets, draftText, aiSections, allergyStatus);
        ObjectNode manifest = writes.objectMapper.createObjectNode();
        manifest.put("ragDegraded", retrieval.degraded());
        manifest.put("ragStatus", retrieval.status().name());
        manifest.put("hasHistory", retrieval.hasHistory());
        manifest.put("degraded", retrieval.degraded());
        if (retrieval.degradeReason() != null) {
            manifest.put("degradeReason", retrieval.degradeReason());
        }
        manifest.put("allergyStatus", allergyStatus);
        manifest.put("allergyConclusion", allergyConclusion.headline());
        manifest.put("chiefComplaint", chief);
        manifest.put("presentIllness", present);
        manifest.put("pastHistory", past);
        manifest.put("physicalExam", exam);
        manifest.put("initialDiagnosis", diagnosis);
        manifest.put("note", note);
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
        if (warning != null && !warning.isBlank()) {
            manifest.put("warning", EmrRedactor.redact(warning, secrets));
        }
        String manifestJson = EmrRedactor.redact(writes.json(manifest), secrets);
        return new DraftContext(sections, manifestJson, retrieval, warning, secrets, instruction, modelNameOf(ai));
    }

    private Boolean saveConsultation(Job job, DraftContext context, long startedNanos) {
        writes.refresh();
        EmrAiGenerationEntity generation = lockGeneration(job.generationId());
        if ("CANCELLED".equals(generation.getStatus())) {
            return Boolean.TRUE;
        }
        ConsultationRecordEntity consultation = lockConsultation(job.consultationId());
        if (ConsultationRules.RECORD_SIGNED.equals(consultation.getStatus())) {
            throw new DomainExceptions.StateConflictException("问诊已签名，不能回写生成结果");
        }
        EmrTemplateEntity template = templateMapper.selectById(job.templateId());
        if (template == null) {
            throw new DomainExceptions.ResourceNotFoundException("病历模板不存在");
        }
        StoredView stored = EmrTexts.store(writes.objectMapper, context.sections());
        long userId = userId(generation);
        EmrRecordEntity existingDraft = resolveConsultationDraft(job, consultation);
        final EmrRecordEntity record;
        int versionNo;
        if (existingDraft == null) {
            record = newConsultationRecord(job, consultation, template, userId);
            versionNo = 1;
        } else {
            record = existingDraft;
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
        snapshot.setEncounterId(consultation.getEncounterId());
        snapshot.setRegistrationId(consultation.getRegistrationId());
        snapshot.setConsultationId(consultation.getId());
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
        generation.setModelName(normalizeModelName(context.modelName()));
        generation.setPromptVersion("1");
        generation.setTokenIn(Math.max(1, context.instruction().length()));
        generation.setTokenOut(Math.max(1, stored.plain().length()));
        generation.setDurationMs(duration);
        generation.setFinishedAt(writes.now());
        generation.setUpdatedBy(userId);
        PersistenceFailures.update(() -> generationMapper.updateById(generation), "生成任务冲突");
        writes.refresh();
        ConsultationRecordEntity current = lockConsultation(consultation.getId());
        if (!ConsultationRules.RECORD_SIGNED.equals(current.getStatus())) {
            current.setStatus(ConsultationRules.RECORD_GENERATED);
            current.setEmrRecordId(record.getId());
            current.setAiGenerationId(generation.getId());
            current.setUpdatedBy(userId);
            PersistenceFailures.update(() -> consultationMapper.updateById(current), "问诊记录状态冲突");
        }
        return Boolean.TRUE;
    }

    private EmrRecordEntity resolveConsultationDraft(Job job, ConsultationRecordEntity consultation) {
        if (job.existingRecordId() != null) {
            EmrRecordEntity record = lockRecord(job.existingRecordId());
            assertDraftOwned(record, consultation);
            return record;
        }
        if (consultation.getEmrRecordId() == null) {
            return null;
        }
        EmrRecordEntity linked = recordMapper.selectById(consultation.getEmrRecordId());
        if (linked == null || !"DRAFT".equals(linked.getStatus()) || linked.getArchivedAt() != null) {
            return null;
        }
        EmrRecordEntity locked = lockRecord(linked.getId());
        assertDraftOwned(locked, consultation);
        return locked;
    }

    private static void assertDraftOwned(EmrRecordEntity record, ConsultationRecordEntity consultation) {
        if (!"DRAFT".equals(record.getStatus()) || record.getArchivedAt() != null) {
            throw new DomainExceptions.StateConflictException("只能向未签名草稿追加 AI 版本");
        }
        if (ConsultationRules.OUTPATIENT.equals(consultation.getEmrCategory())) {
            if (!Objects.equals(record.getRegistrationId(), consultation.getRegistrationId())) {
                throw new DomainExceptions.ValidationException("病历不属于当前门诊问诊");
            }
            return;
        }
        if (!Objects.equals(record.getEncounterId(), consultation.getEncounterId())) {
            throw new DomainExceptions.ValidationException("病历不属于当前住院记录");
        }
    }

    private EmrRecordEntity newConsultationRecord(
            Job job,
            ConsultationRecordEntity consultation,
            EmrTemplateEntity template,
            long userId
    ) {
        LambdaQueryWrapper<EmrRecordEntity> countQuery = new LambdaQueryWrapper<EmrRecordEntity>()
                .eq(EmrRecordEntity::getRecordType, job.recordType())
                .eq(EmrRecordEntity::getRecordDate, job.recordDate());
        if (ConsultationRules.OUTPATIENT.equals(consultation.getEmrCategory())) {
            countQuery.eq(EmrRecordEntity::getRegistrationId, consultation.getRegistrationId());
        } else {
            countQuery.eq(EmrRecordEntity::getEncounterId, consultation.getEncounterId());
        }
        Long existing = recordMapper.selectCount(countQuery);
        int seq = existing == null ? 1 : existing.intValue() + 1;
        EmrRecordEntity record = new EmrRecordEntity();
        record.setVersion(0);
        record.setRecordNo("EMR" + IdWorker.getIdStr());
        record.setEncounterId(consultation.getEncounterId());
        record.setPatientId(consultation.getPatientId());
        record.setEmrCategory(consultation.getEmrCategory());
        record.setRegistrationId(consultation.getRegistrationId());
        record.setRecordType(job.recordType());
        record.setTitle(template.getName());
        record.setRecordDate(job.recordDate());
        record.setRecordSeq(seq);
        record.setTemplateId(template.getId());
        record.setTemplateVersion(template.getTemplateVersion());
        record.setAuthorDoctorId(job.actor().doctorId());
        record.setDepartmentId(consultation.getDepartmentId());
        record.setStatus("DRAFT");
        record.setCreationSource("AI_ASSISTED");
        record.setReviewStage("RESIDENT_DRAFT");
        record.setQcStatus("ON_TIME");
        record.setCreatedBy(userId);
        record.setUpdatedBy(userId);
        AiWrites.insert(() -> recordMapper.insert(record), "病历已存在");
        return record;
    }

    private GenerationTask insertQueuedConsultation(
            ActorSnapshot actor,
            ConsultationRecordEntity consultation,
            EmrTemplateEntity template,
            String recordType,
            String instruction,
            String idempotencyKey
    ) {
        EmrAiGenerationEntity row = new EmrAiGenerationEntity();
        row.setVersion(0);
        row.setGenerationNo("G" + IdWorker.getIdStr());
        row.setEncounterId(consultation.getEncounterId());
        row.setEmrCategory(consultation.getEmrCategory());
        row.setRegistrationId(consultation.getRegistrationId());
        row.setConsultationId(consultation.getId());
        row.setTemplateId(template.getId());
        row.setRecordType(recordType);
        row.setInstruction(clip(instruction, 4000));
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
        return toTask(row);
    }

    private List<SectionView> consultationSections(
            EmrTemplateEntity template,
            ConsultationRecordEntity consultation,
            List<String> secrets,
            String draftText,
            JsonNode aiSections,
            String allergyStatus
    ) {
        List<SectionView> sections = new ArrayList<>();
        JsonNode schema = template == null ? null : ConfigJson.read(writes.objectMapper, template.getSectionSchemaJson());
        JsonNode nodes = schema == null ? null : schema.get("sections");
        if (nodes != null && nodes.isArray() && !nodes.isEmpty()) {
            for (JsonNode node : nodes) {
                String code = node.path("code").asText("section");
                String title = resolveSectionTitle(node, code);
                String content = consultationSectionContent(
                        code, consultation, secrets, draftText, aiSections, allergyStatus);
                sections.add(new SectionView(code, title, content));
            }
        }
        if (sections.isEmpty()) {
            sections.add(new SectionView("chiefComplaint", "主诉", consultationSectionContent(
                    "chiefComplaint", consultation, secrets, draftText, aiSections, allergyStatus)));
            sections.add(new SectionView("presentIllness", "现病史", consultationSectionContent(
                    "presentIllness", consultation, secrets, draftText, aiSections, allergyStatus)));
            sections.add(new SectionView("pastHistory", "既往史", consultationSectionContent(
                    "pastHistory", consultation, secrets, draftText, aiSections, allergyStatus)));
            sections.add(new SectionView("physicalExam", "体格检查", consultationSectionContent(
                    "physicalExam", consultation, secrets, draftText, aiSections, allergyStatus)));
            sections.add(new SectionView("initialDiagnosis", "初步诊断", consultationSectionContent(
                    "initialDiagnosis", consultation, secrets, draftText, aiSections, allergyStatus)));
            sections.add(new SectionView("treatmentPlan", "处理计划", consultationSectionContent(
                    "treatmentPlan", consultation, secrets, draftText, aiSections, allergyStatus)));
            sections.add(new SectionView("note", "问诊备注", consultationSectionContent(
                    "note", consultation, secrets, draftText, aiSections, allergyStatus)));
        }
        return sections;
    }

    private String consultationSectionContent(
            String code,
            ConsultationRecordEntity row,
            List<String> secrets,
            String draftText,
            JsonNode aiSections,
            String allergyStatus
    ) {
        String aiDraft = redactField(draftText, secrets);
        String rowChief = redactField(row.getChiefComplaint(), secrets);
        String rowPresent = redactField(row.getPresentIllness(), secrets);
        String rowPast = redactField(row.getPastHistory(), secrets);
        String rowExam = redactField(row.getPhysicalExam(), secrets);
        String rowDiagnosis = redactField(row.getInitialDiagnosis(), secrets);
        String rowNote = redactField(row.getNote(), secrets);
        return switch (code) {
            case "chiefComplaint" -> firstNonBlank(
                    aiSectionText(aiSections, secrets, "chiefComplaint"), rowChief);
            case "presentIllness" -> firstNonBlank(
                    aiSectionText(aiSections, secrets, "presentIllness"), aiDraft, rowPresent);
            case "pastHistory" -> {
                if (ConsultationRules.INPATIENT.equals(row.getEmrCategory())
                        && ConsultationRules.blank(row.getPastHistory())) {
                    yield "";
                }
                String aiPast = aiSectionText(aiSections, secrets, "pastHistory");
                if (aiPast.isBlank() || unsafePastHistoryClaim(aiPast, allergyStatus)) {
                    yield dedupePastHistory(rowPast);
                }
                yield mergePastHistory(rowPast, aiPast);
            }
            // 医生录入的体格检查为不可变临床原值，绝对禁止 AI 改写。
            case "physicalExam" -> rowExam;
            case "diagnosis" -> firstNonBlank(
                    aiSectionText(aiSections, secrets, "diagnosis"),
                    aiSectionText(aiSections, secrets, "initialDiagnosis"),
                    rowDiagnosis);
            case "initialDiagnosis" -> firstNonBlank(
                    aiSectionText(aiSections, secrets, "initialDiagnosis"),
                    aiSectionText(aiSections, secrets, "diagnosis"),
                    rowDiagnosis);
            case "treatmentPlan" -> firstNonBlank(
                    aiSectionText(aiSections, secrets, "treatmentPlan"), rowNote);
            case "note" -> rowNote;
            default -> aiSectionText(aiSections, secrets, code);
        };
    }

    private static JsonNode aiSections(AiStructuredResponse ai) {
        if (ai == null || ai.output() == null) {
            return null;
        }
        JsonNode sections = ai.output().path("sections");
        return sections != null && sections.isObject() ? sections : null;
    }

    private static String aiSectionText(JsonNode aiSections, List<String> secrets, String code) {
        if (aiSections == null || code == null || code.isBlank()) {
            return "";
        }
        JsonNode node = aiSections.path(code);
        if (node == null || node.isMissingNode() || node.isNull() || !node.isValueNode()) {
            return "";
        }
        String text = node.asText("").trim();
        return text.isBlank() ? "" : EmrRedactor.redact(text, secrets);
    }

    /**
     * 既往史合并去重：AI 整理文本为底稿（时间轴顺序），问诊原文中未被 AI 覆盖的
     * 句子补在后面；按规范化（去空白/标点）后的句子比较，完全重复或被已有句子
     * 包含的片段丢弃，保留首次出现与原顺序，避免问诊既往史与 AI 回声重复拼接。
     */
    static String mergePastHistory(String consultationPast, String aiPast) {
        List<String> kept = new ArrayList<>();
        List<String> keptNormalized = new ArrayList<>();
        for (String source : List.of(aiPast == null ? "" : aiPast,
                consultationPast == null ? "" : consultationPast)) {
            for (String segment : splitPastHistorySegments(source)) {
                String normalized = normalizePastHistorySegment(segment);
                if (normalized.isEmpty()) {
                    continue;
                }
                boolean covered = false;
                for (String existing : keptNormalized) {
                    if (existing.equals(normalized) || existing.contains(normalized)) {
                        covered = true;
                        break;
                    }
                }
                if (!covered) {
                    kept.add(segment);
                    keptNormalized.add(normalized);
                }
            }
        }
        if (kept.isEmpty()) {
            return "";
        }
        if (kept.size() == 1) {
            return kept.get(0);
        }
        return String.join("；", kept) + "。";
    }

    static String dedupePastHistory(String text) {
        return mergePastHistory("", text);
    }

    private static List<String> splitPastHistorySegments(String text) {
        List<String> segments = new ArrayList<>();
        if (text == null || text.isBlank()) {
            return segments;
        }
        for (String part : text.split("[。；;\n]+")) {
            String segment = part.trim();
            // 去掉段首的既往史标签，避免与章节标题重复
            segment = segment.replaceFirst("^既往史[:：]\s*", "");
            if (!segment.isBlank()) {
                segments.add(segment);
            }
        }
        return segments;
    }

    private static String normalizePastHistorySegment(String segment) {
        return segment.replaceAll("[\\s，。；;、,.：:（）()【】\\[\\]\"'“”‘’·—/-]+", "")
                .toLowerCase(Locale.ROOT);
    }

    private static boolean unsafePastHistoryClaim(String text, String allergyStatus) {
        if (text == null || text.isBlank()) {
            return false;
        }
        String status = allergyStatus == null || allergyStatus.isBlank()
                ? "UNKNOWN" : allergyStatus.trim().toUpperCase(Locale.ROOT);
        if (!"UNKNOWN".equals(status)) {
            return false;
        }
        for (String forbidden : List.of(
                "无过敏", "无已知", "否认过敏", "否认药物过敏", "无药物过敏", "无食物过敏", "平素体健",
                "无既往史", "既往体健", "否认既往史", "无特殊病史", "未见特殊病史", "无其他病史")) {
            if (text.contains(forbidden)) {
                return true;
            }
        }
        return false;
    }

    private static String firstNonBlank(String... values) {
        if (values == null) {
            return "";
        }
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value;
            }
        }
        return "";
    }

    private void authorize(AuthenticatedActor actor, EmrAiGenerationEntity row) {
        WorkstationGuard.assertEmrCategoryAllowed(actor, generationCategory(row));
        if (row.getEncounterId() != null) {
            assertScope(actor, requireEncounter(row.getEncounterId()));
            return;
        }
        consultationAccess.assertGenerationVisible(actor, row.getRegistrationId(), row.getRequestedBy());
    }

    private void addGenerationTools(ObjectNode input) {
        var allowed = input.putArray("allowedTools");
        for (String name : AiToolCatalog.emrGenerationTools()) {
            if (AiToolCatalog.allowedForEmrGeneration(name)) {
                allowed.add(name);
            }
        }
    }

    private ConsultationRecordEntity requireConsultation(long id) {
        ConsultationRecordEntity row = consultationMapper.selectById(id);
        if (row == null) {
            throw new DomainExceptions.ResourceNotFoundException("问诊记录不存在");
        }
        return row;
    }

    private ConsultationRecordEntity lockConsultation(long id) {
        List<ConsultationRecordEntity> rows = consultationMapper.selectList(new LambdaQueryWrapper<ConsultationRecordEntity>()
                .eq(ConsultationRecordEntity::getId, id)
                .last("FOR UPDATE"));
        if (rows.isEmpty()) {
            throw new DomainExceptions.ResourceNotFoundException("问诊记录不存在");
        }
        return rows.get(0);
    }

    private List<String> consultationSecrets(ConsultationRecordEntity consultation, StaffPort.DoctorBrief doctor) {
        List<String> secrets = new ArrayList<>();
        boolean outpatient = ConsultationRules.OUTPATIENT.equals(consultation.getEmrCategory());
        PatientAccessContext access = outpatient
                ? new PatientAccessContext(
                PatientAccessContext.PURPOSE_OUTPATIENT, null, null, EmrIds.text(consultation.getRegistrationId()))
                : new PatientAccessContext(
                PatientAccessContext.PURPOSE_INPATIENT_RECORD, null, EmrIds.text(consultation.getEncounterId()), null);
        PatientPort.PatientBasic patient = patientPort.getPatientBasic(EmrIds.text(consultation.getPatientId()), access);
        if (patient != null && patient.patientName() != null && !patient.patientName().isBlank()) {
            secrets.add(patient.patientName());
        }
        if (doctor != null && doctor.doctorName() != null && !doctor.doctorName().isBlank()) {
            secrets.add(doctor.doctorName());
        }
        if (doctor != null && doctor.employeeNo() != null && !doctor.employeeNo().isBlank()) {
            secrets.add(doctor.employeeNo());
        }
        return secrets;
    }

    private static void requireComplete(ConsultationRecordEntity row) {
        if (ConsultationRules.INPATIENT.equals(row.getEmrCategory())) {
            if (ConsultationRules.blank(row.getChiefComplaint())
                    || ConsultationRules.blank(row.getPresentIllness())
                    || ConsultationRules.blank(row.getInitialDiagnosis())) {
                throw new DomainExceptions.AiOutputValidationException(
                        "住院问诊需填写病情变化、病情变化经过和目前诊断后方可发起 AI 生成");
            }
            return;
        }
        if (ConsultationRules.blank(row.getChiefComplaint())
                || ConsultationRules.blank(row.getPresentIllness())
                || ConsultationRules.blank(row.getPastHistory())
                || ConsultationRules.blank(row.getInitialDiagnosis())) {
            throw new DomainExceptions.AiOutputValidationException("问诊主诉、现病史、既往史和初步诊断不完整，不能生成病历");
        }
    }

    private static String recordTypeFor(String category, String raw) {
        Set<String> allowed = ConsultationRules.OUTPATIENT.equals(category) ? OUTPATIENT_TYPES : TYPES;
        return oneOf(raw, allowed, "文书类型");
    }

    private static String redactField(String value, List<String> secrets) {
        return EmrRedactor.redact(value == null ? "" : value, secrets);
    }

    private static String firstText(String preferred, String fallback) {
        if (preferred != null && !preferred.isBlank() && !"null".equals(preferred)) {
            return preferred;
        }
        return fallback;
    }

    private GenerationTask insertQueued(
            ActorSnapshot actor,
            InpatientEncounterEntity encounter,
            EmrTemplateEntity template,
            String recordType,
            LocalDate recordDate,
            String instruction,
            String idempotencyKey
    ) {
        EmrAiGenerationEntity row = new EmrAiGenerationEntity();
        row.setVersion(0);
        row.setGenerationNo("G" + IdWorker.getIdStr());
        row.setEncounterId(encounter.getId());
        row.setEmrCategory(ConsultationRules.INPATIENT);
        row.setTemplateId(template.getId());
        row.setRecordType(recordType);
        row.setInstruction(clip(instruction, 4000));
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
        return toTask(row);
    }

    private void markFailed(long generationId, RuntimeException ex) {
        try {
            writes.write(() -> {
                writes.refresh();
                EmrAiGenerationEntity row = lockGeneration(generationId);
                if ("SUCCEEDED".equals(row.getStatus()) || "CANCELLED".equals(row.getStatus())) {
                    return Boolean.TRUE;
                }
                row.setStatus("FAILED");
                row.setErrorCode(ex instanceof InpatientException inpatient ? Integer.toString(inpatient.getErrorCode().getCode()) : "GENERATION_FAILED");
                row.setErrorMessage(clip(ex.getMessage(), 500));
                row.setFinishedAt(writes.now());
                row.setUpdatedBy(userId(row));
                PersistenceFailures.update(() -> generationMapper.updateById(row), "生成任务冲突");
                return Boolean.TRUE;
            });
        } catch (RuntimeException ignored) {
            // 失败回写不能覆盖已成功的任务，也不再向外抛。
        }
    }

    private List<HistoryHit> redactHistory(List<HistoryHit> history, List<String> secrets) {
        List<HistoryHit> cleaned = new ArrayList<>();
        if (history == null) {
            return cleaned;
        }
        for (HistoryHit hit : history) {
            cleaned.add(new HistoryHit(hit.kind(), hit.ref(), EmrRedactor.redact(hit.excerpt(), secrets), hit.score(),
                    hit.recordDate(), hit.recordType(), hit.recordSeq()));
        }
        return cleaned;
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
        if (encounter == null) {
            throw new DomainExceptions.ResourceNotFoundException("住院记录不存在");
        }
        return encounter;
    }

    private EmrAiGenerationEntity requireGeneration(long id) {
        EmrAiGenerationEntity row = generationMapper.selectById(id);
        if (row == null) {
            throw new DomainExceptions.ResourceNotFoundException("生成任务不存在");
        }
        return row;
    }

    private EmrAiGenerationEntity lockGeneration(long id) {
        List<EmrAiGenerationEntity> rows = generationMapper.selectList(new LambdaQueryWrapper<EmrAiGenerationEntity>()
                .eq(EmrAiGenerationEntity::getId, id)
                .last("FOR UPDATE"));
        if (rows.isEmpty()) {
            throw new DomainExceptions.ResourceNotFoundException("生成任务不存在");
        }
        return rows.get(0);
    }

    private EmrRecordEntity lockRecord(long id) {
        List<EmrRecordEntity> rows = recordMapper.selectList(new LambdaQueryWrapper<EmrRecordEntity>()
                .eq(EmrRecordEntity::getId, id)
                .last("FOR UPDATE"));
        if (rows.isEmpty()) {
            throw new DomainExceptions.ResourceNotFoundException("病历不存在");
        }
        return rows.get(0);
    }

    private EmrTemplateEntity requireTemplate(String code, String recordType) {
        List<EmrTemplateEntity> rows = templateMapper.selectList(new LambdaQueryWrapper<EmrTemplateEntity>()
                .eq(EmrTemplateEntity::getCode, code)
                .eq(EmrTemplateEntity::getStatus, "ACTIVE")
                .eq(EmrTemplateEntity::getRecordType, recordType));
        if (rows.isEmpty()) {
            throw new DomainExceptions.ResourceNotFoundException("病历模板不存在或未启用");
        }
        return rows.get(0);
    }

    private StaffPort.DoctorBrief requireDoctor(AuthenticatedActor actor, Long departmentId) {
        StaffPort.DoctorIdentity identity;
        try {
            identity = staffPort.getDoctorByUser(actor.userId());
        } catch (DomainExceptions.ResourceNotFoundException ex) {
            throw new DomainExceptions.AccessDeniedForResourceException("当前账号没有可用的医生档案");
        }
        if (identity == null || identity.doctorId() == null || !"ACTIVE".equals(identity.status())) {
            throw new DomainExceptions.AccessDeniedForResourceException("医生未启用");
        }
        try {
            return staffPort.getDoctor(identity.doctorId(), departmentId == null ? null : Long.toString(departmentId));
        } catch (DomainExceptions.ResourceNotFoundException ex) {
            throw new DomainExceptions.AccessDeniedForResourceException("当前账号没有可用的医生档案");
        }
    }

    private static void assertOpen(InpatientEncounterEntity encounter) {
        if (!OPEN.contains(encounter.getStatus())) {
            throw new DomainExceptions.StateConflictException("当前住院状态不能生成病历");
        }
    }

    private static String generationCategory(EmrAiGenerationEntity row) {
        if (row.getEmrCategory() != null && !row.getEmrCategory().isBlank()) {
            return row.getEmrCategory();
        }
        return row.getEncounterId() != null ? ConsultationRules.INPATIENT : ConsultationRules.OUTPATIENT;
    }

    private static long userId(EmrAiGenerationEntity row) {
        return row.getCreatedBy() == null ? row.getRequestedBy() : row.getCreatedBy();
    }

    private static GenerationTask toTask(EmrAiGenerationEntity row) {
        return new GenerationTask(
                EmrIds.text(row.getId()),
                row.getGenerationNo(),
                EmrIds.text(row.getEncounterId()),
                EmrIds.text(row.getRecordId()),
                row.getRecordType(),
                row.getStatus(),
                row.getProgressStage(),
                row.getProgressPercent(),
                EmrIds.text(row.getResultVersionId()),
                row.getTokenIn(),
                row.getTokenOut(),
                row.getDurationMs(),
                row.getErrorCode(),
                row.getErrorMessage(),
                row.getModelName(),
                offset(row.getStartedAt()),
                offset(row.getFinishedAt()),
                offset(row.getCreatedAt()),
                EmrIds.text(row.getConsultationId()),
                row.getEmrCategory() == null || row.getEmrCategory().isBlank()
                        ? ConsultationRules.INPATIENT
                        : row.getEmrCategory(),
                EmrIds.text(row.getRegistrationId())
        );
    }

    private static OffsetDateTime offset(LocalDateTime time) {
        return time == null ? null : time.atOffset(ZoneOffset.UTC);
    }

    private static String oneOf(String raw, Set<String> allowed, String label) {
        if (raw == null || raw.isBlank() || !allowed.contains(raw.trim())) {
            throw new DomainExceptions.ValidationException(label + "不在允许范围内");
        }
        return raw.trim();
    }

    private static String clip(String value, int max) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.length() <= max ? trimmed : trimmed.substring(0, max);
    }

    private record Job(
            long generationId,
            Long encounterId,
            long templateId,
            String recordType,
            LocalDate recordDate,
            String instruction,
            Long existingRecordId,
            List<String> additionalSourceIds,
            ActorSnapshot actor,
            Long consultationId,
            Long registrationId,
            String emrCategory,
            Long patientId,
            Long departmentId
    ) {
    }

    private record DraftContext(
            List<SectionView> sections,
            String manifestJson,
            Retrieval retrieval,
            String warning,
            List<String> secrets,
            String instruction,
            String modelName
    ) {
    }

    private static String modelNameOf(AiStructuredResponse response) {
        return normalizeModelName(response == null ? null : response.modelVersion());
    }

    private static String normalizeModelName(String raw) {
        return AiModelNames.normalize(raw);
    }
}
