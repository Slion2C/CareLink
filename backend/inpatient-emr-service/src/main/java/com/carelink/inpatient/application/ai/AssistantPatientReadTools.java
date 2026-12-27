package com.carelink.inpatient.application.ai;

import com.carelink.inpatient.application.ai.AiModels.ToolExecuteRequest;
import com.carelink.inpatient.application.ai.AiModels.ToolExecutionResult;
import com.carelink.inpatient.application.discharge.ChargeService;
import com.carelink.inpatient.application.emr.EmrQueryService;
import com.carelink.inpatient.application.port.AiPort;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.TraceContext;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Component;
import static com.carelink.inpatient.application.ai.AssistantClinicalFormatter.*;

/**
 * 患者上下文只读工具：复用 AiToolService 统一审计/脱敏/权限校验，
 * 费用汇总经 ChargeService 门面只读查询；回答按提问方面裁剪。
 */
@Component
class AssistantPatientReadTools {

    private static final String NO_PATIENT_SELECTED = "请先在 AI 助手顶部选择患者后再查询。";

    private final EmrQueryService emrQueries;
    private final ChargeService chargeService;
    private final AiToolService aiToolService;
    private final AiPort aiPort;
    private final ObjectMapper objectMapper;
    private final AssistantModelTracker tracker;

    AssistantPatientReadTools(EmrQueryService emrQueries,
                              ChargeService chargeService,
                              AiToolService aiToolService,
                              AiPort aiPort,
                              ObjectMapper objectMapper,
                              AssistantModelTracker tracker) {
        this.emrQueries = emrQueries;
        this.chargeService = chargeService;
        this.aiToolService = aiToolService;
        this.aiPort = aiPort;
        this.objectMapper = objectMapper;
        this.tracker = tracker;
    }

    /** 按姓名/编号/住院号在本人患者列表内解析住院记录，解析不到返回 null。 */
    String resolveEncounterByName(String patientName) {
        if (patientName == null) return null;
        try {
            for (var box : emrQueries.myPatients()) {
                if (box.encounterId() == null) continue;
                if (patientName.equals(box.patientName()) || patientName.equals(box.patientId())
                        || patientName.equals(box.inpatientNo())
                        || (box.patientName() != null && box.patientName().contains(patientName))) {
                    return box.encounterId();
                }
            }
        } catch (RuntimeException ignored) {
        }
        return null;
    }

    record PatientTarget(AssistantChatService.ChatRequest request, String errorReply) {
    }

    /**
     * 患者只读工具统一按 patientName 解析当前有权访问的患者：未选患者时可直接按姓名/患者编号/住院号定位；
     * 提供了 patientName 但解析不到（含已选患者与姓名不一致）返回明确未找到提示，绝不回退读取其他患者；
     * 未提供 patientName 时保持原 request（未选患者由各工具继续返回 NO_PATIENT_SELECTED）。
     */
    PatientTarget resolvePatientTarget(AssistantChatService.ChatRequest request, JsonNode args) {
        String patientName = argText(args, "patientName");
        if (patientName == null) {
            return new PatientTarget(request, null);
        }
        String resolved = resolveEncounterByName(patientName);
        if (resolved == null) {
            return new PatientTarget(request, patientNotFoundReply(patientName));
        }
        if (resolved.equals(request.encounterId())) {
            return new PatientTarget(request, null);
        }
        return new PatientTarget(new AssistantChatService.ChatRequest(request.message(), request.wardId(), request.sessionId(), resolved), null);
    }

    // ---------------------------------------------------------------------
    // 患者上下文只读工具（复用 AiToolService，统一审计/脱敏/权限校验）
    // ---------------------------------------------------------------------

    /** 当前登录人有权访问的在院患者列表：直接复用 EmrQueryService.myPatients() 的权限过滤，不绕过、不泄露无权限患者。 */
    AssistantChatService.ToolResult listMyPatients() {
        try {
            var boxes = emrQueries.myPatients();
            if (boxes == null || boxes.isEmpty()) {
                return new AssistantChatService.ToolResult("当前没有可访问的在院患者。", null, null);
            }
            int total = boxes.size();
            int limit = Math.min(total, 20);
            StringBuilder reply = new StringBuilder("【我的患者】\n");
            reply.append("共 ").append(total).append(" 位可访问的在院患者");
            if (total > limit) {
                reply.append("（仅显示前 ").append(limit).append(" 位）");
            }
            reply.append("：\n");
            for (int i = 0; i < limit; i++) {
                var box = boxes.get(i);
                String name = firstNonBlank(textOf(box.patientName()), "姓名未记录");
                String patientId = firstNonBlank(textOf(box.patientId()), "未知");
                String inpatientNo = firstNonBlank(textOf(box.inpatientNo()), "未记录");
                String diagnosis = firstNonBlank(textOf(box.admissionDiagnosisName()), "未记录");
                String ward = firstNonBlank(textOf(box.wardName()), "未分配病区");
                String bed = firstNonBlank(textOf(box.bedNo()), "未分配床位");
                reply.append(i + 1).append(". ").append(name)
                        .append("（患者编号：").append(patientId)
                        .append("，住院号：").append(inpatientNo).append("）\n");
                reply.append("   - 入院诊断：").append(diagnosis).append('\n');
                reply.append("   - 病区/床位：").append(ward).append(" / ").append(bed).append('\n');
                reply.append("   - 在院状态：").append(inpatientStatusText(textOf(box.status()))).append('\n');
            }
            if (total > limit) {
                reply.append("其余 ").append(total - limit).append(" 位未显示，请到患者列表查看或进一步筛选。\n");
            }
            reply.append("可继续告诉我患者姓名/患者编号/住院号，查询其患者信息、病历摘要、有效医嘱或检验检查结果。");
            return new AssistantChatService.ToolResult(reply.toString().trim(), null, null);
        } catch (RuntimeException ex) {
            return new AssistantChatService.ToolResult("患者列表暂时无法读取，请稍后重试或到患者列表查看。", null, null);
        }
    }

    AssistantChatService.ToolResult patientInfo(AuthenticatedActor actor, String message, AssistantChatService.ChatRequest request, JsonNode args) {
        String encounterId = selectedEncounterId(request);
        if (encounterId == null) {
            // 规则降级无 patientName 参数时，按消息中出现的姓名/患者编号/住院号在本人患者列表内解析
            // （护士/护士长为本病区患者，跨病区不在列表内仍拒绝），与费用工具一致。
            encounterId = resolveEncounterByMessage(message);
        }
        if (encounterId == null) {
            return new AssistantChatService.ToolResult(NO_PATIENT_SELECTED, null, null);
        }
        try {
            Map<String, Object> data = mapOf(executeReadTool("get_patient_context", encounterId));
            String aspect = argText(args, "aspect");
            // aspect 判定前剥离患者姓名/编号/住院号，避免姓名本身含“过敏/分期”等词污染提问方面；
            // 只问护理级别/分期时明确 aspect，只答该方面（确定性裁剪，不依赖模型复述整包数据）。
            String scopedMessage = messageWithoutPatientTokens(message, encounterId);
            if (aspect == null && questionScopes(scopedMessage).equals(Set.of("care_level"))) {
                aspect = "care_level";
            }
            return new AssistantChatService.ToolResult(
                    composePatientAnswer(actor, scopedMessage, "patient_info", data,
                            scopes -> renderPatientInfo(data, scopes), aspect), null, null);
        } catch (RuntimeException ex) {
            return new AssistantChatService.ToolResult("无法读取该患者信息，请确认已选择当前有权限的患者。", null, null);
        }
    }

    /**
     * 规则降级（无模型/模型不可用）时的确定性回答：按提问方面（aspect）裁剪，
     * 只渲染被问到的方面；概览才给全量。内部编号（住院记录/科室/医护编号等长数字 ID）
     * 与英文状态码一律不进回答，状态/类型统一经中文标签映射，未知编码兜底中文。
     * 患者编号/住院号/病区与床位编码是用户可见的查询标识，保留。
     */

    /** 主管医护只展示姓名；无姓名数据时只说已分配/未分配，内部医护编号不进回答。 */

    /** 危急值行：来源与状态一律中文标签，英文来源/状态码不进回答。 */

    /**
     * 护理级别/分期文本：有最新评估时为「一级护理（分期：进展期，生效日期：…，评估人：…）」；
     * 无评估时回退住院记录当前级别并注明未评估分期，不虚构分期/生效日期/评估人。
     */

    /** 待生效评估只标注、不当当前级别：如「；另有待生效评估：二级护理（生效日期：…，尚未变更当前护理级别）」。 */

    /** 分期中文与前端 labels 一致：EARLY 初期 / PROGRESSIVE 进展期 / LATE 晚期。 */

    AssistantChatService.ToolResult patientEmrSummary(AuthenticatedActor actor, String message, AssistantChatService.ChatRequest request) {
        String encounterId = selectedEncounterId(request);
        if (encounterId == null) {
            encounterId = resolveEncounterByMessage(message);
        }
        if (encounterId == null) {
            return new AssistantChatService.ToolResult(NO_PATIENT_SELECTED, null, null);
        }
        try {
            Map<String, Object> data = mapOf(executeReadTool("get_emr_history", encounterId));
            return new AssistantChatService.ToolResult(
                    composePatientAnswer(actor, message, "patient_emr", data,
                            scopes -> renderEmrSummary(data), null), null, null);
        } catch (RuntimeException ex) {
            return new AssistantChatService.ToolResult("无法读取该患者病历摘要，请确认已选择当前有权限的患者。", null, null);
        }
    }

    AssistantChatService.ToolResult patientActiveOrders(AuthenticatedActor actor, String message, AssistantChatService.ChatRequest request) {
        String encounterId = selectedEncounterId(request);
        if (encounterId == null) {
            encounterId = resolveEncounterByMessage(message);
        }
        if (encounterId == null) {
            return new AssistantChatService.ToolResult(NO_PATIENT_SELECTED, null, null);
        }
        try {
            Map<String, Object> data = mapOf(executeReadTool("get_active_orders", encounterId));
            return new AssistantChatService.ToolResult(
                    composePatientAnswer(actor, message, "patient_orders", data,
                            scopes -> renderActiveOrders(data), null), null, null);
        } catch (RuntimeException ex) {
            return new AssistantChatService.ToolResult("无法读取该患者当前有效医嘱，请确认已选择当前有权限的患者。", null, null);
        }
    }

    AssistantChatService.ToolResult patientDiagnostics(AuthenticatedActor actor, String message, AssistantChatService.ChatRequest request) {
        String encounterId = selectedEncounterId(request);
        if (encounterId == null) {
            encounterId = resolveEncounterByMessage(message);
        }
        if (encounterId == null) {
            return new AssistantChatService.ToolResult(NO_PATIENT_SELECTED, null, null);
        }
        try {
            Map<String, Object> data = mapOf(executeReadTool("get_diagnostic_results", encounterId));
            return new AssistantChatService.ToolResult(
                    composePatientAnswer(actor, messageWithoutPatientTokens(message, encounterId),
                            "patient_diagnostics", data,
                            scopes -> renderDiagnostics(data, scopes), null), null, null);
        } catch (RuntimeException ex) {
            return new AssistantChatService.ToolResult("无法读取该患者检验检查结果，请确认已选择当前有权限的患者。", null, null);
        }
    }

    AssistantChatService.ToolResult patientCharges(String message, AssistantChatService.ChatRequest request, JsonNode args) {
        String encounterId = selectedEncounterId(request);
        if (encounterId == null) {
            encounterId = resolveEncounterByMessage(message);
        }
        if (encounterId == null) {
            return new AssistantChatService.ToolResult(NO_PATIENT_SELECTED, null, null);
        }
        try {
            var account = chargeService.account(encounterId);
            if (account == null || account.occurredAmount() == null
                    || account.occurredAmount().signum() == 0) {
                return new AssistantChatService.ToolResult("该患者暂无费用记录。", null, null);
            }
            String aspect = chargeAspect(argText(args, "aspect"), message);
            String reply = switch (aspect == null ? "" : aspect) {
                case "self_pay" -> "该患者自付金额 " + money(account.selfPayAmount())
                        + "（医保类型：" + insuranceTypeLabel(account.insuranceType()) + "）。";
                case "reimbursable" -> "该患者可报销金额 " + money(account.reimbursableAmount()) + "。";
                case "total" -> "该患者费用总额 " + money(account.occurredAmount()) + "。";
                case "pending" -> "该患者待确认拆分金额 " + money(account.pendingSplitAmount()) + "。";
                case "categories" -> "【费用分类汇总】\n" + chargeCategoryLines(account);
                default -> {
                    java.math.BigDecimal outstanding = account.outstandingAmount() != null
                            ? account.outstandingAmount()
                            : account.occurredAmount().subtract(
                                    account.settledAmount() == null
                                            ? java.math.BigDecimal.ZERO : account.settledAmount());
                    yield "【费用概览】（医保类型：" + insuranceTypeLabel(account.insuranceType()) + "）\n"
                            + "- 费用总额：" + money(account.occurredAmount()) + "\n"
                            + "- 自付金额：" + money(account.selfPayAmount()) + "\n"
                            + "- 可报销金额：" + money(account.reimbursableAmount()) + "\n"
                            + "- 待确认拆分：" + money(account.pendingSplitAmount()) + "\n"
                            + "- 已结算：" + money(account.settledAmount()) + "\n"
                            + "- 待结算：" + money(outstanding) + "\n"
                            + "分类汇总：\n" + chargeCategoryLines(account);
                }
            };
            return new AssistantChatService.ToolResult(reply, null, null);
        } catch (RuntimeException ex) {
            return new AssistantChatService.ToolResult("无法读取该患者费用信息，请确认已选择当前有权限的患者。", null, null);
        }
    }

    String resolveEncounterByMessage(String message) {
        if (message == null || message.isBlank()) return null;
        try {
            String bestEncounter = null;
            int bestLength = 0;
            for (var box : emrQueries.myPatients()) {
                if (box.encounterId() == null) continue;
                for (String token : new String[]{box.patientName(), box.patientId(), box.inpatientNo()}) {
                    if (token != null && token.length() >= 2 && token.length() > bestLength
                            && message.contains(token)) {
                        bestEncounter = box.encounterId();
                        bestLength = token.length();
                    }
                }
            }
            return bestEncounter;
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private String messageWithoutPatientTokens(String message, String encounterId) {
        if (message == null || encounterId == null) return message;
        try {
            for (var box : emrQueries.myPatients()) {
                if (!encounterId.equals(box.encounterId())) continue;
                String stripped = message;
                for (String token : new String[]{box.patientName(), box.patientId(), box.inpatientNo()}) {
                    if (token != null && token.length() >= 2) {
                        stripped = stripped.replace(token, "");
                    }
                }
                return stripped;
            }
        } catch (RuntimeException ignored) {
        }
        return message;
    }

    private String composePatientAnswer(
            AuthenticatedActor actor,
            String message,
            String toolName,
            Map<String, Object> data,
            java.util.function.Function<Set<String>, String> fallbackByScopes,
            String aspect
    ) {
        Set<String> scopes = aspect != null && QUESTION_SCOPES.containsKey(aspect)
                ? Set.of(aspect) : questionScopes(message);
        String fallback = fallbackByScopes.apply(scopes);
        // 过敏结论后校验准备：本轮回答涉及过敏（概览或过敏方面）时，
        // 过敏段以工具三态结论原文为准，模型二次组织不得改写。
        boolean allergyInScope = "patient_info".equals(toolName)
                && (scopes.isEmpty() || scopes.contains("allergy"))
                && (data.containsKey("allergyStatus") || data.containsKey("allergies"));
        String canonicalAllergy = allergyInScope ? allergyBlock(data) : null;
        List<String> allergenNames = allergyInScope
                ? listOfMaps(data.get("allergies")).stream()
                        .map(item -> textOf(item.get("allergen")))
                        .filter(name -> name != null && !name.isBlank()).toList()
                : List.of();
        try {
            ObjectNode input = objectMapper.createObjectNode();
            input.put("question", message == null ? "" : message);
            input.put("toolName", toolName);
            input.put("answerScope", scopes.isEmpty() ? "full" : String.join(",", scopes));
            input.put("answerRule", "只回答用户问到的方面，使用中文标签，不要输出内部编号或英文状态码"
                    + (allergyInScope
                            ? "；过敏结论以 toolData.allergyConclusion 为准，不得改写为其他结论" : ""));
            Map<String, Object> scopedData = new LinkedHashMap<>(scopeToolData(data, scopes));
            if (allergyInScope) {
                // 喂模型的数据也用三态结论口径，避免状态码与明细不一致时模型先被误导
                scopedData.put("allergyConclusion", allergyConclusion(data).headline());
                scopedData.put("allergyStatus", allergyConclusion(data).headline());
            }
            input.set("toolData", objectMapper.valueToTree(sanitizeToolData(scopedData)));
            AiPort.AiStructuredResponse response = aiPort.structured(new AiPort.AiStructuredRequest(
                    TraceContext.currentTraceId(), AiPort.InpatientAiScene.EMR_CHAT, "1", input));
            if (response == null || response.output() == null) {
                return fallback;
            }
            String composed = structuredModelText(response.output());
            if (composed.isBlank() || composed.contains("STUB") || leaksInternalCode(composed, data)) {
                return fallback;
            }
            tracker.noteModelUsed(response.modelVersion());
            return allergyInScope
                    ? enforceAllergyConclusion(composed, canonicalAllergy, allergenNames)
                    : composed;
        } catch (RuntimeException ex) {
            return fallback;
        }
    }

    private Object executeReadTool(String toolName, String encounterId) {
        String idempotencyKey = "assistant-read-" + UUID.randomUUID().toString().replace("-", "").substring(0, 24);
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("encounterId", encounterId);
        ToolExecutionResult result = aiToolService.execute(
                toolName,
                idempotencyKey,
                new ToolExecuteRequest(encounterId, args, null)
        );
        return result == null ? null : result.result();
    }

    /** 流式最终回答：chatStream 逐 token 推送，失败/为空时降级 structured。 */
}
