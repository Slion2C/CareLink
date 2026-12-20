package com.carelink.inpatient.infrastructure.integration.port;

import com.carelink.inpatient.domain.exception.DomainExceptions;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;

/**
 * 站内通知防腐层，对接 COM-10。
 * 收件人是解析后的 userIds。params 只放展示参数，禁止放入病历原文。
 */
public interface NotificationPort {

    String TEMPLATE_INPATIENT_ADMISSION = "INPATIENT_ADMISSION";
    String TEMPLATE_NURSING_TASK = "NURSING_TASK";
    String TEMPLATE_EMR_REVIEW = "EMR_REVIEW";
    String TEMPLATE_INPATIENT_SETTLEMENT = "INPATIENT_SETTLEMENT";

    NotificationBatchResult sendBatch(
            List<String> userIds,
            String templateCode,
            Map<String, String> params,
            String bizType,
            String bizId,
            String idempotencyKey
    );

    /**
     * 兼容入口。通知键由模板、业务类型和业务编号确定性派生。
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
                IdempotencyKeys.fit(templateCode + ":" + bizType + ":" + biz));
    }

    record NotificationItem(String userId, String notificationId, OffsetDateTime createTime) {
    }

    record NotificationBatchResult(int acceptedCount, List<NotificationItem> items) {
        public NotificationBatchResult {
            items = items == null ? List.of() : List.copyOf(items);
        }
    }
}
