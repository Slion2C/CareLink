package com.carelink.inpatient.application.ai;

import com.carelink.inpatient.application.ai.AiModels.ToolExecuteRequest;
import com.carelink.inpatient.application.ai.AiModels.ToolExecutionResult;
import com.carelink.inpatient.application.nursing.NurseAssignmentRecommendService;
import com.carelink.inpatient.infrastructure.integration.port.AiPort;
import com.carelink.inpatient.infrastructure.security.ActorContext;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.carelink.inpatient.infrastructure.security.TraceContext;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.stereotype.Service;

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
    private final Map<String, Map<String, Session>> sessions = new ConcurrentHashMap<>();
    private final Map<String, List<String>> longTermMemory = new ConcurrentHashMap<>();

    private static final class Session {
        final String id;
        final String encounterId;
        String title = "新会话";
        final Deque<Turn> turns = new ArrayDeque<>();
        /** 被压缩的原文归档：压缩只影响上下文视图，原文可恢复。 */
        final List<Turn> archivedTurns = new ArrayList<>();
        String summary = "";
        Session(String id, String encounterId) {
            this.id = id;
            this.encounterId = encounterId;
        }
    }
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

    /** 聊天内确认的一次性令牌：服务端保存动作参数，确认时重新校验权限与版本。 */
    private record PendingConfirm(String userId, String kind, Map<String, String> params,
                                  long expiresAt, AtomicBoolean claimed) {
    }

    private final Map<String, PendingConfirm> pendingConfirms = new ConcurrentHashMap<>();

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
        long now = System.currentTimeMillis();
        pendingConfirms.entrySet().removeIf(entry -> entry.getValue().expiresAt() < now);
        String token = java.util.UUID.randomUUID().toString();
        pendingConfirms.put(token, new PendingConfirm(actor.userId(), kind, params,
                System.currentTimeMillis() + 10 * 60_000L, new AtomicBoolean(false)));
        return token;
    }

    public record ConfirmResult(boolean ok, String message) {
    }

    /** 聊天内确认低风险动作（派工指派/质控退回）：令牌一次性，服务端重新校验。 */
    public ConfirmResult confirmAction(String token, String editedReason) {
        AuthenticatedActor actor = ActorContext.requireStaff();
        PendingConfirm pending = token == null ? null : pendingConfirms.get(token);
        if (pending == null || !pending.userId().equals(actor.userId())
                || System.currentTimeMillis() > pending.expiresAt()) {
            return new ConfirmResult(false, "确认已失效，请重新发起。");
        }
        // 原子抢占：并发重复确认只有一个能进入执行，其余直接拒绝，不重复执行写动作。
        if (!pending.claimed().compareAndSet(false, true)) {
            return new ConfirmResult(false, "该动作已确认过，不重复执行。");
        }
        try {
            String message = switch (pending.kind()) {
                case "nurse-assign" -> {
                    var task = nursingCommands.assign(pending.params().get("taskId"),
                            "assistant-confirm-" + token,
                            new com.carelink.inpatient.application.nursing.NursingModels.TaskAssignRequest(
                                    pending.params().get("nurseId"),
                                    pending.params().getOrDefault("shiftCode", "DAY"),
                                    pending.params().get("comment"),
                                    Long.valueOf(pending.params().get("version"))));
                    yield "已分派给 " + (task.assignedNurseName() == null ? "责任护士" : task.assignedNurseName()) + "。";
                }
                case "qc-return" -> {
                    String reason = editedReason == null || editedReason.isBlank()
                            ? pending.params().get("reason") : editedReason.trim();
                    emrCommands.qcReturn(pending.params().get("recordId"),
                            "assistant-confirm-" + token,
                            new com.carelink.inpatient.application.emr.EmrModels.ReasonRequest(
                                    reason, Long.valueOf(pending.params().get("version")),
                                    pending.params().get("expectedStatus")));
                    yield "已质控退回，退回原因：" + reason;
                }
                default -> throw new IllegalStateException("未知动作");
            };
            audit(actor, "confirm_" + pending.kind(),
                    "聊天内确认：" + pending.params().getOrDefault("summary", pending.kind()), message, 0);
            return new ConfirmResult(true, message);
        } catch (RuntimeException ex) {
            // 执行失败释放抢占，允许用户修正后顺序重试；并发期间的重复确认已被拒绝。
            pending.claimed().set(false);
            return new ConfirmResult(false, "执行失败：" + ex.getMessage());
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

    private static String argText(JsonNode args, String key) {
        if (args == null) return null;
        JsonNode node = args.path(key);
        String text = node.isMissingNode() || node.isNull() ? null : node.asText("").trim();
        return text == null || text.isEmpty() ? null : text;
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

    private static String patientNotFoundReply(String patientName) {
        return "未找到你有权访问的患者「" + patientName + "」，请确认姓名/患者编号/住院号，或询问“我有哪些患者”。";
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

    private static String pagePath(String page) {
        if (page == null) return null;
        return switch (page) {
            case "orders" -> "/orders";
            case "beds" -> "/beds";
            case "emr" -> "/emr";
            case "nursing" -> "/nursing";
            case "handover" -> "/handover";
            case "discharge" -> "/discharge";
            case "qc" -> "/qc";
            case "admissions" -> "/admissions";
            case "consultation" -> "/consultation";
            case "outpatient" -> "/outpatient";
            case "config" -> "/config";
            case "profile" -> "/profile";
            case "home" -> "/";
            default -> null;
        };
    }

    private void registerTools() {
        // 既有导航/预填优先级保持高于患者只读工具，患者只读工具高于宽泛 RAG 关键词
        register(new ToolDef("navigate",
                "用户想去某个系统页面时调用，包括隐含意图：带我去/看看/去…看看/回首页/办出院/质控怎么样，以及没有给出具体内容的“我想开医嘱”“新病人入院”（只表达要去做事、没给医嘱内容或患者信息时跳到对应页面）；支持页面：医嘱、床位、病历、护理、交接/危急值、出院、质控、入院、问诊、门诊、配置、个人信息、首页。已给出具体医嘱内容用 prefill_orders，已给出患者编号/诊断用 prefill_admission，不要用本工具",
                Set.of(), List.of("打开", "跳转", "进入", "去", "看看", "看一下", "带我", "我想", "我要", "回", "到", "查一下", "查看", "切换", "转到"),
                schema("page|目标页面|orders,beds,emr,nursing,handover,discharge,qc,admissions,consultation,outpatient,config,profile,home"),
                (actor, message, request, args) -> {
            String target = pagePath(argText(args, "page"));
            if (target == null) target = resolveNavigation(message);
            return new ToolResult(target == null ? "没找到对应页面，你可以说打开医嘱、床位、病历、护理、交接班等。"
                    : "正在为你打开" + navigationLabel(target) + "。", null, target);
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
        return tool.roles().isEmpty() || tool.roles().stream().anyMatch(actor::hasRole);
    }

    public ChatReply chat(ChatRequest request) {
        return chat(request, null);
    }

    public ChatReply chat(ChatRequest request, java.util.function.Consumer<StreamEvent> listener) {
        long startedNanos = System.nanoTime();
        currentModelName.remove();
        AuthenticatedActor actor = ActorContext.requireStaff();
        String message = request == null || request.message() == null ? "" : request.message().trim();
        String encounterId = request == null || request.encounterId() == null || request.encounterId().isBlank()
                ? null : request.encounterId().trim();
        ChatRequest effectiveRequest = new ChatRequest(
                message,
                request == null ? null : request.wardId(),
                request == null ? null : request.sessionId(),
                encounterId
        );
        Session session = resolveSession(actor, effectiveRequest.sessionId(), encounterId);
        if (message.isEmpty()) {
            return new ChatReply("请先输入问题。", null, historyOf(session), session.id, null, null, session.encounterId);
        }
        Deque<Turn> turns = session.turns;
        String toolUsed = null;
        String reply = null;
        Action action = null;
        String navigateTo = null;
        JsonNode toolArgs = null;
        List<Step> steps = new ArrayList<>();
        // Agent 循环（LangChain tool-calling 模式）：模型选工具 -> 执行 -> 结果回传 -> 再决策，最多 6 步
        List<AiPort.AiToolMessage> toolHistory = new ArrayList<>();
        List<ExecutedToolCall> executedToolCalls = new ArrayList<>();
        String userMessage = encounterId == null
                ? message : "当前已选择住院患者 encounterId=" + encounterId + "。\n" + message;
        toolHistory.add(AiPort.AiToolMessage.user(userMessage));
        boolean modelAvailable = true;
        boolean modelFinal = false;
        for (int step = 0; step < MAX_AGENT_STEPS; step++) {
            // 步骤耗时含模型选工具的思考时间，而非仅工具执行时间
            long stepStartedNanos = System.nanoTime();
            SelectedTool aiTool = aiSelectTool(actor, message, encounterId, toolHistory);
            if (aiTool == null) {
                modelAvailable = false;
                break;
            }
            if ("none".equals(aiTool.name())) {
                if (listener != null) {
                    // 流式模式（含无工具的普通问答）：toolCall 仅用于选工具/判定，最终回答改走 chatStream 逐 token 输出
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
            JsonNode normalizedArgs = aiTool.args() == null || aiTool.args().isNull()
                    ? objectMapper.createObjectNode() : aiTool.args();
            boolean duplicatedCall = executedToolCalls.stream()
                    .anyMatch(call -> call.name().equals(candidate.name()) && call.args().equals(normalizedArgs));
            if (duplicatedCall) {
                // 模型重复调用同一工具同一参数时停止循环，保留已有工具结果（已由模型/模板组织回答）
                break;
            }
            executedToolCalls.add(new ExecutedToolCall(candidate.name(), normalizedArgs));
            toolUsed = candidate.name();
            toolArgs = aiTool.args();
            ToolResult result;
            try {
                result = candidate.handler().handle(actor, message, effectiveRequest, toolArgs);
            } catch (RuntimeException ex) {
                System.err.println("assistant tool failed " + candidate.name() + ": " + ex);
                reply = "该操作执行失败：" + ex.getMessage() + "。请稍后重试或到对应页面处理。";
                modelFinal = true;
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
            // 终点工具（跳转/预填/派工确认）执行后停链，等待用户确认
            if (action != null || navigateTo != null) {
                break;
            }
            if (step == MAX_AGENT_STEPS - 1) {
                break;
            }
        }
        if (!modelAvailable && steps.isEmpty()) {
            // 模型不可用：关键词规则降级单工具
            for (ToolDef candidate : toolRegistry.values()) {
                if (!toolAllowed(candidate, actor)
                        || !candidate.keywords().stream().anyMatch(message::contains)) {
                    continue;
                }
                if ("navigate".equals(candidate.name())) {
                    if (resolveNavigation(message) == null) {
                        continue;
                    }
                    // 通用“查看+页面词”仍优先导航；仅当软查询词命中患者只读专有查询（如“查看当前有效医嘱”）
                    // 时让位给 patient_* 工具，显式导航动词（打开/跳转/进入等）不受影响。
                    boolean hasSoftViewKeyword = SOFT_VIEW_NAV_KEYWORDS.stream().anyMatch(message::contains);
                    boolean hasHardNavKeyword = candidate.keywords().stream()
                            .filter(keyword -> !SOFT_VIEW_NAV_KEYWORDS.contains(keyword))
                            .anyMatch(message::contains);
                    boolean softViewOnly = hasSoftViewKeyword && !hasHardNavKeyword;
                    if (softViewOnly && hasPatientReadSpecificIntent(message)) {
                        continue;
                    }
                }
                toolUsed = candidate.name();
                long ruleStepStartedNanos = System.nanoTime();
                ToolResult result = candidate.handler().handle(actor, message, effectiveRequest, null);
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
        }
        if (!modelFinal && (steps.size() > 1 || (listener != null && !steps.isEmpty()))
                && action == null && navigateTo == null) {
            // 多步链未得到模型最终回答时，基于全部工具结果综合，避免只剩最后一步
            StringBuilder evidence = new StringBuilder("用户问题：").append(message).append("\n工具结果：\n");
            for (AiPort.AiToolMessage item : toolHistory) {
                if ("tool".equals(item.role())) {
                    evidence.append("- ").append(item.toolName()).append("：").append(item.content()).append("\n");
                }
            }
            evidence.append("请只依据以上工具结果，完整回答用户问题的每一部分，不要遗漏前面步骤的信息。");
            String synthesized = listener == null
                    ? modelReply(actor, session, evidence.toString())
                    : modelReplyStreaming(actor, session, evidence.toString(), listener);
            if (synthesized != null && !synthesized.isBlank()) {
                reply = synthesized;
            }
        }
        if (reply == null || reply.isBlank()) {
            reply = listener == null
                    ? modelReply(actor, session, message)
                    : modelReplyStreaming(actor, session, message, listener);
            if (toolUsed == null) {
                toolUsed = reply == null ? null : "model_chat";
            }
            if (reply == null) {
                reply = "我可以帮你查过敏交叉与诊疗规范、推荐护士派工（护士长），也可以结合当前工作台待办答疑。当前未接入真实模型，复杂问题请到对应模块处理。";
            }
        }
        // 前端气泡按纯文本渲染，去掉模型 Markdown 加粗符号
        reply = reply.replace("**", "");
        synchronized (turns) {
            turns.addLast(new Turn("user", message));
            turns.addLast(new Turn("assistant", reply));
            if ("新会话".equals(session.title)) {
                session.title = message.length() > 18 ? message.substring(0, 18) + "…" : message;
            }
            compressIfNeeded(session);
        }
        recordLongTermMemory(actor, message);
        persistSession(actor, session);
        audit(actor, toolUsed, message, reply, durationMs(startedNanos, System.nanoTime()));
        String resolvedEncounter = resolveEncounterByName(argText(toolArgs, "patientName"));
        if (resolvedEncounter == null && toolUsed != null && PATIENT_READ_TOOLS.contains(toolUsed)) {
            // 规则降级无 patientName 参数时，工具已按消息中姓名解析患者，回填住院记录供前端选中
            resolvedEncounter = resolveEncounterByMessage(message);
        }
        String modelName = currentModelName.get();
        currentModelName.remove();
        return new ChatReply(reply, toolUsed, historyOf(session), session.id, navigateTo, action,
                resolvedEncounter == null ? session.encounterId : resolvedEncounter, steps,
                modelName == null ? AiModelNames.RULE : modelName);
    }

    public record AuditEntry(String userId, String toolName, String message, String reply,
                             String status, Integer durationMs, String startedAt) {
    }

    /** 审计查询：仅管理员/质控可看全量，普通用户只看自己。 */
    private static String jsonText(Object value) {
        if (value == null) return "{}";
        String text = value instanceof byte[] bytes
                ? new String(bytes, java.nio.charset.StandardCharsets.UTF_8)
                : String.valueOf(value);
        // H2 JSON 列可能返回被引号包裹转义的字符串
        if (text.length() > 1 && text.startsWith("\"") && text.endsWith("\"")) {
            try {
                return new ObjectMapper().readValue(text, String.class);
            } catch (Exception ignored) {
            }
        }
        return text;
    }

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
            System.err.println("assistant audit read failed: " + ex);
            return List.of();
        }
    }

    public List<SessionInfo> listSessions() {
        AuthenticatedActor actor = ActorContext.requireStaff();
        Map<String, Session> mine = sessions.getOrDefault(actor.userId(), Map.of());
        List<SessionInfo> result = new ArrayList<>();
        mine.values().forEach(session -> {
            synchronized (session.turns) {
                result.add(new SessionInfo(
                        session.id, session.title, session.turns.size() / 2, session.encounterId));
            }
        });
        return result;
    }

    public ChatReply openSession(String sessionId) {
        AuthenticatedActor actor = ActorContext.requireStaff();
        // 完成一整轮会话触发：离开已有内容的会话前先沉淀长期记忆
        sessions.getOrDefault(actor.userId(), Map.of()).values().stream()
                .filter(existing -> !existing.id.equals(sessionId))
                .forEach(existing -> sedimentSession(actor, existing));
        Session session = resolveExistingSession(actor, sessionId);
        return new ChatReply("", null, historyOf(session), session.id, null, null, session.encounterId);
    }

    /** 整轮会话沉淀：把本轮用户要点压缩记入长期记忆，同一会话只沉淀增量。 */
    private void sedimentSession(AuthenticatedActor actor, Session session) {
        List<Turn> snapshot;
        synchronized (session.turns) {
            snapshot = new ArrayList<>(session.turns);
        }
        if (snapshot.size() < 2) {
            return;
        }
        // 主题摘要：提取高频主题词 + 首尾用户要点，不拼全部原话。
        // 隐私过滤与显式记忆一致：标题（取自首条原话）、主题词（姓名双字组）、
        // 要点原文都先脱敏，患者姓名/住院号/床号不进长期记忆。
        List<String> patientTokens = knownPatientTokens(actor);
        Map<String, Integer> topicCount = new java.util.HashMap<>();
        snapshot.stream().filter(t -> "user".equals(t.role())).forEach(t -> {
            for (String token : bigrams(sanitizeMemoryText(t.text(), patientTokens))) {
                topicCount.merge(token, 1, Integer::sum);
            }
        });
        List<String> topics = topicCount.entrySet().stream()
                .filter(e -> e.getValue() >= 2)
                .filter(e -> !e.getKey().contains("[") && !e.getKey().contains("]")
                        && e.getKey().chars().noneMatch(Character::isDigit)
                        && patientTokens.stream().noneMatch(token -> token.contains(e.getKey())))
                .sorted((a, b) -> Integer.compare(b.getValue(), a.getValue()))
                .limit(6).map(Map.Entry::getKey).toList();
        List<String> userPoints = snapshot.stream().filter(t -> "user".equals(t.role()))
                .map(t -> sanitizeMemoryText(t.text(), patientTokens))
                .filter(text -> !text.isBlank()).toList();
        String safeTitle = sanitizeMemoryText(session.title, patientTokens);
        String entry = "[" + java.time.LocalDate.now() + "·主题] 会话《" + safeTitle + "》"
                + (topics.isEmpty() ? "" : "主题：" + String.join("、", topics) + "；")
                + (userPoints.isEmpty() ? "" : "要点：" + userPoints.get(0)
                + (userPoints.size() > 1 ? "；" + userPoints.get(userPoints.size() - 1) : ""));
        entry = sanitizeMemoryText(entry, patientTokens);
        if (entry.length() > 200) entry = entry.substring(0, 200);
        List<String> mine = memoryOf(actor.userId());
        synchronized (mine) {
            List<String> replaced = mine.stream()
                    .filter(existing -> existing.contains("会话《" + safeTitle + "》")).toList();
            mine.removeAll(replaced);
            replaced.forEach(old -> deleteMemoryRow(actor.userId(), old));
            if (!mine.contains(entry)) {
                mine.add(entry);
                persistMemory(actor, entry);
            }
            while (mine.size() > 50) {
                deleteMemoryRow(actor.userId(), mine.remove(0));
            }
        }
    }

    private Session resolveSession(AuthenticatedActor actor, String sessionId, String encounterId) {
        String normalizedEncounterId = blankToNull(encounterId);
        Map<String, Session> mine = sessions.computeIfAbsent(actor.userId(), k -> new ConcurrentHashMap<>());
        if (sessionId != null && !sessionId.isBlank()) {
            Session existing = mine.get(sessionId);
            if (existing != null && Objects.equals(existing.encounterId, normalizedEncounterId)) {
                return existing;
            }
            if (existing == null) {
                Session loaded = loadSession(actor.userId(), sessionId);
                if (loaded != null && Objects.equals(loaded.encounterId, normalizedEncounterId)) {
                    mine.put(loaded.id, loaded);
                    return loaded;
                }
            }
            // 会话与当前患者不一致（或请求带旧患者 sessionId）：不复用旧历史，新建绑定当前 encounterId 的会话
        }
        Session created = new Session(newSessionId(normalizedEncounterId), normalizedEncounterId);
        mine.put(created.id, created);
        return created;
    }

    private Session resolveExistingSession(AuthenticatedActor actor, String sessionId) {
        Map<String, Session> mine = sessions.computeIfAbsent(actor.userId(), k -> new ConcurrentHashMap<>());
        if (sessionId != null && !sessionId.isBlank()) {
            Session existing = mine.get(sessionId);
            if (existing != null) {
                return existing;
            }
            Session loaded = loadSession(actor.userId(), sessionId);
            if (loaded != null) {
                mine.put(loaded.id, loaded);
                return loaded;
            }
        }
        Session created = new Session(newSessionId(null), null);
        mine.put(created.id, created);
        return created;
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private static String newSessionId(String encounterId) {
        String uuid = UUID.randomUUID().toString().replace("-", "");
        String normalized = blankToNull(encounterId);
        if (normalized == null) {
            return uuid;
        }
        String safe = normalized.replaceAll("[^0-9A-Za-z_-]", "");
        if (safe.isEmpty()) {
            return uuid;
        }
        String id = uuid + "-e" + safe;
        return id.length() <= 64 ? id : id.substring(0, 64);
    }

    private static String encounterIdFromSessionId(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return null;
        }
        java.util.regex.Matcher matcher = java.util.regex.Pattern
                .compile("^[0-9a-f]{32}-e([0-9A-Za-z_-]+)$")
                .matcher(sessionId.trim());
        return matcher.matches() ? matcher.group(1) : null;
    }

    /** 落库：会话与记忆写穿数据库，重启/多实例可恢复；表不存在时降级内存。 */
    private void persistSession(AuthenticatedActor actor, Session session) {
        try {
            String turnsJson;
            synchronized (session.turns) {
                List<Turn> all = new ArrayList<>(session.archivedTurns);
                all.addAll(session.turns);
                turnsJson = objectMapper.writeValueAsString(all);
            }
            jdbc.update("INSERT INTO assistant_session (id,user_id,title,summary,turns_json) VALUES (?,?,?,?,?) "
                            + "ON DUPLICATE KEY UPDATE title=VALUES(title),summary=VALUES(summary),turns_json=VALUES(turns_json),updated_at=CURRENT_TIMESTAMP(3)",
                    session.id, actor.userId(), session.title, session.summary, turnsJson);
        } catch (RuntimeException | com.fasterxml.jackson.core.JsonProcessingException ignored) {
            // 降级内存模式
        }
    }

    private Session loadSession(String userId, String sessionId) {
        try {
            var rows = jdbc.queryForList(
                    "SELECT title,summary,turns_json FROM assistant_session WHERE id=? AND user_id=?", sessionId, userId);
            if (rows.isEmpty()) return null;
            Session session = new Session(sessionId, encounterIdFromSessionId(sessionId));
            session.title = String.valueOf(rows.get(0).get("title"));
            Object summary = rows.get(0).get("summary");
            session.summary = summary == null ? "" : String.valueOf(summary);
            Object turnsJson = rows.get(0).get("turns_json");
            if (turnsJson != null) {
                var node = objectMapper.readTree(String.valueOf(turnsJson));
                node.forEach(item -> session.turns.addLast(
                        new Turn(item.path("role").asText("user"), item.path("text").asText(""))));
            }
            return session;
        } catch (RuntimeException | com.fasterxml.jackson.core.JsonProcessingException ex) {
            return null;
        }
    }

    private void persistMemory(AuthenticatedActor actor, String entry) {
        try {
            jdbc.update("INSERT INTO assistant_memory (user_id,entry) VALUES (?,?)", actor.userId(), entry);
        } catch (RuntimeException ignored) {
        }
    }

    /** 审计：每次助手调用落 ai_tool_call，谁问、调什么工具、结果摘要。 */
    private void audit(AuthenticatedActor actor, String toolUsed, String message, String reply, long durationMs) {
        try {
            jdbc.update("INSERT INTO ai_tool_call (id,trace_id,tool_name,tool_version,call_mode,"
                            + "request_args_json,response_summary_json,status,started_at,finished_at,duration_ms,version) "
                            + "VALUES (?,?,?,?,?,?,?,?,?,?,?,0)",
                    System.nanoTime() ^ java.util.concurrent.ThreadLocalRandom.current().nextLong(1_000_000),
                    TraceContext.currentTraceId(),
                    toolUsed == null ? "assistant_chat" : toolUsed, "1", "ASSISTANT",
                    objectMapper.writeValueAsString(java.util.Map.of("userId", actor.userId(),
                            "message", message.substring(0, Math.min(200, message.length())))),
                    objectMapper.writeValueAsString(java.util.Map.of(
                            "reply", reply.substring(0, Math.min(200, reply.length())))),
                    "SUCCEEDED",
                    java.sql.Timestamp.valueOf(java.time.LocalDateTime.now().minusNanos(durationMs * 1_000_000)),
                    java.sql.Timestamp.valueOf(java.time.LocalDateTime.now()),
                    (int) Math.min(durationMs, Integer.MAX_VALUE));
        } catch (RuntimeException | com.fasterxml.jackson.core.JsonProcessingException ex) {
            System.err.println("assistant audit failed: " + ex);
        }
    }

    private List<Turn> historyOf(Session session) {
        synchronized (session.turns) {
            List<Turn> result = new ArrayList<>();
            if (!session.summary.isBlank()) {
                result.add(new Turn("assistant", "【早期对话摘要】" + session.summary));
            }
            result.addAll(session.turns);
            return result;
        }
    }

    /**
     * 上下文压缩：超过 10 轮时把最早一半对话压缩成摘要，目标长度为原文 20%。
     * 摘要保留关键事实与结论，原文移出上下文；模型可用时用模型摘要，否则规则截取要点句。
     */
    private void compressIfNeeded(Session session) {
        if (session.turns.size() <= MAX_TURNS * 2) {
            return;
        }
        List<Turn> oldest = new ArrayList<>();
        int take = session.turns.size() / 2;
        for (int i = 0; i < take; i++) {
            oldest.add(session.turns.removeFirst());
        }
        StringBuilder raw = new StringBuilder();
        oldest.forEach(turn -> raw.append(turn.role()).append(": ").append(turn.text()).append("\n"));
        int target = Math.max(40, raw.length() / 5);
        String compressed = modelSummarize(raw.toString(), target);
        if (compressed == null || compressed.isBlank()) {
            StringBuilder points = new StringBuilder();
            oldest.stream().filter(t -> "user".equals(t.role())).forEach(t -> points.append(t.text()).append("；"));
            compressed = points.length() > target ? points.substring(0, target) : points.toString();
        }
        // 摘要校验：原文中的数字/关键实体必须保留，丢了就降级规则要点
        if (!summaryKeepsKeyFacts(raw.toString(), compressed)) {
            StringBuilder points = new StringBuilder();
            oldest.stream().filter(t -> "user".equals(t.role())).forEach(t -> points.append(t.text()).append("；"));
            compressed = points.length() > target ? points.substring(0, target) : points.toString();
        }
        session.archivedTurns.addAll(oldest);
        session.summary = (session.summary + " " + compressed).trim();
        if (session.summary.length() > target * 2) {
            session.summary = session.summary.substring(session.summary.length() - target * 2);
        }
    }

    private static boolean summaryKeepsKeyFacts(String raw, String summary) {
        var numbers = java.util.regex.Pattern.compile("\\d+").matcher(raw);
        while (numbers.find()) {
            if (!summary.contains(numbers.group())) {
                return false;
            }
        }
        return true;
    }

    /** 恢复被压缩的原文到会话（摘要保留，原文重新进入历史）。 */
    public int restoreArchivedTurns(String sessionId) {
        AuthenticatedActor actor = ActorContext.requireStaff();
        Session session = resolveExistingSession(actor, sessionId);
        synchronized (session.turns) {
            int restored = session.archivedTurns.size();
            List<Turn> all = new ArrayList<>(session.archivedTurns);
            all.addAll(session.turns);
            session.turns.clear();
            all.forEach(session.turns::addLast);
            session.archivedTurns.clear();
            persistSession(actor, session);
            return restored;
        }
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

    /**
     * 长期记忆记录触发点（我确定的规则）：
     * 1. 用户显式要求记住（记住/以后都/下次）；
     * 2. 表达偏好（我喜欢/我习惯/不要/别用）；
     * 3. 做出决策（就用/定下来/按这个）；
     * 4. 完成一整轮会话（切换/新建会话离开当前会话时，把整轮要点沉淀为长期记忆）。
     * 只记用户原话要点，不记患者隐私与一次性查询。
     */
    private void recordLongTermMemory(AuthenticatedActor actor, String message) {
        boolean trigger = message.contains("记住") || message.contains("以后都") || message.contains("下次记得")
                || message.contains("我喜欢") || message.contains("我习惯") || message.contains("以后不要")
                || message.contains("别再用") || message.contains("就用这个") || message.contains("定下来")
                || message.contains("就按这个");
        if (!trigger) {
            return;
        }
        // 隐私过滤：患者姓名/住院号/床号/证件/电话先脱敏再写入，
        // 与个人信息页「患者隐私信息不会进入记忆」文案一致，避免随上下文外发。
        String safeMessage = sanitizeMemoryText(message, knownPatientTokens(actor));
        if (safeMessage.isBlank()) {
            return;
        }
        List<String> mine = memoryOf(actor.userId());
        String source = message.contains("记住") || message.contains("以后都") || message.contains("下次记得") ? "显式"
                : message.contains("我喜欢") || message.contains("我习惯") ? "偏好" : "决策";
        String entry = "[" + java.time.LocalDate.now() + "·" + source + "] "
                + (safeMessage.length() > 120 ? safeMessage.substring(0, 120) : safeMessage);
        synchronized (mine) {
            // 相似去重：与已有记忆高度重叠时更新旧条目，不堆积近似重复
            for (int i = 0; i < mine.size(); i++) {
                if (similarity(mine.get(i), entry) > 0.7) {
                    String old = mine.set(i, entry);
                    updateMemoryRow(actor.userId(), old, entry);
                    return;
                }
            }
            mine.add(entry);
            persistMemory(actor, entry);
            while (mine.size() > 50) {
                deleteMemoryRow(actor.userId(), mine.remove(0));
            }
        }
    }

    /** 本人有权访问患者的姓名/患者编号/住院号词表，供记忆脱敏精确替换（不跨用户取）。 */
    private List<String> knownPatientTokens(AuthenticatedActor actor) {
        try {
            java.util.Set<String> tokens = new java.util.LinkedHashSet<>();
            for (var box : emrQueries.myPatients()) {
                for (String token : new String[]{box.patientName(), box.patientId(), box.inpatientNo()}) {
                    if (token != null && token.trim().length() >= 2) {
                        tokens.add(token.trim());
                    }
                }
            }
            List<String> sorted = new ArrayList<>(tokens);
            sorted.sort((a, b) -> Integer.compare(b.length(), a.length()));
            return sorted;
        } catch (RuntimeException ignored) {
            return List.of();
        }
    }

    private static final java.util.Set<String> PATIENT_NAME_STOPWORDS = java.util.Set.of(
            "信息", "列表", "隐私", "姓名", "编号", "住院", "情况", "病历", "医嘱", "费用",
            "过敏", "诊断", "家属", "本人", "数量", "总数", "选择", "查询", "详情", "状态");

    /**
     * 长期记忆脱敏：已知患者姓名/编号/住院号精确替换，另以模式兜底证件、电话、
     * 住院号/挂号单号/患者编号取值、床号（301-01、301-01床、12床、床号301）与
     * 「患者/病人+姓名」「姓名：X」写法。只替换标识本身，保留偏好/决策语义。
     */
    static String sanitizeMemoryText(String text, List<String> patientTokens) {
        if (text == null || text.isBlank()) {
            return "";
        }
        String result = text;
        if (patientTokens != null) {
            for (String token : patientTokens) {
                if (token != null && token.length() >= 2 && result.contains(token)) {
                    result = result.replace(token,
                            token.chars().allMatch(Character::isDigit) ? "[编号]" : "[患者]");
                }
            }
        }
        result = result.replaceAll("\\d{17}[\\dXx]", "[证件号]");
        result = result.replaceAll("(?<!\\d)1[3-9]\\d{9}(?!\\d)", "[电话]");
        result = result.replaceAll("(住院号|挂号单号|患者编号|病案号|就诊卡号)\\s*[:：]?\\s*[A-Za-z0-9][A-Za-z0-9-]*",
                "$1[已隐藏]");
        result = result.replaceAll("(床号|床位号|房间号)\\s*[:：]?\\s*[A-Za-z0-9][A-Za-z0-9-]*", "$1[已隐藏]");
        // 床号 301-01 / 12-01床；三位房号+防日期误伤（2026-12-25 不得被当床号）
        result = result.replaceAll("(?<![A-Za-z0-9])\\d{2,4}\\s*[-—]\\s*\\d{1,2}\\s*床", "[床位]");
        result = result.replaceAll("(?<![0-9A-Za-z-])\\d{3}\\s*[-—]\\s*\\d{1,2}(?![0-9-])", "[床位]");
        result = result.replaceAll("(?<!\\d)\\d{1,3}\\s*床(?!位|旁|边)", "[床位]");
        result = result.replaceAll("姓名\\s*[:：]\\s*[\\u4e00-\\u9fa5]{2,4}", "姓名[已隐藏]");
        // 「患者张三的…/病人李四，…」：姓名取 2-3 字且后接的/标点/空白，避开患者信息等词组
        var matcher = java.util.regex.Pattern
                .compile("(患者|病人)([\\u4e00-\\u9fa5]{2,3})(?=[的，。；、：:\\s]|$)")
                .matcher(result);
        StringBuilder cleaned = new StringBuilder();
        while (matcher.find()) {
            String candidate = matcher.group(2);
            boolean stopword = PATIENT_NAME_STOPWORDS.stream().anyMatch(candidate::startsWith);
            matcher.appendReplacement(cleaned, stopword
                    ? java.util.regex.Matcher.quoteReplacement(matcher.group())
                    : matcher.group(1) + "[患者]");
        }
        matcher.appendTail(cleaned);
        return cleaned.toString().trim();
    }

    private void deleteMemoryRow(String userId, String entry) {
        try {
            jdbc.update("DELETE FROM assistant_memory WHERE user_id=? AND entry=?", userId, entry);
        } catch (RuntimeException ignored) {
        }
    }

    private void updateMemoryRow(String userId, String oldEntry, String newEntry) {
        try {
            int updated = jdbc.update("UPDATE assistant_memory SET entry=? WHERE user_id=? AND entry=?",
                    newEntry, userId, oldEntry);
            if (updated == 0) {
                jdbc.update("INSERT INTO assistant_memory (user_id,entry) VALUES (?,?)", userId, newEntry);
            }
        } catch (RuntimeException ignored) {
        }
    }

    private static double similarity(String a, String b) {
        java.util.Set<String> tokensA = bigrams(a);
        java.util.Set<String> tokensB = bigrams(b);
        if (tokensA.isEmpty() || tokensB.isEmpty()) return 0;
        long common = tokensA.stream().filter(tokensB::contains).count();
        return (double) common / Math.min(tokensA.size(), tokensB.size());
    }

    private static java.util.Set<String> bigrams(String text) {
        java.util.Set<String> tokens = new java.util.HashSet<>();
        for (int i = 0; i + 1 < text.length(); i++) {
            tokens.add(text.substring(i, i + 2));
        }
        return tokens;
    }

    /** 删除一条长期记忆（用户可纠正错误记忆）。 */
    public boolean deleteLongTermMemory(String entry) {
        AuthenticatedActor actor = ActorContext.requireStaff();
        List<String> mine = memoryOf(actor.userId());
        if (mine == null) return false;
        synchronized (mine) {
            boolean removed = mine.remove(entry);
            if (removed) {
                try {
                    jdbc.update("DELETE FROM assistant_memory WHERE user_id=? AND entry=?", actor.userId(), entry);
                } catch (RuntimeException ignored) {
                }
            }
            return removed;
        }
    }

    /** 修改一条长期记忆（个人信息页编辑）。 */
    public boolean updateLongTermMemory(String oldEntry, String newEntry) {
        if (newEntry == null || newEntry.isBlank()) return false;
        AuthenticatedActor actor = ActorContext.requireStaff();
        // 编辑同样过隐私过滤：患者姓名/住院号/床号不因手动编辑进入记忆
        String safeEntry = sanitizeMemoryText(newEntry.trim(), knownPatientTokens(actor));
        if (safeEntry.isBlank()) return false;
        List<String> mine = memoryOf(actor.userId());
        if (mine == null) return false;
        synchronized (mine) {
            int index = mine.indexOf(oldEntry);
            if (index < 0) return false;
            mine.set(index, safeEntry);
            updateMemoryRow(actor.userId(), oldEntry, safeEntry);
            return true;
        }
    }

    /** 记忆内存未命中时从 DB 恢复（重启后不丢），并扫描清理存量含患者标识的条目。 */
    private List<String> memoryOf(String userId) {
        return longTermMemory.computeIfAbsent(userId, id -> {
            List<String> loaded = new ArrayList<>();
            try {
                loaded.addAll(jdbc.queryForList(
                        "SELECT entry FROM assistant_memory WHERE user_id=? ORDER BY id", String.class, id));
            } catch (RuntimeException ignored) {
            }
            return cleanStockMemory(id, loaded);
        });
    }

    /**
     * 存量记忆扫描处理：含患者姓名/住院号/床号的旧条目脱敏后回写 DB，
     * 脱敏后与已有条目重复或只剩占位符的条目删除（演示库与正式库同一路径）。
     * 仅当当前登录人即记忆主人时才用其患者词表精确替换，模式兜底始终生效。
     */
    private List<String> cleanStockMemory(String userId, List<String> entries) {
        List<String> tokens = List.of();
        try {
            AuthenticatedActor actor = ActorContext.requireStaff();
            if (actor.userId().equals(userId)) {
                tokens = knownPatientTokens(actor);
            }
        } catch (RuntimeException ignored) {
        }
        List<String> cleaned = new ArrayList<>();
        for (String entry : entries) {
            if (entry == null || entry.isBlank()) {
                continue;
            }
            String safe = sanitizeMemoryText(entry, tokens);
            String meaningful = safe.replaceAll("\\[[^]]*\\]", "")
                    .replaceAll("[\\[\\]·主题显式偏好决策会话《》要点：；，。、\\s0-9-]", "");
            if (meaningful.isBlank() || cleaned.contains(safe)) {
                deleteMemoryRow(userId, entry);
                continue;
            }
            if (!safe.equals(entry)) {
                updateMemoryRow(userId, entry, safe);
            }
            cleaned.add(safe);
        }
        return cleaned;
    }

    public List<String> longTermMemory() {
        AuthenticatedActor actor = ActorContext.requireStaff();
        List<String> mine = memoryOf(actor.userId());
        synchronized (mine) {
            // 同进程内旧版本写入的存量也在读取时扫描清理一次
            List<String> cleaned = cleanStockMemory(actor.userId(), new ArrayList<>(mine));
            if (!cleaned.equals(mine)) {
                mine.clear();
                mine.addAll(cleaned);
            }
            return new ArrayList<>(mine);
        }
    }

    /** 粗略 token 估算：中文约 1 字 1 token，英文约 4 字符 1 token，取保守值。 */
    private static int relevance(String entry, java.util.Set<String> queryTokens) {
        int score = 0;
        for (String token : queryTokens) {
            if (entry.contains(token)) score++;
        }
        return score;
    }

    /**
     * Token 估算校准（按主流 BPE 分词器实测系数）：
     * 汉字约 0.7 token/字，英文约 0.25 token/字符（4 字符 1 token），
     * 数字约 0.5 token/位，标点约 0.5 token/个；最后乘 1.1 安全系数保证不超窗。
     * 接真实模型后可用响应 usage.prompt_tokens 回校系数。
     */
    static int estimateTokens(String text) {
        if (text == null || text.isEmpty()) return 0;
        double tokens = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (Character.UnicodeScript.of(c) == Character.UnicodeScript.HAN) {
                tokens += 0.7;
            } else if (Character.isDigit(c)) {
                tokens += 0.5;
            } else if (Character.isLetter(c) || c == ' ') {
                tokens += 0.25;
            } else {
                tokens += 0.5;
            }
        }
        return (int) Math.ceil(tokens * 1.1) + 1;
    }

    /**
     * 记忆调用顺序（200K 窗口预算）：
     * 系统提示 2K → 长期记忆 4K（偏好/决策/整轮沉淀，相关性优先）→
     * 会话摘要 8K（压缩到原文 20%）→ 工具结果 20K → 近期对话原文（剩余约 158K）→ 输出预留 8K。
     * 超预算时先截长期记忆尾部，再触发上下文压缩，最后丢最旧原文，永不丢系统与当前问题。
     */
    ObjectNode buildContext(AuthenticatedActor actor, Session session, String message, String toolResult) {
        ObjectNode input = objectMapper.createObjectNode();
        input.put("message", message);
        ArrayNode memories = input.putArray("longTermMemory");
        int used = BUDGET_SYSTEM + estimateTokens(message) + BUDGET_OUTPUT;
        List<String> rankedMemory;
        synchronized (memoryOf(actor.userId())) { rankedMemory = new ArrayList<>(memoryOf(actor.userId())); }
        java.util.Set<String> queryTokens = new java.util.HashSet<>();
        for (int i = 0; i + 1 < message.length(); i++) {
            queryTokens.add(message.substring(i, i + 2));
        }
        rankedMemory.sort((a, b) -> Integer.compare(relevance(b, queryTokens), relevance(a, queryTokens)));
        // 只注入与当前问题相关的记忆，无关记忆不占预算也不干扰模型
        rankedMemory.removeIf(entry -> relevance(entry, queryTokens) == 0);
        for (String entry : rankedMemory) {
            // 注入模型前最后一道模式脱敏（姓名已在写入/存量扫描时精确替换）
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

    /**
     * AI 工具选择：把工具清单给模型，模型按语义决定调哪个。
     * 返回白名单内工具名、"none" 表示不调工具、null 表示模型不可用（走规则降级）。
     * 模型只能选工具，执行权限仍由后端按请求者身份校验。
     */
    private static String summarizeArgs(JsonNode args) {
        if (args == null || args.isEmpty()) return "";
        List<String> parts = new ArrayList<>();
        args.fields().forEachRemaining(entry -> {
            String value = entry.getValue().asText("");
            if (!value.isBlank()) parts.add(entry.getKey() + "=" + (value.length() > 30 ? value.substring(0, 30) + "…" : value));
        });
        return String.join("，", parts);
    }

    private static String summarizeText(String text) {
        if (text == null) return "";
        String flat = text.replaceAll("\\s+", " ").trim();
        return flat.length() > 80 ? flat.substring(0, 80) + "…" : flat;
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
    private static String renderPatientInfo(Map<String, Object> data, Set<String> scopes) {
        boolean full = scopes == null || scopes.isEmpty();
        List<String> lines = new ArrayList<>();
        if (full) {
            lines.add("【患者信息】");
            lines.add("- 患者编号：" + firstNonBlank(textOf(data.get("patientId")), "未知"));
            lines.add("- 住院号：" + firstNonBlank(textOf(data.get("inpatientNo")), "未记录")
                    + "；在院状态：" + inpatientStatusText(textOf(data.get("status"))));
            lines.add("- 住院位置：" + locationText(data));
            lines.add("- 入院诊断：" + firstNonBlank(textOf(data.get("admissionDiagnosisName")), "未记录"));
            lines.add("- " + staffText(data));
            lines.add("- 护理级别：" + careLevelText(data));
            String age = textOf(data.get("age"));
            lines.add("- 性别：" + genderLabel(textOf(data.get("gender")))
                    + "；年龄：" + (age == null || age.isBlank() ? "未知" : age));
            lines.addAll(allergyLines(data));
            lines.add(vitalSignsLine(data));
            lines.add(progressLine(data));
            lines.add(medicationsLine(data));
            lines.add(diagnosticsLine(data));
            lines.add(criticalValuesLine(listOfMaps(mapOf(data.get("clinicalOverview")).get("criticalValues"))));
            return String.join("\n", lines);
        }
        lines.add(scopes.size() == 1 ? aspectTitle(scopes.iterator().next()) : "【患者信息】");
        // 按固定顺序渲染被问到的方面，避免整包转储
        for (String scope : List.of("location", "diagnosis", "staff", "care_level", "allergy",
                "vitals", "progress", "medications", "diagnostics", "critical")) {
            if (!scopes.contains(scope)) {
                continue;
            }
            switch (scope) {
                case "location" -> {
                    lines.add("- 住院位置：" + locationText(data));
                    lines.add("- 住院号：" + firstNonBlank(textOf(data.get("inpatientNo")), "未记录")
                            + "；在院状态：" + inpatientStatusText(textOf(data.get("status"))));
                }
                case "diagnosis" -> lines.add("- 入院诊断："
                        + firstNonBlank(textOf(data.get("admissionDiagnosisName")), "未记录"));
                case "staff" -> lines.add("- " + staffText(data));
                case "care_level" -> lines.add("- 护理级别：" + careLevelText(data));
                case "allergy" -> lines.addAll(allergyLines(data));
                case "vitals" -> lines.add(vitalSignsLine(data));
                case "progress" -> lines.add(progressLine(data));
                case "medications" -> lines.add(medicationsLine(data));
                case "diagnostics" -> lines.add(diagnosticsLine(data));
                case "critical" -> lines.add(criticalValuesLine(
                        listOfMaps(mapOf(data.get("clinicalOverview")).get("criticalValues"))));
                default -> { }
            }
        }
        return String.join("\n", lines);
    }

    private static String aspectTitle(String scope) {
        return switch (scope) {
            case "location" -> "【住院位置】";
            case "allergy" -> "【过敏信息】";
            case "vitals" -> "【生命体征】";
            case "diagnosis" -> "【入院诊断】";
            case "staff" -> "【主管医护】";
            case "medications" -> "【当前用药】";
            case "diagnostics" -> "【检验检查】";
            case "critical" -> "【危急值】";
            case "progress" -> "【病情变化】";
            case "care_level" -> "【护理级别】";
            default -> "【患者信息】";
        };
    }

    /** 主管医护只展示姓名；无姓名数据时只说已分配/未分配，内部医护编号不进回答。 */
    private static String staffText(Map<String, Object> data) {
        String doctor = firstNonBlank(textOf(data.get("attendingDoctorName")),
                textOf(data.get("attendingDoctorId")) == null ? "未分配" : "已分配");
        String nurse = firstNonBlank(textOf(data.get("primaryNurseName")),
                textOf(data.get("primaryNurseId")) == null ? "未分配" : "已分配");
        return "主管医生：" + doctor + "；责任护士：" + nurse;
    }

    private static List<String> allergyLines(Map<String, Object> data) {
        String allergyStatus = textOf(data.get("allergyStatus"));
        if (allergyStatus == null || allergyStatus.isBlank()) {
            allergyStatus = "UNKNOWN";
        }
        List<String> lines = new ArrayList<>();
        lines.add("- 过敏状态：" + allergyStatusLabel(allergyStatus)
                + (Boolean.TRUE.equals(data.get("allergyDegraded")) ? "（过敏查询降级）" : ""));
        List<Map<String, Object>> allergies = listOfMaps(data.get("allergies"));
        if (allergies.isEmpty()) {
            String normalizedStatus = allergyStatus.trim().toUpperCase(java.util.Locale.ROOT);
            lines.add(switch (normalizedStatus) {
                case "UNKNOWN" -> "- 过敏项：未记录/待核实（不能视为无过敏）";
                case "HAS_ALLERGY" -> "- 过敏项：未返回过敏明细，请核实";
                case "NONE_KNOWN" -> "- 过敏项：无";
                default -> "- 过敏项：未知，请核实";
            });
        } else {
            lines.add("- 过敏项：");
            for (Map<String, Object> item : allergies) {
                String allergen = firstNonBlank(textOf(item.get("allergen")), "未提供过敏原");
                lines.add("  - " + allergen
                        + "（严重度：" + severityLabel(textOf(item.get("severity")))
                        + "；状态：" + allergyItemStatusLabel(textOf(item.get("status"))) + "）");
            }
        }
        return lines;
    }

    private static String vitalSignsLine(Map<String, Object> data) {
        Map<String, Object> overview = mapOf(data.get("clinicalOverview"));
        Map<String, Object> vitalSigns = mapOf(overview.get("vitalSigns"));
        Object availableRaw = vitalSigns.get("available");
        boolean vitalAvailable = Boolean.TRUE.equals(availableRaw)
                || "true".equalsIgnoreCase(String.valueOf(availableRaw));
        String vitalText = textOf(vitalSigns.get("text"));
        StringBuilder line = new StringBuilder("- 生命体征：");
        if (vitalAvailable && vitalText != null) {
            line.append(vitalText);
            String recordTitle = textOf(vitalSigns.get("recordTitle"));
            String recordDate = textOf(vitalSigns.get("recordDate"));
            String note = textOf(vitalSigns.get("note"));
            if (recordTitle != null || recordDate != null || note != null) {
                line.append("（来源：");
                List<String> sourceParts = new ArrayList<>();
                if (recordTitle != null) sourceParts.add(recordTitle);
                if (recordDate != null) sourceParts.add(recordDate);
                line.append(String.join(" ", sourceParts));
                if (note != null) {
                    if (!sourceParts.isEmpty()) line.append("；");
                    line.append(note);
                }
                line.append("）");
            }
        } else {
            line.append("当前住院病历未记录生命体征/体格检查（非实时床旁监护）");
        }
        return line.toString();
    }

    private static String progressLine(Map<String, Object> data) {
        String progress = latestProgressText(mapOf(data.get("clinicalOverview")));
        return "- 病情变化：" + (progress == null || progress.isBlank() ? "暂无住院病程记录" : progress);
    }

    private static String medicationsLine(Map<String, Object> data) {
        List<Map<String, Object>> medications =
                listOfMaps(mapOf(data.get("clinicalOverview")).get("medications"));
        if (medications.isEmpty()) {
            return "- 当前用药：当前无执行中用药医嘱";
        }
        List<String> medParts = new ArrayList<>();
        for (Map<String, Object> med : medications) {
            String itemName = firstNonBlank(textOf(med.get("itemName")), "未命名药品");
            String dosage = textOf(med.get("dosage"));
            String dosageUnit = textOf(med.get("dosageUnit"));
            List<String> details = new ArrayList<>();
            if (dosage != null) {
                String normalizedDosage = dosage.toLowerCase(java.util.Locale.ROOT);
                String normalizedUnit = dosageUnit == null ? "" : dosageUnit.toLowerCase(java.util.Locale.ROOT);
                if (dosageUnit != null && !normalizedUnit.isEmpty() && !normalizedDosage.contains(normalizedUnit)) {
                    details.add(dosage + " " + dosageUnit);
                } else {
                    details.add(dosage);
                }
            }
            String frequency = frequencyLabel(textOf(med.get("frequencyCode")));
            if (frequency != null) details.add(frequency);
            String route = routeLabel(textOf(med.get("routeCode")));
            if (route != null) details.add(route);
            medParts.add(details.isEmpty() ? itemName : itemName + "（" + String.join("，", details) + "）");
        }
        return "- 当前用药：" + String.join("、", medParts);
    }

    private static String diagnosticsLine(Map<String, Object> data) {
        Map<String, Object> diagnostics = mapOf(mapOf(data.get("clinicalOverview")).get("diagnostics"));
        List<Map<String, Object>> labs = listOfMaps(diagnostics.get("labs"));
        List<Map<String, Object>> exams = listOfMaps(diagnostics.get("exams"));
        if (labs.isEmpty() && exams.isEmpty()) {
            return "- 检验检查：暂无检验检查结果";
        }
        StringBuilder line = new StringBuilder("- 检验检查：");
        if (!labs.isEmpty()) {
            List<String> labParts = new ArrayList<>();
            for (Map<String, Object> lab : labs) {
                labParts.add(diagnosticEntryText(lab, "未命名检验"));
            }
            line.append("检验：").append(String.join("、", labParts));
        }
        if (!exams.isEmpty()) {
            List<String> examParts = new ArrayList<>();
            for (Map<String, Object> exam : exams) {
                examParts.add(diagnosticEntryText(exam, "未命名检查"));
            }
            if (!labs.isEmpty()) line.append("；");
            line.append("检查：").append(String.join("、", examParts));
        }
        String note = textOf(diagnostics.get("note"));
        if (note != null) {
            line.append("；").append(note);
        }
        return line.toString();
    }

    /** 危急值行：来源与状态一律中文标签，英文来源/状态码不进回答。 */
    private static String criticalValuesLine(List<Map<String, Object>> criticalValues) {
        if (criticalValues.isEmpty()) {
            return "- 危急值：暂无危急值记录";
        }
        List<String> alertParts = new ArrayList<>();
        for (Map<String, Object> alert : criticalValues) {
            String itemName = firstNonBlank(textOf(alert.get("itemName")), "未知危急项");
            String valueText = firstNonBlank(textOf(alert.get("valueText")), "未知结果");
            String refRange = textOf(alert.get("refRange"));
            StringBuilder part = new StringBuilder(itemName).append(' ').append(valueText).append("（");
            if (refRange != null) part.append("参考 ").append(refRange).append("；");
            part.append("来源：").append(sourceLabelText(textOf(alert.get("sourceType"))))
                    .append("；状态：").append(criticalStatusLabel(textOf(alert.get("status")))).append("）");
            alertParts.add(part.toString());
        }
        return "- 危急值：" + String.join("；", alertParts);
    }

    private static String diagnosticEntryText(Map<String, Object> entry, String fallbackName) {
        String itemName = firstNonBlank(textOf(entry.get("itemName")), fallbackName);
        String sourceLabel = sourceLabelText(textOf(entry.get("sourceLabel")));
        String verified = verifiedLabel(entry.get("verified"));
        return itemName + "（来源 " + sourceLabel + "，" + verified + "）";
    }

    private static String latestProgressText(Map<String, Object> overview) {
        Map<String, Object> latestRecord = mapOf(overview.get("latestRecord"));
        Map<String, Object> sections = mapOf(latestRecord.get("sections"));
        for (Map.Entry<String, Object> entry : sections.entrySet()) {
            String normalized = normalizeSectionKey(entry.getKey());
            if (normalized.contains("chiefcomplaint") || normalized.contains("presentillness")
                    || normalized.contains("主诉") || normalized.contains("病情变化")) {
                String text = textOf(entry.getValue());
                if (text != null) {
                    return text.length() > 220 ? text.substring(0, 220) + "…" : text;
                }
            }
        }
        List<Map<String, Object>> recent = listOfMaps(overview.get("recentRecords"));
        if (!recent.isEmpty()) {
            String summary = textOf(recent.get(0).get("summary"));
            if (summary != null) {
                return summary.length() > 220 ? summary.substring(0, 220) + "…" : summary;
            }
        }
        return null;
    }

    private static String normalizeSectionKey(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        return raw.trim().toLowerCase(java.util.Locale.ROOT)
                .replace("_", "").replace("-", "").replace(" ", "");
    }

    /**
     * 护理级别/分期文本：有最新评估时为「一级护理（分期：进展期，生效日期：…，评估人：…）」；
     * 无评估时回退住院记录当前级别并注明未评估分期，不虚构分期/生效日期/评估人。
     */
    private static String careLevelText(Map<String, Object> data) {
        Map<String, Object> careLevel = mapOf(data.get("careLevel"));
        String levelName = firstNonBlank(textOf(careLevel.get("careLevelName")), "未记录");
        boolean assessed = Boolean.TRUE.equals(careLevel.get("assessed"))
                || "true".equalsIgnoreCase(String.valueOf(careLevel.get("assessed")));
        if (!assessed) {
            return levelName + "（未评估分期，为住院记录当前护理级别）" + pendingCareLevelText(careLevel);
        }
        List<String> details = new ArrayList<>();
        String stageLabel = textOf(careLevel.get("stageLabel"));
        if (stageLabel == null) {
            stageLabel = careStageLabel(textOf(careLevel.get("stage")));
        }
        if (stageLabel != null) {
            details.add("分期：" + stageLabel);
        }
        String effectiveDate = textOf(careLevel.get("effectiveDate"));
        if (effectiveDate != null) {
            details.add("生效日期：" + effectiveDate);
        }
        // 评估人只展示姓名，内部编号不进回答
        String assessor = textOf(careLevel.get("assessorName"));
        if (assessor != null) {
            details.add("评估人：" + assessor);
        }
        return (details.isEmpty() ? levelName : levelName + "（" + String.join("，", details) + "）")
                + pendingCareLevelText(careLevel);
    }

    /** 待生效评估只标注、不当当前级别：如「；另有待生效评估：二级护理（生效日期：…，尚未变更当前护理级别）」。 */
    private static String pendingCareLevelText(Map<String, Object> careLevel) {
        Map<String, Object> pending = mapOf(careLevel.get("pendingEffective"));
        if (pending.isEmpty()) {
            return "";
        }
        String pendingName = firstNonBlank(textOf(pending.get("careLevelName")), "护理级别");
        String effectiveDate = textOf(pending.get("effectiveDate"));
        String stageLabel = textOf(pending.get("stageLabel"));
        List<String> details = new ArrayList<>();
        if (stageLabel != null) {
            details.add("分期：" + stageLabel);
        }
        if (effectiveDate != null) {
            details.add("生效日期：" + effectiveDate);
        }
        details.add("尚未变更当前护理级别");
        return "；另有待生效评估：" + pendingName + "（" + String.join("，", details) + "）";
    }

    /** 分期中文与前端 labels 一致：EARLY 初期 / PROGRESSIVE 进展期 / LATE 晚期。 */
    private static String careStageLabel(String stage) {
        if (stage == null) {
            return null;
        }
        return switch (stage.trim().toUpperCase(java.util.Locale.ROOT)) {
            case "EARLY" -> "初期";
            case "PROGRESSIVE" -> "进展期";
            case "LATE" -> "晚期";
            default -> null;
        };
    }

    private static String locationText(Map<String, Object> data) {
        String wardCode = textOf(data.get("wardCode"));
        String wardName = textOf(data.get("wardName"));
        String ward;
        if (wardCode == null && wardName == null) {
            ward = "未分配病区";
        } else if (wardCode != null && wardName != null) {
            ward = wardCode + " " + wardName;
        } else {
            ward = wardCode != null ? wardCode : wardName;
        }
        String roomNo = textOf(data.get("roomNo"));
        String room = roomNo == null ? "未分配房间" : roomNo + " 房";
        String bedCode = textOf(data.get("bedCode"));
        String bedStatus = textOf(data.get("bedStatus"));
        String bed;
        if (bedCode == null) {
            bed = "未分配床位";
        } else if (bedStatus == null) {
            bed = bedCode + " 床";
        } else {
            bed = bedCode + " 床（" + bedStatusLabel(bedStatus) + "）";
        }
        return ward + " / " + room + " / " + bed;
    }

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

    /** 病历摘要降级渲染：类型/状态中文标签，病历内部编号不进回答。 */
    private static String renderEmrSummary(Map<String, Object> data) {
        List<Map<String, Object>> items = listOfMaps(data.get("items"));
        StringBuilder reply = new StringBuilder("【病历摘要】\n");
        if (items.isEmpty()) {
            reply.append("- 暂无可展示的病历摘要。\n");
        } else {
            for (Map<String, Object> item : items) {
                String date = firstNonBlank(textOf(item.get("recordDate")), "日期未知");
                String summary = textOf(item.get("summary"));
                if (summary == null) {
                    summary = "";
                }
                if (summary.length() > 220) {
                    summary = summary.substring(0, 220) + "…";
                }
                reply.append("- ").append(date).append(" | ")
                        .append(recordTypeLabel(textOf(item.get("recordType"))))
                        .append(" | ").append(recordStatusLabel(textOf(item.get("status"))))
                        .append("：").append(summary).append('\n');
            }
        }
        reply.append("仅展示脱敏摘要，完整内容请到电子病历页查看。");
        return reply.toString();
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

    /** 有效医嘱降级渲染：医嘱类型/执行状态中文标签，医嘱内部编号不进回答。 */
    private static String renderActiveOrders(Map<String, Object> data) {
        List<Map<String, Object>> orders = listOfMaps(data.get("orders"));
        StringBuilder reply = new StringBuilder("【当前有效医嘱（仅执行中）】\n");
        if (orders.isEmpty()) {
            reply.append("- 当前没有执行中的有效医嘱。");
        } else {
            for (Map<String, Object> order : orders) {
                List<String> items = stringList(order.get("items"));
                Map<String, Object> plans = mapOf(order.get("executionPlans"));
                String total = firstNonBlank(textOf(plans.get("total")), "0");
                Map<String, Object> byStatus = mapOf(plans.get("byStatus"));
                reply.append("- ").append(orderTypeLabel(textOf(order.get("orderType"))))
                        .append("：项目：").append(items.isEmpty() ? "无" : String.join("、", items))
                        .append("；执行计划共 ").append(total).append(" 条");
                if (!byStatus.isEmpty()) {
                    List<String> statusParts = new ArrayList<>();
                    byStatus.forEach((status, count) ->
                            statusParts.add(executionStatusLabel(status) + " " + textOf(count) + " 条"));
                    reply.append("（").append(String.join("，", statusParts)).append("）");
                }
                reply.append('\n');
            }
        }
        return reply.toString().trim();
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
            // aspect 判定前剥离患者姓名/编号，避免姓名含“过敏”等词污染只问危急值的裁剪
            return new ToolResult(
                    composePatientAnswer(actor, messageWithoutPatientTokens(message, encounterId),
                            "patient_diagnostics", data,
                            scopes -> renderDiagnostics(data, scopes), null), null, null);
        } catch (RuntimeException ex) {
            return new ToolResult("无法读取该患者检验检查结果，请确认已选择当前有权限的患者。", null, null);
        }
    }

    /**
     * 检验检查降级渲染：只问危急值只答危急值、只问检验检查不带危急值；
     * 来源/状态一律中文标签，英文来源与状态码不进回答。
     */
    private static String renderDiagnostics(Map<String, Object> data, Set<String> scopes) {
        boolean onlyCritical = scopes != null && scopes.equals(Set.of("critical"));
        // 检验检查工具契约同时返回危急值：问检验检查带危急值，只问危急值才只答危急值
        List<Map<String, Object>> labs = listOfMaps(data.get("labs"));
        List<Map<String, Object>> exams = listOfMaps(data.get("exams"));
        StringBuilder reply = new StringBuilder(onlyCritical ? "【危急值】\n" : "【检验检查结果】\n");
        if (!onlyCritical) {
            if (labs.isEmpty() && exams.isEmpty()) {
                reply.append("- 暂无可展示的检验检查结果。\n");
            } else {
                for (Map<String, Object> lab : labs) {
                    reply.append("- 检验：").append(firstNonBlank(textOf(lab.get("itemName")), "未命名检验"))
                            .append("（来源：").append(sourceLabelText(textOf(lab.get("sourceLabel"))))
                            .append("；").append(verifiedLabel(lab.get("verified"))).append("）\n");
                }
                for (Map<String, Object> exam : exams) {
                    reply.append("- 检查：").append(firstNonBlank(textOf(exam.get("itemName")), "未命名检查"))
                            .append("（来源：").append(sourceLabelText(textOf(exam.get("sourceLabel"))))
                            .append("；").append(verifiedLabel(exam.get("verified"))).append("）\n");
                }
            }
            String note = textOf(data.get("note"));
            reply.append("风险提示：结果未标注为已核实，不能作为已确认检验结果。");
            if (note != null && !note.isBlank()) {
                reply.append("（").append(note).append("）");
            }
            reply.append('\n');
        }
        reply.append(criticalValuesLine(listOfMaps(data.get("criticalValues"))));
        return reply.toString().trim();
    }

    /**
     * 费用只读汇总：aspect（模型给出）或消息关键词裁剪回答，问哪方面只答哪方面；
     * 规则降级时 args 为空，未选患者则按消息中出现的姓名/患者编号/住院号在本人的患者列表内解析。
     * 病区权限由 ChargeService.account 内部校验，失败只给友好提示不抛异常。
     */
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

    private static String chargeCategoryLines(
            com.carelink.inpatient.application.discharge.DischargeModels.AccountSummary account) {
        if (account.categories() == null || account.categories().isEmpty()) {
            return "- 暂无分类明细";
        }
        StringBuilder sb = new StringBuilder();
        for (var category : account.categories()) {
            // 分类标签缺失或误传英文编码时按分类编码映射中文，英文码不进回答
            String label = chargeCategoryLabel(category.category(), category.categoryLabel());
            if (!sb.isEmpty()) sb.append('\n');
            sb.append("- ").append(label).append("：").append(money(category.amount()))
                    .append("（").append(category.count()).append(" 项）");
        }
        return sb.toString();
    }

    /**
     * 费用提问方面：模型 aspect 合法时优先；否则按消息关键词判定，
     * 同时问多个方面（如“自付和报销各多少”）返回 null 走概览，避免只答一半。
     */
    private static String chargeAspect(String aspect, String message) {
        if (aspect != null && Set.of("total", "self_pay", "reimbursable", "pending", "categories")
                .contains(aspect)) {
            return aspect;
        }
        if (message == null) return null;
        Map<String, List<String>> scopes = Map.of(
                "self_pay", List.of("自付", "自费", "自己付", "个人支付", "个人承担"),
                "reimbursable", List.of("报销", "能报", "统筹"),
                "pending", List.of("待确认", "待拆分", "未确认"),
                "categories", List.of("分类", "类别", "构成", "各项"),
                "total", List.of("总额", "总费用", "一共", "总共", "合计"));
        List<String> matched = new ArrayList<>();
        scopes.forEach((scope, keywords) -> {
            if (keywords.stream().anyMatch(message::contains)) matched.add(scope);
        });
        return matched.size() == 1 ? matched.get(0) : null;
    }

    /** 规则降级无 patientName 参数时，按消息中出现的姓名/患者编号/住院号在本人的患者列表内解析（最长命中优先）。 */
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

    /** aspect 判定前剥离患者姓名/编号/住院号，避免姓名本身含“过敏”等词污染提问方面判定。 */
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

    private static String money(java.math.BigDecimal amount) {
        java.math.BigDecimal value = amount == null ? java.math.BigDecimal.ZERO : amount;
        return "¥" + value.setScale(2, java.math.RoundingMode.HALF_UP).toPlainString();
    }

    /** 医保类型中文名；未知/缺失明确为未知，不默认自费（与前端 labels 一致）。 */
    private static String insuranceTypeLabel(String insuranceType) {
        if (insuranceType == null) return "未知";
        return switch (insuranceType.trim()) {
            case "EMPLOYEE_MI" -> "职工医保";
            case "RESIDENT_MI" -> "居民医保";
            case "SELF_PAY" -> "自费";
            case "COMMERCIAL" -> "商业保险";
            case "CROSS_PROVINCE" -> "异地医保";
            default -> "未知";
        };
    }

    // 针对性提问只喂相关字段：问床位不给过敏/用药/检验，问过敏不给床位/体征，避免模型复述整包工具数据
    private static final Map<String, List<String>> QUESTION_SCOPES = Map.ofEntries(
            Map.entry("location", List.of("床", "病区", "病房", "住哪", "位置", "房间")),
            Map.entry("allergy", List.of("过敏")),
            Map.entry("vitals", List.of("体温", "血压", "心率", "脉搏", "呼吸", "血氧", "生命体征", "体征")),
            Map.entry("diagnosis", List.of("诊断", "什么病", "病名")),
            Map.entry("staff", List.of("主管医生", "管床", "责任护士", "谁负责")),
            Map.entry("medications", List.of("用药", "吃什么药", "药物")),
            Map.entry("diagnostics", List.of("检验", "检查", "化验", "报告")),
            Map.entry("critical", List.of("危急值")),
            Map.entry("progress", List.of("病情变化", "病程", "最近怎么样", "恢复")),
            Map.entry("care_level", List.of("护理级别", "护理分期", "分期"))
    );

    private static Set<String> questionScopes(String message) {
        if (message == null) return Set.of();
        // 概览类提问要全量
        if (message.contains("概览") || message.contains("全部") || message.contains("基本信息")
                || message.contains("患者信息") || message.contains("情况怎么样") || message.contains("严重")) {
            return Set.of();
        }
        Set<String> scopes = new java.util.LinkedHashSet<>();
        QUESTION_SCOPES.forEach((scope, keywords) -> {
            if (keywords.stream().anyMatch(message::contains)) scopes.add(scope);
        });
        return scopes;
    }

    private static Map<String, Object> scopeToolData(Map<String, Object> data, Set<String> scopes) {
        if (scopes.isEmpty() || data == null) return data;
        Map<String, Object> scoped = new LinkedHashMap<>();
        Map<String, Object> overview = mapOf(data.get("clinicalOverview"));
        Map<String, Object> scopedOverview = new LinkedHashMap<>();
        for (String scope : scopes) {
            switch (scope) {
                case "location" -> copyKeys(data, scoped, "wardCode", "wardName", "roomNo", "bedCode", "bedStatus",
                        "departmentId", "inpatientNo", "status");
                case "allergy" -> copyKeys(data, scoped, "allergyStatus", "allergies", "allergyDegraded");
                case "diagnosis" -> copyKeys(data, scoped, "admissionDiagnosisName", "admissionDiagnosisCode");
                case "staff" -> copyKeys(data, scoped, "attendingDoctorName", "primaryNurseName",
                        "attendingDoctorId", "primaryNurseId");
                case "vitals" -> copyKeys(overview, scopedOverview, "vitalSigns");
                case "medications" -> copyKeys(overview, scopedOverview, "medications", "activeOrders");
                case "diagnostics" -> copyKeys(overview, scopedOverview, "diagnostics");
                case "critical" -> copyKeys(overview, scopedOverview, "criticalValues");
                case "progress" -> copyKeys(overview, scopedOverview, "latestRecord", "recentRecords");
                case "care_level" -> copyKeys(data, scoped, "careLevel");
                default -> { }
            }
        }
        if (!scopedOverview.isEmpty()) scoped.put("clinicalOverview", scopedOverview);
        // 工具本身已是单主题（病历/医嘱/检验）时 scoped 为空则保留原数据
        return scoped.isEmpty() ? data : scoped;
    }

    private static void copyKeys(Map<String, Object> from, Map<String, Object> to, String... keys) {
        for (String key : keys) {
            if (from.containsKey(key)) to.put(key, from.get(key));
        }
    }

    /**
     * 组织患者只读工具回答：有模型时只喂被问方面（aspect 裁剪）且净化后的数据
     * （内部编号剔除、英文状态码转中文标签），模型答若仍含内部编号/英文状态码则弃用；
     * 无模型/模型不可用时走规则降级渲染，同样按 aspect 裁剪、全中文，不整段转储工具结果。
     */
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

    /** 喂模型前净化：剔除内部编号字段，英文状态/类型码转中文标签，避免模型复述内部 ID/英文码。 */
    private static final Set<String> INTERNAL_ID_KEYS = Set.of(
            "encounterId", "departmentId", "wardId", "roomId", "bedId",
            "attendingDoctorId", "primaryNurseId", "careLevelId", "assessorId",
            "recordId", "orderId", "alertNo");

    private static Object sanitizeToolData(Object value) {
        return sanitizeValue(null, value);
    }

    private static Object sanitizeValue(String key, Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> copy = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                String entryKey = String.valueOf(entry.getKey());
                if (INTERNAL_ID_KEYS.contains(entryKey)) {
                    continue;
                }
                if ("byStatus".equals(entryKey) && entry.getValue() instanceof Map<?, ?> byStatus) {
                    Map<String, Object> labelled = new LinkedHashMap<>();
                    byStatus.forEach((status, count) ->
                            labelled.put(executionStatusLabel(String.valueOf(status)), count));
                    copy.put(entryKey, labelled);
                    continue;
                }
                copy.put(entryKey, sanitizeValue(entryKey, entry.getValue()));
            }
            return copy;
        }
        if (value instanceof List<?> list) {
            List<Object> copy = new ArrayList<>();
            for (Object item : list) {
                copy.add(sanitizeValue(key, item));
            }
            return copy;
        }
        if (value instanceof String text) {
            return sanitizeText(key, text);
        }
        return value;
    }

    private static String sanitizeText(String key, String text) {
        if (text == null || text.isBlank() || key == null) {
            return text;
        }
        String labelled = switch (key) {
            case "allergyStatus" -> allergyStatusLabel(text);
            case "bedStatus" -> bedStatusLabel(text);
            case "severity" -> severityLabel(text);
            case "stage" -> firstNonBlank(careStageLabel(text), "未知分期");
            case "sourceType", "sourceLabel", "source" -> sourceLabelText(text);
            case "orderType" -> orderTypeLabel(text);
            case "frequencyCode" -> firstNonBlank(frequencyLabel(text), "未知频次");
            case "routeCode" -> firstNonBlank(routeLabel(text), "未知途径");
            case "recordType" -> recordTypeLabel(text);
            case "gender" -> genderLabel(text);
            case "status" -> genericStatusLabel(text);
            default -> null;
        };
        if (labelled != null) {
            return labelled;
        }
        // 未知字段的纯英文状态码（全大写下划线）不喂模型，兜底中文
        return text.matches("[A-Z][A-Z0-9_]{2,}") ? "未知状态" : text;
    }

    private static String genericStatusLabel(String status) {
        if (status == null || status.isBlank()) {
            return "未知";
        }
        String raw = status.trim().toUpperCase(java.util.Locale.ROOT);
        return switch (raw) {
            case "IN_HOSPITAL", "PRE_ADMISSION", "PENDING_DISCHARGE", "DISCHARGED", "ADMITTED" ->
                    inpatientStatusText(raw);
            case "UNACKED", "ACKED", "ESCALATED" -> criticalStatusLabel(raw);
            case "DRAFT", "RESIDENT_DRAFT", "PENDING_SIGN", "SIGNED", "ARCHIVED",
                    "RETURNED", "RETURNED_QC", "VOID" -> recordStatusLabel(raw);
            case "CONFIRMED", "ACTIVE", "PENDING", "EXCLUDED" -> allergyItemStatusLabel(raw);
            default -> containsChinese(status) ? status.trim() : "未知状态";
        };
    }

    /** 模型答泄漏检查：含工具数据中的内部编号值或已知英文状态码时弃用模型答，走规则降级渲染。 */
    private static boolean leaksInternalCode(String composed, Map<String, Object> data) {
        if (composed.matches("(?s).*\\b(IN_HOSPITAL|PRE_ADMISSION|PENDING_DISCHARGE|HAS_ALLERGY|NONE_KNOWN|"
                + "UNACKED|ACKED|OCCUPIED|PROTOTYPE_SAMPLE|PENDING_SIGN|RETURNED_QC|EMR_PHYSICAL_EXAM)\\b.*")) {
            return true;
        }
        List<String> internalIds = new ArrayList<>();
        collectInternalIds(data, internalIds);
        return internalIds.stream().anyMatch(composed::contains);
    }

    private static void collectInternalIds(Object value, List<String> into) {
        if (value instanceof Map<?, ?> map) {
            map.forEach((key, item) -> {
                if (INTERNAL_ID_KEYS.contains(String.valueOf(key)) && item != null) {
                    String text = String.valueOf(item).trim();
                    if (text.length() >= 4) {
                        into.add(text);
                    }
                } else {
                    collectInternalIds(item, into);
                }
            });
        } else if (value instanceof List<?> list) {
            list.forEach(item -> collectInternalIds(item, into));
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

    private static String selectedEncounterId(ChatRequest request) {
        if (request == null || request.encounterId() == null || request.encounterId().isBlank()) {
            return null;
        }
        return request.encounterId().trim();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> mapOf(Object value) {
        return value instanceof Map<?, ?> raw ? (Map<String, Object>) raw : Map.of();
    }

    private static List<Map<String, Object>> listOfMaps(Object value) {
        List<Map<String, Object>> result = new ArrayList<>();
        if (value instanceof List<?> raw) {
            for (Object item : raw) {
                if (item instanceof Map<?, ?> map) {
                    result.add(mapOf(map));
                }
            }
        }
        return result;
    }

    private static List<String> stringList(Object value) {
        List<String> result = new ArrayList<>();
        if (value instanceof List<?> raw) {
            for (Object item : raw) {
                if (item != null) {
                    result.add(String.valueOf(item));
                }
            }
        }
        return result;
    }

    private static String textOf(Object value) {
        if (value == null) {
            return null;
        }
        String text = String.valueOf(value).trim();
        return text.isEmpty() || "null".equalsIgnoreCase(text) ? null : text;
    }

    private static String firstNonBlank(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value;
    }

    private static boolean containsChinese(String text) {
        return text != null && text.chars().anyMatch(ch -> ch >= 0x4E00 && ch <= 0x9FFF);
    }

    /** 英文编码转中文标签：已是中文原样返回，未知英文码兜底中文，英文码不进回答。 */
    private static String codeLabel(String raw, Map<String, String> labels, String fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        String label = labels.get(raw.trim().toUpperCase(java.util.Locale.ROOT));
        if (label != null) {
            return label;
        }
        return containsChinese(raw) ? raw.trim() : fallback;
    }

    private static String genderLabel(String gender) {
        if (gender == null || gender.isBlank()) {
            return "未知";
        }
        return switch (gender.trim().toUpperCase(java.util.Locale.ROOT)) {
            case "M", "MALE", "男" -> "男";
            case "F", "FEMALE", "女" -> "女";
            default -> containsChinese(gender) ? gender.trim() : "未知";
        };
    }

    private static String inpatientStatusText(String status) {
        return codeLabel(status, Map.of(
                "IN_HOSPITAL", "在院",
                "PRE_ADMISSION", "预住院",
                "PENDING_DISCHARGE", "待出院",
                "DISCHARGED", "已出院",
                "ADMITTED", "已入院",
                "CANCELLED", "已取消"), "未知");
    }

    private static String bedStatusLabel(String status) {
        return codeLabel(status, Map.of(
                "OCCUPIED", "已占用",
                "AVAILABLE", "空闲",
                "FREE", "空闲",
                "CLEANING", "清洁中",
                "MAINTENANCE", "维护中",
                "DISABLED", "停用",
                "RESERVED", "已预约",
                "LOCKED", "已锁定"), "未知状态");
    }

    private static String severityLabel(String severity) {
        return codeLabel(severity, Map.of(
                "SEVERE", "重度",
                "MODERATE", "中度",
                "MILD", "轻度",
                "CRITICAL", "危重",
                "SERIOUS", "较重",
                "STABLE", "平稳"), "未知");
    }

    private static String allergyStatusLabel(String status) {
        return codeLabel(status, Map.of(
                "NONE_KNOWN", "无已知过敏，已核实",
                "UNKNOWN", "过敏史未知，待核实",
                "HAS_ALLERGY", "有过敏史"), "过敏史未知，待核实");
    }

    private static String allergyItemStatusLabel(String status) {
        return codeLabel(status, Map.of(
                "CONFIRMED", "已确认",
                "ACTIVE", "已确认",
                "PENDING", "待核实",
                "UNCONFIRMED", "待确认",
                "EXCLUDED", "已排除"), "未知");
    }

    private static String criticalStatusLabel(String status) {
        return codeLabel(status, Map.of(
                "UNACKED", "未签收",
                "ACKED", "已签收",
                "PENDING", "待处理",
                "CLOSED", "已关闭",
                "ESCALATED", "已升级",
                "HANDLED", "已处理"), "未知状态");
    }

    private static String recordTypeLabel(String recordType) {
        return codeLabel(recordType, Map.ofEntries(
                Map.entry("ADMISSION", "入院记录"),
                Map.entry("FIRST_COURSE", "首次病程记录"),
                Map.entry("DAILY_COURSE", "日常病程记录"),
                Map.entry("WARD_ROUND", "查房记录"),
                Map.entry("RESCUE", "抢救记录"),
                Map.entry("DISCHARGE", "出院记录"),
                Map.entry("SUMMARY", "病历摘要"),
                Map.entry("OUTPATIENT", "门诊病历"),
                Map.entry("INPATIENT", "住院病历"),
                Map.entry("PROFILE", "患者档案"),
                Map.entry("OPERATION", "手术记录"),
                Map.entry("CONSULTATION", "会诊记录")), "未知类型");
    }

    private static String recordStatusLabel(String status) {
        return codeLabel(status, Map.ofEntries(
                Map.entry("DRAFT", "草稿"),
                Map.entry("RESIDENT_DRAFT", "住院医师草稿"),
                Map.entry("PENDING_SIGN", "待签名"),
                Map.entry("SIGNED", "已签名"),
                Map.entry("ARCHIVED", "已归档"),
                Map.entry("RETURNED", "已退回"),
                Map.entry("RETURNED_QC", "质控退回"),
                Map.entry("VOID", "已作废"),
                Map.entry("SUBMITTED", "已提交")), "未知状态");
    }

    private static String orderTypeLabel(String orderType) {
        return codeLabel(orderType, Map.of(
                "LONG", "长期医嘱",
                "TEMPORARY", "临时医嘱",
                "TEMP", "临时医嘱",
                "STAT", "即刻医嘱"), "未知类型医嘱");
    }

    private static String executionStatusLabel(String status) {
        return codeLabel(status, Map.ofEntries(
                Map.entry("PENDING", "待执行"),
                Map.entry("ASSIGNED", "待执行"),
                Map.entry("IN_PROGRESS", "执行中"),
                Map.entry("COMPLETED", "已完成"),
                Map.entry("EXECUTED", "已执行"),
                Map.entry("SKIPPED", "已跳过"),
                Map.entry("CANCELLED", "已取消"),
                Map.entry("DELAYED", "已延迟"),
                Map.entry("TASK_CREATED", "已生成任务"),
                Map.entry("PARTIAL", "部分完成"),
                Map.entry("PATIENT_REFUSED", "患者拒绝"),
                Map.entry("STOPPED", "已停止")), "未知状态");
    }

    /** 频次中文名（不带英文频次码）；未知英文码返回 null 由调用方省略。 */
    private static String frequencyLabel(String frequency) {
        if (frequency == null || frequency.isBlank()) {
            return null;
        }
        String label = Map.ofEntries(
                Map.entry("QD", "每日一次"),
                Map.entry("BID", "每日两次"),
                Map.entry("TID", "每日三次"),
                Map.entry("QID", "每日四次"),
                Map.entry("QOD", "隔日一次"),
                Map.entry("Q4H", "每4小时一次"),
                Map.entry("Q6H", "每6小时一次"),
                Map.entry("Q8H", "每8小时一次"),
                Map.entry("Q12H", "每12小时一次"),
                Map.entry("QN", "每晚一次"),
                Map.entry("ONCE", "仅一次"),
                Map.entry("DAILY", "每日一次"))
                .get(frequency.trim().toUpperCase(java.util.Locale.ROOT));
        if (label != null) {
            return label;
        }
        return containsChinese(frequency) ? frequency.trim() : null;
    }

    /** 给药途径中文名；未知英文码返回 null 由调用方省略。 */
    private static String routeLabel(String route) {
        if (route == null || route.isBlank()) {
            return null;
        }
        String label = Map.ofEntries(
                Map.entry("PO", "口服"),
                Map.entry("IV", "静脉给药"),
                Map.entry("IM", "肌肉注射"),
                Map.entry("SC", "皮下注射"),
                Map.entry("ID", "皮内注射"),
                Map.entry("INH", "吸入"),
                Map.entry("TOPICAL", "外用"))
                .get(route.trim().toUpperCase(java.util.Locale.ROOT));
        if (label != null) {
            return label;
        }
        return containsChinese(route) ? route.trim() : null;
    }

    private static String sourceLabelText(String source) {
        return codeLabel(source, Map.ofEntries(
                Map.entry("PROTOTYPE_SAMPLE", "演示样本"),
                Map.entry("LAB", "检验"),
                Map.entry("EXAM", "检查"),
                Map.entry("EMR", "病历"),
                Map.entry("EMR_PHYSICAL_EXAM", "病历体格检查"),
                Map.entry("MANUAL", "手工录入"),
                Map.entry("IMPORTED", "导入"),
                Map.entry("EXTERNAL", "外部系统"),
                Map.entry("LOCAL", "本院系统"),
                Map.entry("LIS", "检验系统"),
                Map.entry("PACS", "影像系统")), "未知来源");
    }

    /** 费用分类中文名：后端中文标签优先，缺失/英文时按分类编码映射，未知兜底其他费用。 */
    private static String chargeCategoryLabel(String category, String categoryLabel) {
        if (categoryLabel != null && containsChinese(categoryLabel)) {
            return categoryLabel.trim();
        }
        String code = category != null && !category.isBlank() ? category : categoryLabel;
        return codeLabel(code, Map.ofEntries(
                Map.entry("BED", "床位费"),
                Map.entry("BED_DAILY", "床位费"),
                Map.entry("NURSING", "护理费"),
                Map.entry("NURSING_DAILY", "护理费"),
                Map.entry("DRUG", "药品费"),
                Map.entry("EXAM", "检查费"),
                Map.entry("LAB", "检验费"),
                Map.entry("ORDER_ITEM", "医嘱项目费"),
                Map.entry("TREATMENT", "治疗费"),
                Map.entry("CONSULT", "会诊费"),
                Map.entry("CONSULTATION", "诊查费"),
                Map.entry("SURGERY", "手术费"),
                Map.entry("ANESTHESIA", "麻醉费"),
                Map.entry("MATERIAL", "材料费"),
                Map.entry("BLOOD", "输血费"),
                Map.entry("OXYGEN", "吸氧费"),
                Map.entry("REHAB", "康复费"),
                Map.entry("REHABILITATION", "康复费"),
                Map.entry("TCM", "中药费"),
                Map.entry("OTHER", "其他费用")), "其他费用");
    }

    private static String verifiedLabel(Object verified) {
        boolean checked = verified instanceof Boolean b ? b : Boolean.parseBoolean(String.valueOf(verified));
        return checked ? "已核实" : "未核实";
    }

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

    private static boolean containsAny(String text, String... keywords) {
        for (String keyword : keywords) {
            if (text.contains(keyword)) return true;
        }
        return false;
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
    private String modelReplyStreaming(AuthenticatedActor actor, Session session, String message,
                                       java.util.function.Consumer<StreamEvent> listener) {
        try {
            ObjectNode input = buildContext(actor, session, message, null);
            String prompt = "你是严谨的中文临床 AI 助手。基于以下上下文 JSON 回答 message 的问题，"
                    + "只依据其中事实，不得编造；全中文，不用 Markdown 加粗；直接输出回答正文，不要 JSON。"
                    + "\n上下文：" + input.toString();
            StringBuilder full = new StringBuilder();
            aiPort.chatStream(new AiPort.AiChatRequest(TraceContext.currentTraceId(),
                            AiPort.InpatientAiScene.EMR_CHAT,
                            List.of(new AiPort.AiMessage("user", prompt)), "1"))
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
            String text = full.toString().trim();
            if (!text.isBlank() && !text.contains("STUB")) {
                return text;
            }
        } catch (RuntimeException ex) {
            System.err.println("assistant stream reply failed: " + ex);
        }
        return modelReply(actor, session, message);
    }

    private String modelReply(AuthenticatedActor actor, Session session, String message) {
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
    private static String structuredModelText(JsonNode output) {
        if (output == null || output.isNull()) {
            return "";
        }
        for (String field : List.of("reply", "message", "content", "text", "explanation")) {
            String value = output.path(field).asText("");
            if (!value.isBlank()) {
                return value;
            }
        }
        return "";
    }
}
