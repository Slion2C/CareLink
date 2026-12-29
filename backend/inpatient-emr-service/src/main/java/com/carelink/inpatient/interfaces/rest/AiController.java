package com.carelink.inpatient.interfaces.rest;

import jakarta.validation.Valid;

import com.carelink.inpatient.application.ai.AiGenerationService;
import com.carelink.inpatient.application.ai.AssistantChatService;
import com.carelink.inpatient.application.ai.AiModels.ConfirmIntentRequest;
import com.carelink.inpatient.application.ai.AiModels.GenerateEmrRequest;
import com.carelink.inpatient.application.ai.AiModels.GenerationTask;
import com.carelink.inpatient.application.ai.AiModels.IntentResult;
import com.carelink.inpatient.application.ai.AiModels.AiRecommendation;
import com.carelink.inpatient.application.ai.AiModels.OrderPreReviewRequest;
import com.carelink.inpatient.application.ai.AiModels.ParseIntentRequest;
import com.carelink.inpatient.application.ai.AiModels.ReasonRequest;
import com.carelink.inpatient.application.ai.AiModels.VersionedActionRequest;
import com.carelink.inpatient.application.ai.AiModels.ToolExecuteRequest;
import com.carelink.inpatient.application.ai.AiModels.ToolExecutionResult;
import com.carelink.inpatient.application.ai.AiToolService;
import com.carelink.inpatient.application.ai.DoctorIntentService;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.application.ai.OrderPreReviewService;
import com.carelink.inpatient.infrastructure.idempotency.IdempotencyGuard;
import com.carelink.inpatient.infrastructure.security.ActorContext;
import com.carelink.inpatient.infrastructure.security.TraceContext;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/inpatient/v1")
public class AiController {

    private final AiGenerationService generations;
    private final DoctorIntentService intents;
    private final OrderPreReviewService preReviews;
    private final AssistantChatService assistantChat;
    private final AiToolService aiTools;
    private final IdempotencyGuard idempotencyGuard;
    private final ObjectMapper objectMapper;

    public AiController(AiGenerationService generations, DoctorIntentService intents, OrderPreReviewService preReviews,
                        AssistantChatService assistantChat, AiToolService aiTools, IdempotencyGuard idempotencyGuard,
                        ObjectMapper objectMapper) {
        this.generations = generations;
        this.intents = intents;
        this.preReviews = preReviews;
        this.assistantChat = assistantChat;
        this.aiTools = aiTools;
        this.idempotencyGuard = idempotencyGuard;
        this.objectMapper = objectMapper;
    }

    /**
     * 助手写端点幂等：携带 Idempotency-Key 时同键同体重放原结果（前端默认传）；
     * 未携带时兼容旧调用直接执行。
     */
    private <T> T idempotent(String operation, String idempotencyKey, Object body,
                             java.util.function.Supplier<T> action) {
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            return action.get();
        }
        String canonical;
        try {
            canonical = objectMapper.writeValueAsString(body);
        } catch (JsonProcessingException ex) {
            canonical = String.valueOf(body);
        }
        return idempotencyGuard.execute(
                ActorContext.requireActor().userId(), operation, idempotencyKey, canonical, action);
    }

    @PostMapping("/ai/assistant/chat")
    public ApiResponse<AssistantChatService.ChatReply> assistantChat(
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody(required = false) AssistantChatService.ChatRequest command
    ) {
        return ApiResponse.ok(
                idempotent("AI-ASSISTANT-CHAT:" + (command == null ? "" : command.sessionId())
                        + ":" + (command == null ? "" : command.encounterId()), idempotencyKey, command, () -> assistantChat.chat(command)),
                TraceContext.currentTraceId());
    }

    /** SSE 流式对话：step（工具步骤）/ token（回答增量）/ done（完整 ChatReply）/ error。 */
    @PostMapping(value = "/ai/assistant/chat/stream",
            produces = org.springframework.http.MediaType.TEXT_EVENT_STREAM_VALUE)
    public org.springframework.web.servlet.mvc.method.annotation.SseEmitter assistantChatStream(
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody(required = false) AssistantChatService.ChatRequest command
    ) {
        // 助手总预算约 150s（AssistantChatService），emitter 165s 兜底，前端 180s 最后 abort，不先掐断。
        var emitter = new org.springframework.web.servlet.mvc.method.annotation.SseEmitter(165_000L);
        var authentication = org.springframework.security.core.context.SecurityContextHolder
                .getContext().getAuthentication();
        String traceId = TraceContext.currentTraceId();
        java.util.concurrent.atomic.AtomicBoolean cancelled = new java.util.concurrent.atomic.AtomicBoolean(false);
        emitter.onCompletion(() -> cancelled.set(true));
        emitter.onTimeout(() -> cancelled.set(true));
        emitter.onError(ex -> cancelled.set(true));
        Thread.ofVirtual().start(() -> {
            org.springframework.security.core.context.SecurityContextHolder.getContext()
                    .setAuthentication(authentication);
            org.slf4j.MDC.put(TraceContext.MDC_TRACE_ID, traceId);
            try {
                AssistantChatService.ChatReply reply = idempotent("AI-ASSISTANT-CHAT-STREAM", idempotencyKey, command,
                        () -> assistantChat.chat(command, event -> {
                    if (cancelled.get()) {
                        return;
                    }
                    try {
                        emitter.send(org.springframework.web.servlet.mvc.method.annotation.SseEmitter
                                .event().name(event.type()).data(event));
                    } catch (java.io.IOException ex) {
                        cancelled.set(true);
                        throw new IllegalStateException(ex);
                    }
                }, cancelled::get));
                if (cancelled.get()) {
                    return;
                }
                try {
                    emitter.send(org.springframework.web.servlet.mvc.method.annotation.SseEmitter
                            .event().name("done").data(reply));
                } catch (java.io.IOException ex) {
                    cancelled.set(true);
                    return;
                }
                emitter.complete();
            } catch (Exception ex) {
                if (!cancelled.get()) {
                    try {
                        emitter.send(org.springframework.web.servlet.mvc.method.annotation.SseEmitter
                                .event().name("error")
                                .data(java.util.Map.of("message", "助手暂时不可用，请重试")));
                    } catch (Exception ignored) {
                        cancelled.set(true);
                    }
                    try {
                        emitter.complete();
                    } catch (Exception ignored) {
                    }
                }
            } finally {
                org.slf4j.MDC.remove(TraceContext.MDC_TRACE_ID);
                org.springframework.security.core.context.SecurityContextHolder.clearContext();
            }
        });
        return emitter;
    }

    public record ConfirmActionRequest(String token, String reason) {
    }

    @PostMapping("/ai/assistant/action/confirm")
    public ApiResponse<AssistantChatService.ConfirmResult> assistantConfirmAction(
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody ConfirmActionRequest request
    ) {
        return ApiResponse.ok(
                idempotent("AI-ASSISTANT-CONFIRM", idempotencyKey, request,
                        () -> assistantChat.confirmAction(request.token(), request.reason())),
                TraceContext.currentTraceId());
    }

    @GetMapping("/ai/assistant/sessions")
    public ApiResponse<java.util.List<AssistantChatService.SessionInfo>> assistantSessions() {
        return ApiResponse.ok(assistantChat.listSessions(), TraceContext.currentTraceId());
    }

    @GetMapping("/ai/assistant/sessions/{sessionId}")
    public ApiResponse<AssistantChatService.ChatReply> assistantOpenSession(
            @PathVariable String sessionId
    ) {
        return ApiResponse.ok(assistantChat.openSession(sessionId), TraceContext.currentTraceId());
    }

    @GetMapping("/ai/assistant/audit")
    public ApiResponse<java.util.List<AssistantChatService.AuditEntry>> assistantAudit(
            @org.springframework.web.bind.annotation.RequestParam(defaultValue = "50") int limit
    ) {
        return ApiResponse.ok(assistantChat.auditLog(limit), TraceContext.currentTraceId());
    }

    @GetMapping("/ai/assistant/memory")
    public ApiResponse<java.util.List<String>> assistantMemory() {
        return ApiResponse.ok(assistantChat.longTermMemory(), TraceContext.currentTraceId());
    }

    public record MemoryEditRequest(String oldEntry, String newEntry) {
    }

    @PostMapping("/ai/assistant/memory/delete")
    public ApiResponse<Boolean> assistantMemoryDelete(
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody MemoryEditRequest request) {
        return ApiResponse.ok(
                idempotent("AI-ASSISTANT-MEMORY-DELETE", idempotencyKey, request,
                        () -> assistantChat.deleteLongTermMemory(request.oldEntry())),
                TraceContext.currentTraceId());
    }

    @PostMapping("/ai/assistant/memory/update")
    public ApiResponse<Boolean> assistantMemoryUpdate(
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody MemoryEditRequest request) {
        return ApiResponse.ok(
                idempotent("AI-ASSISTANT-MEMORY-UPDATE", idempotencyKey, request,
                        () -> assistantChat.updateLongTermMemory(request.oldEntry(), request.newEntry())),
                TraceContext.currentTraceId());
    }

    /**
     * 浏览器面 AI 工具入口：仅开放前端实际调用的只读病史与归档提议两工具。
     * 内部面 /internal/.../ai/tools 默认关闭且 nginx 对 /internal/ 返回 404，
     * 浏览器直调必然失败；此处走用户 JWT + 工具内权限校验，内部面保持不变。
     */
    @PostMapping("/ai/tools/{toolName}:execute")
    public ApiResponse<ToolExecutionResult> executeBrowserTool(
            @PathVariable String toolName,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody(required = false) ToolExecuteRequest command
    ) {
        if (!"get_emr_history".equals(toolName) && !"propose_emr_archive".equals(toolName)) {
            throw new DomainExceptions.ResourceNotFoundException("AI 工具不存在");
        }
        return ApiResponse.ok(aiTools.execute(toolName, idempotencyKey, command), TraceContext.currentTraceId());
    }

    @PostMapping("/encounters/{encounterId}/ai/emr-generations")
    public ResponseEntity<ApiResponse<GenerationTask>> generate(
            @PathVariable String encounterId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody(required = false) GenerateEmrRequest command
    ) {
        return ResponseEntity.status(HttpStatus.ACCEPTED)
                .body(ApiResponse.ok(generations.start(encounterId, idempotencyKey, command), TraceContext.currentTraceId()));
    }

    @PostMapping("/consultations/{consultationId}/ai/emr-generations")
    public ResponseEntity<ApiResponse<GenerationTask>> generateFromConsultation(
            @PathVariable String consultationId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody(required = false) GenerateEmrRequest command
    ) {
        return ResponseEntity.status(HttpStatus.ACCEPTED)
                .body(ApiResponse.ok(
                        generations.startFromConsultation(consultationId, idempotencyKey, command),
                        TraceContext.currentTraceId()));
    }

    @GetMapping("/ai/emr-generations/{generationId}")
    public ApiResponse<GenerationTask> generation(@PathVariable String generationId) {
        return ok(generations.get(generationId));
    }

    @PostMapping("/ai/emr-generations/{generationId}/cancel")
    public ApiResponse<GenerationTask> cancel(
            @PathVariable String generationId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody(required = false) VersionedActionRequest command
    ) {
        return ok(generations.cancel(generationId, idempotencyKey, command));
    }

    @PostMapping("/encounters/{encounterId}/ai/intents")
    public ApiResponse<IntentResult> parseIntent(
            @PathVariable String encounterId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody(required = false) ParseIntentRequest command
    ) {
        return ok(intents.parse(encounterId, idempotencyKey, command));
    }

    @GetMapping("/ai/intents/{intentId}")
    public ApiResponse<IntentResult> intent(@PathVariable String intentId) {
        return ok(intents.get(intentId));
    }

    @PostMapping("/ai/intents/{intentId}/confirm")
    public ApiResponse<IntentResult> confirm(
            @PathVariable String intentId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody(required = false) ConfirmIntentRequest command
    ) {
        return ok(intents.confirm(intentId, idempotencyKey, command));
    }

    @PostMapping("/ai/intents/{intentId}/reject")
    public ApiResponse<IntentResult> reject(
            @PathVariable String intentId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody(required = false) ReasonRequest command
    ) {
        return ok(intents.reject(intentId, idempotencyKey, command));
    }

    @PostMapping("/encounters/{encounterId}/ai/order-pre-reviews")
    public ApiResponse<AiRecommendation> preReview(
            @PathVariable String encounterId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody(required = false) OrderPreReviewRequest command
    ) {
        return ok(preReviews.review(encounterId, idempotencyKey, command));
    }

    private <T> ApiResponse<T> ok(T data) {
        return ApiResponse.ok(data, TraceContext.currentTraceId());
    }
}
