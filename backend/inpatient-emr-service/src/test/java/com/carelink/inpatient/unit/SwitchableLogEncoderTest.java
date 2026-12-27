package com.carelink.inpatient.unit;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.LoggingEvent;
import com.carelink.inpatient.infrastructure.logging.SwitchableLogEncoder;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * P2 日志结构化：默认 text 保持既有格式，json 每行一条含
 * timestamp/level/logger/thread/message/traceId/MDC/堆栈，未知格式回落 text。
 */
class SwitchableLogEncoderTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    private LoggingEvent event(Throwable throwable) {
        LoggerContext context = (LoggerContext) LoggerFactory.getILoggerFactory();
        LoggingEvent event = new LoggingEvent(
                SwitchableLogEncoderTest.class.getName(),
                context.getLogger("com.carelink.inpatient.TestLogger"),
                Level.WARN, "外部服务调用失败 {}", throwable, new Object[]{"503"});
        event.setThreadName("test-thread");
        event.setMDCPropertyMap(Map.of("traceId", "trace-123", "actorId", "42"));
        return event;
    }

    private SwitchableLogEncoder encoder(String format) {
        SwitchableLogEncoder encoder = new SwitchableLogEncoder();
        encoder.setContext((LoggerContext) LoggerFactory.getILoggerFactory());
        encoder.setFormat(format);
        encoder.start();
        return encoder;
    }

    @Test
    void textFormatKeepsExistingPattern() {
        String line = new String(encoder("text").encode(event(null)), StandardCharsets.UTF_8);
        assertThat(line)
                .contains("WARN")
                .contains("[test-thread]")
                .contains("[trace-123]")
                .contains("外部服务调用失败 503")
                .endsWith("\n");
        assertThat(line.trim()).doesNotStartWith("{");
    }

    @Test
    void unknownFormatFallsBackToText() {
        String line = new String(encoder("yaml").encode(event(null)), StandardCharsets.UTF_8);
        assertThat(line.trim()).doesNotStartWith("{");
        assertThat(line).contains("外部服务调用失败 503");
    }

    @Test
    void jsonFormatContainsStructuredFieldsAndStackTrace() throws Exception {
        String line = new String(
                encoder("json").encode(event(new IllegalStateException("上游超时"))),
                StandardCharsets.UTF_8);
        assertThat(line).endsWith("\n");
        JsonNode json = objectMapper.readTree(line);
        assertThat(json.get("timestamp").asText()).isNotBlank();
        assertThat(json.get("level").asText()).isEqualTo("WARN");
        assertThat(json.get("logger").asText()).isEqualTo("com.carelink.inpatient.TestLogger");
        assertThat(json.get("thread").asText()).isEqualTo("test-thread");
        assertThat(json.get("message").asText()).isEqualTo("外部服务调用失败 503");
        assertThat(json.get("traceId").asText()).isEqualTo("trace-123");
        assertThat(json.get("mdc").get("actorId").asText()).isEqualTo("42");
        assertThat(json.get("exception").asText()).isEqualTo("java.lang.IllegalStateException");
        assertThat(json.get("stackTrace").asText())
                .contains("IllegalStateException")
                .contains("上游超时");
    }

    @Test
    void jsonFormatWithoutThrowableOmitsStackTrace() throws Exception {
        JsonNode json = objectMapper.readTree(
                new String(encoder("JSON").encode(event(null)), StandardCharsets.UTF_8));
        assertThat(json.has("stackTrace")).isFalse();
        assertThat(json.get("traceId").asText()).isEqualTo("trace-123");
    }
}
