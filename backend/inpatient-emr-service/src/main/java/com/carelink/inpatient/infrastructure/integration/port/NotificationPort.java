package com.carelink.inpatient.infrastructure.integration.port;

import com.carelink.inpatient.domain.exception.DomainExceptions;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 站内通知防腐层，对接 COM-10。
 * 收件人是解析后的 userIds。params 只放展示参数，禁止放入病历原文。
 */
public interface NotificationPort {

    String TEMPLATE_INPATIENT_ADMISSION = "INPATIENT_ADMISSION";
    String TEMPLATE_NURSING_TASK = "NURSING_TASK";
    String TEMPLATE_EMR_REVIEW = "EMR_REVIEW";
    String TEMPLATE_INPATIENT_SETTLEMENT = "INPATIENT_SETTLEMENT";
    /** 退方通知（余组已注册模板）：药房拒绝用 RX_REJECTED，退回用 RX_RETURNED，bizType 均为 PRESCRIPTION。 */
    String TEMPLATE_RX_REJECTED = "RX_REJECTED";
    String TEMPLATE_RX_RETURNED = "RX_RETURNED";
    String BIZ_TYPE_PRESCRIPTION = "PRESCRIPTION";

    NotificationBatchResult sendBatch(
            List<String> userIds,
            String templateCode,
            Map<String, String> params,
            String bizType,
            String bizId,
            String idempotencyKey
    );

    /**
     * 兼容入口。幂等键带事件唯一成分（UUID），同一业务的重复通知（如医嘱再次驳回、
     * 处方再次退回）不会被余组按同键重放/冲突；单次调用内的网络重试仍由调用方显式传键保证。
     */
    default NotificationBatchResult sendBatch(
            List<String> userIds,
            String templateCode,
            Map<String, String> params,
            String bizType,
            String bizId
    ) {
        if (templateCode == null || bizType == null) {
            throw new DomainExceptions.ValidationException("通知请求不能为空");
        }
        String biz = bizId == null ? "" : bizId;
        return sendBatch(userIds, templateCode, params, bizType, bizId,
                IdempotencyKeys.fit(templateCode + ":" + bizType + ":" + biz + ":"
                        + UUID.randomUUID().toString().replace("-", "")));
    }

    record NotificationItem(String userId, String notificationId, OffsetDateTime createTime) {
    }

    record NotificationBatchResult(int acceptedCount, List<NotificationItem> items) {
        public NotificationBatchResult {
            items = items == null ? List.of() : List.copyOf(items);
        }
    }
}
