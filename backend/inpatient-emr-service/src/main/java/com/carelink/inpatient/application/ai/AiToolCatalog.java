package com.carelink.inpatient.application.ai;

import com.carelink.inpatient.application.ai.AiModels.ToolDescriptor;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

public final class AiToolCatalog {

    private static final Set<String> EMR_GENERATION_FORBIDDEN = Set.of(
            "propose_emr_archive", "archive_emr_record", "get_bed_candidates");

    private static final Set<String> EMR_GENERATION_READ = Set.of(
            "get_patient_context",
            "get_outpatient_history",
            "get_emr_history",
            "get_active_orders",
            "get_diagnostic_results",
            "get_drug_info",
            "get_emr_template",
            "search_rag_knowledge",
            "validate_emr_draft"
    );

    private static final List<ToolDescriptor> TOOLS = List.of(
            tool("get_patient_context",
                    "读取当前住院患者上下文：基本信息、住院号/状态/入院诊断、病区/房间/床位、科室、主管医护、过敏状态/过敏项与护理级别/分期（最新护理评估的级别名/分期/生效日期/评估人，无评估时回退住院记录当前级别并标注未评估），以及临床概览（最新生命体征-来源病历体格检查文本、近期病情变化/病历摘要、执行中有效医嘱与用药、检验检查条目与来源/是否核实、危急值）；生命体征非实时监护数据，未记录项明确提示",
                    "READ", false, List.of("encounterId"), List.of()),
            tool("get_outpatient_history",
                    "若住院记录关联来源挂号单，读取挂号单编号/状态/科室摘要；无来源返回空（不返回完整门诊病历）",
                    "READ", false, List.of("encounterId"), List.of()),
            tool("get_emr_history",
                    "读取同患者最近 5 份非作废病历的类型、日期、状态与脱敏摘要；可选 synthesizePastHistory 生成既往史建议",
                    "READ", false, List.of(), List.of("patientId", "encounterId", "registrationId", "synthesizePastHistory")),
            tool("get_active_orders",
                    "读取住院记录状态为 ACTIVE 的有效医嘱项目及执行计划统计（不含其他状态医嘱）",
                    "READ", false, List.of("encounterId"), List.of()),
            tool("get_diagnostic_results",
                    "读取检验/检查结果条目、来源标签与是否已核实，并附当前住院记录最近危急值（项目、结果、参考范围、来源、状态）；不返回报告原文",
                    "READ", false, List.of("encounterId"), List.of()),
            tool("get_drug_info",
                    "读取药品知识提示（不替代过敏校验与药房相互作用校验；以实际实现为准）",
                    "READ", false, List.of("drugId"), List.of()),
            tool("get_emr_template",
                    "读取启用中的病历模板与章节结构",
                    "READ", false, List.of("recordType"), List.of("templateCode")),
            tool("search_rag_knowledge",
                    "检索诊疗规范/药品知识与过敏交叉相关规则，返回命中规范标题/评分与历史摘录，不生成处方",
                    "READ", false, List.of("query"), List.of("recordType", "patientId")),
            tool("validate_emr_draft",
                    "校验病历草稿，返回阻塞与警告问题清单",
                    "READ", false, List.of("recordId"), List.of()),
            tool("get_bed_candidates",
                    "读取当前住院记录所属病区（无病区时按收治科室启用病区）下可用、未锁定且未占用的候选空床；不按房型偏好评分、不自动分配",
                    "READ", false, List.of("encounterId"), List.of()),
            tool("propose_emr_archive",
                    "为指定病历版本生成归档确认令牌（不执行归档，需医生确认后提交）",
                    "WRITE_SUGGEST", true, List.of("recordId", "versionId", "archiveType"), List.of()),
            tool("archive_emr_record",
                    "凭确认令牌提交正式归档；缺少/无效确认令牌拒绝",
                    "WRITE_COMMIT", true, List.of("recordId", "versionId", "archiveType"), List.of("confirmationId"))
    );

    private AiToolCatalog() {
    }

    public static List<ToolDescriptor> tools() {
        return TOOLS;
    }

    public static ToolDescriptor require(String name) {
        return TOOLS.stream().filter(tool -> tool.name().equals(name)).findFirst().orElse(null);
    }

    public static boolean allowedForEmrGeneration(String name) {
        return name != null && !EMR_GENERATION_FORBIDDEN.contains(name) && EMR_GENERATION_READ.contains(name);
    }

    public static Set<String> emrGenerationTools() {
        return EMR_GENERATION_READ;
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
