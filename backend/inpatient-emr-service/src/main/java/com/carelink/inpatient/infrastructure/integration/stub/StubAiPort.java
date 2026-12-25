package com.carelink.inpatient.infrastructure.integration.stub;

import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.integration.port.AiPort;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;

/**
 * 本地 AI 桩只返回占位事件，不编造诊断、医嘱或病历事实。
 */
@Component
@ConditionalOnExpression("'${carelink.integration.mode:local-stub}' == 'local-stub' and '${carelink.local-ai.enabled:false}' != 'true'")
public class StubAiPort implements AiPort {

    private final ObjectMapper objectMapper;

    public StubAiPort(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    @Override
    public Flux<AiStreamEvent> chatStream(AiChatRequest request) {
        requireRequest(request == null ? null : request.requestId(), request == null ? null : request.sceneCode());
        return Flux.just(
                new AiStreamEvent("delta", request.requestId(), "", null, null, null, "stub"),
                new AiStreamEvent("done", request.requestId(), null, "stop", null, null, "stub")
        );
    }

    @Override
    public AiStructuredResponse structured(AiStructuredRequest request) {
        requireRequest(request == null ? null : request.requestId(), request == null ? null : request.sceneCode());
        ObjectNode output = objectMapper.createObjectNode();
        output.putArray("warnings").add("STUB_NO_CLINICAL_FACT");
        output.putArray("missingFields");
        output.putNull("draftText");
        return new AiStructuredResponse(request.requestId(), "stub", request.schemaVersion(), output);
    }

    private static void requireRequest(String requestId, InpatientAiScene sceneCode) {
        if (requestId == null || requestId.isBlank() || sceneCode == null) {
            throw new DomainExceptions.ValidationException("AI 请求缺少 requestId 或 sceneCode");
        }
    }
}
