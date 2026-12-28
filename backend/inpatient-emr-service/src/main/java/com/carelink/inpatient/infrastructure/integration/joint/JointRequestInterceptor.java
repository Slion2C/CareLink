package com.carelink.inpatient.infrastructure.integration.joint;

import com.carelink.inpatient.infrastructure.security.ActorContext;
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
 */
public final class JointRequestInterceptor implements RequestInterceptor {

    private final String serviceId;
    private final String serviceSecret;
    private final String serviceToken;
    private final Clock clock;

    public JointRequestInterceptor(String serviceId, String serviceSecret) {
        this(serviceId, serviceSecret, null, Clock.systemUTC());
    }

    public JointRequestInterceptor(String serviceId, String serviceSecret, String serviceToken) {
        this(serviceId, serviceSecret, serviceToken, Clock.systemUTC());
    }

    public JointRequestInterceptor(String serviceId, String serviceSecret, Clock clock) {
        this(serviceId, serviceSecret, null, clock);
    }

    public JointRequestInterceptor(String serviceId, String serviceSecret, String serviceToken, Clock clock) {
        this.serviceId = serviceId;
        this.serviceSecret = serviceSecret;
        this.serviceToken = serviceToken;
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    @Override
    public void apply(RequestTemplate template) {
        JointOutboundHeaders.apply(template::header, serviceId, serviceSecret, serviceToken,
                com.carelink.inpatient.infrastructure.security.TraceContext.currentTraceId());
        // 患者查询补操作人头（第二阶段清单）：路径含 /patients/ 且当前有登录操作人时附带，
        // 显式 @RequestHeader 已传的（本人校验）不覆盖。
        String path = template.path() == null ? "" : template.path();
        if (path.contains("/patients/")
                && !template.headers().containsKey(JointOutboundHeaders.HEADER_ACTOR_USER_ID)) {
            ActorContext.currentActor().ifPresent(actor -> {
                if (actor.userId() != null && !actor.userId().isBlank()) {
                    template.header(JointOutboundHeaders.HEADER_ACTOR_USER_ID, actor.userId());
                }
            });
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
}
