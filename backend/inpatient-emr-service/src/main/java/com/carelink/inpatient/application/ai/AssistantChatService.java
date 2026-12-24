package com.carelink.inpatient.application.ai;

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
import java.util.List;
import java.util.Map;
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
        String title = "新会话";
        final Deque<Turn> turns = new ArrayDeque<>();
        /** 被压缩的原文归档：压缩只影响上下文视图，原文可恢复。 */
        final List<Turn> archivedTurns = new ArrayList<>();
        String summary = "";
        Session(String id) { this.id = id; }
    }
    private final RagKnowledgeService rag;
    private final NurseAssignmentRecommendService nurseRecommend;
    private final AiPort aiPort;
    private final ObjectMapper objectMapper;
    private final org.springframework.jdbc.core.JdbcTemplate jdbc;
    private final com.carelink.inpatient.infrastructure.persistence.mapper.WardMapper wardMapper;
    private final com.carelink.inpatient.infrastructure.persistence.mapper.AiToolCallMapper auditMapper;

    public AssistantChatService(RagKnowledgeService rag, NurseAssignmentRecommendService nurseRecommend,
                                AiPort aiPort, ObjectMapper objectMapper,
                                org.springframework.jdbc.core.JdbcTemplate jdbc,
                                com.carelink.inpatient.infrastructure.persistence.mapper.WardMapper wardMapper,
                                com.carelink.inpatient.infrastructure.persistence.mapper.AiToolCallMapper auditMapper) {
        this.rag = rag;
        this.nurseRecommend = nurseRecommend;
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

    public record ChatRequest(String message, String wardId, String sessionId) {
    }

    public record ChatReply(String reply, String toolUsed, List<Turn> history, String sessionId, String navigateTo,
                            Action action) {
    }

    /** 可执行动作：跳转页面并预填表单，用户确认后才提交。 */
    public record Action(String type, String navigateTo, String label, java.util.Map<String, String> payload) {
    }

    public record SessionInfo(String sessionId, String title, int turnCount) {
    }

    public record ToolResult(String reply, Action action, String navigateTo) {
    }

    /** 工具注册表条目：新工具只需 register 一行，主流程不再改。 */
    private record ToolDef(String name, String description, java.util.Set<RoleCode> roles,
                           List<String> keywords,
                           java.util.function.BiFunction<AuthenticatedActor, String, ToolResult> handler) {
    }

    private final Map<String, ToolDef> toolRegistry = new java.util.LinkedHashMap<>();

    private void registerTools() {
        register(new ToolDef("navigate", "用户要求打开/进入某个页面时调用", java.util.Set.of(),
                List.of("打开", "跳转", "进入"), (actor, message) -> {
            String target = resolveNavigation(message);
            return new ToolResult(target == null ? "没找到对应页面，你可以说打开医嘱、床位、病历、护理、交接班等。"
                    : "正在为你打开" + navigationLabel(target) + "。", null, target);
        }));
        register(new ToolDef("nurse_assignment_recommendation", "根据护士任务与工作量推荐新任务派给谁，仅护士长",
                java.util.Set.of(RoleCode.HEAD_NURSE), List.of("派工", "分配", "派给谁", "排班"), (actor, message) -> {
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
                            java.util.Map.of("form", "nurse-assign", "nurseId", top.nurseId(),
                                    "nurseName", top.nurseName() == null ? "" : top.nurseName(),
                                    "comment", "AI 推荐：" + String.join("；", top.reasons()))), null);
        }));
        register(new ToolDef("search_rag_knowledge", "检索诊疗规范、药品知识与过敏交叉反应", java.util.Set.of(),
                List.of("过敏", "规范", "指南", "交叉"), (actor, message) -> {
            var retrieval = rag.retrieve(message, null, null);
            if (retrieval.guidelines().isEmpty()) {
                return new ToolResult("知识库未检索到相关规范（状态 " + retrieval.status() + "），请查阅药品说明书或咨询药学部。", null, null);
            }
            StringBuilder sb = new StringBuilder("知识库依据：");
            retrieval.guidelines().forEach(hit -> sb.append("《").append(hit.title()).append("》"));
            return new ToolResult(sb.append("。具体处置请结合患者过敏史与医嘱审查结论。").toString(), null, null);
        }));
        register(new ToolDef("prefill_admission", "整理入院申请并预填表单",
                java.util.Set.of(RoleCode.RESIDENT, RoleCode.ATTENDING, RoleCode.CHIEF, RoleCode.DOCTOR),
                List.of("入院申请", "收住院"), (actor, message) -> {
            java.util.regex.Matcher patientMatcher = java.util.regex.Pattern.compile("患者\\s*(\\d{4,})").matcher(message);
            String patientId = patientMatcher.find() ? patientMatcher.group(1) : "";
            String diagnosis = message.replaceAll(".*诊断[是为：:]?", "").trim();
            if (diagnosis.equals(message.trim()) || diagnosis.length() > 40) diagnosis = "";
            return new ToolResult("已根据讨论整理入院申请" + (patientId.isEmpty() ? "" : "（患者 " + patientId + "）")
                    + (diagnosis.isEmpty() ? "" : "，初步诊断：" + diagnosis)
                    + "。点下方按钮跳转入院申请页，内容会自动填入，确认后提交。",
                    new Action("prefill", "/admissions", "跳转并填入入院申请",
                            java.util.Map.of("form", "admission-create", "patientId", patientId,
                                    "preliminaryDiagnosisName", diagnosis, "admissionReason", message)), null);
        }));
        register(new ToolDef("prefill_orders", "整理医嘱内容并预填批量开医嘱框",
                java.util.Set.of(RoleCode.RESIDENT, RoleCode.ATTENDING, RoleCode.CHIEF),
                List.of("开医嘱", "开立医嘱"), (actor, message) -> new ToolResult(
                "已记录医嘱内容。点下方按钮跳转住院医嘱页，内容会自动填入批量开医嘱框，解析确认后生成草稿。",
                new Action("prefill", "/orders", "跳转并填入医嘱",
                        java.util.Map.of("form", "batch-orders", "batchText", message)), null)));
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
        Session session = resolveSession(actor, request == null ? null : request.sessionId());
        if (message.isEmpty()) {
            return new ChatReply("请先输入问题。", null, historyOf(session), session.id, null, null);
        }
        Deque<Turn> turns = session.turns;
        String toolUsed = null;
        String reply;
        Action action = null;
        // AI 决定调哪个工具（原生 Function Calling），注册表校验角色后执行，规则仅作降级
        String aiTool = aiSelectTool(actor, message);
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
            ToolResult result = selected.handler().apply(actor, message);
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
        return new ChatReply(reply, toolUsed, historyOf(session), session.id, navigateTo, action);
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
                result.add(new SessionInfo(session.id, session.title, session.turns.size() / 2));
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
        Session session = resolveSession(actor, sessionId);
        return new ChatReply("", null, historyOf(session), session.id, null, null);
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

    private Session resolveSession(AuthenticatedActor actor, String sessionId) {
        Map<String, Session> mine = sessions.computeIfAbsent(actor.userId(), k -> new ConcurrentHashMap<>());
        if (sessionId != null && !sessionId.isBlank()) {
            if (mine.containsKey(sessionId)) {
                return mine.get(sessionId);
            }
            Session loaded = loadSession(actor.userId(), sessionId);
            if (loaded != null) {
                mine.put(loaded.id, loaded);
                return loaded;
            }
        }
        Session created = new Session(java.util.UUID.randomUUID().toString());
        mine.put(created.id, created);
        return created;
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
            Session session = new Session(sessionId);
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
        Session session = resolveSession(actor, sessionId);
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
    private String aiSelectTool(AuthenticatedActor actor, String message) {
        // 第一优先：原生 Function Calling 协议（tools/tool_calls）
        try {
            ObjectNode emptyParams = objectMapper.createObjectNode();
            emptyParams.put("type", "object");
            emptyParams.putObject("properties");
            var nativeResponse = aiPort.toolCall(new AiPort.AiToolCallRequest(
                    TraceContext.currentTraceId(), AiPort.InpatientAiScene.EMR_CHAT, message,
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
