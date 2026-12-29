package com.carelink.inpatient.application.ai;

import com.carelink.inpatient.application.ai.AiModels.ToolDescriptor;
import com.carelink.inpatient.application.ai.AiModels.ToolExecuteRequest;
import com.carelink.inpatient.application.ai.AiModels.ToolExecutionResult;
import com.carelink.inpatient.application.emr.ClinicalAccess;
import com.carelink.inpatient.application.common.ClinicalIds;
import com.carelink.inpatient.application.emr.EmrRedactor;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.domain.exception.ErrorCode;
import com.carelink.inpatient.application.port.PatientPort;
import com.carelink.inpatient.application.port.StaffPort;
import com.carelink.inpatient.application.port.PatientPort.PatientAccessContext;
import com.carelink.inpatient.infrastructure.persistence.entity.AiToolCallEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrRecordEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientEncounterEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.WardEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.AiToolCallMapper;
import com.carelink.inpatient.application.port.EmrRecordRepository;
import com.carelink.inpatient.application.port.InpatientEncounterRepository;
import com.carelink.inpatient.application.port.WardRepository;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.TraceContext;
import com.carelink.inpatient.infrastructure.security.WorkstationGuard;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.*;

@Component
public class AiToolAuditSupport {

    private static final String REDACTED_AUDIT = "{\"redacted\":true}";

    private final AiToolCallMapper toolCallMapper;
    private final InpatientEncounterRepository encounterRepository;
    private final WardRepository wardRepository;
    private final EmrRecordRepository emrRecordRepository;
    private final PatientPort patientPort;
    private final StaffPort staffPort;
    private final AiWrites writes;

    public AiToolAuditSupport(
            AiToolCallMapper toolCallMapper,
            InpatientEncounterRepository encounterRepository,
            WardRepository wardRepository,
            EmrRecordRepository emrRecordRepository,
            PatientPort patientPort,
            StaffPort staffPort,
            AiWrites writes
    ) {
        this.toolCallMapper = toolCallMapper;
        this.encounterRepository = encounterRepository;
        this.wardRepository = wardRepository;
        this.emrRecordRepository = emrRecordRepository;
        this.patientPort = patientPort;
        this.staffPort = staffPort;
        this.writes = writes;
    }

    public ToolExecutionResult succeeded(
            ToolDescriptor tool,
            AuthenticatedActor actor,
            ToolExecuteRequest command,
            Object result,
            long started
    ) {
        return succeeded(tool, actor, command, result, started, List.of());
    }

    public ToolExecutionResult succeeded(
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
        return new ToolExecutionResult(tool.name(), "SUCCEEDED", result, false, null, ClinicalIds.text(call.getId()), "已完成");
    }

    public void auditFailure(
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

    public void auditUnknown(AuthenticatedActor actor, String toolName, ToolExecuteRequest command) {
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
        call.setCreatedBy(ClinicalIds.actorId(actor));
        call.setUpdatedBy(ClinicalIds.actorId(actor));
        return call;
    }

    public InpatientEncounterEntity scoped(AuthenticatedActor actor, long encounterId) {
        InpatientEncounterEntity encounter = encounterRepository.selectById(encounterId);
        if (encounter == null) {
            throw new DomainExceptions.ResourceNotFoundException("住院记录不存在");
        }
        String wardCode = null;
        if (encounter.getWardId() != null) {
            WardEntity ward = wardRepository.selectById(encounter.getWardId());
            wardCode = ward == null ? null : ward.getWardCode();
        }
        ClinicalAccess.assertEncounterRead(actor, encounter, wardCode, staffPort, "无权访问该患者的住院数据");
        return encounter;
    }

    public void guardArchiveTool(AuthenticatedActor actor, ToolExecuteRequest command) {
        Map<String, Object> args = command.args() == null ? Map.of() : command.args();
        String encounter = text(command.encounterId());
        if (encounter == null || encounter.isBlank()) {
            encounter = text(args.get("encounterId"));
        }
        String category = null;
        String recordText = text(args.get("recordId"));
        if (recordText != null && !recordText.isBlank()) {
            try {
                EmrRecordEntity record = emrRecordRepository.selectById(ClinicalIds.parseId(recordText, "病历编号"));
                if (record != null) {
                    category = record.getEmrCategory();
                }
            } catch (RuntimeException ignored) {
                // 无效病历编号交由后续参数校验/资源不存在处理，这里只做已存在病历的轨道守卫。
            }
        }
        WorkstationGuard.assertOutpatientArchiveToolAllowed(actor, encounter, category);
    }

    public static void requireSchema(ToolDescriptor tool, Map<String, Object> args) {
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
            return ClinicalIds.parseId(raw, "住院编号");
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

    public List<String> encounterSecrets(long encounterId) {
        try {
            return secretNames(encounterId);
        } catch (DomainExceptions.ExternalServiceException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            throw new DomainExceptions.ExternalServiceException("患者档案不可用，不能输出未脱敏内容");
        }
    }

    public List<String> secretNames(long encounterId) {
        if (encounterId <= 0L) {
            return List.of();
        }
        InpatientEncounterEntity encounter = encounterRepository.selectById(encounterId);
        if (encounter == null || encounter.getPatientId() == null) {
            return List.of();
        }
        PatientPort.PatientBasic patient = patientPort.getPatientBasic(
                ClinicalIds.text(encounter.getPatientId()),
                new PatientAccessContext(PatientAccessContext.PURPOSE_INPATIENT_RECORD, null, ClinicalIds.text(encounter.getId()), null));
        if (patient == null || patient.patientName() == null || patient.patientName().isBlank()) {
            return List.of();
        }
        return List.of(patient.patientName());
    }

    public static String confirmationOf(ToolExecuteRequest command, Map<String, Object> args) {
        if (command.confirmationId() != null && !command.confirmationId().isBlank()) {
            return command.confirmationId().trim();
        }
        return text(args.get("confirmationId"));
    }

    public static String suppliedEncounter(ToolExecuteRequest command, Map<String, Object> args) {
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

    public static long encounterId(ToolExecuteRequest command, Map<String, Object> args) {
        String raw = command.encounterId();
        if (raw == null || raw.isBlank()) {
            raw = args == null ? null : text(args.get("encounterId"));
        }
        return ClinicalIds.parseId(raw, "住院编号");
    }

    public static String text(Object value) {
        return value == null ? null : String.valueOf(value).trim();
    }

    private static int duration(long started) {
        long millis = (System.nanoTime() - started) / 1_000_000L;
        return millis > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) Math.max(millis, 0);
    }

    public static String clip(String value, int max) {
        if (value == null) {
            return null;
        }
        return value.length() <= max ? value : value.substring(0, max);
    }

    public static String redactOrNull(String value, List<String> secrets) {
        return value == null ? null : EmrRedactor.redact(value, secrets);
    }

    public static boolean matchesSummarySection(String key) {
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

    public static boolean matchesBriefSection(String key) {
        String normalized = normalizeAlias(key);
        for (String alias : List.of(
                "diagnosis", "初步诊断", "出院诊断", "surgery", "手术史", "pasthistory", "既往史")) {
            if (normalized.contains(alias)) {
                return true;
            }
        }
        return false;
    }

    public static String normalizeAlias(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        return raw.trim().toLowerCase(Locale.ROOT)
                .replace("_", "").replace("-", "").replace(" ", "");
    }

    public static String sectionFieldsText(JsonNode fields) {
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

    public static String nullableText(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    public record RedactedBody(Map<String, Object> body, List<String> secrets) {
    }

    public record AuditText(long encounterId, String argsJson, String summaryJson) {
    }
}
