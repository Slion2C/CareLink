package com.carelink.inpatient.infrastructure.integration.stub;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 本地模拟联调模式可选真实 OpenAI 兼容 AI 配置。API Key 仅由环境变量注入，禁止入码或打印。
 */
@Component
@ConfigurationProperties(prefix = "carelink.local-ai")
public class LocalAiProperties {

    private boolean enabled = false;
    private String baseUrl = "https://api.deepseek.com/v1";
    private String apiKey = "";
    private String model = "deepseek-chat";
    private long timeoutMs = 25000L;
    private double temperature = 0.2d;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public String getBaseUrl() {
        return baseUrl;
    }

    public void setBaseUrl(String baseUrl) {
        this.baseUrl = baseUrl;
    }

    public String getApiKey() {
        return apiKey;
    }

    public void setApiKey(String apiKey) {
        this.apiKey = apiKey;
    }

    public String getModel() {
        return model;
    }

    public void setModel(String model) {
        this.model = model;
    }

    public long getTimeoutMs() {
        return timeoutMs;
    }

    public void setTimeoutMs(long timeoutMs) {
        this.timeoutMs = timeoutMs;
    }

    public double getTemperature() {
        return temperature;
    }

    public void setTemperature(double temperature) {
        this.temperature = temperature;
    }

    @Override
    public String toString() {
        String keyState = apiKey == null || apiKey.isBlank() ? "<empty>" : "***";
        return "LocalAiProperties{"
                + "enabled=" + enabled
                + ", baseUrl='" + baseUrl + '\''
                + ", apiKey='" + keyState + '\''
                + ", model='" + model + '\''
                + ", timeoutMs=" + timeoutMs
                + ", temperature=" + temperature
                + '}';
    }
}
