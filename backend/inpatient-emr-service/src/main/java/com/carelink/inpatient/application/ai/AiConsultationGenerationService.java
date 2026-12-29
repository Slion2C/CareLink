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
import com.carelink.inpatient.application.port.MedicationContextPort;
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
import com.carelink.inpatient.infrastructure.persistence.mapper.AiContextSnapshotMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.ConsultationRecordMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrAiGenerationMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrEvidenceMapper;
import com.carelink.inpatient.application.port.EmrRecordRepository;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrRecordVersionMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrTemplateMapper;
import com.carelink.inpatient.infrastructure.security.ActorContext;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.carelink.inpatient.infrastructure.security.TraceContext;
import com.carelink.inpatient.infrastructure.security.WorkstationGuard;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.stereotype.Service;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
@Service
public class AiConsultationGenerationService {
    final AiGenerationSectionBuilder sectionBuilder;
    final EmrAiGenerationMapper generationMapper;
    final AiContextSnapshotMapper snapshotMapper;
    final EmrRecordRepository emrRecordRepository;
    final EmrRecordVersionMapper versionMapper;
    final EmrEvidenceMapper evidenceMapper;
    final EmrTemplateMapper templateMapper;
    final PatientPort patientPort;
    final StaffPort staffPort;
    final DiagnosticPort diagnosticPort;
    final AiPort aiPort;
    final RagKnowledgeService ragKnowledgeService;
    final ConsultationRecordMapper consultationMapper;
    final ConsultationAccess consultationAccess;
    final IdempotencyGuard idempotencyGuard;
    final AiWrites writes;
    final MedicationContextPort medicationContextPort;
    public AiConsultationGenerationService( AiGenerationSectionBuilder sectionBuilder, EmrAiGenerationMapper generationMapper, AiContextSnapshotMapper snapshotMapper, EmrRecordRepository emrRecordRepository, EmrRecordVersionMapper versionMapper, EmrEvidenceMapper evidenceMapper, EmrTemplateMapper templateMapper, PatientPort patientPort, StaffPort staffPort, DiagnosticPort diagnosticPort, AiPort aiPort, RagKnowledgeService ragKnowledgeService, ConsultationRecordMapper consultationMapper, ConsultationAccess consultationAccess, IdempotencyGuard idempotencyGuard, AiWrites writes, MedicationContextPort medicationContextPort
    ) {
        this.sectionBuilder = sectionBuilder;
        this.generationMapper = generationMapper;
        this.snapshotMapper = snapshotMapper;
        this.emrRecordRepository = emrRecordRepository;
        this.versionMapper = versionMapper;
        this.evidenceMapper = evidenceMapper;
        this.templateMapper = templateMapper;
        this.patientPort = patientPort;
        this.staffPort = staffPort;
        this.diagnosticPort = diagnosticPort;
        this.aiPort = aiPort;
        this.ragKnowledgeService = ragKnowledgeService;
        this.consultationMapper = consultationMapper;
        this.consultationAccess = consultationAccess;
        this.idempotencyGuard = idempotencyGuard;
        this.writes = writes;
        this.medicationContextPort = medicationContextPort;
    }
    public ConsultationPreparation prepareQueuedConsultation(String consultationId, String idempotencyKey, GenerateEmrRequest command) {
        AuthenticatedActor actor = ActorContext.requireRole(RoleCode.DOCTOR, RoleCode.RESIDENT, RoleCode.ATTENDING, RoleCode.CHIEF);
        if (command == null) { throw new DomainExceptions.ValidationException("请求体不能为空"); }
        long consultationKey = ClinicalIds.parseId(consultationId, "问诊编号");
        ConsultationRecordEntity located = requireConsultation(consultationKey);
        WorkstationGuard.assertEmrCategoryAllowed(actor, located.getEmrCategory());
        if (command.templateCode() == null || command.templateCode().isBlank()) { throw new DomainExceptions.ValidationException("模板编码不能为空"); }
        if (command.recordDate() == null) { throw new DomainExceptions.ValidationException("病历日期不能为空"); }
        Long existing = command.existingRecordId() == null || command.existingRecordId().isBlank()
                ? null
                : ClinicalIds.parseId(command.existingRecordId(), "病历编号");
        if (existing != null) {
            EmrRecordEntity existingRecord = emrRecordRepository.selectById(existing);
            if (existingRecord != null) { WorkstationGuard.assertEmrCategoryAllowed(actor, existingRecord.getEmrCategory()); }
        }
        AtomicBoolean created = new AtomicBoolean(false);
        long[] doctorIdHolder = new long[1];
        String[] instructionHolder = new String[1];
        String[] recordTypeHolder = new String[1];
        EmrTemplateEntity[] templateHolder = new EmrTemplateEntity[1];
        List<String>[] sourcesHolder = new List[]{List.of()};
        GenerationTask queued = idempotencyGuard.execute( actor.userId(), "G-09:" + consultationKey, idempotencyKey, writes.json(command), () -> {
                    writes.refresh();
                    ConsultationRecordEntity fresh = requireConsultation(consultationKey);
                    StaffPort.DoctorBrief doctor = consultationAccess.assertCanWrite(actor, fresh);
                    if (ConsultationRules.RECORD_SIGNED.equals(fresh.getStatus())) { throw new DomainExceptions.StateConflictException("问诊已签名，不能再次生成病历"); }
                    requireComplete(fresh);
                    String recordType = recordTypeFor(fresh.getEmrCategory(), command.recordType());
                    EmrTemplateEntity template = requireTemplate(command.templateCode().trim(), recordType);
                    long doctorId = ClinicalIds.parseId(doctor.doctorId(), "医生编号");
                    List<String> secrets = consultationSecrets(fresh, doctor);
                    recordTypeHolder[0] = recordType;
                    templateHolder[0] = template;
                    String instruction = EmrRedactor.redact(command.instruction(), secrets);
                    List<String> additionalSourceIds = new ArrayList<>();
                    if (command.additionalSourceIds() != null) {
                        for (String sourceId : command.additionalSourceIds()) {
                            if (sourceId != null && !sourceId.isBlank()) { additionalSourceIds.add(EmrRedactor.redact(sourceId, secrets)); }
                        }
                    }
                    ActorSnapshot snapshot = ActorSnapshot.from(actor, doctorId, TraceContext.currentTraceId());
                    doctorIdHolder[0] = doctorId;
                    instructionHolder[0] = instruction;
                    sourcesHolder[0] = List.copyOf(additionalSourceIds);
                    GenerationTask task = writes.write(() -> insertQueuedConsultation( snapshot, fresh, template, recordType, instruction, idempotencyKey, command.recordDate(), existing, additionalSourceIds));
                    created.set(true);
                    return task;
                });
        if (created.get()) {
            long generationId = ClinicalIds.parseId(queued.generationId(), "生成任务编号");
            Job job = new Job( generationId, located.getEncounterId(), templateHolder[0].getId(), recordTypeHolder[0], command.recordDate(), instructionHolder[0], existing, sourcesHolder[0], ActorSnapshot.from(actor, doctorIdHolder[0], TraceContext.currentTraceId()), located.getId(), located.getRegistrationId(), located.getEmrCategory(), located.getPatientId(), located.getDepartmentId()
            );
            return new ConsultationPreparation(queued, job);
        }
        return new ConsultationPreparation(queued, null);
    }
    DraftContext collectConsultation(Job job) {
        ConsultationRecordEntity consultation = requireConsultation(job.consultationId());
        boolean outpatient = ConsultationRules.OUTPATIENT.equals(consultation.getEmrCategory());
        PatientAccessContext access = outpatient
                ? new PatientAccessContext( PatientAccessContext.PURPOSE_OUTPATIENT, null, null, ClinicalIds.text(consultation.getRegistrationId()))
                : new PatientAccessContext( PatientAccessContext.PURPOSE_INPATIENT_RECORD, null, ClinicalIds.text(consultation.getEncounterId()), null);
        String patientId = ClinicalIds.text(consultation.getPatientId());
        // 异步线程无 actor，本地责任回落不触发；患者基本信息仅作脱敏姓名，
        // 余组未同步本地患者时占位继续生成，不让整单失败。
        PatientPort.PatientBasic patient = patientBasicOrPlaceholder(patientId, access);
        PatientPort.AllergyProfile allergies;
        try {
            allergies = patientPort.getAllergies(patientId, access);
            if (allergies == null) { allergies = new PatientPort.AllergyProfile("UNKNOWN", List.of()); }
        } catch (RuntimeException ex) {
            allergies = new PatientPort.AllergyProfile("UNKNOWN", List.of());
        }
        // 过敏三态统一判定：状态码与明细不一致时以明细为准（如 NONE_KNOWN+待核明细按未知处理）
        var allergyConclusion = AllergyStatusText.conclude(allergies.allergyStatus(), allergies.items().stream()
                        .map(item -> new AllergyStatusText.Item(item.allergenName(), item.status()))
                        .toList());
        String allergyStatus = allergyConclusion.statusCode();
        List<String> secrets = new ArrayList<>();
        if (patient.patientName() != null) { secrets.add(patient.patientName()); }
        String departmentId = consultation.getDepartmentId() == null ? null : Long.toString(consultation.getDepartmentId());
        StaffPort.DoctorBrief doctor = staffPort.getDoctor(Long.toString(job.actor().doctorId()), null);
        if (doctor.doctorName() != null) { secrets.add(doctor.doctorName()); }
        if (doctor.employeeNo() != null) { secrets.add(doctor.employeeNo()); }
        String chief = AiGenerationSectionBuilder.redactField(consultation.getChiefComplaint(), secrets);
        String present = AiGenerationSectionBuilder.redactField(consultation.getPresentIllness(), secrets);
        String past = AiGenerationSectionBuilder.redactField(consultation.getPastHistory(), secrets);
        String exam = AiGenerationSectionBuilder.redactField(consultation.getPhysicalExam(), secrets);
        String diagnosis = AiGenerationSectionBuilder.redactField(consultation.getInitialDiagnosis(), secrets);
        String note = AiGenerationSectionBuilder.redactField(consultation.getNote(), secrets);
        String instruction = EmrRedactor.redact(job.instruction(), secrets);
        String retrievalQuery = chief + " " + present + " " + diagnosis + " " + instruction;
        Retrieval retrieval = ragKnowledgeService.retrieve(retrievalQuery, consultation.getPatientId(), consultation.getEncounterId());
        List<HistoryHit> history = AiGenerationSectionBuilder.redactHistory(retrieval.history(), secrets);
        ObjectNode input = writes.objectMapper.createObjectNode();
        input.put("consultationId", ClinicalIds.text(consultation.getId()));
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
        if (retrieval.degradeReason() != null) { input.put("degradeReason", retrieval.degradeReason()); }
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
        ObjectNode manifest = writes.objectMapper.createObjectNode();
        var examNode = input.putArray("exams");
        var labNode = input.putArray("labs");
        var outpatientExams = (outpatient || consultation.getRegistrationId() != null)
                ? medicationContextPort.findOutpatientExams(consultation.getRegistrationId(), 5)
                : List.<MedicationContextPort.OutpatientExamSnapshot>of();
        var examContext = AiMedicationContextSupport.appendOutpatientExams(examNode, manifest, outpatientExams, secrets);
        boolean diagnosticMissing = consultation.getEncounterId() == null && examContext.evidences().isEmpty();
        input.put("diagnosticMissing", diagnosticMissing);
        if (consultation.getEncounterId() != null) {
            String encounterText = ClinicalIds.text(consultation.getEncounterId());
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
        var prescriptions = (outpatient || consultation.getRegistrationId() != null)
                ? medicationContextPort.findOutpatientPrescriptions(consultation.getRegistrationId(), consultation.getPatientId(), 5)
                : List.<MedicationContextPort.OutpatientPrescriptionSnapshot>of();
        var activeOrders = consultation.getEncounterId() != null
                ? medicationContextPort.findInpatientMedicationOrders(consultation.getEncounterId(), 10)
                : List.<MedicationContextPort.InpatientMedicationOrderSnapshot>of();
        var medContext = AiMedicationContextSupport.append(input, manifest, prescriptions, activeOrders, secrets);
        List<AiMedicationContextSupport.MedicationEvidence> allEvidences = new ArrayList<>(examContext.evidences());
        allEvidences.addAll(medContext.evidences());
        AiGenerationSectionBuilder.addGenerationSections(input, new String[][]{
                {"chiefComplaint", "主诉", chief}, {"presentIllness", "现病史", present},
                {"pastHistory", "既往史", past}, {"physicalExam", "体格检查", exam},
                {"initialDiagnosis", "初步诊断", diagnosis}, {"treatmentPlan", "处理计划", note}});
        AiGenerationSectionBuilder.addGenerationTools(input);
        AiStructuredResponse ai = aiPort.structured(new AiStructuredRequest( job.actor().traceId() + "-" + job.generationId(), InpatientAiScene.EMR_GENERATION, "1", input
        ));
        String warning = ai.output() == null ? "" : ai.output().path("warnings").toString();
        String draftText = AiGenerationSectionBuilder.draftTextOf(ai);
        JsonNode aiSections = AiGenerationSectionBuilder.aiSections(ai);
        EmrTemplateEntity template = templateMapper.selectById(job.templateId());
        List<SectionView> sections = AiMedicationContextSupport.enrichSectionsWithFacts(
                sectionBuilder.consultationSections(template, consultation, secrets, draftText, aiSections, allergyStatus, medContext.summaryText()),
                examContext.summaryText(), medContext.summaryText(), aiSections, secrets);
        manifest.put("ragDegraded", retrieval.degraded());
        manifest.put("ragStatus", retrieval.status().name());
        manifest.put("hasHistory", retrieval.hasHistory());
        manifest.put("degraded", retrieval.degraded());
        if (retrieval.degradeReason() != null) { manifest.put("degradeReason", retrieval.degradeReason()); }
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
        if (warning != null && !warning.isBlank()) { manifest.put("warning", EmrRedactor.redact(warning, secrets)); }
        String manifestJson = EmrRedactor.redact(writes.json(manifest), secrets);
        return new DraftContext(sections, manifestJson, retrieval, warning, secrets, instruction, AiGenerationSectionBuilder.modelNameOf(ai), List.copyOf(allEvidences));
    }
    Boolean saveConsultation(Job job, DraftContext context, long startedNanos) {
        writes.refresh();
        EmrAiGenerationEntity generation = lockGeneration(job.generationId());
        if ("CANCELLED".equals(generation.getStatus())) { return Boolean.TRUE; }
        // 写回校验所有权令牌：已被接管的旧执行不落草稿、不覆盖新所有者结果。
        if (!AiGenerationQueueSupport.owns(generation, job.ownerToken())) { return Boolean.FALSE; }
        ConsultationRecordEntity consultation = lockConsultation(job.consultationId());
        if (ConsultationRules.RECORD_SIGNED.equals(consultation.getStatus())) { throw new DomainExceptions.StateConflictException("问诊已签名，不能回写生成结果"); }
        EmrTemplateEntity template = templateMapper.selectById(job.templateId());
        if (template == null) { throw new DomainExceptions.ResourceNotFoundException("病历模板不存在"); }
        StoredView stored = EmrTexts.store(writes.objectMapper, context.sections());
        long userId = AiGenerationSectionBuilder.userId(generation);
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
        PersistenceFailures.update(() -> emrRecordRepository.updateById(record), "病历状态冲突");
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
        generation.setModelName(AiGenerationSectionBuilder.normalizeModelName(context.modelName()));
        generation.setPromptVersion("1");
        generation.setTokenIn(Math.max(1, context.instruction().length()));
        generation.setTokenOut(Math.max(1, stored.plain().length()));
        generation.setDurationMs(duration);
        generation.setFinishedAt(writes.now());
        generation.setUpdatedBy(userId);
        PersistenceFailures.update(() -> generationMapper.updateById(generation), "生成任务冲突");
        AiGenerationQueueSupport.clearOwner(generationMapper, generation.getId());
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
        if (consultation.getEmrRecordId() == null) { return null; }
        EmrRecordEntity linked = emrRecordRepository.selectById(consultation.getEmrRecordId());
        if (linked == null || !"DRAFT".equals(linked.getStatus()) || linked.getArchivedAt() != null) { return null; }
        EmrRecordEntity locked = lockRecord(linked.getId());
        assertDraftOwned(locked, consultation);
        return locked;
    }
    private static void assertDraftOwned(EmrRecordEntity record, ConsultationRecordEntity consultation) {
        if (!"DRAFT".equals(record.getStatus()) || record.getArchivedAt() != null) { throw new DomainExceptions.StateConflictException("只能向未签名草稿追加 AI 版本"); }
        if (ConsultationRules.OUTPATIENT.equals(consultation.getEmrCategory())) {
            if (!Objects.equals(record.getRegistrationId(), consultation.getRegistrationId())) { throw new DomainExceptions.ValidationException("病历不属于当前门诊问诊"); }
            return;
        }
        if (!Objects.equals(record.getEncounterId(), consultation.getEncounterId())) { throw new DomainExceptions.ValidationException("病历不属于当前住院记录"); }
    }
    private EmrRecordEntity newConsultationRecord( Job job, ConsultationRecordEntity consultation, EmrTemplateEntity template, long userId
    ) {
        LambdaQueryWrapper<EmrRecordEntity> countQuery = new LambdaQueryWrapper<EmrRecordEntity>()
                .eq(EmrRecordEntity::getRecordType, job.recordType())
                .eq(EmrRecordEntity::getRecordDate, job.recordDate());
        if (ConsultationRules.OUTPATIENT.equals(consultation.getEmrCategory())) { countQuery.eq(EmrRecordEntity::getRegistrationId, consultation.getRegistrationId()); } else {
            countQuery.eq(EmrRecordEntity::getEncounterId, consultation.getEncounterId());
        }
        Long existing = emrRecordRepository.selectCount(countQuery);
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
        AiWrites.insert(() -> emrRecordRepository.insert(record), "病历已存在");
        return record;
    }
    private GenerationTask insertQueuedConsultation( ActorSnapshot actor, ConsultationRecordEntity consultation, EmrTemplateEntity template, String recordType, String instruction, String idempotencyKey, java.time.LocalDate recordDate, Long existingRecordId, List<String> additionalSourceIds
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
        row.setInstruction(AiGenerationSectionBuilder.clip(instruction, 4000));
        row.setRequestedBy(actor.doctorId());
        row.setPromptVersion("1");
        row.setModelName(null); // 排队中模型未定，完成后以响应 modelVersion 回填，不预标模拟
        row.setStatus("QUEUED");
        row.setProgressStage("CONTEXT");
        row.setProgressPercent(10);
        row.setIdempotencyKey(idempotencyKey);
        row.setRecordDate(recordDate);
        row.setExistingRecordId(existingRecordId);
        row.setAdditionalSourceIds(AiGenerationSectionBuilder.clip(writes.json(additionalSourceIds), 2000));
        row.setCreatedBy(ClinicalIds.parseId(actor.userId(), "操作者编号"));
        row.setUpdatedBy(row.getCreatedBy());
        AiWrites.insert(() -> generationMapper.insert(row), "生成任务已存在");
        return AiGenerationSectionBuilder.toTask(row);
    }
    private void insertEvidence(long versionId, DraftContext context, long userId) {
        EmrEvidenceEntity doctor = evidence(versionId, "chiefComplaint", "DOCTOR_INPUT", context.instruction(), null, userId);
        AiWrites.insert(() -> evidenceMapper.insert(doctor), "病历证据已存在");
        for (GuidelineHit hit : context.retrieval().guidelines()) {
            EmrEvidenceEntity row = evidence(versionId, "presentIllness", "AI_INFERENCE", hit.title(), hit.version(), userId);
            AiWrites.insert(() -> evidenceMapper.insert(row), "病历证据已存在");
        }
        for (var med : context.medicationEvidences()) {
            EmrEvidenceEntity row = evidence(versionId, med.sectionCode(), med.sourceType(), med.summary(), null, userId);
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
    private ConsultationRecordEntity requireConsultation(long id) {
        ConsultationRecordEntity row = consultationMapper.selectById(id);
        if (row == null) { throw new DomainExceptions.ResourceNotFoundException("问诊记录不存在"); }
        return row;
    }
    private ConsultationRecordEntity lockConsultation(long id) {
        List<ConsultationRecordEntity> rows = consultationMapper.selectList(new LambdaQueryWrapper<ConsultationRecordEntity>()
                .eq(ConsultationRecordEntity::getId, id)
                .last("FOR UPDATE"));
        if (rows.isEmpty()) { throw new DomainExceptions.ResourceNotFoundException("问诊记录不存在"); }
        return rows.get(0);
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
    private List<String> consultationSecrets(ConsultationRecordEntity consultation, StaffPort.DoctorBrief doctor) {
        List<String> secrets = new ArrayList<>();
        boolean outpatient = ConsultationRules.OUTPATIENT.equals(consultation.getEmrCategory());
        PatientAccessContext access = outpatient
                ? new PatientAccessContext( PatientAccessContext.PURPOSE_OUTPATIENT, null, null, ClinicalIds.text(consultation.getRegistrationId()))
                : new PatientAccessContext( PatientAccessContext.PURPOSE_INPATIENT_RECORD, null, ClinicalIds.text(consultation.getEncounterId()), null);
        PatientPort.PatientBasic patient = patientBasicOrPlaceholder(ClinicalIds.text(consultation.getPatientId()), access);
        if (patient != null && patient.patientName() != null && !patient.patientName().isBlank()) { secrets.add(patient.patientName()); }
        if (doctor != null && doctor.doctorName() != null && !doctor.doctorName().isBlank()) { secrets.add(doctor.doctorName()); }
        if (doctor != null && doctor.employeeNo() != null && !doctor.employeeNo().isBlank()) { secrets.add(doctor.employeeNo()); }
        return secrets;
    }
    private static void requireComplete(ConsultationRecordEntity row) {
        if (ConsultationRules.INPATIENT.equals(row.getEmrCategory())) {
            if (ConsultationRules.blank(row.getChiefComplaint())
                    || ConsultationRules.blank(row.getPresentIllness())
                    || ConsultationRules.blank(row.getInitialDiagnosis())) {
                throw new DomainExceptions.AiOutputValidationException( "住院问诊需填写病情变化、病情变化经过和目前诊断后方可发起 AI 生成");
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
        Set<String> allowed = ConsultationRules.OUTPATIENT.equals(category) ? AiGenerationSectionBuilder.OUTPATIENT_TYPES : AiGenerationSectionBuilder.TYPES;
        return AiGenerationSectionBuilder.oneOf(raw, allowed, "文书类型");
    }
    private EmrAiGenerationEntity lockGeneration(long id) {
        List<EmrAiGenerationEntity> rows = generationMapper.selectList(new LambdaQueryWrapper<EmrAiGenerationEntity>()
                .eq(EmrAiGenerationEntity::getId, id)
                .last("FOR UPDATE"));
        if (rows.isEmpty()) { throw new DomainExceptions.ResourceNotFoundException("生成任务不存在"); }
        return rows.get(0);
    }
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
}
