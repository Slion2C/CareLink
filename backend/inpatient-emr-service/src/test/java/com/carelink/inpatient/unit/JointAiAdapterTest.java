package com.carelink.inpatient.unit;

import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.integration.joint.JointAiAdapter;
import com.carelink.inpatient.infrastructure.integration.port.AiPort;
import com.carelink.inpatient.infrastructure.security.TraceContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientResponseException;

import reactor.core.scheduler.Schedulers;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JointAiAdapterTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void keepsSseEventTypesAndForwardsRequestId() {
        AtomicReference<org.springframework.web.reactive.function.client.ClientRequest> captured = new AtomicReference<>();
        String body = """
                event: delta
                data: {"requestId":"req-sse-01","delta":"片段"}

                event: done
                data: {"requestId":"req-sse-01","finishReason":"stop"}

                event: error
                data: {"requestId":"req-sse-01","errorCode":"AI_TIMEOUT","traceId":"tr-ai"}

                """;
        JointAiAdapter adapter = adapter(captured, HttpStatus.OK, MediaType.TEXT_EVENT_STREAM_VALUE, body, "", "");
        MDC.put(TraceContext.MDC_TRACE_ID, "tr-ai-req");
        try {
            List<AiPort.AiStreamEvent> events = adapter.chatStream(chat()).collectList().block(Duration.ofSeconds(5));
            assertThat(captured.get().headers().getFirst("X-Request-Id")).isEqualTo("tr-ai-req");
            assertThat(events).extracting(AiPort.AiStreamEvent::event).containsExactly("delta", "done", "error");
            assertThat(events.get(0).delta()).isEqualTo("片段");
            assertThat(events.get(1).finishReason()).isEqualTo("stop");
            assertThat(events.get(2).errorCode()).isEqualTo("AI_TIMEOUT");
            assertThat(events.get(2).traceId()).isEqualTo("tr-ai");
        } finally {
            MDC.remove(TraceContext.MDC_TRACE_ID);
        }
    }

    @Test
    void doneMarkerIsNotTreatedAsDelta() {
        String body = """
                data: [DONE]

                """;
        JointAiAdapter adapter = adapter(new AtomicReference<>(), HttpStatus.OK, MediaType.TEXT_EVENT_STREAM_VALUE, body, "", "");
        List<AiPort.AiStreamEvent> events = adapter.chatStream(chat()).collectList().block(Duration.ofSeconds(5));
        assertThat(events).hasSize(1);
        assertThat(events.get(0).event()).isEqualTo("done");
    }

    @Test
    void errorEnvelopeAndEmptyBodyBecomeDomainExceptions() {
        assertStatus(HttpStatus.FORBIDDEN, MediaType.APPLICATION_JSON_VALUE,
                "{\"code\":50003,\"message\":\"禁止调用\"}",
                DomainExceptions.AccessDeniedForResourceException.class, "禁止调用");
        assertStatus(HttpStatus.CONFLICT, MediaType.APPLICATION_JSON_VALUE,
                "{\"code\":50008,\"message\":\"幂等冲突\"}",
                DomainExceptions.IdempotencyConflictException.class, "幂等冲突");
        assertStatus(HttpStatus.INTERNAL_SERVER_ERROR, MediaType.TEXT_PLAIN_VALUE, "",
                DomainExceptions.ExternalServiceException.class, null);
    }

    @Test
    void streamDoesNotLeakTraceIdOntoReactorThreads() {
        AtomicReference<org.springframework.web.reactive.function.client.ClientRequest> captured = new AtomicReference<>();
        JointAiAdapter adapter = adapter(captured, HttpStatus.OK, MediaType.TEXT_EVENT_STREAM_VALUE,
                "event: delta\ndata: {\"delta\":\"ok\"}\n\n", "", "");
        MDC.put(TraceContext.MDC_TRACE_ID, "tr-sse-mdc");
        AtomicReference<String> workerTrace = new AtomicReference<>("missing");
        try {
            adapter.chatStream(chat())
                    .publishOn(Schedulers.parallel())
                    .doOnNext(event -> workerTrace.set(MDC.get(TraceContext.MDC_TRACE_ID)))
                    .blockLast(Duration.ofSeconds(5));
            assertThat(captured.get().headers().getFirst("X-Request-Id")).isEqualTo("tr-sse-mdc");
            assertThat(workerTrace.get()).isNotEqualTo("tr-sse-mdc");
            assertThat(MDC.get(TraceContext.MDC_TRACE_ID)).isEqualTo("tr-sse-mdc");
        } finally {
            MDC.remove(TraceContext.MDC_TRACE_ID);
        }

        MDC.put(TraceContext.MDC_TRACE_ID, "tr-sse-error");
        try {
            JointAiAdapter failing = adapter(new AtomicReference<>(), HttpStatus.INTERNAL_SERVER_ERROR,
                    MediaType.TEXT_PLAIN_VALUE, "", "", "");
            assertThatThrownBy(() -> failing.chatStream(chat())
                    .publishOn(Schedulers.parallel())
                    .doOnNext(event -> MDC.put(TraceContext.MDC_TRACE_ID, "should-not-run"))
                    .blockLast(Duration.ofSeconds(5)))
                    .isInstanceOf(DomainExceptions.ExternalServiceException.class);
            assertThat(MDC.get(TraceContext.MDC_TRACE_ID)).isEqualTo("tr-sse-error");
        } finally {
            MDC.remove(TraceContext.MDC_TRACE_ID);
        }

        MDC.put(TraceContext.MDC_TRACE_ID, "tr-sse-cancel");
        AtomicReference<String> cancelledWorker = new AtomicReference<>("missing");
        try {
            adapter.chatStream(chat())
                    .publishOn(Schedulers.parallel())
                    .doOnNext(event -> cancelledWorker.set(MDC.get(TraceContext.MDC_TRACE_ID)))
                    .subscribe()
                    .dispose();
            assertThat(cancelledWorker.get()).isNotEqualTo("tr-sse-cancel");
            assertThat(MDC.get(TraceContext.MDC_TRACE_ID)).isEqualTo("tr-sse-cancel");
        } finally {
            MDC.remove(TraceContext.MDC_TRACE_ID);
        }
    }

    @Test
    void serviceIdentityHeadersAreSentOnlyWhenConfigured() {
        AtomicReference<org.springframework.web.reactive.function.client.ClientRequest> captured = new AtomicReference<>();
        JointAiAdapter adapter = adapter(captured, HttpStatus.OK, MediaType.TEXT_EVENT_STREAM_VALUE,
                "event: delta\ndata: {\"delta\":\"x\"}\n\n", "inpatient-emr-service", "secret-value");
        adapter.chatStream(chat()).collectList().block(Duration.ofSeconds(5));
        HttpHeaders headers = captured.get().headers();
        assertThat(headers.getFirst("X-Internal-Service-Id")).isEqualTo("inpatient-emr-service");
        assertThat(headers.getFirst("X-Internal-Service-Secret")).isEqualTo("secret-value");
    }

    private void assertStatus(HttpStatus status, String contentType, String body, Class<?> type, String message) {
        JointAiAdapter adapter = adapter(new AtomicReference<>(), status, contentType, body, "", "");
        assertThatThrownBy(() -> adapter.chatStream(chat()).collectList().block(Duration.ofSeconds(5)))
                .isInstanceOf(type)
                .isNotInstanceOf(WebClientResponseException.class)
                .satisfies(ex -> {
                    if (message != null) {
                        assertThat(ex).hasMessage(message);
                    }
                });
    }

    private JointAiAdapter adapter(
            AtomicReference<org.springframework.web.reactive.function.client.ClientRequest> captured,
            HttpStatus status,
            String contentType,
            String body,
            String serviceId,
            String serviceSecret
    ) {
        WebClient webClient = WebClient.builder().exchangeFunction(request -> {
            captured.set(request);
            ClientResponse.Builder response = ClientResponse.create(status)
                    .header(HttpHeaders.CONTENT_TYPE, contentType);
            if (body != null && !body.isEmpty()) {
                response.body(body);
            }
            return reactor.core.publisher.Mono.just(response.build());
        }).build();
        return new JointAiAdapter(null, objectMapper, webClient, serviceId, serviceSecret);
    }

    private static AiPort.AiChatRequest chat() {
        return new AiPort.AiChatRequest(
                "req-sse-01",
                AiPort.InpatientAiScene.EMR_CHAT,
                List.of(new AiPort.AiMessage("user", "请总结病程要点")),
                "v1"
        );
    }
}
