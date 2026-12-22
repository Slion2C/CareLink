package com.carelink.inpatient.application.ai;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.carelink.inpatient.application.ai.AiModels.ToolDescriptor;
import com.carelink.inpatient.application.ai.RagRanking.GuidelineHit;
import com.carelink.inpatient.application.ai.RagRanking.HistoryHit;
import com.carelink.inpatient.application.ai.RagRanking.Retrieval;
import com.carelink.inpatient.application.ai.AiModels.ToolExecuteRequest;
import com.carelink.inpatient.application.ai.AiModels.ToolExecutionResult;
import com.carelink.inpatient.application.allergy.AllergyStatusText;
import com.carelink.inpatient.application.config.ConfigJson;
import com.carelink.inpatient.application.emr.ClinicalAccess;
import com.carelink.inpatient.application.emr.EmrArchiveModels.ArchiveEmrRequest;
import com.carelink.inpatient.application.emr.EmrArchiveModels.ArchiveProposal;
import com.carelink.inpatient.application.emr.EmrArchiveModels.ArchiveResult;
import com.carelink.inpatient.application.emr.EmrArchiveService;
import com.carelink.inpatient.application.emr.EmrIds;
import com.carelink.inpatient.application.emr.EmrModels.ValidationIssue;
import com.carelink.inpatient.application.emr.EmrRedactor;
import com.carelink.inpatient.application.emr.EmrValidation;
import com.carelink.inpatient.domain.exception.ErrorCode;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.idempotency.IdempotencyGuard;
import com.carelink.inpatient.infrastructure.integration.port.DiagnosticPort;
import com.carelink.inpatient.infrastructure.integration.port.OutpatientPort;
import com.carelink.inpatient.infrastructure.integration.port.PatientPort;
import com.carelink.inpatient.infrastructure.integration.port.StaffPort;
import com.carelink.inpatient.infrastructure.integration.port.PatientPort.PatientAccessContext;
import com.carelink.inpatient.infrastructure.integration.port.PharmacyPort;
import com.carelink.inpatient.infrastructure.persistence.entity.AiToolCallEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.ConsultationRecordEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.BedEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrConflictEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrRecordEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrRecordVersionEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrTemplateEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.OrderExecutionPlanEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientEncounterEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientOrderEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.OrderItemEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.WardEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.AiToolCallMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.ConsultationRecordMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.BedMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrConflictMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrRecordMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrRecordVersionMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrTemplateMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.OrderExecutionPlanMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientEncounterMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientOrderMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.OrderItemMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.WardMapper;
import com.carelink.inpatient.infrastructure.security.ActorContext;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.carelink.inpatient.infrastructure.security.TraceContext;
import com.carelink.inpatient.infrastructure.security.WorkstationGuard;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

@Service
public class AiToolService {

    private static final String REDACTED_AUDIT = "{\"redacted\":true}";
    private static final Set<String> ARCHIVE_TOOL_NAMES = Set.of(
            "emr_archive", "propose_emr_archive", "archive_emr_record");

    private final EmrArchiveService archiveService;
    private final InpatientEncounterMapper encounterMapper;
    private final WardMapper wardMapper;
    private final BedMapper bedMapper;
    private final InpatientOrderMapper orderMapper;
    private final OrderItemMapper orderItemMapper;
    private final EmrRecordMapper recordMapper;
    private final ConsultationRecordMapper consultationMapper;
    private final EmrRecordVersionMapper versionMapper;
    private final EmrTemplateMapper templateMapper;
    private final AiToolCallMapper toolCallMapper;
    private final PatientPort patientPort;
    private final OutpatientPort outpatientPort;
    private final StaffPort staffPort;
    private final DiagnosticPort diagnosticPort;
    private final PharmacyPort pharmacyPort;
    private final RagKnowledgeService ragKnowledgeService;
    private final OrderExecutionPlanMapper planMapper;
    private final EmrConflictMapper conflictMapper;
    private final Clock clock;
    private final IdempotencyGuard idempotencyGuard;
    private final AiWrites writes;

    public AiToolService(
            EmrArchiveService archiveService,
            InpatientEncounterMapper encounterMapper,
            WardMapper wardMapper,
            BedMapper bedMapper,
            InpatientOrderMapper orderMapper,
            OrderItemMapper orderItemMapper,
            EmrRecordMapper recordMapper,
            ConsultationRecordMapper consultationMapper,
            EmrRecordVersionMapper versionMapper,
            EmrTemplateMapper templateMapper,
            AiToolCallMapper toolCallMapper,
            PatientPort patientPort,
            OutpatientPort outpatientPort,
            StaffPort staffPort,
            DiagnosticPort diagnosticPort,
            PharmacyPort pharmacyPort,
            RagKnowledgeService ragKnowledgeService,
            OrderExecutionPlanMapper planMapper,
            EmrConflictMapper conflictMapper,
            Clock clock,
            IdempotencyGuard idempotencyGuard,
            AiWrites writes
    ) {
        this.archiveService = archiveService;
        this.encounterMapper = encounterMapper;
        this.wardMapper = wardMapper;
        this.bedMapper = bedMapper;
        this.orderMapper = orderMapper;
        this.orderItemMapper = orderItemMapper;
        this.recordMapper = recordMapper;
        this.consultationMapper = consultationMapper;
        this.versionMapper = versionMapper;
        this.templateMapper = templateMapper;
        this.toolCallMapper = toolCallMapper;
        this.patientPort = patientPort;
        this.outpatientPort = outpatientPort;
        this.staffPort = staffPort;
        this.diagnosticPort = diagnosticPort;
        this.pharmacyPort = pharmacyPort;
        this.ragKnowledgeService = ragKnowledgeService;
        this.planMapper = planMapper;
        this.conflictMapper = conflictMapper;
        this.clock = clock;
        this.idempotencyGuard = idempotencyGuard;
        this.writes = writes;
    }

    public void assertEmrGenerationAllowed(String toolName) {
        if (!AiToolCatalog.allowedForEmrGeneration(toolName)) {
            throw new DomainExceptions.AccessDeniedForResourceException("EMR_GENERATION 场景不允许调用该工具");
        }
    }

    public List<ToolDescriptor> list() {
        ActorContext.requireRole(
                RoleCode.RESIDENT, RoleCode.ATTENDING, RoleCode.CHIEF,
                RoleCode.NURSE, RoleCode.HEAD_NURSE, RoleCode.QC_OFFICER, RoleCode.ADMIN);
        return AiToolCatalog.tools();
    }

    public ToolExecutionResult execute(String toolName, String idempotencyKey, ToolExecuteRequest command) {
        ToolDescriptor tool = AiToolCatalog.require(toolName);
        AuthenticatedActor actor = ActorContext.requireRole(
                RoleCode.RESIDENT, RoleCode.ATTENDING, RoleCode.CHIEF,
                RoleCode.NURSE, RoleCode.HEAD_NURSE, RoleCode.QC_OFFICER, RoleCode.ADMIN);
        if (command == null) {
            throw new DomainExceptions.ValidationException("请求体不能为空");
        }
        if (ARCHIVE_TOOL_NAMES.contains(toolName)) {
            guardArchiveTool(actor, command);
        }
        if (tool == null) {
            auditUnknown(actor, toolName, command);
            throw new DomainExceptions.ResourceNotFoundException("AI 工具不存在");
        }
        return idempotencyGuard.execute(actor.userId(), "K-02:" + tool.name(), idempotencyKey, writes.json(command), () ->
                executeBody(actor, tool, idempotencyKey, command));
    }

    private ToolExecutionResult executeBody(
            AuthenticatedActor actor,
            ToolDescriptor tool,
            String idempotencyKey,
            ToolExecuteRequest command
    ) {
        long started = System.nanoTime();
        Map<String, Object> args = command.args() == null ? Map.of() : command.args();
        try {
            requireSchema(tool, args);
            ToolExecutionResult result = switch (tool.name()) {
                case "get_patient_context" -> succeeded(tool, actor, command, patientContext(actor, command), started);
                case "get_outpatient_history" -> succeeded(tool, actor, command, outpatientHistory(actor, command), started);
                case "get_active_orders" -> succeeded(tool, actor, command, activeOrders(actor, command), started);
                case "get_diagnostic_results" -> succeeded(tool, actor, command, diagnostics(actor, command), started);
                case "get_drug_info" -> succeeded(tool, actor, command, drugInfo(args), started);
                case "get_emr_history" -> {
                    RedactedBody history = emrHistory(actor, args);
                    yield succeeded(tool, actor, command, history.body(), started, history.secrets());
                }
                case "get_emr_template" -> succeeded(tool, actor, command, emrTemplate(args), started);
                case "search_rag_knowledge" -> {
                    RedactedBody knowledge = searchKnowledge(actor, args);
                    yield succeeded(tool, actor, command, knowledge.body(), started, knowledge.secrets());
                }
                case "validate_emr_draft" -> succeeded(tool, actor, command, validateDraft(actor, args), started);
                case "get_bed_candidates" -> succeeded(tool, actor, command, beds(actor, command), started);
                case "propose_emr_archive" -> propose(actor, command, args);
                case "archive_emr_record" -> commitArchive(command, args, idempotencyKey);
                default -> throw new DomainExceptions.ResourceNotFoundException("AI 工具不存在");
            };
            return result;
        } catch (DomainExceptions.ConfirmationRequiredException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            auditFailure(actor, tool, command, ex, started);
            throw ex;
        }
    }

    private ToolExecutionResult propose(AuthenticatedActor actor, ToolExecuteRequest command, Map<String, Object> args) {
        long recordId = EmrIds.parse(text(args.get("recordId")), "病历编号");
        EmrRecordEntity record = recordMapper.selectById(recordId);
        if (record == null) {
            throw new DomainExceptions.ResourceNotFoundException("病历不存在");
        }
        WorkstationGuard.assertEmrCategoryAllowed(actor, record.getEmrCategory());
        String encounterText = null;
        if (!ClinicalAccess.outpatient(record)) {
            String supplied = suppliedEncounter(command, args);
            long encounterId;
            if (supplied == null) {
                if (record.getEncounterId() == null) {
                    throw new DomainExceptions.ValidationException("住院编号不能为空");
                }
                encounterId = record.getEncounterId();
            } else {
                encounterId = EmrIds.parse(supplied, "住院编号");
                if (!Objects.equals(record.getEncounterId(), encounterId)) {
                    throw new DomainExceptions.ValidationException("病历不属于当前住院记录");
                }
            }
            scoped(actor, encounterId);
            encounterText = Long.toString(encounterId);
        }
        ArchiveProposal proposal = archiveService.propose(
                encounterText,
                text(args.get("recordId")),
                text(args.get("versionId")),
                text(args.get("archiveType"))
        );
        return new ToolExecutionResult(
                "propose_emr_archive",
                proposal.status(),
                Map.of("recordId", text(args.get("recordId")), "versionId", text(args.get("versionId"))),
                true,
                proposal.confirmationId(),
                proposal.toolCallId(),
                "归档需要医生确认"
        );
    }

    private ToolExecutionResult commitArchive(ToolExecuteRequest command, Map<String, Object> args, String idempotencyKey) {
        ArchiveResult archived = archiveService.archive(
                text(args.get("recordId")),
                idempotencyKey,
                new ArchiveEmrRequest(
                        text(args.get("versionId")),
                        confirmationOf(command, args),
                        text(args.get("archiveType"))
                ),
                false
        );
        return new ToolExecutionResult(
                "archive_emr_record",
                "SUCCEEDED",
                archived,
                false,
                null,
                archived.toolCallId(),
                "归档已提交"
        );
    }

    private Map<String, Object> patientContext(AuthenticatedActor actor, ToolExecuteRequest command) {
        InpatientEncounterEntity encounter = scoped(actor, encounterId(command, command.args()));
        String patientId = EmrIds.text(encounter.getPatientId());
        PatientAccessContext access = new PatientAccessContext(
                PatientAccessContext.PURPOSE_INPATIENT_RECORD, null, EmrIds.text(encounter.getId()), null);
        PatientPort.PatientBasic patient = patientPort.getPatientBasic(patientId, access);
        PatientPort.AllergyProfile allergies = patientPort.getAllergies(patientId, access);
        List<String> secrets = List.of(patient.patientName() == null ? "" : patient.patientName());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("encounterId", EmrIds.text(encounter.getId()));
        body.put("patientId", patientId);
        body.put("gender", patient.gender());
        body.put("age", patient.age());
        body.put("allergyStatus", allergies.allergyStatus());
        List<Map<String, String>> items = new ArrayList<>();
        for (PatientPort.AllergyItem item : allergies.items()) {
            Map<String, String> row = new LinkedHashMap<>();
            row.put("allergen", EmrRedactor.redact(item.allergenName(), secrets));
            row.put("severity", item.severity());
            row.put("status", item.status());
            row.put("statusLabel", AllergyStatusText.label(item.status()));
            items.add(row);
        }
        body.put("allergies", items);
        body.put("departmentId", EmrIds.text(encounter.getAdmittingDepartmentId()));
        return body;
    }

    private Map<String, Object> outpatientHistory(AuthenticatedActor actor, ToolExecuteRequest command) {
        InpatientEncounterEntity encounter = scoped(actor, encounterId(command, command.args()));
        if (encounter.getSourceRegistrationId() == null) {
            return Map.of("called", false, "items", List.of());
        }
        OutpatientPort.RegistrationSummary summary = outpatientPort.getRegistrationSummary(
                EmrIds.text(encounter.getSourceRegistrationId()), EmrIds.text(encounter.getPatientId()));
        return Map.of(
                "called", true,
                "registrationId", summary.registrationId(),
                "status", summary.status(),
                "departmentId", summary.departmentId()
        );
    }

    private Map<String, Object> activeOrders(AuthenticatedActor actor, ToolExecuteRequest command) {
        long encounterId = encounterId(command, command.args());
        scoped(actor, encounterId);
        List<InpatientOrderEntity> orders = orderMapper.selectList(new LambdaQueryWrapper<InpatientOrderEntity>()
                .eq(InpatientOrderEntity::getEncounterId, encounterId)
                .eq(InpatientOrderEntity::getStatus, "ACTIVE"));
        List<Map<String, Object>> rows = new ArrayList<>();
        for (InpatientOrderEntity order : orders) {
            List<String> names = orderItemMapper.selectList(new LambdaQueryWrapper<OrderItemEntity>()
                            .eq(OrderItemEntity::getOrderId, order.getId())).stream()
                    .map(OrderItemEntity::getItemName)
                    .toList();
            List<OrderExecutionPlanEntity> plans = planMapper.selectList(new LambdaQueryWrapper<OrderExecutionPlanEntity>()
                    .eq(OrderExecutionPlanEntity::getOrderId, order.getId()));
            Map<String, Integer> byStatus = new LinkedHashMap<>();
            for (OrderExecutionPlanEntity plan : plans) {
                String status = plan.getStatus() == null || plan.getStatus().isBlank() ? "UNKNOWN" : plan.getStatus();
                byStatus.merge(status, 1, Integer::sum);
            }
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("orderId", EmrIds.text(order.getId()));
            row.put("orderType", order.getOrderType());
            row.put("items", names);
            row.put("executionPlans", Map.of("total", plans.size(), "byStatus", byStatus));
            rows.add(row);
        }
        return Map.of("orders", rows);
    }

    private Map<String, Object> diagnostics(AuthenticatedActor actor, ToolExecuteRequest command) {
        long encounterId = encounterId(command, command.args());
        scoped(actor, encounterId);
        String id = Long.toString(encounterId);
        List<Map<String, Object>> labs = new ArrayList<>();
        for (DiagnosticPort.LabResult lab : diagnosticPort.getLabResults(id)) {
            labs.add(Map.of(
                    "itemName", lab.itemName(),
                    "sourceLabel", lab.sourceLabel(),
                    "verified", lab.verified()
            ));
        }
        List<Map<String, Object>> exams = new ArrayList<>();
        for (DiagnosticPort.ExamReport exam : diagnosticPort.getExamReports(id)) {
            exams.add(Map.of(
                    "itemName", exam.itemName() == null ? "" : exam.itemName(),
                    "sourceLabel", exam.sourceLabel(),
                    "verified", exam.verified()
            ));
        }
        return Map.of("labs", labs, "exams", exams, "note", "结果未标注为已核实，不能写成检验通过");
    }

    private RedactedBody emrHistory(AuthenticatedActor actor, Map<String, Object> args) {
        String patientText = text(args.get("patientId"));
        String encounterText = text(args.get("encounterId"));
        boolean patientBlank = patientText == null || patientText.isBlank();
        boolean encounterBlank = encounterText == null || encounterText.isBlank();
        if (patientBlank && encounterBlank) {
            throw new DomainExceptions.ValidationException("patientId 或 encounterId 至少提供一项");
        }
        long patientId;
        List<String> secrets = new ArrayList<>();
        if (!encounterBlank) {
            InpatientEncounterEntity encounter = scoped(actor, EmrIds.parse(encounterText, "住院编号"));
            if (encounter.getPatientId() == null) {
                throw new DomainExceptions.StateConflictException("住院记录缺少患者");
            }
            if (!patientBlank && !patientText.equals(EmrIds.text(encounter.getPatientId()))) {
                throw new DomainExceptions.AccessDeniedForResourceException("患者与住院记录不匹配");
            }
            patientId = encounter.getPatientId();
            secrets.addAll(encounterSecrets(encounter.getId()));
        } else {
            patientId = EmrIds.parse(patientText, "患者编号");
            secrets.addAll(assertPatientHistoryReadable(actor, patientId));
        }
        List<EmrRecordEntity> records = recordMapper.selectList(new LambdaQueryWrapper<EmrRecordEntity>()
                .eq(EmrRecordEntity::getPatientId, patientId)
                .ne(EmrRecordEntity::getStatus, "VOID")
                .orderByDesc(EmrRecordEntity::getRecordDate)
                .orderByDesc(EmrRecordEntity::getId)
                .last("LIMIT 5"));
        List<Map<String, Object>> items = new ArrayList<>();
        for (EmrRecordEntity record : records) {
            String excerpt = record.getTitle() == null ? "" : record.getTitle();
            if (record.getCurrentVersionId() != null) {
                EmrRecordVersionEntity version = versionMapper.selectById(record.getCurrentVersionId());
                if (version != null && version.getPlainText() != null && !version.getPlainText().isBlank()) {
                    excerpt = version.getPlainText();
                }
            }
            if (excerpt.length() > 180) {
                excerpt = excerpt.substring(0, 180);
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("recordId", EmrIds.text(record.getId()));
            item.put("recordType", record.getRecordType());
            item.put("recordDate", record.getRecordDate() == null ? null : record.getRecordDate().toString());
            item.put("status", record.getStatus());
            item.put("summary", EmrRedactor.redact(excerpt, secrets));
            items.add(item);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("patientId", Long.toString(patientId));
        body.put("items", items);
        return new RedactedBody(body, secrets);
    }

    private List<String> assertPatientHistoryReadable(AuthenticatedActor actor, long patientId) {
        String patientText = Long.toString(patientId);
        if (actor.hasRole(RoleCode.ADMIN) || actor.hasRole(RoleCode.QC_OFFICER)) {
            PatientAccessContext context = new PatientAccessContext(
                    PatientAccessContext.PURPOSE_INPATIENT_APPLICATION, null, null, null);
            requireVerified(patientText, context);
            return patientSecrets(actor, patientText, context);
        }
        PatientAccessContext gate = new PatientAccessContext(
                PatientAccessContext.PURPOSE_INPATIENT_APPLICATION, null, null, null);
        requireVerified(patientText, gate);
        PatientAccessContext linked = readableContext(actor, patientId);
        if (linked == null) {
            throw new DomainExceptions.AccessDeniedForResourceException("无权读取该患者的病历摘要");
        }
        requireVerified(patientText, linked);
        return patientSecrets(actor, patientText, linked);
    }

    private void requireVerified(String patientId, PatientAccessContext context) {
        PatientPort.AccessCheckResult result;
        try {
            result = patientPort.verifyAccess(patientId, context);
        } catch (DomainExceptions.AccessDeniedForResourceException ex) {
            throw ex;
        } catch (DomainExceptions.ExternalServiceException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            throw new DomainExceptions.AccessDeniedForResourceException("患者访问校验失败");
        }
        if (result == null || !result.allowed() || result.patientId() == null || !patientId.equals(result.patientId())) {
            throw new DomainExceptions.AccessDeniedForResourceException("无权读取该患者的病历摘要");
        }
    }

    private PatientAccessContext readableContext(AuthenticatedActor actor, long patientId) {
        List<InpatientEncounterEntity> encounters = encounterMapper.selectList(new LambdaQueryWrapper<InpatientEncounterEntity>()
                .eq(InpatientEncounterEntity::getPatientId, patientId)
                .last("LIMIT 50"));
        for (InpatientEncounterEntity encounter : encounters) {
            try {
                scoped(actor, encounter.getId());
                return new PatientAccessContext(
                        PatientAccessContext.PURPOSE_INPATIENT_RECORD, null, EmrIds.text(encounter.getId()), null);
            } catch (DomainExceptions.AccessDeniedForResourceException ex) {
                // 当前角色看不到这条住院记录。
            }
        }
        StaffPort.DoctorBrief doctor = currentDoctor(actor);
        if (doctor == null) {
            return null;
        }
        long doctorId = EmrIds.parse(doctor.doctorId(), "医生编号");
        List<ConsultationRecordEntity> consultations = consultationMapper.selectList(new LambdaQueryWrapper<ConsultationRecordEntity>()
                .eq(ConsultationRecordEntity::getPatientId, patientId)
                .eq(ConsultationRecordEntity::getEmrCategory, "OUTPATIENT")
                .last("LIMIT 20"));
        for (ConsultationRecordEntity consultation : consultations) {
            if (consultation.getRegistrationId() == null || !Objects.equals(consultation.getDoctorId(), doctorId)) {
                continue;
            }
            if (!serves(doctor, consultation.getDepartmentId())) {
                continue;
            }
            return new PatientAccessContext(
                    PatientAccessContext.PURPOSE_OUTPATIENT, null, null, EmrIds.text(consultation.getRegistrationId()));
        }
        List<EmrRecordEntity> records = recordMapper.selectList(new LambdaQueryWrapper<EmrRecordEntity>()
                .eq(EmrRecordEntity::getPatientId, patientId)
                .and(query -> query.eq(EmrRecordEntity::getEmrCategory, "OUTPATIENT")
                        .or()
                        .isNull(EmrRecordEntity::getEncounterId))
                .last("LIMIT 20"));
        for (EmrRecordEntity record : records) {
            if (record.getRegistrationId() == null || !serves(doctor, record.getDepartmentId())) {
                continue;
            }
            if (!Objects.equals(record.getAuthorDoctorId(), doctorId) && !Objects.equals(record.getSignedBy(), doctorId)) {
                continue;
            }
            return new PatientAccessContext(
                    PatientAccessContext.PURPOSE_OUTPATIENT, null, null, EmrIds.text(record.getRegistrationId()));
        }
        return null;
    }

    private List<String> patientSecrets(AuthenticatedActor actor, String patientId, PatientAccessContext context) {
        PatientPort.PatientBasic patient = patientPort.getPatientBasic(patientId, context);
        List<String> secrets = new ArrayList<>();
        if (patient != null && patient.patientName() != null && !patient.patientName().isBlank()) {
            secrets.add(patient.patientName());
        }
        StaffPort.DoctorBrief doctor = currentDoctor(actor);
        if (doctor != null && doctor.doctorName() != null && !doctor.doctorName().isBlank()) {
            secrets.add(doctor.doctorName());
        }
        if (doctor != null && doctor.employeeNo() != null && !doctor.employeeNo().isBlank()) {
            secrets.add(doctor.employeeNo());
        }
        return secrets;
    }

    private StaffPort.DoctorBrief currentDoctor(AuthenticatedActor actor) {
        if (!actor.hasRole(RoleCode.RESIDENT) && !actor.hasRole(RoleCode.ATTENDING) && !actor.hasRole(RoleCode.CHIEF)) {
            return null;
        }
        try {
            StaffPort.DoctorIdentity identity = staffPort.getDoctorByUser(actor.userId());
            if (identity == null || identity.doctorId() == null || !"ACTIVE".equals(identity.status())) {
                return null;
            }
            return staffPort.getDoctor(identity.doctorId(), null);
        } catch (RuntimeException ex) {
            return null;
        }
    }

    private static boolean serves(StaffPort.DoctorBrief doctor, Long departmentId) {
        if (doctor == null || departmentId == null || doctor.departments() == null) {
            return false;
        }
        String expected = Long.toString(departmentId);
        for (StaffPort.DoctorDepartment department : doctor.departments()) {
            if (department != null && expected.equals(department.departmentId())) {
                return true;
            }
        }
        return false;
    }

    private Map<String, Object> emrTemplate(Map<String, Object> args) {
        String recordType = text(args.get("recordType"));
        if (recordType == null || recordType.isBlank()) {
            throw new DomainExceptions.ValidationException("recordType 不能为空");
        }
        String templateCode = text(args.get("templateCode"));
        LambdaQueryWrapper<EmrTemplateEntity> query = new LambdaQueryWrapper<EmrTemplateEntity>()
                .eq(EmrTemplateEntity::getStatus, "ACTIVE")
                .eq(EmrTemplateEntity::getRecordType, recordType);
        if (templateCode != null && !templateCode.isBlank()) {
            query.eq(EmrTemplateEntity::getCode, templateCode);
        }
        List<EmrTemplateEntity> rows = templateMapper.selectList(query);
        if (rows.isEmpty()) {
            throw new DomainExceptions.ResourceNotFoundException("病历模板不存在或未启用");
        }
        EmrTemplateEntity template = rows.get(0);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("templateId", EmrIds.text(template.getId()));
        body.put("code", template.getCode());
        body.put("recordType", template.getRecordType());
        body.put("name", template.getName());
        body.put("templateVersion", template.getTemplateVersion());
        body.put("sectionSchema", ConfigJson.read(writes.objectMapper, template.getSectionSchemaJson()));
        return body;
    }

    private RedactedBody searchKnowledge(AuthenticatedActor actor, Map<String, Object> args) {
        String query = text(args.get("query"));
        if (query == null || query.isBlank()) {
            throw new DomainExceptions.ValidationException("query 不能为空");
        }
        String patientText = text(args.get("patientId"));
        String encounterText = text(args.get("encounterId"));
        Long patientId = patientText == null || patientText.isBlank() ? null : EmrIds.parse(patientText, "患者编号");
        Long encounterId = null;
        List<String> secrets = new ArrayList<>();
        if (encounterText != null && !encounterText.isBlank()) {
            InpatientEncounterEntity encounter = scoped(actor, EmrIds.parse(encounterText, "住院编号"));
            encounterId = encounter.getId();
            if (patientId != null && encounter.getPatientId() != null && !patientId.equals(encounter.getPatientId())) {
                throw new DomainExceptions.AccessDeniedForResourceException("患者与住院记录不匹配");
            }
            if (patientId == null) {
                patientId = encounter.getPatientId();
            }
            secrets.addAll(encounterSecrets(encounter.getId()));
        } else if (patientId != null) {
            secrets.addAll(assertPatientHistoryReadable(actor, patientId));
        }
        Retrieval retrieval = ragKnowledgeService.retrieve(query, patientId, encounterId);
        List<Map<String, Object>> guidelines = new ArrayList<>();
        for (GuidelineHit hit : retrieval.guidelines()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("docCode", hit.docCode());
            item.put("version", hit.version());
            item.put("title", EmrRedactor.redact(hit.title(), secrets));
            item.put("score", hit.score());
            guidelines.add(item);
        }
        List<Map<String, Object>> history = new ArrayList<>();
        List<HistoryHit> hits = retrieval.history() == null ? List.of() : retrieval.history();
        int limit = Math.min(5, hits.size());
        for (int i = 0; i < limit; i++) {
            HistoryHit hit = hits.get(i);
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("kind", hit.kind());
            item.put("ref", hit.ref());
            item.put("excerpt", EmrRedactor.redact(hit.excerpt(), secrets));
            item.put("score", hit.score());
            history.add(item);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("degraded", retrieval.degraded());
        body.put("degradeReason", retrieval.degradeReason());
        body.put("guidelines", guidelines);
        body.put("history", history);
        return new RedactedBody(body, secrets);
    }

    private Map<String, Object> drugInfo(Map<String, Object> args) {
        PharmacyPort.DrugInfo drug = pharmacyPort.getDrug(text(args.get("drugId")));
        return Map.of(
                "drugId", drug.drugId(),
                "drugName", drug.drugName(),
                "sourceLabel", drug.sourceLabel(),
                "verified", drug.verified()
        );
    }

    private Map<String, Object> validateDraft(AuthenticatedActor actor, Map<String, Object> args) {
        long recordId = EmrIds.parse(text(args.get("recordId")), "病历编号");
        EmrRecordEntity record = recordMapper.selectById(recordId);
        if (record == null) {
            throw new DomainExceptions.ResourceNotFoundException("病历不存在");
        }
        WorkstationGuard.assertEmrCategoryAllowed(actor, record.getEmrCategory());
        if (ClinicalAccess.outpatient(record)) {
            ClinicalAccess.assertOutpatientRead(actor, record, staffPort, outpatientPort);
        } else {
            scoped(actor, record.getEncounterId());
        }
        List<String> blocking = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        if (record.getCurrentVersionId() == null) {
            blocking.add("缺少当前版本");
            return Map.of("blocking", blocking, "warnings", warnings);
        }
        EmrRecordVersionEntity version = versionMapper.selectById(record.getCurrentVersionId());
        if (version == null) {
            blocking.add("当前版本不存在");
            return Map.of("blocking", blocking, "warnings", warnings);
        }
        EmrTemplateEntity template = templateMapper.selectById(record.getTemplateId());
        List<EmrConflictEntity> conflicts = conflictMapper.selectList(new LambdaQueryWrapper<EmrConflictEntity>()
                .eq(EmrConflictEntity::getVersionId, version.getId()));
        EmrValidation.Outcome outcome = new EmrValidation(patientPort, writes.objectMapper, clock)
                .evaluate(record, version, template, conflicts);
        for (ValidationIssue issue : outcome.issues()) {
            if (issue.blocking() || "BLOCKING".equals(issue.severity())) {
                blocking.add(issue.message());
            } else {
                warnings.add(issue.message());
            }
        }
        if (!"DRAFT".equals(version.getVersionStatus())) {
            warnings.add("当前版本不是草稿");
        }
        return Map.of("blocking", blocking, "warnings", warnings);
    }

    private Map<String, Object> beds(AuthenticatedActor actor, ToolExecuteRequest command) {
        InpatientEncounterEntity encounter = scoped(actor, encounterId(command, command.args()));
        List<WardEntity> wards = new ArrayList<>();
        if (encounter.getWardId() != null) {
            WardEntity ward = wardMapper.selectById(encounter.getWardId());
            if (ward != null) {
                wards.add(ward);
            }
        } else if (encounter.getAdmittingDepartmentId() != null) {
            wards.addAll(wardMapper.selectList(new LambdaQueryWrapper<WardEntity>()
                    .eq(WardEntity::getDepartmentId, encounter.getAdmittingDepartmentId())
                    .eq(WardEntity::getStatus, "ACTIVE")));
        }
        List<Map<String, Object>> candidates = new ArrayList<>();
        for (WardEntity ward : wards) {
            List<BedEntity> beds = bedMapper.selectList(new LambdaQueryWrapper<BedEntity>()
                    .eq(BedEntity::getWardId, ward.getId())
                    .eq(BedEntity::getStatus, "AVAILABLE"));
            for (BedEntity bed : beds) {
                if (bed.getLocked() != null && bed.getLocked() == 1) {
                    continue;
                }
                if (bed.getCurrentEncounterId() != null) {
                    continue;
                }
                candidates.add(Map.of(
                        "bedId", EmrIds.text(bed.getId()),
                        "bedNo", bed.getBedNo(),
                        "wardCode", ward.getWardCode(),
                        "score", 1,
                        "reasons", List.of("空床且未锁定")
                ));
            }
        }
        return Map.of("candidates", candidates, "mutated", false);
    }

    private ToolExecutionResult succeeded(
            ToolDescriptor tool,
            AuthenticatedActor actor,
            ToolExecuteRequest command,
            Object result,
            long started
    ) {
        return succeeded(tool, actor, command, result, started, List.of());
    }

    private ToolExecutionResult succeeded(
            ToolDescriptor tool,
            AuthenticatedActor actor,
            ToolExecuteRequest command,
            Object result,
            long started,
            List<String> knownSecrets
    ) {
        AuditText audited = auditText(command, knownSecrets, writes.json(result));
        AiToolCallEntity call = baseCall(actor, audited.encounterId(), tool, "SUCCEEDED");
        call.setRequestArgsJson(audited.argsJson());
        call.setResponseSummaryJson(clip(audited.summaryJson(), 4000));
        call.setFinishedAt(writes.now());
        call.setDurationMs(duration(started));
        writes.write(() -> {
            AiWrites.insert(() -> toolCallMapper.insert(call), "工具调用已存在");
            return Boolean.TRUE;
        });
        return new ToolExecutionResult(tool.name(), "SUCCEEDED", result, false, null, EmrIds.text(call.getId()), "已完成");
    }

    private void auditFailure(
            AuthenticatedActor actor,
            ToolDescriptor tool,
            ToolExecuteRequest command,
            RuntimeException ex,
            long started
    ) {
        AuditText audited = auditText(command, List.of(), "{\"status\":\"FAILED\"}");
        AiToolCallEntity call = baseCall(actor, audited.encounterId(), tool, "FAILED");
        call.setRequestArgsJson(audited.argsJson());
        call.setErrorCode(ex instanceof com.carelink.inpatient.domain.exception.InpatientException inpatient
                ? Integer.toString(inpatient.getErrorCode().getCode())
                : "TOOL_FAILED");
        call.setResponseSummaryJson(audited.summaryJson());
        call.setFinishedAt(writes.now());
        call.setDurationMs(duration(started));
        try {
            writes.write(() -> {
                AiWrites.insert(() -> toolCallMapper.insert(call), "工具调用已存在");
                return Boolean.TRUE;
            });
        } catch (RuntimeException ignored) {
            // 审计失败不能盖住工具错误
        }
    }

    private void auditUnknown(AuthenticatedActor actor, String toolName, ToolExecuteRequest command) {
        try {
            ToolDescriptor tool = new ToolDescriptor(toolName, "未知工具", "READ", false, Map.of());
            AuditText audited = auditText(command, List.of(), "{\"status\":\"FAILED\"}");
            AiToolCallEntity call = baseCall(actor, audited.encounterId(), tool, "FAILED");
            call.setRequestArgsJson(audited.argsJson());
            call.setErrorCode(Integer.toString(ErrorCode.NOT_FOUND.getCode()));
            call.setResponseSummaryJson(audited.summaryJson());
            call.setFinishedAt(writes.now());
            call.setDurationMs(0);
            writes.write(() -> {
                AiWrites.insert(() -> toolCallMapper.insert(call), "工具调用已存在");
                return Boolean.TRUE;
            });
        } catch (RuntimeException ignored) {
            // 未知工具仍然返回 404
        }
    }

    private AiToolCallEntity baseCall(AuthenticatedActor actor, Long encounterId, ToolDescriptor tool, String status) {
        LocalDateTime now = writes.now();
        AiToolCallEntity call = new AiToolCallEntity();
        call.setVersion(0);
        call.setTraceId(clip(TraceContext.currentTraceId(), 64));
        call.setEncounterId(encounterId);
        call.setToolName(tool.name());
        call.setToolVersion("1");
        call.setCallMode(tool.mode());
        call.setStatus(status);
        call.setStartedAt(now);
        call.setCreatedBy(EmrIds.actorId(actor));
        call.setUpdatedBy(EmrIds.actorId(actor));
        return call;
    }

    private InpatientEncounterEntity scoped(AuthenticatedActor actor, long encounterId) {
        InpatientEncounterEntity encounter = encounterMapper.selectById(encounterId);
        if (encounter == null) {
            throw new DomainExceptions.ResourceNotFoundException("住院记录不存在");
        }
        String wardCode = null;
        if (encounter.getWardId() != null) {
            WardEntity ward = wardMapper.selectById(encounter.getWardId());
            wardCode = ward == null ? null : ward.getWardCode();
        }
        ClinicalAccess.assertCanRead(actor, encounter.getAdmittingDepartmentId(), encounter.getWardId(), wardCode);
        return encounter;
    }

    private void guardArchiveTool(AuthenticatedActor actor, ToolExecuteRequest command) {
        Map<String, Object> args = command.args() == null ? Map.of() : command.args();
        String encounter = text(command.encounterId());
        if (encounter == null || encounter.isBlank()) {
            encounter = text(args.get("encounterId"));
        }
        String category = null;
        String recordText = text(args.get("recordId"));
        if (recordText != null && !recordText.isBlank()) {
            try {
                EmrRecordEntity record = recordMapper.selectById(EmrIds.parse(recordText, "病历编号"));
                if (record != null) {
                    category = record.getEmrCategory();
                }
            } catch (RuntimeException ignored) {
                // 无效病历编号交由后续参数校验/资源不存在处理，这里只做已存在病历的轨道守卫。
            }
        }
        WorkstationGuard.assertOutpatientArchiveToolAllowed(actor, encounter, category);
    }

    private static void requireSchema(ToolDescriptor tool, Map<String, Object> args) {
        Object properties = tool.inputSchema().get("properties");
        Map<String, Object> declared = new LinkedHashMap<>();
        if (properties instanceof Map<?, ?> raw) {
            for (Map.Entry<?, ?> entry : raw.entrySet()) {
                declared.put(String.valueOf(entry.getKey()), entry.getValue());
            }
        }
        if (Boolean.FALSE.equals(tool.inputSchema().get("additionalProperties"))) {
            for (String key : args.keySet()) {
                if (!declared.containsKey(key)) {
                    throw new DomainExceptions.ValidationException(key + " 不是该工具的参数");
                }
            }
        }
        Object required = tool.inputSchema().get("required");
        if (required instanceof List<?> names) {
            for (Object name : names) {
                Object value = args.get(String.valueOf(name));
                if (value == null || String.valueOf(value).isBlank()) {
                    throw new DomainExceptions.ValidationException(name + " 不能为空");
                }
            }
        }
        for (Map.Entry<String, Object> entry : args.entrySet()) {
            Object spec = declared.get(entry.getKey());
            if (!(spec instanceof Map<?, ?> schema)) {
                continue;
            }
            if ("string".equals(schema.get("type")) && !(entry.getValue() instanceof String)) {
                throw new DomainExceptions.ValidationException(entry.getKey() + " 必须是字符串");
            }
        }
    }

    private long auditEncounter(ToolExecuteRequest command) {
        try {
            String raw = command == null ? null : command.encounterId();
            if ((raw == null || raw.isBlank()) && command != null && command.args() != null) {
                raw = text(command.args().get("encounterId"));
            }
            if (raw == null || raw.isBlank()) {
                return 0L;
            }
            return EmrIds.parse(raw, "住院编号");
        } catch (RuntimeException ex) {
            return 0L;
        }
    }

    private AuditText auditText(ToolExecuteRequest command, List<String> knownSecrets, String summary) {
        long encounterId = auditEncounter(command);
        List<String> secrets = new ArrayList<>();
        if (knownSecrets != null) {
            for (String secret : knownSecrets) {
                if (secret != null && !secret.isBlank()) {
                    secrets.add(secret);
                }
            }
        }
        boolean unsafe = false;
        try {
            secrets.addAll(secretNames(encounterId));
        } catch (RuntimeException ex) {
            unsafe = true;
        }
        String patientText = command == null || command.args() == null ? null : text(command.args().get("patientId"));
        if (patientText != null && !patientText.isBlank()) {
            try {
                PatientPort.PatientBasic patient = patientPort.getPatientBasic(
                        patientText,
                        new PatientAccessContext(PatientAccessContext.PURPOSE_INPATIENT_APPLICATION, null, null, null));
                if (patient != null && patient.patientName() != null && !patient.patientName().isBlank()) {
                    secrets.add(patient.patientName());
                }
            } catch (RuntimeException ex) {
                unsafe = true;
            }
        }
        if (unsafe) {
            return new AuditText(encounterId, REDACTED_AUDIT, REDACTED_AUDIT);
        }
        String argsJson = EmrRedactor.redact(clip(writes.json(command == null ? null : command.args()), 4000), secrets);
        return new AuditText(encounterId, argsJson, EmrRedactor.redact(summary == null ? "" : summary, secrets));
    }

    private List<String> encounterSecrets(long encounterId) {
        try {
            return secretNames(encounterId);
        } catch (DomainExceptions.ExternalServiceException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            throw new DomainExceptions.ExternalServiceException("患者档案不可用，不能输出未脱敏内容");
        }
    }

    private List<String> secretNames(long encounterId) {
        if (encounterId <= 0L) {
            return List.of();
        }
        InpatientEncounterEntity encounter = encounterMapper.selectById(encounterId);
        if (encounter == null || encounter.getPatientId() == null) {
            return List.of();
        }
        PatientPort.PatientBasic patient = patientPort.getPatientBasic(
                EmrIds.text(encounter.getPatientId()),
                new PatientAccessContext(PatientAccessContext.PURPOSE_INPATIENT_RECORD, null, EmrIds.text(encounter.getId()), null));
        if (patient == null || patient.patientName() == null || patient.patientName().isBlank()) {
            return List.of();
        }
        return List.of(patient.patientName());
    }

    private static String confirmationOf(ToolExecuteRequest command, Map<String, Object> args) {
        if (command.confirmationId() != null && !command.confirmationId().isBlank()) {
            return command.confirmationId().trim();
        }
        return text(args.get("confirmationId"));
    }

    private static String suppliedEncounter(ToolExecuteRequest command, Map<String, Object> args) {
        String top = command.encounterId() == null ? "" : command.encounterId().trim();
        String fromArgs = "";
        if (args != null) {
            String raw = text(args.get("encounterId"));
            fromArgs = raw == null ? "" : raw;
        }
        boolean topPresent = !top.isBlank();
        boolean argsPresent = !fromArgs.isBlank();
        if (!topPresent && !argsPresent) {
            return null;
        }
        if (topPresent && argsPresent && !top.equals(fromArgs)) {
            throw new DomainExceptions.ValidationException("病历不属于当前住院记录");
        }
        return topPresent ? top : fromArgs;
    }

    private static long encounterId(ToolExecuteRequest command, Map<String, Object> args) {
        String raw = command.encounterId();
        if (raw == null || raw.isBlank()) {
            raw = args == null ? null : text(args.get("encounterId"));
        }
        return EmrIds.parse(raw, "住院编号");
    }

    private static String text(Object value) {
        return value == null ? null : String.valueOf(value).trim();
    }

    private static int duration(long started) {
        long millis = (System.nanoTime() - started) / 1_000_000L;
        return millis > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) Math.max(millis, 0);
    }

    private static String clip(String value, int max) {
        if (value == null) {
            return null;
        }
        return value.length() <= max ? value : value.substring(0, max);
    }

    private record RedactedBody(Map<String, Object> body, List<String> secrets) {
    }

    private record AuditText(long encounterId, String argsJson, String summaryJson) {
    }
}
