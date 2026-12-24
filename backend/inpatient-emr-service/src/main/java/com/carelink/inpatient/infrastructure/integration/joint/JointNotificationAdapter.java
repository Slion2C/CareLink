package com.carelink.inpatient.infrastructure.integration.joint;

import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.integration.port.IdempotencyKeys;
import com.carelink.inpatient.infrastructure.integration.port.NotificationPort;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * COM-10 站内通知 joint 适配器。
 * 已知模板（沈组 4 模板 + 退方 RX_REJECTED/RX_RETURNED）原样发送；未知模板映射到余组已有
 * NURSING_TASK 并在 params 保留 originalTemplateCode；已知模板被余组明确拒绝（403/404，
 * 如模板未注册）时降级用 NURSING_TASK 重发一次，仍失败则返回 acceptedCount=0 不崩主流程。
 * 外部故障（424，结果未知）不重试，避免重复通知。
 */
@Component
@ConditionalOnProperty(name = "carelink.integration.mode", havingValue = "joint")
public class JointNotificationAdapter implements NotificationPort {

    private static final Logger log = LoggerFactory.getLogger(JointNotificationAdapter.class);

    private static final Set<String> KNOWN_TEMPLATES = Set.of(
            TEMPLATE_INPATIENT_ADMISSION,
            TEMPLATE_NURSING_TASK,
            TEMPLATE_EMR_REVIEW,
            TEMPLATE_INPATIENT_SETTLEMENT,
            TEMPLATE_RX_REJECTED,
            TEMPLATE_RX_RETURNED
    );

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
        String template = templateCode == null ? "" : templateCode.trim();
        Map<String, String> safeParams = params == null ? Map.of() : params;
        if (!KNOWN_TEMPLATES.contains(template)) {
            Map<String, String> mapped = new LinkedHashMap<>(safeParams);
            mapped.putIfAbsent("originalTemplateCode", template);
            log.warn("通知模板 {} 未在已知清单，降级映射为 {} bizType={} bizId={}",
                    template, TEMPLATE_NURSING_TASK, bizType, bizId);
            return send(userIds, TEMPLATE_NURSING_TASK, mapped, bizType, bizId, idempotencyKey);
        }
        try {
            return send(userIds, template, safeParams, bizType, bizId, idempotencyKey);
        } catch (DomainExceptions.AccessDeniedForResourceException
                 | DomainExceptions.ResourceNotFoundException ex) {
            if (TEMPLATE_NURSING_TASK.equals(template)) {
                throw ex;
            }
            log.warn("通知模板 {} 被余组拒绝（{}），降级为 {} 重发 bizType={} bizId={}",
                    template, ex.getMessage(), TEMPLATE_NURSING_TASK, bizType, bizId);
            Map<String, String> mapped = new LinkedHashMap<>(safeParams);
            mapped.putIfAbsent("originalTemplateCode", template);
            try {
                return send(userIds, TEMPLATE_NURSING_TASK, mapped, bizType, bizId,
                        IdempotencyKeys.fit(idempotencyKey + ":fallback"));
            } catch (RuntimeException fallbackEx) {
                log.warn("通知降级发送仍失败，返回未受理不阻断主流程 bizType={} bizId={}: {}",
                        bizType, bizId, fallbackEx.getMessage());
                return new NotificationBatchResult(0, List.of());
            }
        }
    }

    private NotificationBatchResult send(
            List<String> userIds,
            String templateCode,
            Map<String, String> params,
            String bizType,
            String bizId,
            String idempotencyKey
    ) {
        RemoteEnvelope<NotificationBatchResult> envelope = common.sendNotification(
                idempotencyKey,
                new CommonInternalFeignClient.NotificationRequest(userIds, templateCode, params, bizType, bizId)
        );
        return JointErrorMapper.unwrap(envelope.code(), envelope.message(), envelope.data());
    }
}
