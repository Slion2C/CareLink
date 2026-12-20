package com.carelink.inpatient.infrastructure.integration.joint;

import com.carelink.inpatient.infrastructure.integration.port.IdempotencyKeys;
import com.carelink.inpatient.infrastructure.integration.port.NotificationPort;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

@Component
@ConditionalOnProperty(name = "carelink.integration.mode", havingValue = "joint")
public class JointNotificationAdapter implements NotificationPort {

    private final CommonInternalFeignClient common;

    public JointNotificationAdapter(CommonInternalFeignClient common) {
        this.common = common;
    }

    @Override
    public NotificationBatchResult sendBatch(
            List<String> userIds,
            String templateCode,
            Map<String, String> params,
            String bizType,
            String bizId,
            String idempotencyKey
    ) {
        IdempotencyKeys.requireValid(idempotencyKey);
        RemoteEnvelope<NotificationBatchResult> envelope = common.sendNotification(
                idempotencyKey,
                new CommonInternalFeignClient.NotificationRequest(userIds, templateCode, params, bizType, bizId)
        );
        return JointErrorMapper.unwrap(envelope.code(), envelope.message(), envelope.data());
    }
}
