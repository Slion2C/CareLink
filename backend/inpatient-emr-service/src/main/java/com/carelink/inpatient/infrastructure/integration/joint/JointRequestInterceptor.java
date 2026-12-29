package com.carelink.inpatient.infrastructure.integration.joint;

import com.carelink.inpatient.infrastructure.security.ActorContext;
import com.carelink.inpatient.infrastructure.security.BearerTokenContext;
import com.carelink.inpatient.infrastructure.security.InternalHmacSigner;
import feign.RequestInterceptor;
import feign.RequestTemplate;

import java.time.Clock;

/**
 * 所有 Feign 出站请求透传追踪号，并在配置完整时附带内部服务标识与 HMAC 签名。
 * 签名头（X-Internal-Timestamp / X-Internal-Signature）只要配置了内部服务密钥
 * 就始终附带，不受入站验签开关（carelink.integration.internal-hmac-enabled）
 * 影响：对方未开启验签时忽略多余头，开启后可直接验签，无需沈组再改代码。
 * 规范串见 {@link InternalHmacSigner}；path 取解析后的实际路径与查询串。
 * 余组客户端可按开关透传当前登录用户 Authorization: Bearer（仅 /api/v1/**），
 * /internal/** 绝不转发用户 Bearer。李组客户端例外：李组接口认服务凭据
 * Authorization: Bearer（目录/药品与检查两份凭据按接口选），同时保留
 * X-Service-Token 同值兼容；发的是李组分配的服务凭据，不是用户令牌。
 */
public final class JointRequestInterceptor implements RequestInterceptor {

    private final String serviceId;
    private final String serviceSecret;
    private final String serviceToken;
    /** 李组检查凭据（推送/取消/报告类）；非李组客户端为 null。 */
    private final String liExamToken;
    private final Clock clock;
    private final boolean forwardUserBearer;

    public JointRequestInterceptor(String serviceId, String serviceSecret) {
        this(serviceId, serviceSecret, null, null, Clock.systemUTC(), false);
    }

    public JointRequestInterceptor(String serviceId, String serviceSecret, String serviceToken) {
        this(serviceId, serviceSecret, serviceToken, null, Clock.systemUTC(), false);
    }

    public JointRequestInterceptor(String serviceId, String serviceSecret, Clock clock) {
        this(serviceId, serviceSecret, null, null, clock, false);
    }

    public JointRequestInterceptor(String serviceId, String serviceSecret, String serviceToken, Clock clock) {
        this(serviceId, serviceSecret, serviceToken, null, clock, false);
    }

    public JointRequestInterceptor(String serviceId, String serviceSecret, String serviceToken,
                                   boolean forwardUserBearer) {
        this(serviceId, serviceSecret, serviceToken, null, Clock.systemUTC(), forwardUserBearer);
    }

    /**
     * 李组客户端：serviceToken 为目录/药品凭据（CARELINK_LI_SERVICE_TOKEN），
     * liExamToken 为检查凭据（CARELINK_LI_EXAM_TOKEN，推送/取消/报告类）；
     * 检查凭据未配置时回落目录凭据，兼容单凭据部署。
     */
    public JointRequestInterceptor(String serviceId, String serviceSecret, String serviceToken,
                                   String liExamToken) {
        this(serviceId, serviceSecret, serviceToken, liExamToken, Clock.systemUTC(), false);
    }

    public JointRequestInterceptor(String serviceId, String serviceSecret, String serviceToken,
                                   String liExamToken, Clock clock, boolean forwardUserBearer) {
        this.serviceId = serviceId;
        this.serviceSecret = serviceSecret;
        this.serviceToken = serviceToken;
        this.liExamToken = liExamToken;
        this.clock = clock == null ? Clock.systemUTC() : clock;
        this.forwardUserBearer = forwardUserBearer;
    }

    @Override
    public void apply(RequestTemplate template) {
        String path = template.path() == null ? "" : template.path();
        String selectedToken = selectServiceToken(path);
        JointOutboundHeaders.apply(template::header, serviceId, serviceSecret, selectedToken,
                com.carelink.inpatient.infrastructure.security.TraceContext.currentTraceId());
        // 李组接口认 Authorization: Bearer <服务凭据>（2026-12-28 联调实测，
        // 只发 X-Service-Token 会 401）；X-Service-Token 同值保留兼容。
        // 仅李组路径发送，绝不把服务凭据 Bearer 发往余组，也不转发用户令牌。
        if (path.contains("/internal/li/")
                && selectedToken != null && !selectedToken.isBlank()
                && !template.headers().containsKey(JointOutboundHeaders.HEADER_AUTHORIZATION)) {
            template.header(JointOutboundHeaders.HEADER_AUTHORIZATION,
                    "Bearer " + selectedToken.trim());
        }
        // 患者查询与文件接口补操作人头（第二阶段清单）：显式 @RequestHeader 已传的不覆盖。
        boolean needsActor = path.contains("/patients/") || path.contains("/files")
                || path.contains("/registration/orders");
        if (needsActor
                && !template.headers().containsKey(JointOutboundHeaders.HEADER_ACTOR_USER_ID)) {
            ActorContext.currentActor().ifPresent(actor -> {
                if (actor.userId() != null && !actor.userId().isBlank()) {
                    template.header(JointOutboundHeaders.HEADER_ACTOR_USER_ID, actor.userId());
                }
            });
        }
        // 仅余组客户端且 /api/v1/** 透传当前登录用户 Bearer；用户令牌绝不转发李组。
        if (forwardUserBearer
                && path.startsWith("/api/v1/")
                && !template.headers().containsKey(JointOutboundHeaders.HEADER_AUTHORIZATION)) {
            String bearer = BearerTokenContext.current();
            if (bearer != null && !bearer.isBlank()) {
                template.header(JointOutboundHeaders.HEADER_AUTHORIZATION, bearer);
            }
        }
        if (serviceSecret == null || serviceSecret.isBlank()) {
            return;
        }
        long timestamp = clock.instant().getEpochSecond();
        String pathWithQuery = template.path()
                + (template.queryLine() == null ? "" : template.queryLine());
        String signature = InternalHmacSigner.sign(
                serviceSecret, template.method(), pathWithQuery, timestamp, serviceId, template.body());
        if (signature != null) {
            template.header(InternalHmacSigner.HEADER_TIMESTAMP, Long.toString(timestamp));
            template.header(InternalHmacSigner.HEADER_SIGNATURE, signature);
        }
    }

    /**
     * 按接口选李组凭据：检查执行/报告/检验/诊断建议用检查凭据，
     * 目录（medical-technologies）与药品（drugs）用目录凭据；
     * 非李组路径恒用 serviceToken（余组令牌），不串组。
     */
    private String selectServiceToken(String path) {
        if (!path.contains("/internal/li/")) {
            return serviceToken;
        }
        boolean examPath = path.contains("/exam-executions")
                || path.contains("/exam-reports")
                || path.contains("/lis-results")
                || path.contains("/exam-requests/")
                || path.contains("/exam-orders/");
        if (examPath && liExamToken != null && !liExamToken.isBlank()) {
            return liExamToken;
        }
        return serviceToken;
    }
}
