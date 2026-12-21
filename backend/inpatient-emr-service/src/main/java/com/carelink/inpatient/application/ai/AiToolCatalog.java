package com.carelink.inpatient.application.ai;

import com.carelink.inpatient.application.ai.AiModels.ToolDescriptor;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class AiToolCatalog {

    private static final List<ToolDescriptor> TOOLS = List.of(
            tool("get_patient_context", "读取脱敏后的住院上下文", "READ", false, List.of("encounterId"), List.of()),
            tool("get_outpatient_history", "仅在存在挂号单时读取门诊摘要", "READ", false, List.of("encounterId"), List.of()),
            tool("get_active_orders", "读取当前有效医嘱与执行计划进度", "READ", false, List.of("encounterId"), List.of()),
            tool("get_diagnostic_results", "读取带来源标记的检验检查", "READ", false, List.of("encounterId"), List.of()),
            tool("get_drug_info", "读取药品知识，未校验结果不得当成事实", "READ", false, List.of("drugId"), List.of()),
            tool("validate_emr_draft", "校验病历草稿的阻断项与警告", "READ", false, List.of("recordId"), List.of()),
            tool("get_bed_candidates", "按空床与约束给出候选，不分配床位", "READ", false, List.of("encounterId"), List.of()),
            tool("propose_emr_archive", "建议归档并签发确认令牌", "WRITE_SUGGEST", true, List.of("recordId", "versionId", "archiveType"), List.of()),
            tool("archive_emr_record", "凭确认令牌提交归档", "WRITE_COMMIT", true, List.of("recordId", "versionId", "archiveType"), List.of("confirmationId"))
    );

    private AiToolCatalog() {
    }

    public static List<ToolDescriptor> tools() {
        return TOOLS;
    }

    public static ToolDescriptor require(String name) {
        return TOOLS.stream().filter(tool -> tool.name().equals(name)).findFirst().orElse(null);
    }

    private static ToolDescriptor tool(
            String name,
            String description,
            String mode,
            boolean confirm,
            List<String> required,
            List<String> optional
    ) {
        Map<String, Object> properties = new LinkedHashMap<>();
        for (String field : required) {
            properties.put(field, Map.of("type", "string"));
        }
        for (String field : optional) {
            properties.putIfAbsent(field, Map.of("type", "string"));
        }
        if (!properties.containsKey("encounterId")) {
            properties.put("encounterId", Map.of("type", "string"));
        }
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties);
        schema.put("required", required);
        schema.put("additionalProperties", false);
        return new ToolDescriptor(name, description, mode, confirm, schema);
    }
}
