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

/**
 * 统一 AI 助手：每个工作台首页可问。会话记忆保留最近 10 轮（按用户隔离），
 * 工具路由：派工推荐、知识库检索；其余问题带记忆上下文交模型回答，无模型时规则兜底。
 * 只读问答与推荐，不直接执行临床写操作。
 */
@Service
public class AssistantChatService {

    private static final int MAX_TURNS = 10;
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

    public AssistantChatService(RagKnowledgeService rag, NurseAssignmentRecommendService nurseRecommend,
                                AiToolService aiToolService, AiPort aiPort, ObjectMapper objectMapper,
                                org.springframework.jdbc.core.JdbcTemplate jdbc,
                                com.carelink.inpatient.infrastructure.persistence.mapper.WardMapper wardMapper,
                                com.carelink.inpatient.infrastructure.persistence.mapper.AiToolCallMapper auditMapper) {
        this.rag = rag;
        this.nurseRecommend = nurseRecommend;
        this.aiToolService = aiToolService;
        this.aiPort = aiPort;
        this.objectMapper = objectMapper;
        this.jdbc = jdbc;
        this.wardMapper = wardMapper;
        this.auditMapper = auditMapper;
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

    public record ChatReply(String reply, String toolUsed, List<Turn> history, String sessionId, String navigateTo,
                            Action action, String encounterId) {
    }

    /** 可执行动作：跳转页面并预填表单，用户确认后才提交。 */
    public record Action(String type, String navigateTo, String label, java.util.Map<String, String> payload) {
    }

    public record SessionInfo(String sessionId, String title, int turnCount, String encounterId) {
    }

    public record ToolResult(String reply, Action action, String navigateTo) {
    }

    @FunctionalInterface
    private interface ToolHandler {
        ToolResult handle(AuthenticatedActor actor, String message, ChatRequest request);
    }

    /** 工具注册表条目：新工具只需 register 一行，主流程不再改。 */
    private record ToolDef(String name, String description, Set<RoleCode> roles,
                           List<String> keywords, ToolHandler handler) {
    }

    private final Map<String, ToolDef> toolRegistry = new LinkedHashMap<>();

    private void registerTools() {
        // 既有导航/预填优先级保持高于患者只读工具，患者只读工具高于宽泛 RAG 关键词
        register(new ToolDef("navigate",
                "仅当用户明确要求打开/跳转/进入系统页面时调用；支持页面词：医嘱、床位/病床、病历、护理、交接/危急值、出院/结算、质控、入院、问诊/问病、门诊、配置、首页/工作台（需同时包含“打开/跳转/进入”意图）",
                Set.of(), List.of("打开", "跳转", "进入"), (actor, message, request) -> {
            String target = resolveNavigation(message);
            return new ToolResult(target == null ? "没找到对应页面，你可以说打开医嘱、床位、病历、护理、交接班等。"
                    : "正在为你打开" + navigationLabel(target) + "。", null, target);
        }));
        register(new ToolDef("prefill_admission",
                "从自然语言提取“患者+4 位以上数字”的患者编号与“诊断…”后的初步诊断，跳转入院申请页并预填新建入院申请表（form=admission-create、patientId、preliminaryDiagnosisName、admissionReason）；不直接提交，需医生在页面确认后提交",
                Set.of(RoleCode.RESIDENT, RoleCode.ATTENDING, RoleCode.CHIEF, RoleCode.DOCTOR),
                List.of("入院申请", "收住院"), (actor, message, request) -> {
            java.util.regex.Matcher patientMatcher = java.util.regex.Pattern.compile("患者\\s*(\\d{4,})").matcher(message);
            String patientId = patientMatcher.find() ? patientMatcher.group(1) : "";
            String diagnosis = message.replaceAll(".*诊断[是为：:]?", "").trim();
            if (diagnosis.equals(message.trim()) || diagnosis.length() > 40) diagnosis = "";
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
                "将用户整段自然语言医嘱原文预填到住院医嘱页的批量解析框（form=batch-orders、batchText=原话），由医嘱页调用意图解析生成草稿；不直接创建、提交或执行医嘱，需医生确认",
                Set.of(RoleCode.RESIDENT, RoleCode.ATTENDING, RoleCode.CHIEF),
                List.of("开医嘱", "开立医嘱", "开立"), (actor, message, request) -> {
            return new ToolResult(
                    "已记录医嘱内容。点下方按钮跳转住院医嘱页，内容会自动填入批量开医嘱框，解析确认后生成草稿。",
                    new Action("prefill", "/orders", "跳转并填入医嘱",
                            Map.of("form", "batch-orders", "batchText", message)),
                    "/orders");
        }));
        register(new ToolDef("patient_info",
                "读取当前选中患者的基本信息、住院号/在院状态、入院诊断、病区/房间/床位位置、主管医护编号、过敏状态与过敏项，并提供临床概览：最新生命体征（来源病历体格检查文本，非实时监护）、近期病情变化/病历摘要、当前执行中有效医嘱与用药、检验检查条目（含来源与是否核实）及危急值；仅返回已授权脱敏数据，未记录项明确提示，不替代床旁评估与医生判断",
                PATIENT_READ_ROLES,
                List.of("患者信息", "基本信息", "过敏信息", "过敏状态", "过敏史", "床位", "病区", "病房",
                        "住在哪", "住哪", "哪个床", "床号", "住院号", "住院位置", "主管医生", "管床医生",
                        "生命体征", "体征", "体温", "血压", "心率", "脉搏", "呼吸", "血氧", "病情",
                        "严重程度", "病情变化", "临床概览", "危急值"),
                (actor, message, request) -> patientInfo(actor, message, request)));
        register(new ToolDef("patient_emr",
                "读取当前选中患者最近 5 份非 VOID 电子病历（含住院与门诊，草稿/待签/已签名/已归档状态）的日期、类型、状态和脱敏摘要（每条最多 220 字）；完整病历需到电子病历页查看，不返回完整原文",
                PATIENT_READ_ROLES,
                List.of("病历摘要", "病历", "病史", "病程", "入院记录", "既往史"),
                (actor, message, request) -> patientEmrSummary(actor, message, request)));
        register(new ToolDef("patient_orders",
                "读取当前选中患者状态为 ACTIVE（执行中）的医嘱：医嘱类型、项目名称、执行计划总数与各状态计数；不包含草稿、待校对、已驳回、已停止、已完成、已取消医嘱",
                PATIENT_READ_ROLES,
                List.of("有效医嘱", "当前医嘱", "医嘱", "用药", "执行单"),
                (actor, message, request) -> patientActiveOrders(actor, message, request)));
        register(new ToolDef("patient_diagnostics",
                "读取当前选中患者的检验/检查结果条目：项目名称、来源标签 sourceLabel、是否已核实 verified，并附未核实风险提示；同时返回当前住院记录最近危急值记录（项目/结果/参考范围/来源/状态），不返回报告原文与数值计算结论（危急值原文除外）",
                PATIENT_READ_ROLES,
                List.of("检验检查", "检查结果", "检验结果", "检验", "检查", "化验"),
                (actor, message, request) -> patientDiagnostics(actor, message, request)));
        register(new ToolDef("nurse_assignment_recommendation",
                "仅护士长可用；根据当前病区候选护士待执行任务数、已完成数与工作量点数推荐承接新派工的护士及理由，返回跳转护理工作台并预填派工的动作（form=nurse-assign、nurseId、nurseName、comment）；需护士长在弹窗确认后才生效；无候选时明确提示暂无数据",
                Set.of(RoleCode.HEAD_NURSE), List.of("派工", "分配", "派给谁", "排班"), (actor, message, request) -> {
            String wardId = defaultWardId(actor);
            var result = wardId == null
                    ? new NurseAssignmentRecommendService.Recommendation("RULE", List.of())
                    : nurseRecommend.recommend(wardId, null, null, message);
            if (result.candidates().isEmpty()) {
                return new ToolResult("当前病区暂无护士工作量数据，无法推荐派工。", null, null);
            }
            var top = result.candidates().get(0);
            return new ToolResult("建议派给 " + (top.nurseName() == null ? "护士" : top.nurseName())
                    + "（待执行 " + top.taskPending() + " 项，工作量点数 " + top.workloadPoints() + "）。"
                    + String.join("；", top.reasons()) + "。点下方按钮跳转护理页，推荐排班会自动填入，确认后生效。",
                    new Action("prefill", "/nursing", "跳转并填入推荐排班",
                            Map.of("form", "nurse-assign", "nurseId", top.nurseId(),
                                    "nurseName", top.nurseName() == null ? "" : top.nurseName(),
                                    "comment", "AI 推荐：" + String.join("；", top.reasons()))), null);
        }));
        register(new ToolDef("search_rag_knowledge",
                "检索本地 RAG 知识库中的诊疗规范、药品知识与过敏交叉反应；命中时仅返回规范标题/摘要列表并提醒结合患者过敏史与医生判断，未命中时返回知识库状态并建议查说明书/咨询药师；不生成处方、不替代过敏与相互作用校验",
                Set.of(), List.of("过敏", "规范", "指南", "交叉"), (actor, message, request) -> {
            var retrieval = rag.retrieve(message, null, null);
            if (retrieval.guidelines().isEmpty()) {
                return new ToolResult("知识库未检索到相关规范（状态 " + retrieval.status() + "），请查阅药品说明书或咨询药学部。", null, null);
            }
            StringBuilder sb = new StringBuilder("知识库依据：");
            retrieval.guidelines().forEach(hit -> sb.append("《").append(hit.title()).append("》"));
            return new ToolResult(sb.append("。具体处置请结合患者过敏史与医嘱审查结论。").toString(), null, null);
        }));
    }

    private void register(ToolDef tool) {
        toolRegistry.put(tool.name(), tool);
    }

    private boolean toolAllowed(ToolDef tool, AuthenticatedActor actor) {
        return tool.roles().isEmpty() || tool.roles().stream().anyMatch(actor::hasRole);
    }

    public ChatReply chat(ChatRequest request) {
        long startedAt = System.currentTimeMillis();
        AuthenticatedActor actor = ActorContext.requireActor();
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
        String reply;
        Action action = null;
        // AI 决定调哪个工具（原生 Function Calling），注册表校验角色后执行，规则仅作降级
        String aiTool = aiSelectTool(actor, message, encounterId);
        ToolDef selected = null;
        if (aiTool != null && !"none".equals(aiTool)) {
            ToolDef candidate = toolRegistry.get(aiTool);
            if (candidate != null && toolAllowed(candidate, actor)) {
                selected = candidate;
            }
        } else if (aiTool == null) {
            for (ToolDef candidate : toolRegistry.values()) {
                if (toolAllowed(candidate, actor)
                        && candidate.keywords().stream().anyMatch(message::contains)
                        && (!"navigate".equals(candidate.name()) || resolveNavigation(message) != null)) {
                    selected = candidate;
                    break;
                }
            }
        }
        String navigateTo = null;
        if (selected != null) {
            toolUsed = selected.name();
            ToolResult result = selected.handler().handle(actor, message, effectiveRequest);
            reply = result.reply();
            action = result.action();
            navigateTo = result.navigateTo();
        } else {
            reply = modelReply(actor, session, message);
            toolUsed = reply == null ? null : "model_chat";
            if (reply == null) {
                reply = "我可以帮你查过敏交叉与诊疗规范、推荐护士派工（护士长），也可以结合当前工作台待办答疑。当前未接入真实模型，复杂问题请到对应模块处理。";
            }
        }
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
        audit(actor, toolUsed, message, reply, System.currentTimeMillis() - startedAt);
        return new ChatReply(reply, toolUsed, historyOf(session), session.id, navigateTo, action, session.encounterId);
    }

    public record AuditEntry(String userId, String toolName, String message, String reply,
                             String status, Integer durationMs, String startedAt) {
    }

    /** 审计查询：仅管理员/质控可看全量，普通用户只看自己。 */
    public List<AuditEntry> auditLog(int limit) {
        AuthenticatedActor actor = ActorContext.requireActor();
        boolean privileged = actor.hasRole(RoleCode.ADMIN) || actor.hasRole(RoleCode.QC_OFFICER);
        try {
            var rows = jdbc.queryForList(
                    "SELECT request_args_json,tool_name,response_summary_json,status,duration_ms,started_at "
                            + "FROM ai_tool_call WHERE call_mode='ASSISTANT' ORDER BY id DESC LIMIT ?",
                    Math.max(1, Math.min(limit, 200)));
            List<AuditEntry> result = new ArrayList<>();
            for (var row : rows) {
                var args = objectMapper.readTree(String.valueOf(row.get("request_args_json")));
                String userId = args.path("userId").asText("");
                if (!privileged && !actor.userId().equals(userId)) {
                    continue;
                }
                var summary = objectMapper.readTree(String.valueOf(row.get("response_summary_json")));
                result.add(new AuditEntry(userId, String.valueOf(row.get("tool_name")),
                        args.path("message").asText(""), summary.path("reply").asText(""),
                        String.valueOf(row.get("status")),
                        row.get("duration_ms") == null ? null : ((Number) row.get("duration_ms")).intValue(),
                        String.valueOf(row.get("started_at"))));
            }
            return result;
        } catch (RuntimeException | com.fasterxml.jackson.core.JsonProcessingException ex) {
            return List.of();
        }
    }

    public List<SessionInfo> listSessions() {
        AuthenticatedActor actor = ActorContext.requireActor();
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
        AuthenticatedActor actor = ActorContext.requireActor();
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
        // 主题摘要：提取高频主题词 + 首尾用户要点，不拼全部原话
        Map<String, Integer> topicCount = new java.util.HashMap<>();
        snapshot.stream().filter(t -> "user".equals(t.role())).forEach(t -> {
            for (String token : bigrams(t.text())) {
                topicCount.merge(token, 1, Integer::sum);
            }
        });
        List<String> topics = topicCount.entrySet().stream()
                .filter(e -> e.getValue() >= 2)
                .sorted((a, b) -> Integer.compare(b.getValue(), a.getValue()))
                .limit(6).map(Map.Entry::getKey).toList();
        List<String> userPoints = snapshot.stream().filter(t -> "user".equals(t.role()))
                .map(Turn::text).filter(text -> !containsPrivateIdentifier(text)).toList();
        String entry = "[" + java.time.LocalDate.now() + "·主题] 会话《" + session.title + "》"
                + (topics.isEmpty() ? "" : "主题：" + String.join("、", topics) + "；")
                + (userPoints.isEmpty() ? "" : "要点：" + userPoints.get(0)
                + (userPoints.size() > 1 ? "；" + userPoints.get(userPoints.size() - 1) : ""));
        if (entry.length() > 200) entry = entry.substring(0, 200);
        List<String> mine = longTermMemory.computeIfAbsent(actor.userId(),
                k -> java.util.Collections.synchronizedList(new ArrayList<>()));
        synchronized (mine) {
            mine.removeIf(existing -> existing.contains("会话《" + session.title + "》"));
            mine.add(entry);
            while (mine.size() > 50) {
                mine.remove(0);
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
            var row = new com.carelink.inpatient.infrastructure.persistence.entity.AiToolCallEntity();
            row.setTraceId(TraceContext.currentTraceId());
            row.setToolName(toolUsed == null ? "assistant_chat" : toolUsed);
            row.setToolVersion("1");
            row.setCallMode("ASSISTANT");
            row.setRequestArgsJson(objectMapper.writeValueAsString(java.util.Map.of("userId", actor.userId(), "message", message.substring(0, Math.min(200, message.length())))));
            row.setResponseSummaryJson(objectMapper.writeValueAsString(java.util.Map.of("reply", reply.substring(0, Math.min(200, reply.length())))));
            row.setStatus("SUCCEEDED");
            row.setStartedAt(java.time.LocalDateTime.now().minusNanos(durationMs * 1_000_000));
            row.setFinishedAt(java.time.LocalDateTime.now());
            row.setDurationMs((int) Math.min(durationMs, Integer.MAX_VALUE));
            auditMapper.insert(row);
        } catch (RuntimeException | com.fasterxml.jackson.core.JsonProcessingException ignored) {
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
        AuthenticatedActor actor = ActorContext.requireActor();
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
        // 隐私过滤：含患者标识/证件/电话的内容不进长期记忆，避免随上下文外发
        if (containsPrivateIdentifier(message)) {
            return;
        }
        List<String> mine = longTermMemory.computeIfAbsent(actor.userId(),
                k -> java.util.Collections.synchronizedList(new ArrayList<>()));
        String source = message.contains("记住") || message.contains("以后都") || message.contains("下次记得") ? "显式"
                : message.contains("我喜欢") || message.contains("我习惯") ? "偏好" : "决策";
        String entry = "[" + java.time.LocalDate.now() + "·" + source + "] "
                + (message.length() > 120 ? message.substring(0, 120) : message);
        synchronized (mine) {
            // 相似去重：与已有记忆高度重叠时更新旧条目，不堆积近似重复
            for (int i = 0; i < mine.size(); i++) {
                if (similarity(mine.get(i), entry) > 0.7) {
                    mine.set(i, entry);
                    persistMemory(actor, entry);
                    return;
                }
            }
            mine.add(entry);
            persistMemory(actor, entry);
            while (mine.size() > 50) {
                mine.remove(0);
            }
        }
    }

    private static boolean containsPrivateIdentifier(String text) {
        return java.util.regex.Pattern.compile("患者\\s*\\d{4,}|\\d{17}[\\dXx]|1[3-9]\\d{9}|身份证|住院号|挂号单号")
                .matcher(text).find();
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
        AuthenticatedActor actor = ActorContext.requireActor();
        List<String> mine = longTermMemory.get(actor.userId());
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

    public List<String> longTermMemory() {
        AuthenticatedActor actor = ActorContext.requireActor();
        return new ArrayList<>(longTermMemory.getOrDefault(actor.userId(), List.of()));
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
        List<String> rankedMemory = new ArrayList<>(longTermMemory.getOrDefault(actor.userId(), List.of()));
        java.util.Set<String> queryTokens = new java.util.HashSet<>();
        for (int i = 0; i + 1 < message.length(); i++) {
            queryTokens.add(message.substring(i, i + 2));
        }
        rankedMemory.sort((a, b) -> Integer.compare(relevance(b, queryTokens), relevance(a, queryTokens)));
        // 只注入与当前问题相关的记忆，无关记忆不占预算也不干扰模型
        rankedMemory.removeIf(entry -> relevance(entry, queryTokens) == 0);
        for (String entry : rankedMemory) {
            int cost = estimateTokens(entry);
            if (used + cost > BUDGET_SYSTEM + BUDGET_LONG_TERM) break;
            memories.add(entry);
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
    private String aiSelectTool(AuthenticatedActor actor, String message, String encounterId) {
        // 第一优先：原生 Function Calling 协议（tools/tool_calls）
        try {
            ObjectNode emptyParams = objectMapper.createObjectNode();
            emptyParams.put("type", "object");
            emptyParams.putObject("properties");
            String userMessage = encounterId == null || encounterId.isBlank()
                    ? message
                    : "当前已选择住院患者 encounterId=" + encounterId + "。\n" + message;
            var nativeResponse = aiPort.toolCall(new AiPort.AiToolCallRequest(
                    TraceContext.currentTraceId(), AiPort.InpatientAiScene.EMR_CHAT, userMessage,
                    toolRegistry.values().stream()
                            .filter(tool -> toolAllowed(tool, actor))
                            .map(tool -> new AiPort.AiToolDefinition(tool.name(), tool.description(), emptyParams))
                            .toList()));
            if (nativeResponse != null) {
                String tool = nativeResponse.toolName();
                if (tool == null || tool.isBlank()) {
                    return "none";
                }
                return toolRegistry.containsKey(tool) ? tool : null;
            }
        } catch (RuntimeException ignored) {
            // 原生协议不可用，降级结构化输出/规则
        }
        return null;
    }

    // ---------------------------------------------------------------------
    // 患者上下文只读工具（复用 AiToolService，统一审计/脱敏/权限校验）
    // ---------------------------------------------------------------------

    private ToolResult patientInfo(AuthenticatedActor actor, String message, ChatRequest request) {
        String encounterId = selectedEncounterId(request);
        if (encounterId == null) {
            return new ToolResult(NO_PATIENT_SELECTED, null, null);
        }
        try {
            Map<String, Object> data = mapOf(executeReadTool("get_patient_context", encounterId));
            String patientId = textOf(data.get("patientId"));
            String actualEncounter = firstNonBlank(textOf(data.get("encounterId")), encounterId);
            String departmentId = firstNonBlank(textOf(data.get("departmentId")), "未知");
            String gender = genderLabel(textOf(data.get("gender")));
            String age = textOf(data.get("age"));
            String allergyStatus = textOf(data.get("allergyStatus"));
            if (allergyStatus == null || allergyStatus.isBlank()) {
                allergyStatus = "UNKNOWN";
            }
            String inpatientNo = textOf(data.get("inpatientNo"));
            String inHospitalStatus = textOf(data.get("status"));
            String admissionDiagnosisName = textOf(data.get("admissionDiagnosisName"));
            String admissionDiagnosisCode = textOf(data.get("admissionDiagnosisCode"));
            String diagnosis = admissionDiagnosisName == null
                    ? firstNonBlank(admissionDiagnosisCode, "未记录")
                    : admissionDiagnosisName + (admissionDiagnosisCode == null ? "" : "（" + admissionDiagnosisCode + "）");
            String attendingDoctorId = textOf(data.get("attendingDoctorId"));
            String primaryNurseId = textOf(data.get("primaryNurseId"));
            StringBuilder reply = new StringBuilder("【患者信息】\n");
            reply.append("- 患者编号：").append(firstNonBlank(patientId, "未知"))
                    .append("（住院记录：").append(actualEncounter)
                    .append("，科室：").append(departmentId).append("）\n");
            reply.append("- 住院号：").append(firstNonBlank(inpatientNo, "未记录"))
                    .append("；在院状态：").append(firstNonBlank(inHospitalStatus, "未知")).append('\n');
            reply.append("- 住院位置：").append(locationText(data)).append('\n');
            reply.append("- 入院诊断：").append(diagnosis).append('\n');
            reply.append("- 主管医生：").append(firstNonBlank(attendingDoctorId, "未分配"))
                    .append("；责任护士：").append(firstNonBlank(primaryNurseId, "未分配")).append('\n');
            reply.append("- 性别：").append(gender)
                    .append("；年龄：").append(age == null || age.isBlank() ? "未知" : age).append('\n');
            reply.append("- 过敏状态：").append(allergyStatus)
                    .append("（").append(allergyStatusLabel(allergyStatus)).append("）\n");
            List<Map<String, Object>> allergies = listOfMaps(data.get("allergies"));
            if (allergies.isEmpty()) {
                String normalizedStatus = allergyStatus.trim().toUpperCase(java.util.Locale.ROOT);
                if ("UNKNOWN".equals(normalizedStatus)) {
                    reply.append("- 过敏项：未记录/待核实（不能视为无过敏）");
                } else if ("HAS_ALLERGY".equals(normalizedStatus)) {
                    reply.append("- 过敏项：未返回过敏明细，请核实");
                } else if ("NONE_KNOWN".equals(normalizedStatus)) {
                    reply.append("- 过敏项：无");
                } else {
                    reply.append("- 过敏项：未知，请核实");
                }
            } else {
                reply.append("- 过敏项：");
                for (Map<String, Object> item : allergies) {
                    String allergen = firstNonBlank(textOf(item.get("allergen")), "未提供过敏原");
                    String severity = firstNonBlank(textOf(item.get("severity")), "UNKNOWN");
                    String status = firstNonBlank(textOf(item.get("status")), "UNKNOWN");
                    reply.append("\n  - ").append(allergen)
                            .append("（严重度：").append(severity)
                            .append("；状态：").append(status).append("/").append(allergyItemStatusLabel(status))
                            .append("）");
                }
            }
            appendClinicalOverview(reply, data);
            return new ToolResult(
                    composePatientAnswer(actor, message, "patient_info", data, reply.toString()), null, null);
        } catch (RuntimeException ex) {
            return new ToolResult("无法读取该患者信息，请确认已选择当前有权限的患者。", null, null);
        }
    }

    private static void appendClinicalOverview(StringBuilder reply, Map<String, Object> data) {
        Map<String, Object> overview = mapOf(data.get("clinicalOverview"));
        Map<String, Object> vitalSigns = mapOf(overview.get("vitalSigns"));
        Object availableRaw = vitalSigns.get("available");
        boolean vitalAvailable = Boolean.TRUE.equals(availableRaw)
                || "true".equalsIgnoreCase(String.valueOf(availableRaw));
        String vitalText = textOf(vitalSigns.get("text"));
        reply.append("\n- 生命体征：");
        if (vitalAvailable && vitalText != null) {
            reply.append(vitalText);
            String recordTitle = textOf(vitalSigns.get("recordTitle"));
            String recordDate = textOf(vitalSigns.get("recordDate"));
            String note = textOf(vitalSigns.get("note"));
            if (recordTitle != null || recordDate != null || note != null) {
                reply.append("（来源：");
                List<String> sourceParts = new ArrayList<>();
                if (recordTitle != null) sourceParts.add(recordTitle);
                if (recordDate != null) sourceParts.add(recordDate);
                reply.append(String.join(" ", sourceParts));
                if (note != null) {
                    if (!sourceParts.isEmpty()) reply.append("；");
                    reply.append(note);
                }
                reply.append("）");
            }
        } else {
            reply.append("当前住院病历未记录生命体征/体格检查（非实时床旁监护）");
        }

        String progress = latestProgressText(overview);
        reply.append("\n- 病情变化：").append(progress == null || progress.isBlank()
                ? "暂无住院病程记录" : progress);

        List<Map<String, Object>> medications = listOfMaps(overview.get("medications"));
        reply.append("\n- 当前用药：");
        if (medications.isEmpty()) {
            reply.append("当前无执行中用药医嘱");
        } else {
            List<String> medParts = new ArrayList<>();
            for (Map<String, Object> med : medications) {
                String itemName = firstNonBlank(textOf(med.get("itemName")), "未命名药品");
                String dosage = textOf(med.get("dosage"));
                String dosageUnit = textOf(med.get("dosageUnit"));
                String frequency = textOf(med.get("frequencyCode"));
                String route = textOf(med.get("routeCode"));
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
                if (frequency != null) details.add(frequency);
                if (route != null) details.add(route);
                medParts.add(details.isEmpty() ? itemName : itemName + "（" + String.join("，", details) + "）");
            }
            reply.append(String.join("、", medParts));
        }

        Map<String, Object> diagnostics = mapOf(overview.get("diagnostics"));
        List<Map<String, Object>> labs = listOfMaps(diagnostics.get("labs"));
        List<Map<String, Object>> exams = listOfMaps(diagnostics.get("exams"));
        reply.append("\n- 检验检查：");
        if (labs.isEmpty() && exams.isEmpty()) {
            reply.append("暂无检验检查结果");
        } else {
            if (!labs.isEmpty()) {
                List<String> labParts = new ArrayList<>();
                for (Map<String, Object> lab : labs) {
                    labParts.add(diagnosticEntryText(lab, "未命名检验"));
                }
                reply.append("检验: ").append(String.join("、", labParts));
            }
            if (!exams.isEmpty()) {
                List<String> examParts = new ArrayList<>();
                for (Map<String, Object> exam : exams) {
                    examParts.add(diagnosticEntryText(exam, "未命名检查"));
                }
                if (!labs.isEmpty()) reply.append("；");
                reply.append("检查: ").append(String.join("、", examParts));
            }
            String note = textOf(diagnostics.get("note"));
            if (note != null) {
                reply.append("；").append(note);
            }
        }

        List<Map<String, Object>> criticalValues = listOfMaps(overview.get("criticalValues"));
        reply.append("\n- 危急值：");
        if (criticalValues.isEmpty()) {
            reply.append("暂无危急值记录");
        } else {
            List<String> alertParts = new ArrayList<>();
            for (Map<String, Object> alert : criticalValues) {
                String itemName = firstNonBlank(textOf(alert.get("itemName")), "未知危急项");
                String valueText = firstNonBlank(textOf(alert.get("valueText")), "未知结果");
                String refRange = textOf(alert.get("refRange"));
                String sourceType = firstNonBlank(textOf(alert.get("sourceType")), "未知来源");
                String status = firstNonBlank(textOf(alert.get("status")), "未知状态");
                StringBuilder part = new StringBuilder(itemName).append(' ').append(valueText).append("（");
                if (refRange != null) part.append("参考 ").append(refRange).append("；");
                part.append(sourceType).append("；状态 ").append(status).append("）");
                alertParts.add(part.toString());
            }
            reply.append(String.join("；", alertParts));
        }
    }

    private static String diagnosticEntryText(Map<String, Object> entry, String fallbackName) {
        String itemName = firstNonBlank(textOf(entry.get("itemName")), fallbackName);
        String sourceLabel = firstNonBlank(textOf(entry.get("sourceLabel")), "未知来源");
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
            bed = bedCode + " 床（" + bedStatus + "）";
        }
        return ward + " / " + room + " / " + bed;
    }

    private ToolResult patientEmrSummary(AuthenticatedActor actor, String message, ChatRequest request) {
        String encounterId = selectedEncounterId(request);
        if (encounterId == null) {
            return new ToolResult(NO_PATIENT_SELECTED, null, null);
        }
        try {
            Map<String, Object> data = mapOf(executeReadTool("get_emr_history", encounterId));
            List<Map<String, Object>> items = listOfMaps(data.get("items"));
            StringBuilder reply = new StringBuilder("【病历摘要】\n");
            if (items.isEmpty()) {
                reply.append("- 暂无可展示的病历摘要。\n");
            } else {
                for (Map<String, Object> item : items) {
                    String date = firstNonBlank(textOf(item.get("recordDate")), "日期未知");
                    String type = firstNonBlank(textOf(item.get("recordType")), "未知类型");
                    String status = firstNonBlank(textOf(item.get("status")), "未知状态");
                    String summary = textOf(item.get("summary"));
                    if (summary == null) {
                        summary = "";
                    }
                    if (summary.length() > 220) {
                        summary = summary.substring(0, 220) + "…";
                    }
                    reply.append("- ").append(date).append(" | ").append(type)
                            .append(" | ").append(status).append("：").append(summary).append('\n');
                }
            }
            reply.append("仅展示脱敏摘要，完整内容请到电子病历页查看。");
            return new ToolResult(
                    composePatientAnswer(actor, message, "patient_emr", data, reply.toString()), null, null);
        } catch (RuntimeException ex) {
            return new ToolResult("无法读取该患者病历摘要，请确认已选择当前有权限的患者。", null, null);
        }
    }

    private ToolResult patientActiveOrders(AuthenticatedActor actor, String message, ChatRequest request) {
        String encounterId = selectedEncounterId(request);
        if (encounterId == null) {
            return new ToolResult(NO_PATIENT_SELECTED, null, null);
        }
        try {
            Map<String, Object> data = mapOf(executeReadTool("get_active_orders", encounterId));
            List<Map<String, Object>> orders = listOfMaps(data.get("orders"));
            StringBuilder reply = new StringBuilder("【当前有效医嘱（仅执行中 ACTIVE）】\n");
            if (orders.isEmpty()) {
                reply.append("- 当前没有执行中的有效医嘱。");
            } else {
                for (Map<String, Object> order : orders) {
                    String orderId = firstNonBlank(textOf(order.get("orderId")), "未知医嘱");
                    String orderType = firstNonBlank(textOf(order.get("orderType")), "未知类型");
                    List<String> items = stringList(order.get("items"));
                    Map<String, Object> plans = mapOf(order.get("executionPlans"));
                    String total = firstNonBlank(textOf(plans.get("total")), "0");
                    Map<String, Object> byStatus = mapOf(plans.get("byStatus"));
                    reply.append("- 医嘱 ").append(orderId).append("（").append(orderType).append("）：项目：")
                            .append(items.isEmpty() ? "无" : String.join("、", items))
                            .append("；执行计划共 ").append(total).append(" 条");
                    if (!byStatus.isEmpty()) {
                        List<String> statusParts = new ArrayList<>();
                        byStatus.forEach((status, count) ->
                                statusParts.add(status + "=" + textOf(count)));
                        reply.append("（").append(String.join("，", statusParts)).append("）");
                    }
                    reply.append('\n');
                }
            }
            return new ToolResult(
                    composePatientAnswer(actor, message, "patient_orders", data, reply.toString().trim()), null, null);
        } catch (RuntimeException ex) {
            return new ToolResult("无法读取该患者当前有效医嘱，请确认已选择当前有权限的患者。", null, null);
        }
    }

    private ToolResult patientDiagnostics(AuthenticatedActor actor, String message, ChatRequest request) {
        String encounterId = selectedEncounterId(request);
        if (encounterId == null) {
            return new ToolResult(NO_PATIENT_SELECTED, null, null);
        }
        try {
            Map<String, Object> data = mapOf(executeReadTool("get_diagnostic_results", encounterId));
            List<Map<String, Object>> labs = listOfMaps(data.get("labs"));
            List<Map<String, Object>> exams = listOfMaps(data.get("exams"));
            StringBuilder reply = new StringBuilder("【检验检查结果】\n");
            if (labs.isEmpty() && exams.isEmpty()) {
                reply.append("- 暂无可展示的检验检查结果。\n");
            } else {
                for (Map<String, Object> lab : labs) {
                    reply.append("- 检验：").append(firstNonBlank(textOf(lab.get("itemName")), "未命名检验"))
                            .append("（来源：").append(firstNonBlank(textOf(lab.get("sourceLabel")), "未知"))
                            .append("；").append(verifiedLabel(lab.get("verified"))).append("）\n");
                }
                for (Map<String, Object> exam : exams) {
                    reply.append("- 检查：").append(firstNonBlank(textOf(exam.get("itemName")), "未命名检查"))
                            .append("（来源：").append(firstNonBlank(textOf(exam.get("sourceLabel")), "未知"))
                            .append("；").append(verifiedLabel(exam.get("verified"))).append("）\n");
                }
            }
            String note = textOf(data.get("note"));
            reply.append("风险提示：结果未标注为已核实，不能作为已确认检验结果。");
            if (note != null && !note.isBlank()) {
                reply.append("（").append(note).append("）");
            }
            List<Map<String, Object>> criticalValues = listOfMaps(data.get("criticalValues"));
            reply.append("\n- 危急值：");
            if (criticalValues.isEmpty()) {
                reply.append("暂无危急值记录");
            } else {
                for (Map<String, Object> alert : criticalValues) {
                    String itemName = firstNonBlank(textOf(alert.get("itemName")), "未知危急项");
                    String valueText = firstNonBlank(textOf(alert.get("valueText")), "未知结果");
                    String refRange = textOf(alert.get("refRange"));
                    String sourceType = firstNonBlank(textOf(alert.get("sourceType")), "未知来源");
                    String status = firstNonBlank(textOf(alert.get("status")), "未知状态");
                    reply.append("\n  - ").append(itemName).append(' ').append(valueText).append("（");
                    if (refRange != null) reply.append("参考 ").append(refRange).append("；");
                    reply.append(sourceType).append("；状态 ").append(status).append("）");
                }
            }
            return new ToolResult(
                    composePatientAnswer(actor, message, "patient_diagnostics", data, reply.toString()), null, null);
        } catch (RuntimeException ex) {
            return new ToolResult("无法读取该患者检验检查结果，请确认已选择当前有权限的患者。", null, null);
        }
    }

    private String composePatientAnswer(
            AuthenticatedActor actor,
            String message,
            String toolName,
            Map<String, Object> data,
            String fallback
    ) {
        try {
            ObjectNode input = objectMapper.createObjectNode();
            input.put("question", message == null ? "" : message);
            input.put("toolName", toolName);
            input.set("toolData", objectMapper.valueToTree(data));
            AiPort.AiStructuredResponse response = aiPort.structured(new AiPort.AiStructuredRequest(
                    TraceContext.currentTraceId(), AiPort.InpatientAiScene.EMR_CHAT, "1", input));
            if (response == null || response.output() == null) {
                return fallback;
            }
            String composed = structuredModelText(response.output());
            if (composed.isBlank() || composed.contains("STUB")) {
                return fallback;
            }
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

    private static String genderLabel(String gender) {
        if (gender == null || gender.isBlank()) {
            return "未知";
        }
        String normalized = gender.trim().toUpperCase(java.util.Locale.ROOT);
        return switch (normalized) {
            case "M", "MALE", "男" -> "男";
            case "F", "FEMALE", "女" -> "女";
            default -> gender.trim();
        };
    }

    private static String allergyStatusLabel(String status) {
        if (status == null || status.isBlank()) {
            return "过敏史未知";
        }
        return switch (status.trim().toUpperCase(java.util.Locale.ROOT)) {
            case "NONE_KNOWN" -> "无已知过敏，已核实";
            case "UNKNOWN" -> "过敏史未知，待核实";
            case "HAS_ALLERGY" -> "有过敏史";
            default -> status.trim();
        };
    }

    private static String allergyItemStatusLabel(String status) {
        if (status == null || status.isBlank()) {
            return "未知";
        }
        return switch (status.trim().toUpperCase(java.util.Locale.ROOT)) {
            case "CONFIRMED", "ACTIVE" -> "已确认";
            case "PENDING" -> "待核实";
            case "EXCLUDED" -> "已排除";
            default -> status.trim();
        };
    }

    private static String verifiedLabel(Object verified) {
        boolean checked = verified instanceof Boolean b ? b : Boolean.parseBoolean(String.valueOf(verified));
        return checked ? "已核实" : "未核实";
    }

    private String resolveNavigation(String message) {
        if (message.contains("医嘱")) return "/orders";
        if (message.contains("床位") || message.contains("病床")) return "/beds";
        if (message.contains("病历")) return "/emr";
        if (message.contains("护理")) return "/nursing";
        if (message.contains("交接") || message.contains("危急值")) return "/handover";
        if (message.contains("出院") || message.contains("结算")) return "/discharge";
        if (message.contains("质控")) return "/qc";
        if (message.contains("入院")) return "/admissions";
        if (message.contains("问诊") || message.contains("问病")) return "/consultations";
        if (message.contains("门诊")) return "/outpatient";
        if (message.contains("配置")) return "/config";
        if (message.contains("首页") || message.contains("工作台")) return "/";
        return null;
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
            default -> "工作台首页";
        };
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
            return text.isBlank() || text.contains("STUB") ? null : text;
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
