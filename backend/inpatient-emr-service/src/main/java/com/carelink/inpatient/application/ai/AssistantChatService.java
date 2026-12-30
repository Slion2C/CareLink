package com.carelink.inpatient.application.ai;

import com.carelink.inpatient.application.discharge.ChargeService;
import com.carelink.inpatient.application.emr.EmrCommandService;
import com.carelink.inpatient.application.emr.EmrQueryService;
import com.carelink.inpatient.application.nursing.NurseAssignmentRecommendService;
import com.carelink.inpatient.application.nursing.NursingCommandService;
import com.carelink.inpatient.application.nursing.NursingQueryService;
import com.carelink.inpatient.application.port.AiPort;
import com.carelink.inpatient.application.port.StaffPort;
import com.carelink.inpatient.application.port.WardRepository;
import com.carelink.inpatient.domain.exception.InpatientException;
import com.carelink.inpatient.infrastructure.persistence.mapper.AiToolCallMapper;
import com.carelink.inpatient.infrastructure.security.ActorContext;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.validation.constraints.Size;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import static com.carelink.inpatient.application.ai.AssistantClinicalFormatter.argText;
import static com.carelink.inpatient.application.ai.AssistantClinicalFormatter.enforceAllergyConclusion;
import static com.carelink.inpatient.application.ai.AssistantClinicalFormatter.extractAllergyBlock;
import static com.carelink.inpatient.application.ai.AssistantClinicalFormatter.summarizeArgs;
import static com.carelink.inpatient.application.ai.AssistantClinicalFormatter.summarizeText;

/**
 * 统一 AI 助手：每个工作台首页可问。会话记忆保留最近 10 轮（按用户隔离），
 * 工具路由：派工推荐、知识库检索；其余问题带记忆上下文交模型回答，无模型时规则兜底。
 * 只读问答与推荐；低风险动作（派工/质控退回）经聊天内确认后执行，其余预填跳转确认。
 *
 * <p>本类只做对话编排（会话/链式工具调用/预算/落史）；工具注册表、患者只读工具、
 * 模型应答、确认动作执行与审计分别由 AssistantToolRegistry、
 * AssistantPatientReadTools、AssistantModelResponder、AssistantConfirmActionService、
 * AssistantAuditSupport 承担。
 */
@Service
public class AssistantChatService {
    private static final Logger log = LoggerFactory.getLogger(AssistantChatService.class);
    static final String SAFE_ACTION_FAILED_MESSAGE = "操作暂时无法完成，请稍后重试或到对应页面处理。";
    private static final int MAX_TURNS = 10;
    /** 链式调用最大步数，防模型循环调工具。 */
    private static final int MAX_AGENT_STEPS = 6;
    /**
     * 助手总预算收敛：单次模型调用上限 60s，故新一轮模型调用（工具选择/汇总/终答）
     * 只在已耗时 90s 内启动，整轮约 150s 内收尾；SSE emitter 165s、前端 180s 兜底，
     * 前端不先掐断。超预算时用已有工具结果/规则兜底答复，不再发起模型调用。
     */
    static final long MODEL_CALL_START_DEADLINE_MS = 90_000L;

    public static boolean modelCallBudgetExceeded(long startedNanos, long nowNanos) {
        return durationMs(startedNanos, nowNanos) > MODEL_CALL_START_DEADLINE_MS;
    }

    private final AssistantToolRegistry registry;
    private final AssistantModelResponder responder;
    private final AssistantConfirmActionService confirmActions;
    private final AssistantAuditSupport auditSupport;
    private final AssistantSessionStore sessionStore;
    private final AssistantMemoryStore memoryStore;
    private final AssistantModelTracker tracker;

    /**
     * 单调时钟耗时（毫秒）：用 nanoTime 差值换算，避免墙钟跳变把耗时放大/变负；
     * 结果恒为毫秒，前端除以 1000 显示秒。
     */
    public static long durationMs(long startedNanos, long finishedNanos) {
        return Math.max(0L, TimeUnit.NANOSECONDS.toMillis(finishedNanos - startedNanos));
    }

    @Autowired
    public AssistantChatService(AssistantToolRegistry registry,
                                AssistantModelResponder responder,
                                AssistantConfirmActionService confirmActions,
                                AssistantAuditSupport auditSupport,
                                AssistantSessionStore sessionStore,
                                AssistantMemoryStore memoryStore,
                                AssistantModelTracker tracker) {
        this.registry = registry;
        this.responder = responder;
        this.confirmActions = confirmActions;
        this.auditSupport = auditSupport;
        this.sessionStore = sessionStore;
        this.memoryStore = memoryStore;
        this.tracker = tracker;
    }

    /** 兼容既有单测的旧构造器：按原依赖组装协作者（auditMapper 原本未被使用，仅保留参数）。 */
    public AssistantChatService(RagKnowledgeService rag, NurseAssignmentRecommendService nurseRecommend,
                                AiToolService aiToolService, AiPort aiPort, ObjectMapper objectMapper,
                                JdbcTemplate jdbc,
                                WardRepository wardRepository,
                                AiToolCallMapper auditMapper,
                                EmrQueryService emrQueries,
                                NursingQueryService nursingQueries,
                                NursingCommandService nursingCommands,
                                EmrCommandService emrCommands,
                                ChargeService chargeService,
                                StaffPort staffPort) {
        this(assemble(rag, nurseRecommend, aiToolService, aiPort, objectMapper, jdbc, wardRepository,
                emrQueries, nursingQueries, nursingCommands, emrCommands, chargeService, staffPort));
    }

    /** 兼容既有单测的旧构造器：无护士目录时指定派工只校验工作量候选名单。 */
    public AssistantChatService(RagKnowledgeService rag, NurseAssignmentRecommendService nurseRecommend,
                                AiToolService aiToolService, AiPort aiPort, ObjectMapper objectMapper,
                                JdbcTemplate jdbc,
                                WardRepository wardRepository,
                                AiToolCallMapper auditMapper,
                                EmrQueryService emrQueries,
                                NursingQueryService nursingQueries,
                                NursingCommandService nursingCommands,
                                EmrCommandService emrCommands,
                                ChargeService chargeService) {
        this(rag, nurseRecommend, aiToolService, aiPort, objectMapper, jdbc, wardRepository, auditMapper,
                emrQueries, nursingQueries, nursingCommands, emrCommands, chargeService, null);
    }

    private AssistantChatService(Components components) {
        this(components.registry, components.responder, components.confirmActions, components.auditSupport,
                components.sessionStore, components.memoryStore, components.tracker);
    }

    private record Components(AssistantToolRegistry registry, AssistantModelResponder responder,
                              AssistantConfirmActionService confirmActions, AssistantAuditSupport auditSupport,
                              AssistantSessionStore sessionStore, AssistantMemoryStore memoryStore,
                              AssistantModelTracker tracker) {
    }

    private static Components assemble(RagKnowledgeService rag, NurseAssignmentRecommendService nurseRecommend,
                                       AiToolService aiToolService, AiPort aiPort, ObjectMapper objectMapper,
                                       JdbcTemplate jdbc,
                                       WardRepository wardRepository,
                                       EmrQueryService emrQueries,
                                       NursingQueryService nursingQueries,
                                       NursingCommandService nursingCommands,
                                       EmrCommandService emrCommands,
                                       ChargeService chargeService,
                                       StaffPort staffPort) {
        AssistantModelTracker tracker = new AssistantModelTracker();
        AssistantConfirmStore confirmStore = new AssistantConfirmStore(objectMapper, jdbc);
        AssistantMemoryStore memoryStore = new AssistantMemoryStore(jdbc, emrQueries);
        AssistantSessionStore sessionStore = new AssistantSessionStore(objectMapper, jdbc);
        AssistantAuditSupport auditSupport = new AssistantAuditSupport(objectMapper, jdbc, memoryStore);
        AssistantPatientReadTools patientTools = new AssistantPatientReadTools(
                emrQueries, chargeService, aiToolService, aiPort, objectMapper, tracker);
        AssistantDispatchSupport dispatchSupport = new AssistantDispatchSupport(
                nurseRecommend, nursingQueries, wardRepository, staffPort, confirmStore);
        AssistantToolRegistry registry = new AssistantToolRegistry(
                rag, dispatchSupport, confirmStore, emrQueries, patientTools, wardRepository, objectMapper,
                aiPort, tracker);
        return new Components(registry,
                new AssistantModelResponder(aiPort, objectMapper, memoryStore, tracker),
                new AssistantConfirmActionService(confirmStore, nursingCommands, emrCommands, jdbc, auditSupport),
                auditSupport, sessionStore, memoryStore, tracker);
    }

    /** 对话一轮；createdAt 为 ISO-8601 UTC 时间戳，历史旧数据可为 null（前端不显示）。 */
    public record Turn(String role, String text, String createdAt) {
        public Turn(String role, String text) {
            this(role, text, java.time.Instant.now().toString());
        }
    }

    public record ChatRequest(@Size(max = 4000, message = "消息长度不能超过4000字") String message, String wardId, String sessionId, String encounterId) {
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
        return confirmActions.issueConfirmToken(actor, kind, params);
    }

    public record ConfirmResult(boolean ok, String message, String navigateTo, String actionLabel) {
        public ConfirmResult(boolean ok, String message) {
            this(ok, message, null, null);
        }
    }


    /** 聊天内确认低风险动作（派工指派/质控退回）：令牌一次性，服务端重新校验。 */
    public ConfirmResult confirmAction(String token, String editedReason) {
        return confirmActions.confirmAction(token, editedReason);
    }

    /** 历史会话条目；updatedAt 为最近一轮对话时间（ISO-8601 UTC），列表按其降序。 */
    public record SessionInfo(String sessionId, String title, int turnCount, String encounterId,
                              String updatedAt) {
        public SessionInfo(String sessionId, String title, int turnCount, String encounterId) {
            this(sessionId, title, turnCount, encounterId, null);
        }
    }

    /**
     * 工具结果。clarificationTerminal=true 表示本轮必须停在澄清/确认提示上：
     * 不再让模型拿候选编号自行消歧续调工具，最终回答原样输出 reply，
     * 不经模型汇总改写（SSE 亦然）。以显式类型标记判定，不靠回复文本猜测。
     */
    public record ToolResult(String reply, Action action, String navigateTo,
                             boolean clarificationTerminal) {
        public ToolResult(String reply, Action action, String navigateTo) {
            this(reply, action, navigateTo, false);
        }

        /** 终态澄清：列候选/请用户确认后本轮结束，等待用户下一轮明确选择。 */
        public static ToolResult clarification(String reply) {
            return new ToolResult(reply, null, null, true);
        }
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
        tracker.clear();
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
                List<AssistantToolRegistry.ExecutedToolCall> executedToolCalls = new ArrayList<>();
                String userMessage = encounterId == null
                        ? message : "当前已选择住院患者 encounterId=" + encounterId + "。\n" + message;
                toolHistory.add(AiPort.AiToolMessage.user(userMessage));
                boolean modelAvailable = true;
                boolean modelFinal = false;
                boolean clarificationTerminal = false;
                boolean toolFailed = false;
                boolean cancelledMidway = false;
                for (int step = 0; step < MAX_AGENT_STEPS; step++) {
                    if (cancelCheck.getAsBoolean()) {
                        cancelledMidway = true;
                        break;
                    }
                    if (modelCallBudgetExceeded(startedNanos, System.nanoTime())) {
                        break;
                    }
                    long stepStartedNanos = System.nanoTime();
                    AssistantToolRegistry.SelectedTool aiTool = registry.aiSelectTool(actor, message, encounterId, toolHistory);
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
                    AssistantToolRegistry.ToolDef candidate = registry.get(aiTool.name());
                    if (candidate == null) {
                        break;
                    }
                    if (!registry.toolAllowed(candidate, actor)) {
                        reply = "当前角色无权执行该操作，请切换到对应岗位账号或联系管理员。";
                        modelFinal = true;
                        break;
                    }
                    if (cancelCheck.getAsBoolean()) {
                        cancelledMidway = true;
                        break;
                    }
                    JsonNode normalizedArgs = aiTool.args() == null || aiTool.args().isNull()
                            ? registry.emptyArgs() : aiTool.args();
                    boolean duplicatedCall = executedToolCalls.stream()
                            .anyMatch(call -> call.name().equals(candidate.name()) && call.args().equals(normalizedArgs));
                    if (duplicatedCall) {
                        break;
                    }
                    executedToolCalls.add(new AssistantToolRegistry.ExecutedToolCall(candidate.name(), normalizedArgs));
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
                    if (result.clarificationTerminal()) {
                        // 澄清是终态：中断后续工具步，模型不得拿候选编号自行消歧绕过用户确认；
                        // 也不把澄清文本喂回模型汇总改写，最终回答原样输出（见下方汇总守卫）。
                        clarificationTerminal = true;
                        modelFinal = true;
                        break;
                    }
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
                    for (AssistantToolRegistry.ToolDef candidate : registry.tools()) {
                        if (cancelCheck.getAsBoolean()) {
                            cancelledMidway = true;
                            break;
                        }
                        if (!registry.toolAllowed(candidate, actor)
                                || !candidate.keywords().stream().anyMatch(message::contains)) {
                            continue;
                        }
                        if ("navigate".equals(candidate.name())) {
                            String rawTarget = AssistantNavigationSupport.resolve(message);
                            if (rawTarget == null) {
                                continue;
                            }
                            if (AssistantNavigationSupport.allowed(rawTarget, actor)) {
                                boolean hasSoftViewKeyword = AssistantToolRegistry.SOFT_VIEW_NAV_KEYWORDS.stream().anyMatch(message::contains);
                                boolean hasHardNavKeyword = candidate.keywords().stream()
                                        .filter(keyword -> !AssistantToolRegistry.SOFT_VIEW_NAV_KEYWORDS.contains(keyword))
                                        .anyMatch(message::contains);
                                boolean softViewOnly = hasSoftViewKeyword && !hasHardNavKeyword;
                                if (softViewOnly && registry.hasPatientReadSpecificIntent(message)) {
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
                        if (reply != null && !reply.isBlank()) {
                            toolHistory.add(AiPort.AiToolMessage.toolResult(
                                    "rule_" + steps.size(), candidate.name(), reply));
                        }
                        if (result.clarificationTerminal()) {
                            // 规则/joint 降级同样终态：澄清原样输出，不进模型汇总
                            clarificationTerminal = true;
                            modelFinal = true;
                        }
                        break;
                    }
                    if (cancelledMidway || cancelCheck.getAsBoolean()) {
                        return cancelledChatReply(session, reply, toolUsed, steps);
                    }
                }
                if (cancelCheck.getAsBoolean()) {
                    return cancelledChatReply(session, reply, toolUsed, steps);
                }
                if (!modelFinal && !clarificationTerminal
                        && (steps.size() > 1 || (listener != null && !steps.isEmpty()))
                        && action == null && navigateTo == null
                        && !modelCallBudgetExceeded(startedNanos, System.nanoTime())) {
                    StringBuilder evidence = new StringBuilder("用户问题：").append(message).append("\n工具结果：\n");
                    for (AiPort.AiToolMessage item : toolHistory) {
                        if ("tool".equals(item.role())) {
                            evidence.append("- ").append(item.toolName()).append("：").append(item.content()).append("\n");
                        }
                    }
                    evidence.append("请只依据以上工具结果，完整回答用户问题的每一部分，不要遗漏前面步骤的信息。");
                    // 过敏段原文后校验：工具结果含过敏结论时，汇总模型不得改写；
                    // 涉及过敏时不用流式，避免错误结论先流到前端再被替换。
                    String canonicalAllergy = null;
                    for (AiPort.AiToolMessage item : toolHistory) {
                        if ("tool".equals(item.role())) {
                            String block = extractAllergyBlock(item.content());
                            if (block != null) {
                                canonicalAllergy = block;
                            }
                        }
                    }
                    if (canonicalAllergy != null) {
                        evidence.append("过敏结论必须原样保留工具结果中的过敏段，不得改写。");
                    }
                    if (cancelCheck.getAsBoolean()) {
                        return cancelledChatReply(session, reply, toolUsed, steps);
                    }
                    String synthesized = listener == null || canonicalAllergy != null
                            ? responder.modelReply(actor, session, evidence.toString())
                            : responder.modelReplyStreaming(actor, session, evidence.toString(), listener, cancelCheck);
                    if (synthesized != null && !synthesized.isBlank()) {
                        reply = canonicalAllergy == null ? synthesized
                                : enforceAllergyConclusion(synthesized, canonicalAllergy, List.of());
                    }
                }
                if (cancelCheck.getAsBoolean()) {
                    return cancelledChatReply(session, reply, toolUsed, steps);
                }
                if (clarificationTerminal && (reply == null || reply.isBlank())) {
                    reply = "请确认要查询哪一位患者（可补充患者编号或住院号）。";
                }
                if (reply == null || reply.isBlank()) {
                    reply = modelCallBudgetExceeded(startedNanos, System.nanoTime())
                            ? null
                            : listener == null
                            ? responder.modelReply(actor, session, message)
                            : responder.modelReplyStreaming(actor, session, message, listener, cancelCheck);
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
                    if (AssistantSessionTitles.isIdLikeTitle(session.title)) {
                        // 首条消息后标题自动更新为主题式命名（患者·事项），不再是编号/原文截断
                        session.title = AssistantSessionTitles.derive(message);
                    }
                    sessionStore.compressIfNeeded(session, MAX_TURNS, responder::modelSummarize);
                }
                recordLongTermMemory(actor, message);
                persistSession(actor, session);
                auditSupport.audit(actor, toolUsed, message, reply, durationMs(startedNanos, System.nanoTime()),
                        toolFailed ? "FAILED" : "SUCCEEDED");
                String resolvedEncounter = null;
                // 澄清终态不回填/切换已选患者：等用户确认后再选人，避免候选被静默选中
                if (!outpatient && !clarificationTerminal) {
                    resolvedEncounter = registry.resolveEncounterByName(argText(toolArgs, "patientName"));
                    if (resolvedEncounter == null && toolUsed != null && registry.isPatientReadTool(toolUsed)) {
                        resolvedEncounter = registry.resolveEncounterByMessage(message);
                    }
                }
                return new ChatReply(reply, toolUsed, historyOf(session), session.id, navigateTo, action,
                        resolvedEncounter == null ? session.encounterId : resolvedEncounter, steps,
                        tracker.currentOrRule());
            } finally {
                session.chatLock.unlock();
            }
        } finally {
            tracker.clear();
        }
    }

    private ChatReply cancelledChatReply(AssistantSessionStore.Session session, String reply,
                                         String toolUsed, List<Step> steps) {
        return new ChatReply(reply == null ? "" : reply, toolUsed, historyOf(session), session.id,
                null, null, session.encounterId, steps == null ? List.of() : steps,
                tracker.currentOrRule());
    }

    public record AuditEntry(String userId, String toolName, String message, String reply,
                             String status, Integer durationMs, String startedAt) {
    }

    /** 审计查询：仅管理员/质控可看全量，普通用户只看自己。 */
    public List<AuditEntry> auditLog(int limit) {
        return auditSupport.auditLog(limit);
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

    /** 恢复被压缩的原文到会话（摘要保留，原文重新进入历史）。 */
    public int restoreArchivedTurns(String sessionId) {
        return sessionStore.restoreArchivedTurns(ActorContext.requireStaff(), sessionId);
    }

    static int estimateTokens(String text) {
        return AssistantClinicalFormatter.estimateTokens(text);
    }

    ObjectNode buildContext(AuthenticatedActor actor, AssistantSessionStore.Session session, String message, String toolResult) {
        return responder.buildContext(actor, session, message, toolResult);
    }
}
