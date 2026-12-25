package com.carelink.inpatient.unit;

import com.carelink.inpatient.application.ai.AiToolService;
import com.carelink.inpatient.application.ai.AssistantChatService;
import com.carelink.inpatient.application.discharge.ChargeService;
import com.carelink.inpatient.application.ai.RagKnowledgeService;
import com.carelink.inpatient.application.emr.EmrCommandService;
import com.carelink.inpatient.application.emr.EmrQueryService;
import com.carelink.inpatient.application.nursing.NurseAssignmentRecommendService;
import com.carelink.inpatient.application.nursing.NursingCommandService;
import com.carelink.inpatient.application.nursing.NursingQueryService;
import com.carelink.inpatient.infrastructure.integration.port.AiPort;
import com.carelink.inpatient.infrastructure.persistence.mapper.AiToolCallMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.WardMapper;
import com.carelink.inpatient.infrastructure.security.ActorAuthenticationToken;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.context.SecurityContextHolder;
import reactor.core.publisher.Flux;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 流式对话内部单测：模型返回 none+content（无工具调用）时 SSE 仍须通过 chatStream 产出 token 增量，
 * 非流式 /chat 行为保持不变。
 */
class AssistantStreamingChatTest {

    private AiPort aiPort;
    private AssistantChatService service;

    @BeforeEach
    void setUp() {
        aiPort = mock(AiPort.class);
        service = new AssistantChatService(
                mock(RagKnowledgeService.class),
                mock(NurseAssignmentRecommendService.class),
                mock(AiToolService.class),
                aiPort,
                new ObjectMapper(),
                mock(JdbcTemplate.class),
                mock(WardMapper.class),
                mock(AiToolCallMapper.class),
                mock(EmrQueryService.class),
                mock(NursingQueryService.class),
                mock(NursingCommandService.class),
                mock(EmrCommandService.class),
                mock(ChargeService.class));
        AuthenticatedActor attendant = new AuthenticatedActor(
                "3001", "attending_w1", Set.of(RoleCode.ATTENDING), Set.of("W01"), "D01", "JWT");
        SecurityContextHolder.getContext().setAuthentication(new ActorAuthenticationToken(attendant));
    }

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void streamingChatEmitsTokensForPlainAnswerWithNoToolCalls() {
        when(aiPort.toolCall(any())).thenReturn(new AiPort.AiToolCallResponse(
                null, null, "deepseek-chat", "普通问答完整回答", null));
        when(aiPort.chatStream(any())).thenReturn(Flux.just(
                new AiPort.AiStreamEvent("delta", "req-1", "普通问答", null, null, null),
                new AiPort.AiStreamEvent("delta", "req-1", "流式回答", null, null, null),
                new AiPort.AiStreamEvent("done", "req-1", null, "stop", null, null)));

        List<AssistantChatService.StreamEvent> events = new ArrayList<>();
        AssistantChatService.ChatReply reply = service.chat(
                new AssistantChatService.ChatRequest("请介绍住院病历质控重点", null, null, null),
                events::add);

        List<AssistantChatService.StreamEvent> tokens = events.stream()
                .filter(event -> "token".equals(event.type())).toList();
        assertThat(tokens).extracting(AssistantChatService.StreamEvent::delta)
                .containsExactly("普通问答", "流式回答");
        assertThat(events).noneMatch(event -> "step".equals(event.type()));
        assertThat(reply.reply()).isEqualTo("普通问答流式回答");
        assertThat(reply.toolUsed()).isEqualTo("model_chat");
        assertThat(reply.steps()).isEmpty();
        verify(aiPort).chatStream(any());
        verify(aiPort, never()).structured(any());
    }

    @Test
    void nonStreamingChatKeepsOriginalNoneContentBehavior() {
        when(aiPort.toolCall(any())).thenReturn(new AiPort.AiToolCallResponse(
                null, null, "deepseek-chat", "普通问答完整回答", null));

        AssistantChatService.ChatReply reply = service.chat(
                new AssistantChatService.ChatRequest("请介绍住院病历质控重点", null, null, null));

        assertThat(reply.reply()).isEqualTo("普通问答完整回答");
        verify(aiPort, never()).chatStream(any());
    }
}
