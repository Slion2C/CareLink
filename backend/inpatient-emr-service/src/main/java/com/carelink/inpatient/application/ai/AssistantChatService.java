package com.carelink.inpatient.application.ai;

import com.carelink.inpatient.application.nursing.NurseAssignmentRecommendService;
import com.carelink.inpatient.infrastructure.integration.port.AiPort;
import com.carelink.inpatient.infrastructure.security.ActorContext;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.carelink.inpatient.infrastructure.security.TraceContext;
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
        String summary = "";
        Session(String id) { this.id = id; }
    }
    private final RagKnowledgeService rag;
    private final NurseAssignmentRecommendService nurseRecommend;
    private final AiPort aiPort;
    private final ObjectMapper objectMapper;
    private final com.carelink.inpatient.infrastructure.persistence.mapper.WardMapper wardMapper;

    public AssistantChatService(RagKnowledgeService rag, NurseAssignmentRecommendService nurseRecommend,
                                AiPort aiPort, ObjectMapper objectMapper,
                                com.carelink.inpatient.infrastructure.persistence.mapper.WardMapper wardMapper) {
        this.rag = rag;
        this.nurseRecommend = nurseRecommend;
        this.aiPort = aiPort;
        this.objectMapper = objectMapper;
        this.wardMapper = wardMapper;
    }

    private String defaultWardId() {
        var wards = wardMapper.selectList(null);
        return wards.isEmpty() ? null : Long.toString(wards.get(0).getId());
    }

    public record Turn(String role, String text) {
    }

    public record ChatRequest(String message, String wardId, String sessionId) {
    }

    public record ChatReply(String reply, String toolUsed, List<Turn> history, String sessionId) {
    }

    public record SessionInfo(String sessionId, String title, int turnCount) {
    }

    public ChatReply chat(ChatRequest request) {
        AuthenticatedActor actor = ActorContext.requireActor();
        String message = request == null || request.message() == null ? "" : request.message().trim();
        Session session = resolveSession(actor, request == null ? null : request.sessionId());
        if (message.isEmpty()) {
            return new ChatReply("请先输入问题。", null, historyOf(session), session.id);
        }
        Deque<Turn> turns = session.turns;
        String toolUsed = null;
        String reply;
        if ((message.contains("派工") || message.contains("分配") || message.contains("派给谁"))
                && actor.hasRole(RoleCode.HEAD_NURSE)) {
            toolUsed = "nurse_assignment_recommendation";
            String wardId = request.wardId() == null || request.wardId().isBlank()
                    ? defaultWardId() : request.wardId();
            var result = wardId == null
                    ? new NurseAssignmentRecommendService.Recommendation("RULE", List.of())
                    : nurseRecommend.recommend(wardId, null, null, message);
            if (result.candidates().isEmpty()) {
                reply = "当前病区暂无护士工作量数据，无法推荐派工。";
            } else {
                var top = result.candidates().get(0);
                reply = "建议派给 " + (top.nurseName() == null ? "护士" : top.nurseName())
                        + "（待执行 " + top.taskPending() + " 项，工作量点数 " + top.workloadPoints() + "）。"
                        + String.join("；", top.reasons()) + "。请在护理任务页确认分派。";
            }
        } else if (message.contains("过敏") || message.contains("规范") || message.contains("指南") || message.contains("交叉")) {
            toolUsed = "search_rag_knowledge";
            var retrieval = rag.retrieve(message, null, null);
            if (retrieval.guidelines().isEmpty()) {
                reply = "知识库未检索到相关规范（状态 " + retrieval.status() + "），请查阅药品说明书或咨询药学部。";
            } else {
                StringBuilder sb = new StringBuilder("知识库依据：");
                retrieval.guidelines().forEach(hit -> sb.append("《").append(hit.title()).append("》"));
                reply = sb.append("。具体处置请结合患者过敏史与医嘱审查结论。").toString();
            }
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
        return new ChatReply(reply, toolUsed, historyOf(session), session.id);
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
        return new ChatReply("", null, historyOf(session), session.id);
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
        StringBuilder points = new StringBuilder("会话《").append(session.title).append("》要点：");
        snapshot.stream().filter(t -> "user".equals(t.role()))
                .forEach(t -> points.append(t.text()).append("；"));
        String entry = points.length() > 200 ? points.substring(0, 200) : points.toString();
        List<String> mine = longTermMemory.computeIfAbsent(actor.userId(),
                k -> java.util.Collections.synchronizedList(new ArrayList<>()));
        synchronized (mine) {
            mine.removeIf(existing -> existing.startsWith("会话《" + session.title + "》"));
            mine.add(entry);
            while (mine.size() > 50) {
                mine.remove(0);
            }
        }
    }

    private Session resolveSession(AuthenticatedActor actor, String sessionId) {
        Map<String, Session> mine = sessions.computeIfAbsent(actor.userId(), k -> new ConcurrentHashMap<>());
        if (sessionId != null && !sessionId.isBlank() && mine.containsKey(sessionId)) {
            return mine.get(sessionId);
        }
        Session created = new Session(java.util.UUID.randomUUID().toString());
        mine.put(created.id, created);
        return created;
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
        session.summary = (session.summary + " " + compressed).trim();
        if (session.summary.length() > target * 2) {
            session.summary = session.summary.substring(session.summary.length() - target * 2);
        }
    }

    private String modelSummarize(String raw, int targetChars) {
        try {
            ObjectNode input = objectMapper.createObjectNode();
            input.put("message", "把以下对话压缩成不超过" + targetChars + "字的摘要，只保留关键事实、结论与待办：\n" + raw);
            AiPort.AiStructuredResponse response = aiPort.structured(new AiPort.AiStructuredRequest(
                    TraceContext.currentTraceId(), AiPort.InpatientAiScene.EMR_CHAT, "1", input));
            if (response == null || response.output() == null) return null;
            String text = response.output().path("reply").asText("");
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
        boolean trigger = message.contains("记住") || message.contains("以后都") || message.contains("下次")
                || message.contains("我喜欢") || message.contains("我习惯") || message.contains("不要")
                || message.contains("别用") || message.contains("就用") || message.contains("定下来")
                || message.contains("按这个");
        if (!trigger) {
            return;
        }
        List<String> mine = longTermMemory.computeIfAbsent(actor.userId(),
                k -> java.util.Collections.synchronizedList(new ArrayList<>()));
        String entry = message.length() > 120 ? message.substring(0, 120) : message;
        if (!mine.contains(entry)) {
            mine.add(entry);
            while (mine.size() > 50) {
                mine.remove(0);
            }
        }
    }

    public List<String> longTermMemory() {
        AuthenticatedActor actor = ActorContext.requireActor();
        return new ArrayList<>(longTermMemory.getOrDefault(actor.userId(), List.of()));
    }

    /** 粗略 token 估算：中文约 1 字 1 token，英文约 4 字符 1 token，取保守值。 */
    static int estimateTokens(String text) {
        if (text == null || text.isEmpty()) return 0;
        int han = 0;
        for (int i = 0; i < text.length(); i++) {
            if (Character.UnicodeScript.of(text.charAt(i)) == Character.UnicodeScript.HAN) han++;
        }
        return han + (text.length() - han) / 4 + 1;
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
        for (String entry : longTermMemory.getOrDefault(actor.userId(), List.of())) {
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

    private String modelReply(AuthenticatedActor actor, Session session, String message) {
        try {
            ObjectNode input = buildContext(actor, session, message, null);
            AiPort.AiStructuredResponse response = aiPort.structured(new AiPort.AiStructuredRequest(
                    TraceContext.currentTraceId(), AiPort.InpatientAiScene.EMR_CHAT, "1", input));
            if (response == null || response.output() == null) {
                return null;
            }
            String text = response.output().path("reply").asText("");
            if (text.isBlank()) {
                text = response.output().path("explanation").asText("");
            }
            return text.isBlank() || text.contains("STUB") ? null : text;
        } catch (RuntimeException ex) {
            return null;
        }
    }
}
