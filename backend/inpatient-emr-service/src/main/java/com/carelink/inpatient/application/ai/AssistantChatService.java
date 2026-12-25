package com.carelink.inpatient.application.ai;
import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.carelink.inpatient.application.ai.AiModels.ToolExecuteRequest;
import com.carelink.inpatient.application.ai.AiModels.ToolExecutionResult;
import com.carelink.inpatient.application.nursing.NurseAssignmentRecommendService;
import com.carelink.inpatient.domain.exception.InpatientException;
import com.carelink.inpatient.infrastructure.integration.port.AiPort;
import com.carelink.inpatient.infrastructure.security.ActorContext;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.carelink.inpatient.infrastructure.security.TraceContext;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import static com.carelink.inpatient.application.ai.AssistantClinicalFormatter.*;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
/**
 * 统一 AI 助手：每个工作台首页可问。会话记忆保留最近 10 轮（按用户隔离），
 * 工具路由：派工推荐、知识库检索；其余问题带记忆上下文交模型回答，无模型时规则兜底。
 * 只读问答与推荐；低风险动作（派工/质控退回）经聊天内确认后执行，其余预填跳转确认。
 */
@Service
public class AssistantChatService {
    private static final Logger log = LoggerFactory.getLogger(AssistantChatService.class);
    private static final String SAFE_ACTION_FAILED_MESSAGE = "操作暂时无法完成，请稍后重试或到对应页面处理。";
    private static final Set<String> OUTPATIENT_TOOLS = Set.of("search_rag_knowledge", "navigate");
    private static final Set<String> OUTPATIENT_NAV_ROUTES = Set.of("/outpatient", "/consultations", "/emr", "/profile");
    private static final Set<String> INPATIENT_FORBIDDEN_NAV_ROUTES = Set.of("/outpatient", "/consultations");
    private static final int MAX_TURNS = 10;
    /** 链式调用最大步数，防模型循环调工具。 */
    private static final int MAX_AGENT_STEPS = 6;
    /** 上下文窗口固定 200K tokens，预算分配见 buildContext。 */
    static final int CONTEXT_WINDOW_TOKENS = 200_000;
    static final int BUDGET_SYSTEM = 2_000;
    static final int BUDGET_LONG_TERM = 4_000;
    static final int BUDGET_SUMMARY = 8_000;
    static final int BUDGET_TOOLS = 20_000;
    static final int BUDGET_OUTPUT = 8_000;
    // 其余约 158K 给近期对话原文
    private static final Set<RoleCode> PATIENT_READ_ROLES = Set.of(
            RoleCode.DOCTOR, RoleCode.RESIDENT, RoleCode.ATTENDING, RoleCode.CHIEF,
            RoleCode.NURSE, RoleCode.HEAD_NURSE, RoleCode.QC_OFFICER, RoleCode.ADMIN);
    private static final String NO_PATIENT_SELECTED = "请先在 AI 助手顶部选择患者后再查询。";
    private static final String PATIENT_READ_FAILED = "无法读取该患者数据，请确认已选择当前有权限的患者。";

    private final RagKnowledgeService rag;
    private final NurseAssignmentRecommendService nurseRecommend;
    private final AiToolService aiToolService;
    private final AiPort aiPort;
    private final ObjectMapper objectMapper;
    private final org.springframework.jdbc.core.JdbcTemplate jdbc;
    private final com.carelink.inpatient.infrastructure.persistence.mapper.WardMapper wardMapper;
    private final com.carelink.inpatient.infrastructure.persistence.mapper.AiToolCallMapper auditMapper;
    private final com.carelink.inpatient.application.emr.EmrQueryService emrQueries;
    private final com.carelink.inpatient.application.nursing.NursingQueryService nursingQueries;
    private final com.carelink.inpatient.application.nursing.NursingCommandService nursingCommands;
    private final com.carelink.inpatient.application.emr.EmrCommandService emrCommands;
    private final com.carelink.inpatient.application.discharge.ChargeService chargeService;
    private final AssistantConfirmStore confirmStore;
    private final AssistantMemoryStore memoryStore;
    private final AssistantSessionStore sessionStore;

    /**
     * 本轮对话实际参与的模型标识（工具选择/结构化组织回答的响应 modelVersion）。
     * 工具处理函数签名不携带该信息，故以 ThreadLocal 在单次 chat 调用内传递，
     * chat 入口清除、出口读出并清除；无真实模型参与时保持规则降级标识。
     */
    private final ThreadLocal<String> currentModelName = new ThreadLocal<>();

    private void noteModelUsed(String modelVersion) {
        if (!AiModelNames.isDegraded(modelVersion)) {
            currentModelName.set(AiModelNames.normalize(modelVersion));
        }
    }

    /**
     * 单调时钟耗时（毫秒）：用 nanoTime 差值换算，避免墙钟跳变把耗时放大/变负；
     * 结果恒为毫秒，前端除以 1000 显示秒。
     */
    public static long durationMs(long startedNanos, long finishedNanos) {
        return Math.max(0L, TimeUnit.NANOSECONDS.toMillis(finishedNanos - startedNanos));
    }

    public AssistantChatService(RagKnowledgeService rag, NurseAssignmentRecommendService nurseRecommend,
                                AiToolService aiToolService, AiPort aiPort, ObjectMapper objectMapper,
                                org.springframework.jdbc.core.JdbcTemplate jdbc,
                                com.carelink.inpatient.infrastructure.persistence.mapper.WardMapper wardMapper,
                                com.carelink.inpatient.infrastructure.persistence.mapper.AiToolCallMapper auditMapper,
                                com.carelink.inpatient.application.emr.EmrQueryService emrQueries,
                                com.carelink.inpatient.application.nursing.NursingQueryService nursingQueries,
                                com.carelink.inpatient.application.nursing.NursingCommandService nursingCommands,
                                com.carelink.inpatient.application.emr.EmrCommandService emrCommands,
                                com.carelink.inpatient.application.discharge.ChargeService chargeService) {
        this.rag = rag;
        this.nurseRecommend = nurseRecommend;
        this.aiToolService = aiToolService;
        this.aiPort = aiPort;
        this.objectMapper = objectMapper;
        this.jdbc = jdbc;
        this.wardMapper = wardMapper;
        this.auditMapper = auditMapper;
        this.emrQueries = emrQueries;
        this.nursingQueries = nursingQueries;
        this.nursingCommands = nursingCommands;
        this.emrCommands = emrCommands;
        this.chargeService = chargeService;
        this.confirmStore = new AssistantConfirmStore(objectMapper, jdbc);
        this.memoryStore = new AssistantMemoryStore(jdbc, emrQueries);
        this.sessionStore = new AssistantSessionStore(objectMapper, jdbc);
        registerTools();
    }

    /** 工具调用落在请求者权限交集内：默认病区只能取本人授权病区，不取全院首个。 */
    private String defaultWardId(AuthenticatedActor actor) {
        for (String ward : actor.wardIds()) {
            if (ward != null && ward.chars().allMatch(Character::isDigit)) {
                return ward;
            }
        }
        // 授权范围是病区编码时解析为数字 ID，仍只在本人授权范围内
        for (var row : wardMapper.selectList(null)) {
            if (actor.wardIds().contains(row.getWardCode())) {
                return Long.toString(row.getId());
            }
        }
        return null;
    }

    public record Turn(String role, String text) {
    }

    public record ChatRequest(String message, String wardId, String sessionId, String encounterId) {
    }

    /** 链式调用的一步：思考过程展示与审计用。 */
    /** 流式事件：step=工具步骤完成，token=最终回答增量。 */
    public record StreamEvent(String type, Step step, String delta) {
        public static StreamEvent step(Step step) { return new StreamEvent("step", step, null); }
        public static StreamEvent token(String delta) { return new StreamEvent("token", null, delta); }
    }

    public record Step(String tool, String argsSummary, String resultSummary, long durationMs) {
    }

    public record ChatReply(String reply, String toolUsed, List<Turn> history, String sessionId, String navigateTo,
                            Action action, String encounterId, List<Step> steps, String modelName) {
        public ChatReply(String reply, String toolUsed, List<Turn> history, String sessionId, String navigateTo,
                         Action action, String encounterId, List<Step> steps) {
            this(reply, toolUsed, history, sessionId, navigateTo, action, encounterId, steps, AiModelNames.RULE);
        }

        public ChatReply(String reply, String toolUsed, List<Turn> history, String sessionId, String navigateTo,
                         Action action, String encounterId) {
            this(reply, toolUsed, history, sessionId, navigateTo, action, encounterId, List.of());
        }
    }

    /** 可执行动作：跳转页面并预填表单，用户确认后才提交。 */
    public record Action(String type, String navigateTo, String label, java.util.Map<String, String> payload,
                         String confirmToken, String confirmSummary) {
        public Action(String type, String navigateTo, String label, java.util.Map<String, String> payload) {
            this(type, navigateTo, label, payload, null, null);
        }
    }

    private String issueConfirmToken(AuthenticatedActor actor, String kind, Map<String, String> params) {
        return confirmStore.issue(actor, kind, params);
    }

    public record ConfirmResult(boolean ok, String message, String navigateTo, String actionLabel) {
        public ConfirmResult(boolean ok, String message) {
            this(ok, message, null, null);
        }
    }

    /** 聊天内确认低风险动作（派工指派/质控退回）：令牌一次性，服务端重新校验。 */
    public ConfirmResult confirmAction(String token, String editedReason) {
        AuthenticatedActor actor = ActorContext.requireStaff();
        if (actor.isOutpatientWorkstation()) {
            String blockedMessage = "当前为门诊医生工作站，不支持执行住院快捷动作。";
            audit(actor, "confirm_blocked", "门诊工作站快捷确认", blockedMessage, 0, "FAILED");
            return new ConfirmResult(false, blockedMessage);
        }
        AssistantConfirmStore.ClaimOutcome claim = confirmStore.claim(token, actor.userId());
        if (claim.status() == AssistantConfirmStore.ClaimStatus.NOT_FOUND_OR_EXPIRED) {
            return new ConfirmResult(false, "确认已失效，请重新发起。");
        }
        if (claim.status() == AssistantConfirmStore.ClaimStatus.ALREADY_CLAIMED) {
            return new ConfirmResult(false, "该动作已确认过，不重复执行。");
        }
        AssistantConfirmStore.PendingConfirm pending = claim.pending();
        try {
            ConfirmResult result = switch (pending.kind()) {
                case "nurse-assign" -> {
                    var task = nursingCommands.assign(pending.params().get("taskId"),
                            "assistant-confirm-" + token,
                            new com.carelink.inpatient.application.nursing.NursingModels.TaskAssignRequest(
                                    pending.params().get("nurseId"),
                                    pending.params().getOrDefault("shiftCode", "DAY"),
                                    pending.params().get("comment"),
                                    Long.valueOf(pending.params().get("version"))));
                    yield new ConfirmResult(true, "已分派给 "
                            + (task.assignedNurseName() == null ? "责任护士" : task.assignedNurseName()) + "。");
                }
                case "qc-return" -> {
                    String reason = editedReason == null || editedReason.isBlank()
                            ? pending.params().get("reason") : editedReason.trim();
                    emrCommands.qcReturn(pending.params().get("recordId"),
                            "assistant-confirm-" + token,
                            new com.carelink.inpatient.application.emr.EmrModels.ReasonRequest(
                                    reason, Long.valueOf(pending.params().get("version")),
                                    pending.params().get("expectedStatus")));
                    yield new ConfirmResult(true, "已质控退回，退回原因：" + reason);
                }
                case "emr-draft" -> AssistantEmrDraftSupport.commitDraft(
                        actor, token, pending.params(), editedReason, jdbc, emrCommands);
                default -> throw new IllegalStateException("未知动作");
            };
            confirmStore.markSucceeded(token);
            audit(actor, "confirm_" + pending.kind(),
                    "聊天内确认：" + pending.params().getOrDefault("summary", pending.kind()),
                    result.message(), 0, "SUCCEEDED");
            return result;
        } catch (RuntimeException ex) {
            confirmStore.release(token);
            log.warn("assistant confirm action failed kind={} error={}", pending.kind(), ex.getClass().getSimpleName());
            String safeMessage;
            if (ex instanceof InpatientException) {
                String businessMessage = ex.getMessage();
                safeMessage = businessMessage == null || businessMessage.isBlank()
                        ? SAFE_ACTION_FAILED_MESSAGE
                        : "执行失败：" + businessMessage;
            } else {
                safeMessage = SAFE_ACTION_FAILED_MESSAGE;
            }
            audit(actor, "confirm_" + pending.kind(),
                    "聊天内确认：" + pending.params().getOrDefault("summary", pending.kind()), safeMessage, 0,
                    "FAILED");
            return new ConfirmResult(false, safeMessage);
        }
    }

    public record SessionInfo(String sessionId, String title, int turnCount, String encounterId) {
    }

    public record ToolResult(String reply, Action action, String navigateTo) {
    }

    @FunctionalInterface
    private interface ToolHandler {
        ToolResult handle(AuthenticatedActor actor, String message, ChatRequest request, JsonNode args);
    }

    /** 工具注册表条目：新工具只需 register 一行（含参数 schema），主流程不再改。 */
    private record ToolDef(String name, String description, Set<RoleCode> roles,
                           List<String> keywords, JsonNode parameters, ToolHandler handler) {
    }

    private record SelectedTool(String name, JsonNode args, String content, String callId) {
    }

    private record ExecutedToolCall(String name, JsonNode args) {
    }

    private static final Set<String> PATIENT_READ_TOOLS = Set.of(
            "patient_info", "patient_emr", "patient_orders", "patient_diagnostics", "patient_charges",
            "list_my_patients");
    /** 仅表达“查看”的软查询词：命中患者只读专有短语时让位给患者工具，避免抢走“查看当前有效医嘱”。 */
    private static final List<String> SOFT_VIEW_NAV_KEYWORDS = List.of("查看", "查一下", "看看", "看一下");

    /**
     * 关键词降级时区分“查看+页面词”的通用导航与患者只读查询：
     * “查看病历/查看医嘱/查看床位”没有患者只读限定词仍走导航；
     * “查看当前有效医嘱/查看病历摘要/查看检验检查结果/查看患者信息”等含专有短语或限定词时让位给 patient_* 工具。
     */
    private boolean hasPatientReadSpecificIntent(String message) {
        if (message == null) return false;
        boolean matchesPatientTool = false;
        boolean matchesSpecificPhrase = false;
        for (ToolDef tool : toolRegistry.values()) {
            if (!PATIENT_READ_TOOLS.contains(tool.name())) continue;
            for (String keyword : tool.keywords()) {
                if (!message.contains(keyword)) continue;
                matchesPatientTool = true;
                if (keyword.length() >= 3) {
                    matchesSpecificPhrase = true;
                }
            }
        }
        if (!matchesPatientTool) return false;
        return matchesSpecificPhrase
                || containsAny(message, "患者", "病人", "过敏", "当前", "有效", "摘要", "结果", "信息");
    }

    /** 构建 Function Calling 参数 schema：字段名 -> [类型, 说明, 枚举值...] */
    private JsonNode schema(String... fields) {
        ObjectNode root = objectMapper.createObjectNode();
        root.put("type", "object");
        ObjectNode props = root.putObject("properties");
        for (String field : fields) {
            String[] parts = field.split("\\|", -1);
            ObjectNode prop = props.putObject(parts[0]);
            prop.put("type", "string");
            if (parts.length > 1) prop.put("description", parts[1]);
            if (parts.length > 2 && !parts[2].isBlank()) {
                ArrayNode enumNode = prop.putArray("enum");
                for (String value : parts[2].split(",")) enumNode.add(value.trim());
            }
        }
        root.put("additionalProperties", false);
        return root;
    }

    private JsonNode patientSchema(String... extra) {
        String[] base = {"patientName|用户提到的患者姓名/患者编号/住院号；未选患者时用户直接提到患者也必须填入以便自动解析，不要要求用户先选患者；未提到则省略"};
        String[] all = new String[base.length + extra.length];
        System.arraycopy(base, 0, all, 0, base.length);
        System.arraycopy(extra, 0, all, base.length, extra.length);
        return schema(all);
    }

    /** 按姓名/编号/住院号在本人患者列表内解析住院记录，解析不到返回 null。 */
    private String resolveEncounterByName(String patientName) {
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

    private record PatientTarget(ChatRequest request, String errorReply) {
    }

    /**
     * 患者只读工具统一按 patientName 解析当前有权访问的患者：未选患者时可直接按姓名/患者编号/住院号定位；
     * 提供了 patientName 但解析不到（含已选患者与姓名不一致）返回明确未找到提示，绝不回退读取其他患者；
     * 未提供 patientName 时保持原 request（未选患者由各工具继续返回 NO_PATIENT_SELECTED）。
     */
    private PatientTarget resolvePatientTarget(ChatRequest request, JsonNode args) {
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
        return new PatientTarget(new ChatRequest(request.message(), request.wardId(), request.sessionId(), resolved), null);
    }

    private final Map<String, ToolDef> toolRegistry = new LinkedHashMap<>();

    private void registerTools() {
        // 既有导航/预填优先级保持高于患者只读工具，患者只读工具高于宽泛 RAG 关键词
        register(new ToolDef("draft_emr_record",
                "当医生想把刚问询/查房得知的病情变化、好转情况或临床记录写进病历、新建病程记录或病历草稿时调用；只整理草稿并返回确认卡供医生核对编辑，不直接落库也不自动签名，医生确认后才以 DRAFT 写入",
                Set.of(RoleCode.RESIDENT, RoleCode.ATTENDING, RoleCode.CHIEF),
                List.of("写进病历", "写入病历", "记入病历", "写病程", "记病程", "写份病历", "写一份病历", "病历草稿", "新建病历"),
                schema("patientName|用户提到的患者姓名/患者编号/住院号；未选患者时可据此解析",
                        "recordType|文书类型|DAILY_COURSE,FIRST_COURSE,ADMISSION",
                        "content|根据医生原话整理的客观病情与诊疗记录正文，不得编造未提及数据"),
                (actor, message, request, args) -> AssistantEmrDraftSupport.prepareDraft(
                        actor, message, selectedEncounterId(request), argText(args, "patientName"),
                        argText(args, "recordType"), argText(args, "content"), confirmStore, emrQueries)));
        register(new ToolDef("navigate",
                "用户想去某个系统页面时调用，包括隐含意图：带我去/看看/去…看看/回首页/办出院/质控怎么样，以及没有给出具体内容的“我想开医嘱”“新病人入院”（只表达要去做事、没给医嘱内容或患者信息时跳到对应页面）；支持页面：医嘱、床位、病历、护理、交接/危急值、出院、质控、入院、问诊、门诊、配置、个人信息、首页。已给出具体医嘱内容用 prefill_orders，已给出患者编号/诊断用 prefill_admission；若用户想把病情/查房记录写进病历或新建病历草稿，必须用 draft_emr_record，不要用本工具",
                Set.of(), List.of("打开", "跳转", "进入", "去", "看看", "看一下", "带我", "我想", "我要", "回", "到", "查一下", "查看", "切换", "转到"),
                schema("page|目标页面|orders,beds,emr,nursing,handover,discharge,qc,admissions,consultation,consultations,outpatient,config,profile,home"),
                (actor, message, request, args) -> {
            String target = pagePath(argText(args, "page"));
            if (target == null) target = resolveNavigation(message);
            if (target != null && !navigationAllowed(target, actor)) {
                return new ToolResult(navigationRestrictedMessage(actor), null, null);
            }
            return new ToolResult(target == null ? "没找到对应页面，你可以说打开医嘱、床位、病历、护理、交接班等。"
                    : "已为你打开" + navigationLabel(target) + "，请直接在该页面继续操作。", null, target);
        }));
        register(new ToolDef("prefill_admission",
                "从自然语言提取“患者+4 位以上数字”的患者编号与“诊断…”后的初步诊断，跳转入院申请页并预填新建入院申请表（form=admission-create、patientId、preliminaryDiagnosisName、admissionReason）；不直接提交，需医生在页面确认后提交",
                Set.of(RoleCode.RESIDENT, RoleCode.ATTENDING, RoleCode.CHIEF, RoleCode.DOCTOR),
                List.of("入院申请", "收住院"),
                schema("patientId|患者编号", "diagnosis|初步诊断"),
                (actor, message, request, args) -> {
            String patientId = argText(args, "patientId");
            if (patientId == null) {
                java.util.regex.Matcher patientMatcher = java.util.regex.Pattern.compile("患者\\s*(\\d{4,})").matcher(message);
                patientId = patientMatcher.find() ? patientMatcher.group(1) : "";
            }
            String diagnosis = argText(args, "diagnosis");
            if (diagnosis == null) {
                diagnosis = message.replaceAll(".*诊断[是为：:]?", "").trim();
                if (diagnosis.equals(message.trim()) || diagnosis.length() > 40) diagnosis = "";
            }
            return new ToolResult(
                    "已根据讨论整理入院申请" + (patientId.isEmpty() ? "" : "（患者 " + patientId + "）")
                            + (diagnosis.isEmpty() ? "" : "，初步诊断：" + diagnosis)
                            + "。点下方按钮跳转入院申请页，内容会自动填入，确认后提交。",
                    new Action("prefill", "/admissions", "跳转并填入入院申请",
                            Map.of("form", "admission-create", "patientId", patientId,
                                    "preliminaryDiagnosisName", diagnosis, "admissionReason", message)),
                    "/admissions");
        }));
        register(new ToolDef("prefill_orders",
                "仅当用户已给出具体医嘱内容（药名/剂量/频次/检验项目等）时调用，将整段原文预填到住院医嘱页的批量解析框（form=batch-orders、batchText=原话），由医嘱页调用意图解析生成草稿；不直接创建、提交或执行医嘱，需医生确认",
                Set.of(RoleCode.RESIDENT, RoleCode.ATTENDING, RoleCode.CHIEF),
                List.of("开医嘱", "开立医嘱", "开立"),
                schema("orderText|用户给出的具体医嘱内容原文"),
                (actor, message, request, args) -> {
            return new ToolResult(
                    "已记录医嘱内容。点下方按钮跳转住院医嘱页，内容会自动填入批量开医嘱框，解析确认后生成草稿。",
                    new Action("prefill", "/orders", "跳转并填入医嘱",
                            Map.of("form", "batch-orders", "batchText",
                                    argText(args, "orderText") == null ? message : argText(args, "orderText"))),
                    "/orders");
        }));
        register(new ToolDef("prefill_discharge",
                "用户要为某位患者办理出院/出院结算时调用，跳转出院页并选中该患者（form=discharge-select、encounterId）；不直接结算，需医生在页面核对后办理",
                Set.of(RoleCode.RESIDENT, RoleCode.ATTENDING, RoleCode.CHIEF, RoleCode.DOCTOR, RoleCode.NURSE, RoleCode.HEAD_NURSE),
                List.of("办出院", "出院结算"),
                patientSchema(),
                (actor, message, request, args) -> {
            String encounter = resolveEncounterByName(argText(args, "patientName"));
            if (encounter == null) encounter = selectedEncounterId(request);
            return new ToolResult(
                    encounter == null
                            ? "点下方按钮跳转出院页，选择患者后办理。"
                            : "已定位该患者。点下方按钮跳转出院页并选中，核对后办理结算。",
                    new Action("prefill", "/discharge", "跳转出院页",
                            Map.of("form", "discharge-select", "encounterId", encounter == null ? "" : encounter)),
                    "/discharge");
        }));
        register(new ToolDef("prefill_qc_return",
                "质控员要退回某份病历时调用，跳转质控页、定位该患者病历并预填退回原因（form=qc-return、patientName、reason）；不直接退回，需质控员在弹窗确认",
                Set.of(RoleCode.QC_OFFICER),
                List.of("质控退回", "退回病历"),
                schema("patientName|病历所属患者姓名/编号", "reason|退回原因"),
                (actor, message, request, args) -> {
            String reason = argText(args, "reason") == null ? message : argText(args, "reason");
            String patientName = argText(args, "patientName");
            String confirmToken = null;
            String confirmSummary = null;
            String targetRecordId = "";
            String encounterId = resolveEncounterByName(patientName);
            if (encounterId != null) {
                try {
                    var records = emrQueries.listInpatient(encounterId, null, null, null, null, 1, 20).items();
                    var target = records.stream()
                            .filter(record -> "SIGNED".equals(record.status()) || "ARCHIVED".equals(record.status()))
                            .max(java.util.Comparator.comparing(
                                    record -> record.recordDate() == null
                                            ? java.time.LocalDate.MIN : record.recordDate()))
                            .orElse(null);
                    if (target != null) {
                        targetRecordId = target.recordId();
                        confirmToken = issueConfirmToken(actor, "qc-return", Map.of(
                                "recordId", target.recordId(), "reason", reason,
                                "version", String.valueOf(target.version()),
                                "expectedStatus", target.status()));
                        confirmSummary = "退回" + (patientName == null ? "该患者" : patientName)
                                + "的病历「" + (target.title() == null ? target.recordType() : target.title())
                                + "」" + (target.recordDate() == null ? "" : "（" + target.recordDate() + "）")
                                + "，原因：" + reason;
                    }
                } catch (RuntimeException ignored) {
                }
            }
            return new ToolResult(
                    confirmToken != null
                            ? "已整理退回信息。可在下方直接确认退回，或跳转质控页查看病历详情。"
                            : "已整理退回信息。点下方按钮跳转质控页，退回原因会自动填入，确认后退回。",
                    new Action("prefill", "/qc", "跳转质控页",
                            Map.of("form", "qc-return",
                                    "patientName", patientName == null ? "" : patientName,
                                    "recordId", targetRecordId,
                                    "encounterId", encounterId == null ? "" : encounterId,
                                    "reason", reason), confirmToken, confirmSummary),
                    confirmToken != null ? null : "/qc");
        }));
        register(new ToolDef("patient_info",
                "读取指定患者（当前选中患者，或按 patientName 姓名/患者编号/住院号在本人有权访问患者中解析，未选患者也可直接查询）的基本信息、住院号/在院状态、入院诊断、病区/房间/床位位置、主管医护编号、过敏状态与过敏项、护理级别与病情分期（最新护理评估的级别名/分期/生效日期/评估人，无评估时回退住院记录当前级别并注明未评估分期），并提供临床概览：最新生命体征（来源病历体格检查文本，非实时监护）、近期病情变化/病历摘要、当前执行中有效医嘱与用药、检验检查条目（含来源与是否核实）及危急值；用户只问护理级别/分期等单一方面时填 aspect 只答该方面，问概览或未明确则省略 aspect；仅返回已授权脱敏数据，未记录项明确提示，不替代床旁评估与医生判断",
                PATIENT_READ_ROLES,
                List.of("患者信息", "基本信息", "过敏信息", "过敏状态", "过敏史", "床位", "病区", "病房",
                        "住在哪", "住哪", "哪个床", "床号", "住院号", "住院位置", "主管医生", "管床医生",
                        "生命体征", "体征", "体温", "血压", "心率", "脉搏", "呼吸", "血氧", "病情",
                        "严重程度", "病情变化", "临床概览", "危急值",
                        "护理级别", "护理分期", "分期"),
                patientSchema("aspect|用户问的方面，未明确或问概览则省略|location,allergy,vitals,diagnosis,staff,medications,diagnostics,critical,progress,care_level"),
                (actor, message, request, args) -> {
            PatientTarget target = resolvePatientTarget(request, args);
            if (target.errorReply() != null) return new ToolResult(target.errorReply(), null, null);
            return patientInfo(actor, message, target.request(), args);
        }));
        register(new ToolDef("patient_emr",
                "读取指定患者（当前选中患者，或按 patientName 姓名/患者编号/住院号在本人有权访问患者中解析，未选患者也可直接查询）最近 5 份非 VOID 电子病历（含住院与门诊，草稿/待签/已签名/已归档状态）的日期、类型、状态和脱敏摘要（每条最多 220 字）；完整病历需到电子病历页查看，不返回完整原文",
                PATIENT_READ_ROLES,
                List.of("病历摘要", "病历", "病史", "病程", "入院记录", "既往史"),
                patientSchema(),
                (actor, message, request, args) -> {
            PatientTarget target = resolvePatientTarget(request, args);
            if (target.errorReply() != null) return new ToolResult(target.errorReply(), null, null);
            return patientEmrSummary(actor, message, target.request());
        }));
        register(new ToolDef("patient_orders",
                "读取指定患者（当前选中患者，或按 patientName 姓名/患者编号/住院号在本人有权访问患者中解析，未选患者也可直接查询）执行中的医嘱：医嘱类型、项目名称、执行计划总数与各状态计数；不包含草稿、待校对、已驳回、已停止、已完成、已取消医嘱",
                PATIENT_READ_ROLES,
                List.of("有效医嘱", "当前医嘱", "医嘱", "用药", "执行单"),
                patientSchema(),
                (actor, message, request, args) -> {
            PatientTarget target = resolvePatientTarget(request, args);
            if (target.errorReply() != null) return new ToolResult(target.errorReply(), null, null);
            return patientActiveOrders(actor, message, target.request());
        }));
        register(new ToolDef("patient_diagnostics",
                "读取指定患者（当前选中患者，或按 patientName 姓名/患者编号/住院号在本人有权访问患者中解析，未选患者也可直接查询）的检验/检查结果条目：项目名称、来源标签 sourceLabel、是否已核实 verified，并附未核实风险提示；同时返回当前住院记录最近危急值记录（项目/结果/参考范围/来源/状态），不返回报告原文与数值计算结论（危急值原文除外）",
                PATIENT_READ_ROLES,
                List.of("检验检查", "检查结果", "检验结果", "检验", "检查", "化验"),
                patientSchema(),
                (actor, message, request, args) -> {
            PatientTarget target = resolvePatientTarget(request, args);
            if (target.errorReply() != null) return new ToolResult(target.errorReply(), null, null);
            return patientDiagnostics(actor, message, target.request());
        }));
        register(new ToolDef("patient_charges",
                "只读查询指定患者（当前选中患者，或按 patientName 姓名/患者编号/住院号在本人有权访问患者中解析，未选患者也可直接查询）的住院费用汇总：费用总额、自付金额、可报销金额、待确认拆分金额、已结算/待结算金额与按费用分类汇总，并标注医保类型（未知时明确为未知，不默认自费）；仅汇总已记账费用，不生成费用、不提交结算、不办理缴费；用户只问自付/报销/总额/分类等单一方面时填 aspect 只答该方面，问概览或未明确则省略 aspect",
                PATIENT_READ_ROLES,
                List.of("费用", "自付", "报销", "多少钱", "账单", "结算金额"),
                patientSchema("aspect|用户问的方面，未明确或问概览则省略|total,self_pay,reimbursable,pending,categories"),
                (actor, message, request, args) -> {
            PatientTarget target = resolvePatientTarget(request, args);
            if (target.errorReply() != null) return new ToolResult(target.errorReply(), null, null);
            return patientCharges(message, target.request(), args);
        }));
        register(new ToolDef("list_my_patients",
                "查询当前登录人有权访问的在院患者列表（患者姓名、患者编号、住院号、病区/床位、入院诊断、在院状态），用于回答“我有哪些患者/我的患者/患者列表/管床患者/我管的病人”等列表问题；不用于查询某个患者详情（详情用 patient_info/patient_emr/patient_orders/patient_diagnostics/patient_charges）；无患者时明确说明，最多返回 20 条并标注总数与截断",
                PATIENT_READ_ROLES,
                List.of("我的患者", "我有哪些患者", "患者列表", "管床患者", "我管的病人", "住院患者", "我的病人"),
                schema(),
                (actor, message, request, args) -> listMyPatients()));
        register(new ToolDef("nurse_assignment_recommendation",
                "仅护士长可用；根据当前病区候选护士待执行任务数、已完成数与工作量点数推荐承接新派工的护士及理由，并定位未分派任务给出聊天内确认卡（确认后直接指派，也可跳转护理工作台预填派工 form=nurse-assign、nurseId、nurseName、comment）；需护士长确认后才生效；无候选时明确提示暂无数据",
                Set.of(RoleCode.HEAD_NURSE), List.of("派工", "分配", "派给谁", "排班"),
                schema("taskDescription|待派工任务内容"),
                (actor, message, request, args) -> {
            String wardId = defaultWardId(actor);
            var result = wardId == null
                    ? new NurseAssignmentRecommendService.Recommendation("RULE", List.of())
                    : nurseRecommend.recommend(wardId, null, null, message);
            if (result.candidates().isEmpty()) {
                return new ToolResult("当前病区暂无护士工作量数据，无法推荐派工。", null, null);
            }
            var top = result.candidates().get(0);
            String comment = "AI 推荐：" + String.join("；", top.reasons());
            // 聊天内确认：定位未分派且可分派的任务，生成一次性确认令牌。
            // 旧逻辑仅在「描述关键词命中标题」或「未分派恰好 1 项」时才给确认卡，
            // 演示库多项未分派 + 模型描述与标题措辞不一致时恒落预填；现放宽为：
            // 关键词命中优先，否则取计划时间最早的未分派任务并在摘要中明示共几项，
            // 由护士长在确认卡核对具体任务后确认/跳转/取消，不会误派。
            String confirmToken = null;
            String confirmSummary = null;
            boolean noUnassignedTask = false;
            try {
                String taskDesc = argText(args, "taskDescription");
                if (taskDesc == null || taskDesc.isBlank()) {
                    taskDesc = message;
                }
                var unassignedList = unassignedAssignableTasks(wardId, null);
                if (unassignedList.isEmpty()) {
                    // 今日无未分派时再看明日已生成的待分派任务，避免确认卡整日不可用
                    unassignedList = unassignedAssignableTasks(wardId,
                            java.time.LocalDate.now(java.time.ZoneId.of("Asia/Shanghai"))
                                    .plusDays(1).toString());
                }
                noUnassignedTask = unassignedList.isEmpty();
                String desc = taskDesc;
                var unassigned = unassignedList.stream()
                        .filter(task -> task.title() != null
                                && (desc.contains(task.title()) || task.title().contains(desc)
                                || java.util.stream.Stream.of("输液", "雾化", "换药", "测血压", "血压",
                                                "巡视", "发药", "口服", "注射", "采血", "血糖", "体温",
                                                "翻身", "吸痰", "监护", "宣教", "核对", "监测")
                                        .anyMatch(k -> desc.contains(k) && task.title().contains(k))))
                        .findFirst()
                        .orElse(unassignedList.isEmpty() ? null : unassignedList.get(0));
                if (unassigned != null) {
                    confirmToken = issueConfirmToken(actor, "nurse-assign", Map.of(
                            "taskId", unassigned.taskId(), "nurseId", top.nurseId(),
                            "shiftCode", unassigned.shiftCode() == null ? "DAY" : unassigned.shiftCode(),
                            "comment", comment, "version", String.valueOf(unassigned.version()),
                            "summary", "派工：" + unassigned.title()));
                    confirmSummary = "将任务「" + unassigned.title() + "」"
                            + (unassigned.plannedAt() == null ? "" : "（" + unassigned.plannedAt().toLocalDate() + "）")
                            + "指派给 "
                            + (top.nurseName() == null ? "推荐护士" : top.nurseName())
                            + "（待执行 " + top.taskPending() + " 项）"
                            + (unassignedList.size() > 1
                                    ? "。当前共 " + unassignedList.size()
                                            + " 项未分派任务，此为计划时间最早一项，可跳转护理页查看全部"
                                    : "");
                }
            } catch (RuntimeException ignored) {
            }
            return new ToolResult("建议派给 " + (top.nurseName() == null ? "护士" : top.nurseName())
                    + "（待执行 " + top.taskPending() + " 项，工作量点数 " + top.workloadPoints() + "）。"
                    + String.join("；", top.reasons())
                    + (confirmToken != null ? "。可在下方直接确认指派，或跳转护理页查看全部任务。"
                            : noUnassignedTask
                                    ? "。当前没有未分派的待派任务，点下方按钮跳转护理页查看任务列表。"
                                    : "。点下方按钮跳转护理页，推荐排班会自动填入，确认后生效。"),
                    new Action("prefill", "/nursing", "跳转并填入推荐排班",
                            Map.of("form", "nurse-assign", "nurseId", top.nurseId(),
                                    "nurseName", top.nurseName() == null ? "" : top.nurseName(),
                                    "comment", comment), confirmToken, confirmSummary), null);
        }));
        register(new ToolDef("search_rag_knowledge",
                "检索本地 RAG 知识库中的诊疗规范、药品知识与过敏交叉反应；命中时仅返回规范标题/摘要列表并提醒结合患者过敏史与医生判断，未命中时返回知识库状态并建议查说明书/咨询药师；不生成处方、不替代过敏与相互作用校验",
                Set.of(), List.of("过敏", "规范", "指南", "交叉"),
                schema("query|检索关键词，如药名/过敏原/规范主题"),
                (actor, message, request, args) -> {
            String query = argText(args, "query");
            var retrieval = rag.retrieve(query == null ? message : query, null, null);
            if (retrieval.guidelines().isEmpty()) {
                String ragStatus = retrieval.status() != null
                        && "TIMEOUT".equals(retrieval.status().name())
                        ? "规范检索超时，已降级" : "未命中相关规范";
                return new ToolResult("知识库未检索到相关规范（" + ragStatus + "），请查阅药品说明书或咨询药学部。", null, null);
            }
            StringBuilder sb = new StringBuilder("知识库依据：");
            retrieval.guidelines().forEach(hit -> sb.append("《").append(hit.title()).append("》"));
            return new ToolResult(sb.append("。具体处置请结合患者过敏史与医嘱审查结论。").toString(), null, null);
        }));
    }

    /** 未分派且状态可分派（与 NursingRules.ASSIGNABLE 一致）的任务，按计划时间升序。 */
    private java.util.List<com.carelink.inpatient.application.nursing.NursingModels.ExecutionTask>
            unassignedAssignableTasks(String wardId, String date) {
        return nursingQueries.list(wardId, date, null, null, null, 1, 100).items().stream()
                .filter(task -> task.assignedNurseId() == null || task.assignedNurseId().isBlank())
                .filter(task -> java.util.Set.of("PENDING", "ASSIGNED", "DELAYED")
                        .contains(task.status() == null ? "" : task.status()))
                .toList();
    }

    private void register(ToolDef tool) {
        toolRegistry.put(tool.name(), tool);
    }

    private boolean toolAllowed(ToolDef tool, AuthenticatedActor actor) {
        if (actor != null && actor.isOutpatientWorkstation() && !OUTPATIENT_TOOLS.contains(tool.name())) {
            return false;
        }
        return tool.roles().isEmpty() || tool.roles().stream().anyMatch(actor::hasRole);
    }

    public ChatReply chat(ChatRequest request) {
        return chat(request, null, () -> false);
    }

    public ChatReply chat(ChatRequest request, java.util.function.Consumer<StreamEvent> listener) {
        return chat(request, listener, () -> false);
    }

    public ChatReply chat(ChatRequest request, java.util.function.Consumer<StreamEvent> listener,
                          java.util.function.BooleanSupplier cancelled) {
        long startedNanos = System.nanoTime();
        currentModelName.remove();
        java.util.function.BooleanSupplier cancelCheck = cancelled == null ? () -> false : cancelled;
        try {
            AuthenticatedActor actor = ActorContext.requireStaff();
            boolean outpatient = actor.isOutpatientWorkstation();
            String message = request == null || request.message() == null ? "" : request.message().trim();
            String encounterId = outpatient || request == null || request.encounterId() == null
                    || request.encounterId().isBlank()
                    ? null : request.encounterId().trim();
            ChatRequest effectiveRequest = new ChatRequest(
                    message,
                    request == null ? null : request.wardId(),
                    request == null ? null : request.sessionId(),
                    encounterId
            );
            AssistantSessionStore.Session session = resolveSession(actor, effectiveRequest.sessionId(), encounterId);
            session.chatLock.lock();
            try {
                sessionStore.touch(session);
                if (message.isEmpty()) {
                    return new ChatReply("请先输入问题。", null, historyOf(session), session.id, null, null,
                            session.encounterId);
                }
                Deque<Turn> turns = session.turns;
                String toolUsed = null;
                String reply = null;
                Action action = null;
                String navigateTo = null;
                JsonNode toolArgs = null;
                List<Step> steps = new ArrayList<>();
                List<AiPort.AiToolMessage> toolHistory = new ArrayList<>();
                List<ExecutedToolCall> executedToolCalls = new ArrayList<>();
                String userMessage = encounterId == null
                        ? message : "当前已选择住院患者 encounterId=" + encounterId + "。\n" + message;
                toolHistory.add(AiPort.AiToolMessage.user(userMessage));
                boolean modelAvailable = true;
                boolean modelFinal = false;
                boolean toolFailed = false;
                boolean cancelledMidway = false;
                for (int step = 0; step < MAX_AGENT_STEPS; step++) {
                    if (cancelCheck.getAsBoolean()) {
                        cancelledMidway = true;
                        break;
                    }
                    long stepStartedNanos = System.nanoTime();
                    SelectedTool aiTool = aiSelectTool(actor, message, encounterId, toolHistory);
                    if (aiTool == null) {
                        modelAvailable = false;
                        break;
                    }
                    if ("none".equals(aiTool.name())) {
                        if (listener != null) {
                            reply = null;
                            modelFinal = false;
                        } else {
                            reply = aiTool.content();
                            modelFinal = reply != null && !reply.isBlank();
                        }
                        break;
                    }
                    ToolDef candidate = toolRegistry.get(aiTool.name());
                    if (candidate == null) {
                        break;
                    }
                    if (!toolAllowed(candidate, actor)) {
                        reply = "当前角色无权执行该操作，请切换到对应岗位账号或联系管理员。";
                        modelFinal = true;
                        break;
                    }
                    if (cancelCheck.getAsBoolean()) {
                        cancelledMidway = true;
                        break;
                    }
                    JsonNode normalizedArgs = aiTool.args() == null || aiTool.args().isNull()
                            ? objectMapper.createObjectNode() : aiTool.args();
                    boolean duplicatedCall = executedToolCalls.stream()
                            .anyMatch(call -> call.name().equals(candidate.name()) && call.args().equals(normalizedArgs));
                    if (duplicatedCall) {
                        break;
                    }
                    executedToolCalls.add(new ExecutedToolCall(candidate.name(), normalizedArgs));
                    toolUsed = candidate.name();
                    toolArgs = aiTool.args();
                    ToolResult result;
                    try {
                        result = candidate.handler().handle(actor, message, effectiveRequest, toolArgs);
                    } catch (RuntimeException ex) {
                        log.warn("assistant tool failed tool={} error={}",
                                candidate.name(), ex.getClass().getSimpleName());
                        if (ex instanceof InpatientException && ex.getMessage() != null && !ex.getMessage().isBlank()) {
                            reply = "该操作执行失败：" + ex.getMessage() + "。请稍后重试或到对应页面处理。";
                        } else {
                            reply = SAFE_ACTION_FAILED_MESSAGE;
                        }
                        modelFinal = true;
                        toolFailed = true;
                        break;
                    }
                    Step completed = new Step(candidate.name(), summarizeArgs(toolArgs),
                            summarizeText(result.reply()), durationMs(stepStartedNanos, System.nanoTime()));
                    steps.add(completed);
                    if (listener != null) {
                        listener.accept(StreamEvent.step(completed));
                    }
                    reply = result.reply();
                    action = result.action();
                    navigateTo = result.navigateTo();
                    String callId = aiTool.callId() == null ? "call_" + step : aiTool.callId();
                    toolHistory.add(AiPort.AiToolMessage.assistantToolCall(callId, candidate.name(), toolArgs));
                    toolHistory.add(AiPort.AiToolMessage.toolResult(callId, candidate.name(), result.reply()));
                    if (action != null || navigateTo != null) {
                        break;
                    }
                    if (step == MAX_AGENT_STEPS - 1) {
                        break;
                    }
                }
                if (cancelledMidway || cancelCheck.getAsBoolean()) {
                    return cancelledChatReply(session, reply, toolUsed, steps);
                }
                if (!modelAvailable && steps.isEmpty()) {
                    for (ToolDef candidate : toolRegistry.values()) {
                        if (cancelCheck.getAsBoolean()) {
                            cancelledMidway = true;
                            break;
                        }
                        if (!toolAllowed(candidate, actor)
                                || !candidate.keywords().stream().anyMatch(message::contains)) {
                            continue;
                        }
                        if ("navigate".equals(candidate.name())) {
                            String rawTarget = resolveNavigation(message);
                            if (rawTarget == null) {
                                continue;
                            }
                            if (navigationAllowed(rawTarget, actor)) {
                                boolean hasSoftViewKeyword = SOFT_VIEW_NAV_KEYWORDS.stream().anyMatch(message::contains);
                                boolean hasHardNavKeyword = candidate.keywords().stream()
                                        .filter(keyword -> !SOFT_VIEW_NAV_KEYWORDS.contains(keyword))
                                        .anyMatch(message::contains);
                                boolean softViewOnly = hasSoftViewKeyword && !hasHardNavKeyword;
                                if (softViewOnly && hasPatientReadSpecificIntent(message)) {
                                    continue;
                                }
                            }
                        }
                        toolUsed = candidate.name();
                        long ruleStepStartedNanos = System.nanoTime();
                        ToolResult result;
                        try {
                            result = candidate.handler().handle(actor, message, effectiveRequest, null);
                        } catch (RuntimeException ex) {
                            log.warn("assistant tool failed tool={} error={}",
                                    candidate.name(), ex.getClass().getSimpleName());
                            if (ex instanceof InpatientException && ex.getMessage() != null
                                    && !ex.getMessage().isBlank()) {
                                reply = "该操作执行失败：" + ex.getMessage() + "。请稍后重试或到对应页面处理。";
                            } else {
                                reply = SAFE_ACTION_FAILED_MESSAGE;
                            }
                            toolFailed = true;
                            break;
                        }
                        Step completed = new Step(candidate.name(), "",
                                summarizeText(result.reply()), durationMs(ruleStepStartedNanos, System.nanoTime()));
                        steps.add(completed);
                        if (listener != null) {
                            listener.accept(StreamEvent.step(completed));
                        }
                        reply = result.reply();
                        action = result.action();
                        navigateTo = result.navigateTo();
                        break;
                    }
                    if (cancelledMidway || cancelCheck.getAsBoolean()) {
                        return cancelledChatReply(session, reply, toolUsed, steps);
                    }
                }
                if (cancelCheck.getAsBoolean()) {
                    return cancelledChatReply(session, reply, toolUsed, steps);
                }
                if (!modelFinal && (steps.size() > 1 || (listener != null && !steps.isEmpty()))
                        && action == null && navigateTo == null) {
                    StringBuilder evidence = new StringBuilder("用户问题：").append(message).append("\n工具结果：\n");
                    for (AiPort.AiToolMessage item : toolHistory) {
                        if ("tool".equals(item.role())) {
                            evidence.append("- ").append(item.toolName()).append("：").append(item.content()).append("\n");
                        }
                    }
                    evidence.append("请只依据以上工具结果，完整回答用户问题的每一部分，不要遗漏前面步骤的信息。");
                    if (cancelCheck.getAsBoolean()) {
                        return cancelledChatReply(session, reply, toolUsed, steps);
                    }
                    String synthesized = listener == null
                            ? modelReply(actor, session, evidence.toString())
                            : modelReplyStreaming(actor, session, evidence.toString(), listener, cancelCheck);
                    if (synthesized != null && !synthesized.isBlank()) {
                        reply = synthesized;
                    }
                }
                if (cancelCheck.getAsBoolean()) {
                    return cancelledChatReply(session, reply, toolUsed, steps);
                }
                if (reply == null || reply.isBlank()) {
                    reply = listener == null
                            ? modelReply(actor, session, message)
                            : modelReplyStreaming(actor, session, message, listener, cancelCheck);
                    if (toolUsed == null) {
                        toolUsed = reply == null ? null : "model_chat";
                    }
                    if (reply == null) {
                        reply = outpatient
                                ? "我可以帮你查过敏交叉与诊疗规范，也可以跳转门诊医生站、医生问病或个人信息；当前未接入真实模型，复杂问题请到对应模块处理。"
                                : "我可以帮你查过敏交叉与诊疗规范、推荐护士派工（护士长），也可以结合当前工作台待办答疑。当前未接入真实模型，复杂问题请到对应模块处理。";
                    }
                }
                if (cancelCheck.getAsBoolean()) {
                    return cancelledChatReply(session, reply, toolUsed, steps);
                }
                reply = reply.replace("**", "");
                synchronized (turns) {
                    turns.addLast(new Turn("user", message));
                    turns.addLast(new Turn("assistant", reply));
                    if ("新会话".equals(session.title)) {
                        session.title = message.length() > 18 ? message.substring(0, 18) + "…" : message;
                    }
                    sessionStore.compressIfNeeded(session, MAX_TURNS, this::modelSummarize);
                }
                recordLongTermMemory(actor, message);
                persistSession(actor, session);
                audit(actor, toolUsed, message, reply, durationMs(startedNanos, System.nanoTime()),
                        toolFailed ? "FAILED" : "SUCCEEDED");
                String resolvedEncounter = null;
                if (!outpatient) {
                    resolvedEncounter = resolveEncounterByName(argText(toolArgs, "patientName"));
                    if (resolvedEncounter == null && toolUsed != null && PATIENT_READ_TOOLS.contains(toolUsed)) {
                        resolvedEncounter = resolveEncounterByMessage(message);
                    }
                }
                String modelName = currentModelName.get();
                return new ChatReply(reply, toolUsed, historyOf(session), session.id, navigateTo, action,
                        resolvedEncounter == null ? session.encounterId : resolvedEncounter, steps,
                        modelName == null ? AiModelNames.RULE : modelName);
            } finally {
                session.chatLock.unlock();
            }
        } finally {
            currentModelName.remove();
        }
    }

    private ChatReply cancelledChatReply(AssistantSessionStore.Session session, String reply,
                                         String toolUsed, List<Step> steps) {
        String modelName = currentModelName.get();
        return new ChatReply(reply == null ? "" : reply, toolUsed, historyOf(session), session.id,
                null, null, session.encounterId, steps == null ? List.of() : steps,
                modelName == null ? AiModelNames.RULE : modelName);
    }

    public record AuditEntry(String userId, String toolName, String message, String reply,
                             String status, Integer durationMs, String startedAt) {
    }

    /** 审计查询：仅管理员/质控可看全量，普通用户只看自己。 */

    public List<AuditEntry> auditLog(int limit) {
        AuthenticatedActor actor = ActorContext.requireStaff();
        boolean privileged = actor.hasRole(RoleCode.ADMIN) || actor.hasRole(RoleCode.QC_OFFICER);
        try {
            var rows = jdbc.queryForList(
                    "SELECT request_args_json,tool_name,response_summary_json,status,duration_ms,started_at "
                            + "FROM ai_tool_call WHERE call_mode='ASSISTANT' ORDER BY id DESC LIMIT ?",
                    privileged ? Math.max(1, Math.min(limit, 200))
                            : Math.max(1, Math.min(limit * 20, 1000)));
            List<AuditEntry> result = new ArrayList<>();
            for (var rawRow : rows) {
                // H2 返回大写列名，统一转小写
                Map<String, Object> row = new LinkedHashMap<>();
                rawRow.forEach((key, value) -> row.put(key.toLowerCase(java.util.Locale.ROOT), value));
                var args = objectMapper.readTree(jsonText(row.get("request_args_json")));
                String userId = args.path("userId").asText("");
                if (!privileged && !actor.userId().equals(userId)) {
                    continue;
                }
                var summary = objectMapper.readTree(jsonText(row.get("response_summary_json")));
                result.add(new AuditEntry(userId, String.valueOf(row.get("tool_name")),
                        args.path("message").asText(""), summary.path("reply").asText(""),
                        String.valueOf(row.get("status")),
                        row.get("duration_ms") == null ? null : ((Number) row.get("duration_ms")).intValue(),
                        String.valueOf(row.get("started_at"))));
            }
            return result;
        } catch (RuntimeException | com.fasterxml.jackson.core.JsonProcessingException ex) {
            log.warn("assistant audit read failed error={}", ex.getClass().getSimpleName());
            return List.of();
        }
    }

    public List<SessionInfo> listSessions() {
        return sessionStore.listSessions(ActorContext.requireStaff());
    }

    public ChatReply openSession(String sessionId) {
        AuthenticatedActor actor = ActorContext.requireStaff();
        for (AssistantSessionStore.Session existing : sessionStore.otherSessions(actor.userId(), sessionId)) {
            sedimentSession(actor, existing);
        }
        AssistantSessionStore.Session session = sessionStore.resolveExistingSession(actor, sessionId);
        return new ChatReply("", null, sessionStore.historyOf(session), session.id, null, null, session.encounterId);
    }

    private void sedimentSession(AuthenticatedActor actor, AssistantSessionStore.Session session) {
        List<Turn> snapshot;
        synchronized (session.turns) {
            snapshot = new ArrayList<>(session.turns);
        }
        memoryStore.recordSessionMemory(actor, session.title, snapshot);
    }

    private AssistantSessionStore.Session resolveSession(AuthenticatedActor actor, String sessionId, String encounterId) {
        return sessionStore.resolveSession(actor, sessionId, encounterId);
    }

    private AssistantSessionStore.Session resolveExistingSession(AuthenticatedActor actor, String sessionId) {
        return sessionStore.resolveExistingSession(actor, sessionId);
    }

    private void persistSession(AuthenticatedActor actor, AssistantSessionStore.Session session) {
        sessionStore.persistSession(actor, session);
    }

    private List<Turn> historyOf(AssistantSessionStore.Session session) {
        return sessionStore.historyOf(session);
    }

    private void recordLongTermMemory(AuthenticatedActor actor, String message) {
        memoryStore.recordLongTermMemory(actor, message);
    }

    private List<String> knownPatientTokens(AuthenticatedActor actor) {
        return memoryStore.knownPatientTokens(actor);
    }

    static String sanitizeMemoryText(String text, List<String> patientTokens) {
        return AssistantMemoryStore.sanitizeMemoryText(text, patientTokens);
    }

    public List<String> longTermMemory() {
        return memoryStore.longTermMemory(ActorContext.requireStaff());
    }

    public boolean deleteLongTermMemory(String entry) {
        return memoryStore.deleteLongTermMemory(ActorContext.requireStaff(), entry);
    }

    public boolean updateLongTermMemory(String oldEntry, String newEntry) {
        return memoryStore.updateLongTermMemory(ActorContext.requireStaff(), oldEntry, newEntry);
    }

    /** 审计：每次助手调用落 ai_tool_call，谁问、调什么工具、结果摘要（入表前统一脱敏并截断）。 */
    private void audit(AuthenticatedActor actor, String toolUsed, String message, String reply, long durationMs) {
        audit(actor, toolUsed, message, reply, durationMs, "SUCCEEDED");
    }

    private void audit(AuthenticatedActor actor, String toolUsed, String message, String reply,
                       long durationMs, String status) {
        try {
            List<String> tokens = knownPatientTokens(actor);
            String safeMessage = truncateAuditText(sanitizeMemoryText(message, tokens));
            String safeReply = truncateAuditText(sanitizeMemoryText(reply, tokens));
            jdbc.update("INSERT INTO ai_tool_call (id,trace_id,tool_name,tool_version,call_mode,"
                            + "request_args_json,response_summary_json,status,started_at,finished_at,duration_ms,version) "
                            + "VALUES (?,?,?,?,?,?,?,?,?,?,?,0)",
                    IdWorker.getId(),
                    TraceContext.currentTraceId(),
                    toolUsed == null ? "assistant_chat" : toolUsed, "1", "ASSISTANT",
                    objectMapper.writeValueAsString(java.util.Map.of("userId", actor.userId(),
                            "message", safeMessage)),
                    objectMapper.writeValueAsString(java.util.Map.of("reply", safeReply)),
                    status == null || status.isBlank() ? "SUCCEEDED" : status,
                    java.sql.Timestamp.valueOf(java.time.LocalDateTime.now().minusNanos(durationMs * 1_000_000)),
                    java.sql.Timestamp.valueOf(java.time.LocalDateTime.now()),
                    (int) Math.min(durationMs, Integer.MAX_VALUE));
        } catch (RuntimeException | com.fasterxml.jackson.core.JsonProcessingException ex) {
            log.warn("assistant audit failed error={}", ex.getClass().getSimpleName());
        }
    }

    private static String truncateAuditText(String text) {
        if (text == null) return "";
        return text.length() <= 200 ? text : text.substring(0, 200);
    }

    /** 恢复被压缩的原文到会话（摘要保留，原文重新进入历史）。 */
    public int restoreArchivedTurns(String sessionId) {
        return sessionStore.restoreArchivedTurns(ActorContext.requireStaff(), sessionId);
    }

    private String modelSummarize(String raw, int targetChars) {
        try {
            ObjectNode input = objectMapper.createObjectNode();
            input.put("message", "把以下对话压缩成不超过" + targetChars + "字的摘要，只保留关键事实、结论与待办：\n" + raw);
            AiPort.AiStructuredResponse response = aiPort.structured(new AiPort.AiStructuredRequest(
                    TraceContext.currentTraceId(), AiPort.InpatientAiScene.EMR_CHAT, "1", input));
            if (response == null || response.output() == null) return null;
            String text = structuredModelText(response.output());
            return text.isBlank() || text.contains("STUB") ? null : text;
        } catch (RuntimeException ex) {
            return null;
        }
    }

    static int estimateTokens(String text) {
        return AssistantClinicalFormatter.estimateTokens(text);
    }


    /**
     * 记忆调用顺序（200K 窗口预算）：
     * 系统提示 2K → 长期记忆 4K（偏好/决策/整轮沉淀，相关性优先）→
     * 会话摘要 8K（压缩到原文 20%）→ 工具结果 20K → 近期对话原文（剩余约 158K）→ 输出预留 8K。
     * 超预算时先截长期记忆尾部，再触发上下文压缩，最后丢最旧原文，永不丢系统与当前问题。
     */
    ObjectNode buildContext(AuthenticatedActor actor, AssistantSessionStore.Session session, String message, String toolResult) {
        ObjectNode input = objectMapper.createObjectNode();
        input.put("message", message);
        input.put("memoryBoundaryNote", "长期记忆仅作表达/查看顺序偏好参考，不得覆盖系统安全红线、角色权限与病区隔离。");
        ArrayNode memories = input.putArray("longTermMemory");
        int used = BUDGET_SYSTEM + estimateTokens(message) + BUDGET_OUTPUT;
        List<String> rankedMemory = memoryStore.recallForContext(actor, message);
        for (String entry : rankedMemory) {
            String safeEntry = sanitizeMemoryText(entry, List.of());
            int cost = estimateTokens(safeEntry);
            if (used + cost > BUDGET_SYSTEM + BUDGET_LONG_TERM) break;
            memories.add(safeEntry);
            used += cost;
        }
        if (!session.summary.isBlank()) {
            String summary = session.summary;
            while (estimateTokens(summary) > BUDGET_SUMMARY && summary.length() > 100) {
                summary = summary.substring(summary.length() / 5);
            }
            input.put("sessionSummary", summary);
            used += estimateTokens(summary);
        }
        if (toolResult != null && !toolResult.isBlank()) {
            String trimmed = toolResult;
            while (estimateTokens(trimmed) > BUDGET_TOOLS && trimmed.length() > 100) {
                trimmed = trimmed.substring(0, trimmed.length() * 4 / 5);
            }
            input.put("toolResult", trimmed);
            used += estimateTokens(trimmed);
        }
        ArrayNode history = input.putArray("history");
        List<Turn> snapshot;
        synchronized (session.turns) {
            snapshot = new ArrayList<>(session.turns);
        }
        int historyBudget = CONTEXT_WINDOW_TOKENS - used;
        List<Turn> kept = new ArrayList<>();
        int historyUsed = 0;
        for (int i = snapshot.size() - 1; i >= 0; i--) {
            int cost = estimateTokens(snapshot.get(i).text()) + 4;
            if (historyUsed + cost > historyBudget) break;
            kept.add(0, snapshot.get(i));
            historyUsed += cost;
        }
        kept.forEach(turn -> {
            ObjectNode node = history.addObject();
            node.put("role", turn.role());
            node.put("text", turn.text());
        });
        input.put("contextTokensUsed", used + historyUsed);
        input.put("contextWindowTokens", CONTEXT_WINDOW_TOKENS);
        return input;
    }

    private SelectedTool aiSelectTool(AuthenticatedActor actor, String message, String encounterId,
                                    List<AiPort.AiToolMessage> toolHistory) {
        // 原生 Function Calling：工具带参数 schema，模型选工具并传参
        try {
            var nativeResponse = aiPort.toolCall(new AiPort.AiToolCallRequest(
                    TraceContext.currentTraceId(), AiPort.InpatientAiScene.EMR_CHAT, message,
                    toolRegistry.values().stream()
                            .filter(tool -> toolAllowed(tool, actor))
                            .map(tool -> new AiPort.AiToolDefinition(tool.name(), tool.description(), tool.parameters()))
                            .toList(), toolHistory));
            if (nativeResponse != null) {
                noteModelUsed(nativeResponse.modelVersion());
                String tool = nativeResponse.toolName();
                if (tool == null || tool.isBlank()) {
                    return new SelectedTool("none", null, nativeResponse.content(), null);
                }
                return toolRegistry.containsKey(tool)
                        ? new SelectedTool(tool, nativeResponse.arguments(), null, nativeResponse.toolCallId()) : null;
            }
        } catch (RuntimeException ignored) {
            // 原生协议不可用，降级结构化输出/规则
        }
        return null;
    }

    // ---------------------------------------------------------------------
    // 患者上下文只读工具（复用 AiToolService，统一审计/脱敏/权限校验）
    // ---------------------------------------------------------------------

    /** 当前登录人有权访问的在院患者列表：直接复用 EmrQueryService.myPatients() 的权限过滤，不绕过、不泄露无权限患者。 */
    private ToolResult listMyPatients() {
        try {
            var boxes = emrQueries.myPatients();
            if (boxes == null || boxes.isEmpty()) {
                return new ToolResult("当前没有可访问的在院患者。", null, null);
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
                String ward = firstNonBlank(textOf(box.wardId()), "未分配");
                String bed = firstNonBlank(textOf(box.bedId()), "未分配");
                reply.append(i + 1).append(". ").append(name)
                        .append("（患者编号：").append(patientId)
                        .append("，住院号：").append(inpatientNo).append("）\n");
                reply.append("   - 入院诊断：").append(diagnosis).append('\n');
                reply.append("   - 病区/床位：病区 ").append(ward).append(" / 床位 ").append(bed).append('\n');
                reply.append("   - 在院状态：").append(inpatientStatusText(textOf(box.status()))).append('\n');
            }
            if (total > limit) {
                reply.append("其余 ").append(total - limit).append(" 位未显示，请到患者列表查看或进一步筛选。\n");
            }
            reply.append("可继续告诉我患者姓名/患者编号/住院号，查询其患者信息、病历摘要、有效医嘱或检验检查结果。");
            return new ToolResult(reply.toString().trim(), null, null);
        } catch (RuntimeException ex) {
            return new ToolResult("患者列表暂时无法读取，请稍后重试或到患者列表查看。", null, null);
        }
    }

    private ToolResult patientInfo(AuthenticatedActor actor, String message, ChatRequest request, JsonNode args) {
        String encounterId = selectedEncounterId(request);
        if (encounterId == null) {
            // 规则降级无 patientName 参数时，按消息中出现的姓名/患者编号/住院号在本人患者列表内解析
            // （护士/护士长为本病区患者，跨病区不在列表内仍拒绝），与费用工具一致。
            encounterId = resolveEncounterByMessage(message);
        }
        if (encounterId == null) {
            return new ToolResult(NO_PATIENT_SELECTED, null, null);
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
            return new ToolResult(
                    composePatientAnswer(actor, scopedMessage, "patient_info", data,
                            scopes -> renderPatientInfo(data, scopes), aspect), null, null);
        } catch (RuntimeException ex) {
            return new ToolResult("无法读取该患者信息，请确认已选择当前有权限的患者。", null, null);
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

    private ToolResult patientEmrSummary(AuthenticatedActor actor, String message, ChatRequest request) {
        String encounterId = selectedEncounterId(request);
        if (encounterId == null) {
            encounterId = resolveEncounterByMessage(message);
        }
        if (encounterId == null) {
            return new ToolResult(NO_PATIENT_SELECTED, null, null);
        }
        try {
            Map<String, Object> data = mapOf(executeReadTool("get_emr_history", encounterId));
            return new ToolResult(
                    composePatientAnswer(actor, message, "patient_emr", data,
                            scopes -> renderEmrSummary(data), null), null, null);
        } catch (RuntimeException ex) {
            return new ToolResult("无法读取该患者病历摘要，请确认已选择当前有权限的患者。", null, null);
        }
    }

    private ToolResult patientActiveOrders(AuthenticatedActor actor, String message, ChatRequest request) {
        String encounterId = selectedEncounterId(request);
        if (encounterId == null) {
            encounterId = resolveEncounterByMessage(message);
        }
        if (encounterId == null) {
            return new ToolResult(NO_PATIENT_SELECTED, null, null);
        }
        try {
            Map<String, Object> data = mapOf(executeReadTool("get_active_orders", encounterId));
            return new ToolResult(
                    composePatientAnswer(actor, message, "patient_orders", data,
                            scopes -> renderActiveOrders(data), null), null, null);
        } catch (RuntimeException ex) {
            return new ToolResult("无法读取该患者当前有效医嘱，请确认已选择当前有权限的患者。", null, null);
        }
    }

    private ToolResult patientDiagnostics(AuthenticatedActor actor, String message, ChatRequest request) {
        String encounterId = selectedEncounterId(request);
        if (encounterId == null) {
            encounterId = resolveEncounterByMessage(message);
        }
        if (encounterId == null) {
            return new ToolResult(NO_PATIENT_SELECTED, null, null);
        }
        try {
            Map<String, Object> data = mapOf(executeReadTool("get_diagnostic_results", encounterId));
            return new ToolResult(
                    composePatientAnswer(actor, messageWithoutPatientTokens(message, encounterId),
                            "patient_diagnostics", data,
                            scopes -> renderDiagnostics(data, scopes), null), null, null);
        } catch (RuntimeException ex) {
            return new ToolResult("无法读取该患者检验检查结果，请确认已选择当前有权限的患者。", null, null);
        }
    }

    private ToolResult patientCharges(String message, ChatRequest request, JsonNode args) {
        String encounterId = selectedEncounterId(request);
        if (encounterId == null) {
            encounterId = resolveEncounterByMessage(message);
        }
        if (encounterId == null) {
            return new ToolResult(NO_PATIENT_SELECTED, null, null);
        }
        try {
            var account = chargeService.account(encounterId);
            if (account == null || account.occurredAmount() == null
                    || account.occurredAmount().signum() == 0) {
                return new ToolResult("该患者暂无费用记录。", null, null);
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
            return new ToolResult(reply, null, null);
        } catch (RuntimeException ex) {
            return new ToolResult("无法读取该患者费用信息，请确认已选择当前有权限的患者。", null, null);
        }
    }

    private String resolveEncounterByMessage(String message) {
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
        try {
            ObjectNode input = objectMapper.createObjectNode();
            input.put("question", message == null ? "" : message);
            input.put("toolName", toolName);
            input.put("answerScope", scopes.isEmpty() ? "full" : String.join(",", scopes));
            input.put("answerRule", "只回答用户问到的方面，使用中文标签，不要输出内部编号或英文状态码");
            input.set("toolData", objectMapper.valueToTree(sanitizeToolData(scopeToolData(data, scopes))));
            AiPort.AiStructuredResponse response = aiPort.structured(new AiPort.AiStructuredRequest(
                    TraceContext.currentTraceId(), AiPort.InpatientAiScene.EMR_CHAT, "1", input));
            if (response == null || response.output() == null) {
                return fallback;
            }
            String composed = structuredModelText(response.output());
            if (composed.isBlank() || composed.contains("STUB") || leaksInternalCode(composed, data)) {
                return fallback;
            }
            noteModelUsed(response.modelVersion());
            return composed;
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

    @SuppressWarnings("unchecked")

    private String resolveNavigation(String message) {
        if (containsAny(message, "医嘱", "开药", "处方")) return "/orders";
        if (containsAny(message, "床位", "病床", "床", "空床")) return "/beds";
        if (containsAny(message, "病历", "病程", "记录")) return "/emr";
        if (containsAny(message, "护理", "护士站", "派工", "输液")) return "/nursing";
        if (containsAny(message, "交接", "危急值", "交班")) return "/handover";
        if (containsAny(message, "出院", "结算", "结账")) return "/discharge";
        if (containsAny(message, "质控", "质量")) return "/qc";
        if (containsAny(message, "入院", "收住院", "新病人", "住院申请")) return "/admissions";
        if (containsAny(message, "问诊", "问病", "接诊")) return "/consultations";
        if (containsAny(message, "门诊")) return "/outpatient";
        if (containsAny(message, "配置", "设置", "字典")) return "/config";
        if (containsAny(message, "个人信息", "我的记忆", "个人页")) return "/profile";
        if (containsAny(message, "首页", "工作台", "主页", "待办")) return "/";
        return null;
    }

    private String resolveNavigation(String message, AuthenticatedActor actor) {
        String target = resolveNavigation(message);
        return navigationAllowed(target, actor) ? target : null;
    }

    private boolean navigationAllowed(String path, AuthenticatedActor actor) {
        if (path == null || actor == null) {
            return true;
        }
        if (actor.isOutpatientWorkstation()) {
            return OUTPATIENT_NAV_ROUTES.contains(path);
        }
        if (actor.isInpatientWorkstation()) {
            return !INPATIENT_FORBIDDEN_NAV_ROUTES.contains(path);
        }
        return true;
    }

    private String navigationRestrictedMessage(AuthenticatedActor actor) {
        if (actor != null && actor.isOutpatientWorkstation()) {
            return "当前为门诊医生工作站，无法跳转到住院模块。";
        }
        return "当前为住院工作站，无法跳转到门诊模块。";
    }

    private String navigationLabel(String path) {
        return switch (path) {
            case "/orders" -> "住院医嘱";
            case "/beds" -> "病区床位看板";
            case "/emr" -> "电子病历";
            case "/nursing" -> "护理任务与工作量";
            case "/handover" -> "危急值与交接班";
            case "/discharge" -> "出院准备与结算";
            case "/qc" -> "质控看板";
            case "/admissions" -> "入院申请与接收";
            case "/consultations" -> "医生问病";
            case "/outpatient" -> "门诊医生站";
            case "/config" -> "基础配置管理";
            case "/profile" -> "个人信息";
            default -> "工作台首页";
        };
    }

    /** 流式最终回答：chatStream 逐 token 推送，失败/为空时降级 structured。 */
    private String modelReplyStreaming(AuthenticatedActor actor, AssistantSessionStore.Session session, String message,
                                       java.util.function.Consumer<StreamEvent> listener,
                                       java.util.function.BooleanSupplier cancelled) {
        java.util.function.BooleanSupplier cancelCheck = cancelled == null ? () -> false : cancelled;
        if (cancelCheck.getAsBoolean()) {
            return null;
        }
        try {
            ObjectNode input = buildContext(actor, session, message, null);
            String prompt = "你是严谨的中文临床 AI 助手。基于以下上下文 JSON 回答 message 的问题，"
                    + "只依据其中事实，不得编造；全中文，不用 Markdown 加粗；直接输出回答正文，不要 JSON。"
                    + "\n上下文：" + input.toString();
            StringBuilder full = new StringBuilder();
            aiPort.chatStream(new AiPort.AiChatRequest(TraceContext.currentTraceId(),
                            AiPort.InpatientAiScene.EMR_CHAT,
                            List.of(new AiPort.AiMessage("user", prompt)), "1"))
                    .takeWhile(event -> !cancelCheck.getAsBoolean())
                    .doOnNext(event -> {
                        noteModelUsed(event.modelVersion());
                        if (event.delta() != null && !event.delta().isEmpty()) {
                            String delta = event.delta().replace("**", "");
                            full.append(delta);
                            if (!delta.isEmpty()) {
                                listener.accept(StreamEvent.token(delta));
                            }
                        }
                    })
                    .blockLast(java.time.Duration.ofSeconds(60));
            if (cancelCheck.getAsBoolean()) {
                return null;
            }
            String text = full.toString().trim();
            if (!text.isBlank() && !text.contains("STUB")) {
                return text;
            }
        } catch (RuntimeException ex) {
            log.warn("assistant stream reply failed error={}", ex.getClass().getSimpleName());
        }
        if (cancelCheck.getAsBoolean()) {
            return null;
        }
        return modelReply(actor, session, message);
    }
    private String modelReply(AuthenticatedActor actor, AssistantSessionStore.Session session, String message) {
        try {
            ObjectNode input = buildContext(actor, session, message, null);
            AiPort.AiStructuredResponse response = aiPort.structured(new AiPort.AiStructuredRequest(
                    TraceContext.currentTraceId(), AiPort.InpatientAiScene.EMR_CHAT, "1", input));
            if (response == null || response.output() == null) {
                return null;
            }
            String text = structuredModelText(response.output());
            if (text.isBlank() || text.contains("STUB")) {
                return null;
            }
            noteModelUsed(response.modelVersion());
            return text;
        } catch (RuntimeException ex) {
            return null;
        }
    }

    /**
     * 兼容真实模型 structured 输出的常见文本字段：优先 reply，其次 message/content/text/explanation，
     * 避免模型按通用 JSON 返回 message 时被误判为未接入模型。
     */

}
