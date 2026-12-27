package com.carelink.inpatient.infrastructure.cache;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * 基础限流配置（carelink.rate-limit.*）：固定窗口，Redis 计数优先、本地计数兜底。
 *
 * <p>默认额度按演示/院内正常使用留足余量（前端轮询、批量只读不误伤），
 * 只拦异常高频：登录令牌签发按 IP 收紧（防口令/角色枚举刷取），AI 对话按 actor 收紧（模型成本）。
 * 健康检查与 actuator 不限流（见 RateLimitFilter 豁免清单）。
 */
@ConfigurationProperties(prefix = "carelink.rate-limit")
public class RateLimitProperties {

    private boolean enabled = true;
    /** 固定窗口长度。 */
    private Duration window = Duration.ofMinutes(1);
    /** 每 actor（已登录 userId）窗口内请求上限，覆盖 /api 与 /open。 */
    private int actorLimit = 600;
    /** 每 IP 窗口内请求上限（未登录与已登录都计；院内 NAT 共享出口故放宽）。 */
    private int ipLimit = 3000;
    /** 演示登录令牌签发每 IP 上限（防刷取）。 */
    private int authTokenIpLimit = 30;
    /** AI 对话/生成类端点每 actor 上限。 */
    private int aiActorLimit = 60;
    /**
     * 是否信任 X-Forwarded-For 首段作为客户端 IP。仅当后端只经可信反向代理
     * （compose 内 nginx）暴露时开启；后端端口直连公网时必须关闭，否则可伪造绕过 IP 限流。
     */
    private boolean trustForwardedFor = false;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public Duration getWindow() {
        return window;
    }

    public void setWindow(Duration window) {
        this.window = window;
    }

    public int getActorLimit() {
        return actorLimit;
    }

    public void setActorLimit(int actorLimit) {
        this.actorLimit = actorLimit;
    }

    public int getIpLimit() {
        return ipLimit;
    }

    public void setIpLimit(int ipLimit) {
        this.ipLimit = ipLimit;
    }

    public int getAuthTokenIpLimit() {
        return authTokenIpLimit;
    }

    public void setAuthTokenIpLimit(int authTokenIpLimit) {
        this.authTokenIpLimit = authTokenIpLimit;
    }

    public int getAiActorLimit() {
        return aiActorLimit;
    }

    public void setAiActorLimit(int aiActorLimit) {
        this.aiActorLimit = aiActorLimit;
    }

    public boolean isTrustForwardedFor() {
        return trustForwardedFor;
    }

    public void setTrustForwardedFor(boolean trustForwardedFor) {
        this.trustForwardedFor = trustForwardedFor;
    }
}
