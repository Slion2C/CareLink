package com.carelink.inpatient.infrastructure.integration.joint;

import com.carelink.inpatient.infrastructure.integration.port.AiPort;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;

/**
 * AI-002。AI-001 的 SSE 由 WebClient 承担，不走 Feign。
 */
@FeignClient(
        name = "carelink-ai-internal",
        contextId = "aiInternal",
        url = "${carelink.ai-base-url}",
        configuration = JointFeignConfig.class
)
public interface AiInternalFeignClient {

    @PostMapping("/internal/v1/ai/structured")
    RemoteEnvelope<AiPort.AiStructuredResponse> structured(@RequestBody AiPort.AiStructuredRequest request);
}
