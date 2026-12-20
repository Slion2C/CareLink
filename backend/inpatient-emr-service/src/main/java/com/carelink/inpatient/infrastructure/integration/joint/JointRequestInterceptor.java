package com.carelink.inpatient.infrastructure.integration.joint;

import feign.RequestInterceptor;
import feign.RequestTemplate;

/**
 * 所有 Feign 出站请求透传追踪号，并在配置完整时附带内部服务标识。
 */
public final class JointRequestInterceptor implements RequestInterceptor {

    private final String serviceId;
    private final String serviceSecret;

    public JointRequestInterceptor(String serviceId, String serviceSecret) {
        this.serviceId = serviceId;
        this.serviceSecret = serviceSecret;
    }

    @Override
    public void apply(RequestTemplate template) {
        JointOutboundHeaders.apply(template::header, serviceId, serviceSecret);
    }
}
