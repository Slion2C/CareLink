package com.carelink.inpatient.application.ai;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.carelink.inpatient.application.ai.AiModels.ToolDescriptor;
import com.carelink.inpatient.application.ai.RagRanking.GuidelineHit;
import com.carelink.inpatient.application.ai.RagRanking.HistoryHit;
import com.carelink.inpatient.application.ai.RagRanking.Retrieval;
import com.carelink.inpatient.application.ai.AiModels.ToolExecuteRequest;
import com.carelink.inpatient.application.ai.AiModels.ToolExecutionResult;
import com.carelink.inpatient.application.allergy.AllergyStatusText;
import com.carelink.inpatient.application.config.ConfigJson;
import com.carelink.inpatient.application.emr.ClinicalAccess;
import com.carelink.inpatient.application.nursing.CareLevelAssessmentService;
import com.carelink.inpatient.application.emr.EmrArchiveModels.ArchiveEmrRequest;
import com.carelink.inpatient.application.emr.EmrArchiveModels.ArchiveProposal;
import com.carelink.inpatient.application.emr.EmrArchiveModels.ArchiveResult;
import com.carelink.inpatient.application.emr.EmrArchiveService;
import com.carelink.inpatient.application.emr.EmrIds;
import com.carelink.inpatient.application.emr.EmrModels.ValidationIssue;
import com.carelink.inpatient.application.emr.EmrRecordOrdering;
import com.carelink.inpatient.application.emr.EmrRedactor;
import com.carelink.inpatient.application.safety.CriticalValueOrdering;
import com.carelink.inpatient.application.emr.EmrValidation;
import com.carelink.inpatient.domain.exception.ErrorCode;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.idempotency.IdempotencyGuard;
import com.carelink.inpatient.infrastructure.integration.port.AiPort;
import com.carelink.inpatient.infrastructure.integration.port.AiPort.AiStructuredRequest;
import com.carelink.inpatient.infrastructure.integration.port.AiPort.AiStructuredResponse;
import com.carelink.inpatient.infrastructure.integration.port.DiagnosticPort;
import com.carelink.inpatient.infrastructure.integration.port.OutpatientPort;
import com.carelink.inpatient.infrastructure.integration.port.PatientPort;
import com.carelink.inpatient.infrastructure.integration.port.StaffPort;
import com.carelink.inpatient.infrastructure.integration.port.PatientPort.PatientAccessContext;
import com.carelink.inpatient.infrastructure.integration.port.PharmacyPort;
import com.carelink.inpatient.infrastructure.persistence.entity.AiToolCallEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.ConsultationRecordEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.BedEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.CareLevelAssessmentEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.CareLevelEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.CriticalValueAlertEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrConflictEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrRecordEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrRecordVersionEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrTemplateEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.OrderExecutionPlanEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientEncounterEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientOrderEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.OrderItemEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.RoomEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.WardEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.AiToolCallMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.ConsultationRecordMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.CriticalValueAlertMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.BedMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.CareLevelAssessmentMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.CareLevelMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrConflictMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrRecordMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrRecordVersionMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrTemplateMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.OrderExecutionPlanMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientEncounterMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientOrderMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.OrderItemMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.RoomMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.WardMapper;
import com.carelink.inpatient.infrastructure.security.ActorContext;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.carelink.inpatient.infrastructure.security.TraceContext;
import com.carelink.inpatient.infrastructure.security.WorkstationGuard;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

@Service
public class AiToolService {

    private static final Logger log = LoggerFactory.getLogger(AiToolService.class);
    private static final String REDACTED_AUDIT = "{\"redacted\":true}";
    private static final Set<String> ARCHIVE_TOOL_NAMES = Set.of(
            "emr_archive", "propose_emr_archive", "archive_emr_record");

    private final EmrArchiveService archiveService;
    private final InpatientEncounterMapper encounterMapper;
    private final WardMapper wardMapper;
    private final RoomMapper roomMapper;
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
    private final AiPort aiPort;
    private final RagKnowledgeService ragKnowledgeService;
    private final OrderExecutionPlanMapper planMapper;
    private final EmrConflictMapper conflictMapper;
    private final CriticalValueAlertMapper criticalValueAlertMapper;
    private final CareLevelMapper careLevelMapper;
    private final CareLevelAssessmentMapper careLevelAssessmentMapper;
    private final Clock clock;
    private final IdempotencyGuard idempotencyGuard;
    private final AiWrites writes;

    public AiToolService(
            EmrArchiveService archiveService,
            InpatientEncounterMapper encounterMapper,
            WardMapper wardMapper,
            RoomMapper roomMapper,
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
            AiPort aiPort,
            RagKnowledgeService ragKnowledgeService,
            OrderExecutionPlanMapper planMapper,
            EmrConflictMapper conflictMapper,
            CriticalValueAlertMapper criticalValueAlertMapper,
            CareLevelMapper careLevelMapper,
            CareLevelAssessmentMapper careLevelAssessmentMapper,
            Clock clock,
            IdempotencyGuard idempotencyGuard,
            AiWrites writes
    ) {
        this.archiveService = archiveService;
        this.encounterMapper = encounterMapper;
        this.wardMapper = wardMapper;
        this.roomMapper = roomMapper;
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
        this.aiPort = aiPort;
        this.ragKnowledgeService = ragKnowledgeService;
        this.planMapper = planMapper;
        this.conflictMapper = conflictMapper;
        this.criticalValueAlertMapper = criticalValueAlertMapper;
        this.careLevelMapper = careLevelMapper;
        this.careLevelAssessmentMapper = careLevelAssessmentMapper;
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
                RoleCode.DOCTOR, RoleCode.RESIDENT, RoleCode.ATTENDING, RoleCode.CHIEF,
                RoleCode.NURSE, RoleCode.HEAD_NURSE, RoleCode.QC_OFFICER, RoleCode.ADMIN);
        return AiToolCatalog.tools();
    }

    public ToolExecutionResult execute(String toolName, String idempotencyKey, ToolExecuteRequest command) {
        ToolDescriptor tool = AiToolCatalog.require(toolName);
        AuthenticatedActor actor = ActorContext.requireRole(
                RoleCode.DOCTOR, RoleCode.RESIDENT, RoleCode.ATTENDING, RoleCode.CHIEF,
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
        PatientPort.PatientBasic patient;
        try {
            patient = patientPort.getPatientBasic(patientId, access);
        } catch (DomainExceptions.ExternalServiceException ex) {
            // 外部患者服务降级：基本信息未知，但住院上下文仍可返回
            patient = new PatientPort.PatientBasic(patientId, null, null, null, null, null, null, null);
        }
        PatientPort.AllergyProfile allergies;
        boolean allergyDegraded = false;
        try {
            allergies = patientPort.getAllergies(patientId, access);
        } catch (DomainExceptions.ExternalServiceException ex) {
            // 过敏查询降级：标记 UNKNOWN 待核实，不能视为无过敏，也不能整包失败
            allergies = new PatientPort.AllergyProfile("UNKNOWN", List.of());
            allergyDegraded = true;
        }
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
        body.put("allergyDegraded", allergyDegraded);
        // 过敏三态结论唯一来源：与 patient_info 渲染/既往史过敏事实共用同一判定，
        // 状态码与明细不一致时以明细为准（降级强制未知待核实）。
        var allergyConclusion = AllergyStatusText.conclude(
                allergyDegraded ? "UNKNOWN" : allergies.allergyStatus(),
                allergies.items().stream()
                        .map(item -> new AllergyStatusText.Item(item.allergenName(), item.status()))
                        .toList());
        body.put("allergyConclusion", allergyConclusion.headline());
        body.put("allergyConclusionState", allergyConclusion.state().name());
        body.put("departmentId", EmrIds.text(encounter.getAdmittingDepartmentId()));
        body.put("inpatientNo", redactOrNull(encounter.getInpatientNo(), secrets));
        body.put("status", encounter.getStatus());
        body.put("admissionDiagnosisCode", encounter.getAdmissionDiagnosisCode());
        body.put("admissionDiagnosisName", redactOrNull(encounter.getAdmissionDiagnosisName(), secrets));
        body.put("admissionTime", encounter.getAdmissionTime() == null
                ? null
                : encounter.getAdmissionTime().atOffset(java.time.ZoneOffset.UTC).toString());
        WardEntity ward = encounter.getWardId() == null ? null : wardMapper.selectById(encounter.getWardId());
        body.put("wardId", EmrIds.text(encounter.getWardId()));
        body.put("wardCode", ward == null ? null : ward.getWardCode());
        body.put("wardName", ward == null ? null : redactOrNull(ward.getWardName(), secrets));
        RoomEntity room = encounter.getRoomId() == null ? null : roomMapper.selectById(encounter.getRoomId());
        body.put("roomId", EmrIds.text(encounter.getRoomId()));
        body.put("roomNo", room == null ? null : redactOrNull(room.getRoomNo(), secrets));
        BedEntity bed = encounter.getBedId() == null ? null : bedMapper.selectById(encounter.getBedId());
        body.put("bedId", EmrIds.text(encounter.getBedId()));
        body.put("bedCode", bed == null ? null : redactOrNull(bed.getBedNo(), secrets));
        body.put("bedStatus", bed == null ? null : bed.getStatus());
        body.put("attendingDoctorId", EmrIds.text(encounter.getAttendingDoctorId()));
        body.put("primaryNurseId", EmrIds.text(encounter.getPrimaryNurseId()));
        // 主管医护姓名供助手回答展示（内部编号不进回答）；解析失败返回 null 不阻断
        body.put("attendingDoctorName", attendingDoctorName(encounter));
        body.put("primaryNurseName", primaryNurseName(encounter));
        body.put("careLevel", careLevelContext(encounter));
        body.put("clinicalOverview", clinicalOverview(actor, encounter, secrets));
        return body;
    }

    /** 主管医生姓名经 StaffPort 医生档案解析（doctorId + 科室），失败返回 null 不阻断。 */
    private String attendingDoctorName(InpatientEncounterEntity encounter) {
        if (encounter.getAttendingDoctorId() == null) {
            return null;
        }
        try {
            StaffPort.DoctorBrief doctor = staffPort.getDoctor(
                    EmrIds.text(encounter.getAttendingDoctorId()),
                    EmrIds.text(encounter.getAdmittingDepartmentId()));
            return doctor == null || doctor.doctorName() == null || doctor.doctorName().isBlank()
                    ? null : doctor.doctorName();
        } catch (RuntimeException ex) {
            return null;
        }
    }

    /** 责任护士姓名经 StaffPort 护士档案解析（nurseId），失败返回 null 不阻断。 */
    private String primaryNurseName(InpatientEncounterEntity encounter) {
        if (encounter.getPrimaryNurseId() == null) {
            return null;
        }
        try {
            StaffPort.NurseBrief nurse = staffPort.getNurse(EmrIds.text(encounter.getPrimaryNurseId()));
            return nurse == null || nurse.nurseName() == null || nurse.nurseName().isBlank()
                    ? null : nurse.nurseName();
        } catch (RuntimeException ex) {
            return null;
        }
    }

    /**
     * 护理级别/分期：当前级别取已生效最新评估（复用 CareLevelAssessmentService
     * latestEffectiveOnOrBefore 同口径，effectiveDate 不晚于业务日期），未来评估只在
     * pendingEffective 中标注待生效、绝不当当前级别；无已生效评估时回退 encounter
     * 当前级别并以 assessed=false 注明未评估分期，不虚构分期/生效日期/评估人。
     * 调用方已做 scoped 病区权限校验。
     */
    private Map<String, Object> careLevelContext(InpatientEncounterEntity encounter) {
        Map<String, Object> careLevel = new LinkedHashMap<>();
        List<CareLevelAssessmentEntity> history = careLevelAssessmentMapper.selectList(
                new LambdaQueryWrapper<CareLevelAssessmentEntity>()
                        .eq(CareLevelAssessmentEntity::getEncounterId, encounter.getId())
                        .orderByDesc(CareLevelAssessmentEntity::getEffectiveDate)
                        .orderByDesc(CareLevelAssessmentEntity::getAssessedAt)
                        .orderByDesc(CareLevelAssessmentEntity::getId));
        LocalDate today = LocalDate.now(clock.withZone(CareLevelAssessmentService.BUSINESS_ZONE));
        CareLevelAssessmentEntity latest =
                CareLevelAssessmentService.latestEffectiveOnOrBefore(history, today);
        CareLevelAssessmentEntity pending =
                CareLevelAssessmentService.nextPending(history, today);
        if (latest != null) {
            careLevel.put("assessed", true);
            careLevel.put("careLevelId", EmrIds.text(latest.getCareLevelId()));
            careLevel.put("careLevelName", careLevelName(latest.getCareLevelId()));
            careLevel.put("stage", latest.getStage());
            careLevel.put("stageLabel", careStageLabel(latest.getStage()));
            careLevel.put("effectiveDate",
                    latest.getEffectiveDate() == null ? null : latest.getEffectiveDate().toString());
            careLevel.put("assessorId", EmrIds.text(latest.getAssessorId()));
            careLevel.put("assessorName", assessorName(latest.getAssessorId()));
        } else {
            careLevel.put("assessed", false);
            careLevel.put("careLevelId", EmrIds.text(encounter.getCareLevelId()));
            careLevel.put("careLevelName", careLevelName(encounter.getCareLevelId()));
            careLevel.put("stage", null);
            careLevel.put("stageLabel", null);
            careLevel.put("effectiveDate", null);
            careLevel.put("assessorId", null);
            careLevel.put("assessorName", null);
        }
        if (pending != null) {
            Map<String, Object> pendingEffective = new LinkedHashMap<>();
            pendingEffective.put("careLevelName", careLevelName(pending.getCareLevelId()));
            pendingEffective.put("stageLabel", careStageLabel(pending.getStage()));
            pendingEffective.put("effectiveDate",
                    pending.getEffectiveDate() == null ? null : pending.getEffectiveDate().toString());
            pendingEffective.put("note", "待生效，尚未变更当前护理级别");
            careLevel.put("pendingEffective", pendingEffective);
        }
        return careLevel;
    }

    private String careLevelName(Long careLevelId) {
        if (careLevelId == null) {
            return null;
        }
        CareLevelEntity level = careLevelMapper.selectById(careLevelId);
        return level == null ? null : level.getLevelName();
    }

    /** 分期中文与前端 labels 一致：EARLY 初期 / PROGRESSIVE 进展期 / LATE 晚期。 */
    private static String careStageLabel(String stage) {
        if (stage == null) {
            return null;
        }
        return switch (stage.trim().toUpperCase(Locale.ROOT)) {
            case "EARLY" -> "初期";
            case "PROGRESSIVE" -> "进展期";
            case "LATE" -> "晚期";
            default -> null;
        };
    }

    /** 评估人姓名经 StaffPort 护士档案解析（userId -> nurseId -> 姓名），失败返回 null 不阻断。 */
    private String assessorName(Long assessorUserId) {
        if (assessorUserId == null) {
            return null;
        }
        try {
            StaffPort.NurseIdentity identity = staffPort.getNurseByUser(Long.toString(assessorUserId));
            if (identity == null || identity.nurseId() == null) {
                return null;
            }
            StaffPort.NurseBrief nurse = staffPort.getNurse(identity.nurseId());
            return nurse == null || nurse.nurseName() == null || nurse.nurseName().isBlank()
                    ? null : nurse.nurseName();
        } catch (RuntimeException ex) {
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> clinicalOverview(
            AuthenticatedActor actor,
            InpatientEncounterEntity encounter,
            List<String> secrets
    ) {
        Map<String, Object> overview = new LinkedHashMap<>();
        String encounterText = EmrIds.text(encounter.getId());
        Map<String, Object> overviewArgs = new LinkedHashMap<>();
        overviewArgs.put("encounterId", encounterText);
        ToolExecuteRequest overviewCommand = new ToolExecuteRequest(encounterText, overviewArgs, null);

        List<EmrRecordEntity> records;
        try {
            QueryWrapper<EmrRecordEntity> recordQuery = new QueryWrapper<EmrRecordEntity>()
                    .eq("encounter_id", encounter.getId())
                    .ne("status", "VOID");
            if (encounter.getPatientId() != null) {
                recordQuery.eq("patient_id", encounter.getPatientId());
            }
            // 最近病历/最新病历与病历书同序：同日出院小结在入院记录之前。
            EmrRecordOrdering.applyOrder(recordQuery).last("LIMIT 5");
            records = recordMapper.selectList(recordQuery);
        } catch (RuntimeException ex) {
            records = List.of();
        }

        Map<String, Object> vitalSigns = new LinkedHashMap<>();
        vitalSigns.put("available", false);
        vitalSigns.put("text", null);
        vitalSigns.put("recordTitle", null);
        vitalSigns.put("recordDate", null);
        vitalSigns.put("source", "EMR_PHYSICAL_EXAM");
        vitalSigns.put("note", "当前住院病历未记录生命体征/体格检查");
        boolean vitalFound = false;

        Map<String, Object> latestRecord = null;
        List<Map<String, Object>> recentRecords = new ArrayList<>();
        for (int index = 0; index < records.size(); index++) {
            EmrRecordEntity record = records.get(index);
            EmrRecordVersionEntity version = null;
            try {
                if (record.getCurrentVersionId() != null) {
                    version = versionMapper.selectById(record.getCurrentVersionId());
                }
                if (version == null) {
                    version = versionMapper.selectOne(new LambdaQueryWrapper<EmrRecordVersionEntity>()
                            .eq(EmrRecordVersionEntity::getRecordId, record.getId())
                            .orderByDesc(EmrRecordVersionEntity::getVersionNo)
                            .last("LIMIT 1"));
                }
            } catch (RuntimeException ignored) {
                version = null;
            }
            Map<String, String> rawSections = structuredSections(version, secrets);
            Map<String, String> sections = new LinkedHashMap<>();
            for (Map.Entry<String, String> entry : rawSections.entrySet()) {
                sections.put(entry.getKey(), clip(EmrRedactor.redact(entry.getValue(), secrets), 300));
            }
            String title = redactOrNull(record.getTitle(), secrets);
            String titleText = title == null ? "" : title;
            String dateText = record.getRecordDate() == null ? null : record.getRecordDate().toString();
            String rawSummary = version != null && version.getPlainText() != null && !version.getPlainText().isBlank()
                    ? version.getPlainText()
                    : record.getTitle();
            String summary = clip(EmrRedactor.redact(rawSummary == null ? "" : rawSummary, secrets), 220);

            Map<String, Object> recent = new LinkedHashMap<>();
            recent.put("recordId", EmrIds.text(record.getId()));
            recent.put("recordType", record.getRecordType());
            recent.put("title", titleText);
            recent.put("recordDate", dateText);
            recent.put("recordSeq", record.getRecordSeq());
            recent.put("status", record.getStatus());
            recent.put("summary", summary);
            recentRecords.add(recent);

            if (index == 0) {
                latestRecord = new LinkedHashMap<>();
                latestRecord.put("recordId", EmrIds.text(record.getId()));
                latestRecord.put("recordType", record.getRecordType());
                latestRecord.put("title", titleText);
                latestRecord.put("recordDate", dateText);
                latestRecord.put("status", record.getStatus());
                latestRecord.put("sections", sections);
            }
            if (!vitalFound) {
                for (Map.Entry<String, String> entry : sections.entrySet()) {
                    String normalized = normalizeAlias(entry.getKey());
                    if (normalized.contains("physicalexam")
                            || normalized.contains("vitalsigns")
                            || normalized.contains("生命体征")
                            || normalized.contains("体格检查")) {
                        Map<String, Object> vital = new LinkedHashMap<>();
                        vital.put("available", true);
                        vital.put("text", clip(EmrRedactor.redact(entry.getValue(), secrets), 500));
                        vital.put("recordTitle", titleText);
                        vital.put("recordDate", dateText);
                        vital.put("source", "EMR_PHYSICAL_EXAM");
                        vital.put("note", "来源于病历体格检查文本，非实时床旁监护数据");
                        vitalSigns = vital;
                        vitalFound = true;
                        break;
                    }
                }
            }
        }
        overview.put("vitalSigns", vitalSigns);
        overview.put("latestRecord", latestRecord);
        overview.put("recentRecords", recentRecords);

        List<Map<String, Object>> activeOrderRows = new ArrayList<>();
        try {
            Map<String, Object> active = activeOrders(actor, overviewCommand);
            Object ordersObject = active.get("orders");
            if (ordersObject instanceof List<?> list) {
                for (Object item : list) {
                    if (!(item instanceof Map<?, ?> map)) {
                        continue;
                    }
                    Map<String, Object> orderCopy = new LinkedHashMap<>();
                    orderCopy.put("orderId", map.get("orderId"));
                    orderCopy.put("orderType", map.get("orderType"));
                    List<String> redactedItems = new ArrayList<>();
                    Object itemsObject = map.get("items");
                    if (itemsObject instanceof List<?> rawItems) {
                        for (Object rawItem : rawItems) {
                            if (rawItem != null) {
                                redactedItems.add(EmrRedactor.redact(String.valueOf(rawItem), secrets));
                            }
                        }
                    }
                    orderCopy.put("items", redactedItems);
                    orderCopy.put("executionPlans", map.get("executionPlans"));
                    activeOrderRows.add(orderCopy);
                }
            }
        } catch (RuntimeException ignored) {
            activeOrderRows = new ArrayList<>();
        }
        overview.put("activeOrders", activeOrderRows);

        List<Map<String, Object>> medications = new ArrayList<>();
        try {
            List<InpatientOrderEntity> activeOrders = orderMapper.selectList(
                    new LambdaQueryWrapper<InpatientOrderEntity>()
                            .eq(InpatientOrderEntity::getEncounterId, encounter.getId())
                            .eq(InpatientOrderEntity::getStatus, "ACTIVE"));
            for (InpatientOrderEntity order : activeOrders) {
                List<OrderItemEntity> items = orderItemMapper.selectList(
                        new LambdaQueryWrapper<OrderItemEntity>()
                                .eq(OrderItemEntity::getOrderId, order.getId())
                                .eq(OrderItemEntity::getItemType, "DRUG"));
                for (OrderItemEntity item : items) {
                    String itemStatus = item.getStatus();
                    if (itemStatus != null && !itemStatus.isBlank() && !"ACTIVE".equalsIgnoreCase(itemStatus)) {
                        continue;
                    }
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("orderType", order.getOrderType());
                    row.put("itemName", redactOrNull(item.getItemName(), secrets));
                    row.put("dosage", redactOrNull(item.getDosage(), secrets));
                    row.put("dosageUnit", item.getDosageUnit());
                    row.put("frequencyCode", item.getFrequencyCode());
                    row.put("routeCode", item.getRouteCode());
                    medications.add(row);
                }
            }
        } catch (RuntimeException ignored) {
            medications = new ArrayList<>();
        }
        overview.put("medications", medications);

        Map<String, Object> diagnostics = new LinkedHashMap<>();
        try {
            Map<String, Object> rawDiagnostics = diagnostics(actor, overviewCommand);
            diagnostics.put("labs", redactedDiagnosticRows(rawDiagnostics.get("labs"), secrets));
            diagnostics.put("exams", redactedDiagnosticRows(rawDiagnostics.get("exams"), secrets));
            diagnostics.put("note", rawDiagnostics.get("note"));
        } catch (RuntimeException ignored) {
            diagnostics.put("labs", List.of());
            diagnostics.put("exams", List.of());
            diagnostics.put("note", "结果未标注为已核实，不能作为已确认检验结果");
        }
        overview.put("diagnostics", diagnostics);
        overview.put("criticalValues", queryCriticalValues(encounter.getId(), secrets));
        return overview;
    }

    private static List<Map<String, Object>> redactedDiagnosticRows(Object rawRows, List<String> secrets) {
        List<Map<String, Object>> rows = new ArrayList<>();
        if (!(rawRows instanceof List<?> list)) {
            return rows;
        }
        for (Object raw : list) {
            if (!(raw instanceof Map<?, ?> map)) {
                continue;
            }
            Map<String, Object> copy = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                String key = String.valueOf(entry.getKey());
                Object value = entry.getValue();
                if (("itemName".equals(key) || "sourceLabel".equals(key)) && value instanceof String textValue) {
                    value = EmrRedactor.redact(textValue, secrets);
                }
                copy.put(key, value);
            }
            rows.add(copy);
        }
        return rows;
    }

    private List<Map<String, Object>> queryCriticalValues(long encounterId, List<String> secrets) {
        List<Map<String, Object>> criticalValues = new ArrayList<>();
        try {
            // 与危急值队列同序（升级/超时未签收优先、已签收沉底），先全量排序再截 5 条，
            // 不能按上报倒序 LIMIT，否则超时告警会被新上报挤出。
            List<CriticalValueAlertEntity> alerts = new ArrayList<>(criticalValueAlertMapper.selectList(
                    new LambdaQueryWrapper<CriticalValueAlertEntity>()
                            .eq(CriticalValueAlertEntity::getEncounterId, encounterId)));
            CriticalValueOrdering.sortQueue(alerts,
                    LocalDateTime.ofInstant(clock.instant(), java.time.ZoneOffset.UTC));
            if (alerts.size() > 5) {
                alerts = new ArrayList<>(alerts.subList(0, 5));
            }
            for (CriticalValueAlertEntity alert : alerts) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("alertNo", alert.getAlertNo());
                row.put("sourceType", alert.getSourceType());
                row.put("itemName", redactOrNull(alert.getItemName(), secrets));
                row.put("valueText", redactOrNull(alert.getValueText(), secrets));
                row.put("refRange", redactOrNull(alert.getRefRange(), secrets));
                row.put("status", alert.getStatus());
                row.put("reportedAt", alert.getReportedAt() == null
                        ? null
                        : alert.getReportedAt().atOffset(java.time.ZoneOffset.UTC).toString());
                row.put("deadlineAt", alert.getDeadlineAt() == null
                        ? null
                        : alert.getDeadlineAt().atOffset(java.time.ZoneOffset.UTC).toString());
                row.put("escalated", alert.getEscalated() != null && alert.getEscalated() != 0);
                criticalValues.add(row);
            }
        } catch (RuntimeException ignored) {
            criticalValues = new ArrayList<>();
        }
        return criticalValues;
    }

    private static String redactOrNull(String value, List<String> secrets) {
        return value == null ? null : EmrRedactor.redact(value, secrets);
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
        List<String> secrets;
        try {
            secrets = secretNames(encounterId);
        } catch (RuntimeException ignored) {
            secrets = List.of();
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("labs", labs);
        body.put("exams", exams);
        body.put("note", "结果未标注为已核实，不能作为已确认检验结果");
        body.put("criticalValues", queryCriticalValues(encounterId, secrets));
        return body;
    }

    private RedactedBody emrHistory(AuthenticatedActor actor, Map<String, Object> args) {
        String patientText = text(args.get("patientId"));
        String encounterText = text(args.get("encounterId"));
        String registrationText = text(args.get("registrationId"));
        boolean patientBlank = patientText == null || patientText.isBlank();
        boolean encounterBlank = encounterText == null || encounterText.isBlank();
        boolean registrationBlank = registrationText == null || registrationText.isBlank();
        if (actor.isOutpatientWorkstation() && !encounterBlank) {
            throw new DomainExceptions.AccessDeniedForResourceException("门诊工作站禁止传入 encounterId");
        }
        if (actor.isOutpatientWorkstation() && registrationBlank) {
            throw new DomainExceptions.AccessDeniedForResourceException("门诊工作站必须提供有效挂号单号");
        }
        if (actor.isInpatientWorkstation() && !registrationBlank) {
            throw new DomainExceptions.AccessDeniedForResourceException("住院工作站禁止传入 registrationId");
        }
        if (patientBlank && encounterBlank && registrationBlank) {
            throw new DomainExceptions.ValidationException("patientId、encounterId 或 registrationId 至少提供一项");
        }
        long patientId;
        List<String> secrets = new ArrayList<>();
        PatientAccessContext accessContext;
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
            accessContext = new PatientAccessContext(
                    PatientAccessContext.PURPOSE_INPATIENT_RECORD, null, EmrIds.text(encounter.getId()), null);
        } else if (!registrationBlank) {
            String regId = registrationText.trim();
            OutpatientPort.RegistrationSummary summary = outpatientPort.getRegistrationSummary(
                    regId, patientBlank ? null : patientText);
            if (summary == null) {
                throw new DomainExceptions.ResourceNotFoundException("挂号单不存在: " + regId);
            }
            if ("CANCELLED".equalsIgnoreCase(summary.status())) {
                throw new DomainExceptions.AccessDeniedForResourceException("已取消挂号单禁止访问病史");
            }
            if (!actor.hasRole(RoleCode.ADMIN) && !actor.hasRole(RoleCode.QC_OFFICER)) {
                StaffPort.DoctorBrief doctor = currentDoctor(actor);
                boolean departmentOk = false;
                try {
                    departmentOk = serves(doctor, EmrIds.parse(summary.departmentId(), "科室编号"));
                } catch (RuntimeException ignored) {
                    departmentOk = false;
                }
                if (doctor == null
                        || !Objects.equals(doctor.doctorId(), summary.doctorId())
                        || !departmentOk) {
                    throw new DomainExceptions.AccessDeniedForResourceException("无权访问该挂号单的病史");
                }
            }
            String summaryPatientId = summary.patientId();
            if (summaryPatientId == null || summaryPatientId.isBlank()) {
                throw new DomainExceptions.StateConflictException("挂号单缺少患者");
            }
            if (!patientBlank && !patientText.equals(summaryPatientId)) {
                throw new DomainExceptions.AccessDeniedForResourceException("患者与挂号单不匹配");
            }
            patientId = EmrIds.parse(summaryPatientId, "患者编号");
            accessContext = new PatientAccessContext(
                    PatientAccessContext.PURPOSE_OUTPATIENT, null, null, regId);
            String resolvedPatient = Long.toString(patientId);
            requireVerified(resolvedPatient, accessContext);
            secrets.addAll(patientSecrets(actor, resolvedPatient, accessContext));
        } else {
            patientId = EmrIds.parse(patientText, "患者编号");
            VerifiedPatientHistory readable = verifiedPatientHistory(actor, patientId);
            accessContext = readable.context();
            secrets.addAll(readable.secrets());
        }
        List<EmrRecordEntity> records = recordMapper.selectList(EmrRecordOrdering.applyOrder(
                        new QueryWrapper<EmrRecordEntity>()
                                .eq("patient_id", patientId)
                                .ne("status", "VOID"))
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
            item.put("recordSeq", record.getRecordSeq());
            item.put("createdAt", record.getCreatedAt() == null ? null
                    : record.getCreatedAt().atOffset(java.time.ZoneOffset.UTC).toString());
            item.put("status", record.getStatus());
            item.put("summary", EmrRedactor.redact(excerpt, secrets));
            items.add(item);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("patientId", Long.toString(patientId));
        body.put("items", items);
        if ("true".equalsIgnoreCase(text(args.get("synthesizePastHistory")))) {
            synthesizePastHistory(patientId, accessContext, secrets, body);
        }
        return new RedactedBody(body, secrets);
    }

    private void synthesizePastHistory(
            long patientId,
            PatientAccessContext accessContext,
            List<String> secrets,
            Map<String, Object> body
    ) {
        List<EmrRecordEntity> records = recordMapper.selectList(EmrRecordOrdering.applyOrder(
                        new QueryWrapper<EmrRecordEntity>()
                                .eq("patient_id", patientId)
                                .in("status", List.of("SIGNED", "ARCHIVED")))
                .last("LIMIT 5"));
        int total = records.size();
        List<Map<String, Object>> sources = new ArrayList<>();
        List<Map<String, Object>> aiSources = new ArrayList<>();
        for (int idx = 0; idx < total; idx++) {
            EmrRecordEntity record = records.get(idx);
            EmrRecordVersionEntity version = record.getCurrentVersionId() == null
                    ? null : versionMapper.selectById(record.getCurrentVersionId());
            int recencyRank = idx + 1;
            int visitOrder = total - idx;
            String detailTier = recencyRank == 1 ? "DETAILED" : (recencyRank <= 3 ? "SUMMARY" : "BRIEF");
            Map<String, String> sectionMap = structuredSections(version, secrets);
            String excerpt = tierHistoryExcerpt(detailTier, version, record.getTitle(), sectionMap, secrets);
            String title = EmrRedactor.redact(record.getTitle() == null ? "" : record.getTitle(), secrets);
            String recordDate = record.getRecordDate() == null ? null : record.getRecordDate().toString();
            Map<String, Object> source = new LinkedHashMap<>();
            source.put("recordId", EmrIds.text(record.getId()));
            source.put("recordType", record.getRecordType());
            source.put("recordDate", recordDate);
            source.put("recordSeq", record.getRecordSeq());
            source.put("createdAt", record.getCreatedAt() == null ? null
                    : record.getCreatedAt().atOffset(java.time.ZoneOffset.UTC).toString());
            source.put("title", title);
            source.put("status", record.getStatus());
            source.put("excerpt", excerpt);
            source.put("visitOrder", visitOrder);
            source.put("recencyRank", recencyRank);
            source.put("detailTier", detailTier);
            sources.add(source);

            Map<String, Object> aiSource = new LinkedHashMap<>();
            aiSource.put("recordId", EmrIds.text(record.getId()));
            aiSource.put("recordType", record.getRecordType());
            aiSource.put("recordDate", recordDate);
            aiSource.put("title", title);
            aiSource.put("status", record.getStatus());
            aiSource.put("excerpt", excerpt);
            aiSource.put("visitOrder", visitOrder);
            aiSource.put("recencyRank", recencyRank);
            aiSource.put("detailTier", detailTier);
            if ("DETAILED".equals(detailTier) && !sectionMap.isEmpty()) {
                aiSource.put("sections", sectionMap);
            }
            aiSources.add(aiSource);
        }
        aiSources.sort(java.util.Comparator.comparingInt(row -> ((Number) row.get("visitOrder")).intValue()));
        List<String> historyPoints = new ArrayList<>();
        for (Map<String, Object> aiSource : aiSources) {
            String excerpt = aiSource.get("excerpt") == null ? "" : String.valueOf(aiSource.get("excerpt"));
            if (!excerpt.isBlank()) {
                historyPoints.add(excerpt);
            }
        }
        List<String> warnings = new ArrayList<>();
        List<String> confirmedFacts = new ArrayList<>();
        List<String> pendingAllergens = new ArrayList<>();
        String allergyStatus = collectAllergyFacts(
                patientId, accessContext, secrets, warnings, confirmedFacts, pendingAllergens);
        if (sources.isEmpty() && "UNKNOWN".equals(allergyStatus) && confirmedFacts.isEmpty()) {
            warnings.add("未检出已签名历史病历；过敏史尚未核实，请现场询问补充");
            body.put("suggestedPastHistory", "");
            body.put("synthesisMode", "FALLBACK_EXTRACTION");
            body.put("modelVersion", null);
            body.put("degradedReason", "未检出已签名历史病历且过敏史未核实，未生成既往史事实");
            body.put("allergyStatus", allergyStatus);
            body.put("sources", sources);
            body.put("warnings", warnings);
            return;
        }

        String suggested = "";
        String synthesisMode = "FALLBACK_EXTRACTION";
        String modelVersion = null;
        String degradedReason = null;
        boolean aiSucceeded = false;
        try {
            ObjectNode input = writes.objectMapper.createObjectNode();
            input.put("allergyStatus", allergyStatus);
            ArrayNode sourceNodes = input.putArray("sources");
            for (Map<String, Object> source : aiSources) {
                ObjectNode node = sourceNodes.addObject();
                node.put("recordId", nullableText(source.get("recordId")));
                node.put("recordType", nullableText(source.get("recordType")));
                node.put("recordDate", nullableText(source.get("recordDate")));
                node.put("title", nullableText(source.get("title")));
                node.put("status", nullableText(source.get("status")));
                node.put("excerpt", nullableText(source.get("excerpt")));
                node.put("visitOrder", ((Number) source.get("visitOrder")).intValue());
                node.put("recencyRank", ((Number) source.get("recencyRank")).intValue());
                node.put("detailTier", nullableText(source.get("detailTier")));
                Object sectionsValue = source.get("sections");
                if (sectionsValue instanceof Map<?, ?> sectionEntries) {
                    ObjectNode sectionsNode = node.putObject("sections");
                    for (Map.Entry<?, ?> entry : sectionEntries.entrySet()) {
                        sectionsNode.put(String.valueOf(entry.getKey()), String.valueOf(entry.getValue()));
                    }
                }
            }
            ArrayNode factsNode = input.putArray("confirmedAllergyFacts");
            for (String fact : confirmedFacts) {
                factsNode.add(fact);
            }
            String traceId = TraceContext.currentTraceId();
            String requestId = traceId == null || traceId.isBlank()
                    ? "k02-past-history-" + patientId : traceId;
            AiStructuredResponse response = aiPort.structured(new AiStructuredRequest(
                    requestId, AiPort.InpatientAiScene.EMR_GENERATION, "1", input));
            String draftText = response == null || response.output() == null
                    ? "" : response.output().path("draftText").asText("");
            String aiWarnings = response == null || response.output() == null
                    ? "" : response.output().path("warnings").toString();
            if (!draftText.isBlank() && !aiWarnings.contains("STUB_NO_CLINICAL_FACT")) {
                String redactedDraft = EmrRedactor.redact(draftText.trim(), secrets);
                String safetyViolation = aiDraftSafetyViolation(
                        redactedDraft, allergyStatus, pendingAllergens);
                if (safetyViolation == null) {
                    suggested = redactedDraft;
                    synthesisMode = "AI_FUNCTION_CALLING";
                    modelVersion = AiModelNames.isDegraded(response.modelVersion())
                            ? null : AiModelNames.normalize(response.modelVersion());
                    degradedReason = null;
                    aiSucceeded = true;
                } else {
                    degradedReason = safetyViolation;
                }
            } else if (aiWarnings.contains("STUB_NO_CLINICAL_FACT")) {
                degradedReason = "AI 服务返回占位内容（STUB_NO_CLINICAL_FACT），已降级为本地规则提取";
            } else {
                degradedReason = "AI 未返回可用既往史，已降级为本地规则提取";
            }
        } catch (RuntimeException ex) {
            degradedReason = "AI 调用异常，已降级为本地规则提取";
        }
        if (!aiSucceeded) {
            LinkedHashSet<String> parts = new LinkedHashSet<>();
            for (String point : historyPoints) {
                if (point != null && !point.isBlank()) {
                    parts.add(point.trim());
                }
            }
            for (String fact : confirmedFacts) {
                if (fact != null && !fact.isBlank()) {
                    parts.add(fact.trim());
                }
            }
            suggested = EmrRedactor.redact(String.join("；", parts), secrets);
            synthesisMode = "FALLBACK_EXTRACTION";
            modelVersion = null;
        }
        body.put("suggestedPastHistory", suggested);
        body.put("synthesisMode", synthesisMode);
        body.put("modelVersion", modelVersion);
        body.put("degradedReason", degradedReason);
        body.put("allergyStatus", allergyStatus);
        body.put("sources", sources);
        body.put("warnings", warnings);
    }

    private String collectAllergyFacts(
            long patientId,
            PatientAccessContext accessContext,
            List<String> secrets,
            List<String> warnings,
            List<String> confirmedFacts,
            List<String> pendingAllergens
    ) {
        String status;
        try {
            PatientPort.AllergyProfile profile = patientPort.getAllergies(
                    Long.toString(patientId), accessContext);
            String rawStatus = profile == null ? null : profile.allergyStatus();
            List<PatientPort.AllergyItem> profileItems =
                    profile == null || profile.items() == null ? List.of() : profile.items();
            // 三态统一判定（与 patient_info 同源）：明细事实优先于档案状态码，
            // NONE_KNOWN+待核明细不得写成已核实无过敏，UNKNOWN+已确认明细按有过敏处理。
            var conclusion = AllergyStatusText.conclude(rawStatus, profileItems.stream()
                    .map(item -> new AllergyStatusText.Item(item.allergenName(), item.status()))
                    .toList());
            status = conclusion.statusCode();
            List<String> confirmed = new ArrayList<>();
            for (PatientPort.AllergyItem item : profileItems) {
                String allergen = EmrRedactor.redact(
                        item.allergenName() == null ? "" : item.allergenName().trim(), secrets);
                if (allergen.isBlank()) {
                    continue;
                }
                if (AllergyStatusText.isConfirmed(item.status())) {
                    String reaction = EmrRedactor.redact(
                            item.reaction() == null ? "" : item.reaction().trim(), secrets);
                    confirmed.add(reaction.isBlank()
                            ? allergen + "（已确认）"
                            : allergen + "（" + reaction + "，已确认）");
                } else if (AllergyStatusText.isPending(item.status())) {
                    pendingAllergens.add(allergen);
                    warnings.add("过敏项「" + allergen + "」为待核实状态，待医生现场核实");
                }
            }
            switch (conclusion.state()) {
                case VERIFIED_HAS_ALLERGY -> {
                    if (!confirmed.isEmpty()) {
                        confirmedFacts.add(EmrRedactor.redact(
                                "过敏史：" + String.join("、", confirmed), secrets));
                    } else {
                        warnings.add("过敏档案标记为有过敏史但缺少已确认明细，请现场核实");
                    }
                }
                case VERIFIED_NO_ALLERGY ->
                        confirmedFacts.add("过敏史：无已知药物及食物过敏（已核实）");
                case UNKNOWN_PENDING -> {
                    if (pendingAllergens.isEmpty()) {
                        warnings.add("过敏史尚未核实，请现场询问患者并完善过敏档案");
                    }
                }
            }
        } catch (RuntimeException ex) {
            status = "UNKNOWN";
            warnings.add("过敏史查询失败，未获取过敏状态，请现场询问患者并完善过敏档案");
            log.warn("AI 调取历史病历过敏档案失败，按 UNKNOWN 降级处理");
        }
        return status;
    }

    private static String aiDraftSafetyViolation(
            String draftText,
            String allergyStatus,
            List<String> pendingAllergens
    ) {
        if (pendingAllergens != null) {
            for (String pending : pendingAllergens) {
                if (pending != null && !pending.isBlank() && draftText.contains(pending)) {
                    return "AI 文本包含待核实过敏原「" + pending + "」，已拒采并降级为本地规则提取";
                }
            }
        }
        if ("UNKNOWN".equalsIgnoreCase(allergyStatus)) {
            for (String forbidden : List.of(
                    "无过敏", "无已知", "否认过敏", "否认药物过敏", "无药物过敏", "无食物过敏", "平素体健")) {
                if (draftText.contains(forbidden)) {
                    return "过敏史尚未核实，AI 文本包含「" + forbidden + "」表述，已拒采并降级为本地规则提取";
                }
            }
        }
        return null;
    }

    private Map<String, String> structuredSections(EmrRecordVersionEntity version, List<String> secrets) {
        Map<String, String> sections = new LinkedHashMap<>();
        if (version == null || version.getContentJson() == null || version.getContentJson().isBlank()) {
            return sections;
        }
        try {
            JsonNode root = ConfigJson.read(writes.objectMapper, version.getContentJson());
            JsonNode array = root == null ? null : root.get("sections");
            if (array != null && array.isArray()) {
                for (JsonNode section : array) {
                    String code = section.path("code").asText("").trim();
                    String title = section.path("title").asText("").trim();
                    String content = section.path("content").asText("");
                    if (content.isBlank()) {
                        content = sectionFieldsText(section.path("fields"));
                    }
                    if (content.isBlank()) {
                        continue;
                    }
                    String key = !code.isEmpty() ? code : (!title.isEmpty() ? title : "section" + (sections.size() + 1));
                    sections.putIfAbsent(key, EmrRedactor.redact(content.trim(), secrets));
                }
            }
        } catch (RuntimeException ignored) {
            // 内容无法解析时继续回退 plainText/标题
        }
        return sections;
    }

    private String tierHistoryExcerpt(
            String detailTier,
            EmrRecordVersionEntity version,
            String fallbackTitle,
            Map<String, String> sections,
            List<String> secrets
    ) {
        List<String> parts = new ArrayList<>();
        int maxLength;
        if ("DETAILED".equals(detailTier)) {
            maxLength = 500;
            for (String content : sections.values()) {
                if (content != null && !content.isBlank()) {
                    parts.add(content.trim());
                }
            }
        } else if ("SUMMARY".equals(detailTier)) {
            maxLength = 240;
            for (Map.Entry<String, String> entry : sections.entrySet()) {
                if (matchesSummarySection(entry.getKey()) && entry.getValue() != null && !entry.getValue().isBlank()) {
                    parts.add(entry.getValue().trim());
                }
            }
        } else {
            maxLength = 100;
            for (Map.Entry<String, String> entry : sections.entrySet()) {
                if (matchesBriefSection(entry.getKey()) && entry.getValue() != null && !entry.getValue().isBlank()) {
                    parts.add(entry.getValue().trim());
                }
            }
        }
        String excerpt;
        if (!parts.isEmpty()) {
            excerpt = String.join("；", new LinkedHashSet<>(parts));
        } else if (version != null && version.getPlainText() != null && !version.getPlainText().isBlank()) {
            excerpt = version.getPlainText().trim();
        } else {
            excerpt = fallbackTitle == null ? "" : fallbackTitle.trim();
        }
        excerpt = EmrRedactor.redact(excerpt, secrets);
        return excerpt.length() > maxLength ? excerpt.substring(0, maxLength) : excerpt;
    }

    private static boolean matchesSummarySection(String key) {
        String normalized = normalizeAlias(key);
        for (String alias : List.of(
                "pasthistory", "既往史", "diagnosis", "初步诊断", "出院诊断",
                "surgery", "手术史", "medication", "drug", "用药", "处方",
                "treatmentplan", "处理计划")) {
            if (normalized.contains(alias)) {
                return true;
            }
        }
        return false;
    }

    private static boolean matchesBriefSection(String key) {
        String normalized = normalizeAlias(key);
        for (String alias : List.of(
                "diagnosis", "初步诊断", "出院诊断", "surgery", "手术史", "pasthistory", "既往史")) {
            if (normalized.contains(alias)) {
                return true;
            }
        }
        return false;
    }

    private static String normalizeAlias(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        return raw.trim().toLowerCase(Locale.ROOT)
                .replace("_", "").replace("-", "").replace(" ", "");
    }

    private static String sectionFieldsText(JsonNode fields) {
        if (fields == null || !fields.isObject()) {
            return "";
        }
        List<String> values = new ArrayList<>();
        var names = fields.fieldNames();
        while (names.hasNext()) {
            JsonNode value = fields.get(names.next());
            if (value != null && value.isValueNode() && !value.isNull()) {
                String text = value.asText("").trim();
                if (!text.isBlank()) {
                    values.add(text);
                }
            }
        }
        return String.join("；", values);
    }

    private static String nullableText(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private VerifiedPatientHistory verifiedPatientHistory(AuthenticatedActor actor, long patientId) {
        String patientText = Long.toString(patientId);
        if (actor.hasRole(RoleCode.ADMIN) || actor.hasRole(RoleCode.QC_OFFICER)) {
            PatientAccessContext context = new PatientAccessContext(
                    PatientAccessContext.PURPOSE_INPATIENT_APPLICATION, null, null, null);
            requireVerified(patientText, context);
            return new VerifiedPatientHistory(context, patientSecrets(actor, patientText, context));
        }
        PatientAccessContext gate = new PatientAccessContext(
                PatientAccessContext.PURPOSE_INPATIENT_APPLICATION, null, null, null);
        requireVerified(patientText, gate);
        PatientAccessContext linked = readableContext(actor, patientId);
        if (linked == null) {
            throw new DomainExceptions.AccessDeniedForResourceException("无权读取该患者的病历摘要");
        }
        requireVerified(patientText, linked);
        return new VerifiedPatientHistory(linked, patientSecrets(actor, patientText, linked));
    }

    private List<String> assertPatientHistoryReadable(AuthenticatedActor actor, long patientId) {
        return verifiedPatientHistory(actor, patientId).secrets();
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
        if (!actor.isOutpatientWorkstation()) {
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
        if (!actor.hasRole(RoleCode.DOCTOR) && !actor.hasRole(RoleCode.RESIDENT) && !actor.hasRole(RoleCode.ATTENDING) && !actor.hasRole(RoleCode.CHIEF)) {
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

    private record VerifiedPatientHistory(PatientAccessContext context, List<String> secrets) {
    }

    private record AuditText(long encounterId, String argsJson, String summaryJson) {
    }
}
