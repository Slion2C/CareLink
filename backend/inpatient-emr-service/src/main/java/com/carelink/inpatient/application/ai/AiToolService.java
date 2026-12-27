package com.carelink.inpatient.application.ai;

import com.carelink.inpatient.application.ai.AiModels.ToolDescriptor;
import com.carelink.inpatient.application.ai.AiModels.ToolExecuteRequest;
import com.carelink.inpatient.application.ai.AiModels.ToolExecutionResult;
import com.carelink.inpatient.application.ai.AiToolAuditSupport.RedactedBody;
import com.carelink.inpatient.application.emr.ClinicalAccess;
import com.carelink.inpatient.application.emr.EmrArchiveModels.ArchiveEmrRequest;
import com.carelink.inpatient.application.emr.EmrArchiveModels.ArchiveProposal;
import com.carelink.inpatient.application.emr.EmrArchiveModels.ArchiveResult;
import com.carelink.inpatient.application.emr.EmrArchiveService;
import com.carelink.inpatient.application.common.ClinicalIds;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.idempotency.IdempotencyGuard;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrRecordEntity;
import com.carelink.inpatient.application.port.EmrRecordRepository;
import com.carelink.inpatient.infrastructure.security.ActorContext;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.carelink.inpatient.infrastructure.security.WorkstationGuard;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

@Service
public class AiToolService {

    private static final Set<String> ARCHIVE_TOOL_NAMES = Set.of(
            "emr_archive", "propose_emr_archive", "archive_emr_record");

    private final EmrArchiveService archiveService;
    private final EmrRecordRepository emrRecordRepository;
    private final IdempotencyGuard idempotencyGuard;
    private final AiWrites writes;
    private final AiToolAuditSupport auditSupport;
    private final AiClinicalContextToolHandler clinicalContextHandler;
    private final AiEmrHistoryToolHandler emrHistoryHandler;

    public AiToolService(
            EmrArchiveService archiveService,
            EmrRecordRepository emrRecordRepository,
            IdempotencyGuard idempotencyGuard,
            AiWrites writes,
            AiToolAuditSupport auditSupport,
            AiClinicalContextToolHandler clinicalContextHandler,
            AiEmrHistoryToolHandler emrHistoryHandler
    ) {
        this.archiveService = archiveService;
        this.emrRecordRepository = emrRecordRepository;
        this.idempotencyGuard = idempotencyGuard;
        this.writes = writes;
        this.auditSupport = auditSupport;
        this.clinicalContextHandler = clinicalContextHandler;
        this.emrHistoryHandler = emrHistoryHandler;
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
            auditSupport.guardArchiveTool(actor, command);
        }
        if (tool == null) {
            auditSupport.auditUnknown(actor, toolName, command);
            throw new DomainExceptions.ResourceNotFoundException("AI 工具不存在");
        }
        return idempotencyGuard.execute(actor.userId(), "K-02:" + tool.name() + ":" + command.encounterId(), idempotencyKey, writes.json(command), () ->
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
            AiToolAuditSupport.requireSchema(tool, args);
            ToolExecutionResult result = switch (tool.name()) {
                case "get_patient_context" -> auditSupport.succeeded(
                        tool, actor, command, clinicalContextHandler.patientContext(actor, command), started);
                case "get_outpatient_history" -> auditSupport.succeeded(
                        tool, actor, command, clinicalContextHandler.outpatientHistory(actor, command), started);
                case "get_active_orders" -> auditSupport.succeeded(
                        tool, actor, command, clinicalContextHandler.activeOrders(actor, command), started);
                case "get_diagnostic_results" -> auditSupport.succeeded(
                        tool, actor, command, clinicalContextHandler.diagnostics(actor, command), started);
                case "get_drug_info" -> auditSupport.succeeded(
                        tool, actor, command, emrHistoryHandler.drugInfo(args), started);
                case "get_emr_history" -> {
                    RedactedBody history = emrHistoryHandler.emrHistory(actor, args);
                    yield auditSupport.succeeded(
                            tool, actor, command, history.body(), started, history.secrets());
                }
                case "get_emr_template" -> auditSupport.succeeded(
                        tool, actor, command, emrHistoryHandler.emrTemplate(args), started);
                case "search_rag_knowledge" -> {
                    RedactedBody knowledge = emrHistoryHandler.searchKnowledge(actor, args);
                    yield auditSupport.succeeded(
                            tool, actor, command, knowledge.body(), started, knowledge.secrets());
                }
                case "validate_emr_draft" -> auditSupport.succeeded(
                        tool, actor, command, emrHistoryHandler.validateDraft(actor, args), started);
                case "get_bed_candidates" -> auditSupport.succeeded(
                        tool, actor, command, clinicalContextHandler.beds(actor, command), started);
                case "propose_emr_archive" -> propose(actor, command, args);
                case "archive_emr_record" -> commitArchive(command, args, idempotencyKey);
                default -> throw new DomainExceptions.ResourceNotFoundException("AI 工具不存在");
            };
            return result;
        } catch (DomainExceptions.ConfirmationRequiredException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            auditSupport.auditFailure(actor, tool, command, ex, started);
            throw ex;
        }
    }

    private ToolExecutionResult propose(AuthenticatedActor actor, ToolExecuteRequest command, Map<String, Object> args) {
        long recordId = ClinicalIds.parseId(AiToolAuditSupport.text(args.get("recordId")), "病历编号");
        EmrRecordEntity record = emrRecordRepository.selectById(recordId);
        if (record == null) {
            throw new DomainExceptions.ResourceNotFoundException("病历不存在");
        }
        WorkstationGuard.assertEmrCategoryAllowed(actor, record.getEmrCategory());
        String encounterText = null;
        if (!ClinicalAccess.outpatient(record)) {
            String supplied = AiToolAuditSupport.suppliedEncounter(command, args);
            long encounterId;
            if (supplied == null) {
                if (record.getEncounterId() == null) {
                    throw new DomainExceptions.ValidationException("住院编号不能为空");
                }
                encounterId = record.getEncounterId();
            } else {
                encounterId = ClinicalIds.parseId(supplied, "住院编号");
                if (!Objects.equals(record.getEncounterId(), encounterId)) {
                    throw new DomainExceptions.ValidationException("病历不属于当前住院记录");
                }
            }
            auditSupport.scoped(actor, encounterId);
            encounterText = Long.toString(encounterId);
        }
        ArchiveProposal proposal = archiveService.propose(
                encounterText,
                AiToolAuditSupport.text(args.get("recordId")),
                AiToolAuditSupport.text(args.get("versionId")),
                AiToolAuditSupport.text(args.get("archiveType"))
        );
        return new ToolExecutionResult(
                "propose_emr_archive",
                proposal.status(),
                Map.of("recordId", AiToolAuditSupport.text(args.get("recordId")), "versionId", AiToolAuditSupport.text(args.get("versionId"))),
                true,
                proposal.confirmationId(),
                proposal.toolCallId(),
                "归档需要医生确认"
        );
    }

    private ToolExecutionResult commitArchive(ToolExecuteRequest command, Map<String, Object> args, String idempotencyKey) {
        ArchiveResult archived = archiveService.archive(
                AiToolAuditSupport.text(args.get("recordId")),
                idempotencyKey,
                new ArchiveEmrRequest(
                        AiToolAuditSupport.text(args.get("versionId")),
                        AiToolAuditSupport.confirmationOf(command, args),
                        AiToolAuditSupport.text(args.get("archiveType"))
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
}
