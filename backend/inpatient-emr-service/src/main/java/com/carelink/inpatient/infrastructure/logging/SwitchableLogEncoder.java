package com.carelink.inpatient.infrastructure.logging;

import ch.qos.logback.classic.PatternLayout;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.ThrowableProxyUtil;
import ch.qos.logback.core.encoder.EncoderBase;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.carelink.inpatient.infrastructure.json.SharedObjectMapper;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 可切换日志编码器（零新依赖，Jackson 已在类路径）：
 * {@code CARELINK_LOG_FORMAT=text}（默认）输出与既有
 * {@code logging.pattern.console} 完全一致的文本格式；
 * {@code =json} 每行一条 JSON，含 timestamp/level/logger/thread/message/
 * traceId/完整 MDC/异常堆栈，便于日志采集系统解析。
 * 未知格式值回落 text，避免配错导致日志不可读。
 */
public class SwitchableLogEncoder extends EncoderBase<ILoggingEvent> {

    public static final String DEFAULT_PATTERN =
            "%d{yyyy-MM-dd HH:mm:ss.SSS} %-5level [%thread] [%X{traceId:-}] %logger{36} - %msg%n";

    private final ObjectMapper objectMapper = SharedObjectMapper.INSTANCE;
    private String format = "text";
    private String pattern = DEFAULT_PATTERN;
    private PatternLayout textLayout;

    public void setFormat(String format) {
        this.format = format == null ? "text" : format.trim().toLowerCase();
    }

    public void setPattern(String pattern) {
        if (pattern != null && !pattern.isBlank()) {
            this.pattern = pattern;
        }
    }

    boolean jsonMode() {
        return "json".equals(format);
    }

    @Override
    public void start() {
        textLayout = new PatternLayout();
        textLayout.setContext(getContext());
        textLayout.setPattern(pattern);
        textLayout.start();
        super.start();
    }

    @Override
    public void stop() {
        if (textLayout != null) {
            textLayout.stop();
        }
        super.stop();
    }

    @Override
    public byte[] headerBytes() {
        return new byte[0];
    }

    @Override
    public byte[] footerBytes() {
        return new byte[0];
    }

    @Override
    public byte[] encode(ILoggingEvent event) {
        if (!jsonMode()) {
            if (textLayout == null) {
                start();
            }
            return textLayout.doLayout(event).getBytes(StandardCharsets.UTF_8);
        }
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("timestamp", Instant.ofEpochMilli(event.getTimeStamp()).toString());
        fields.put("level", event.getLevel() == null ? null : event.getLevel().toString());
        fields.put("logger", event.getLoggerName());
        fields.put("thread", event.getThreadName());
        fields.put("message", event.getFormattedMessage());
        Map<String, String> mdc = event.getMDCPropertyMap();
        fields.put("traceId", mdc == null ? null : mdc.get("traceId"));
        fields.put("mdc", mdc == null ? Map.of() : new LinkedHashMap<>(mdc));
        if (event.getThrowableProxy() != null) {
            fields.put("exception", event.getThrowableProxy().getClassName());
            fields.put("stackTrace", ThrowableProxyUtil.asString(event.getThrowableProxy()));
        }
        try {
            return (objectMapper.writeValueAsString(fields) + "\n")
                    .getBytes(StandardCharsets.UTF_8);
        } catch (JsonProcessingException ex) {
            // JSON 编码失败也不能丢日志：回落文本格式。
            if (textLayout == null) {
                start();
            }
            return textLayout.doLayout(event).getBytes(StandardCharsets.UTF_8);
        }
    }
}
