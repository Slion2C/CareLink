package com.carelink.inpatient.infrastructure.integration.stub;

import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.integration.port.IdempotencyKeys;
import com.carelink.inpatient.infrastructure.integration.port.NotificationPort;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Component
@ConditionalOnProperty(name = "carelink.integration.mode", havingValue = "local-stub", matchIfMissing = true)
public class StubNotificationPort implements NotificationPort {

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
        if (templateCode == null || templateCode.isBlank() || bizType == null || bizType.isBlank()) {
            throw new DomainExceptions.ValidationException("通知缺少模板或业务类型");
        }
        if (userIds == null) {
            throw new DomainExceptions.ValidationException("通知收件人不能为空");
        }
        Set<String> unique = new LinkedHashSet<>();
        for (String userId : userIds) {
            if (userId != null && !userId.isBlank()) {
                unique.add(userId);
            }
        }
        if (unique.isEmpty()) {
            throw new DomainExceptions.ValidationException("通知收件人不能为空");
        }
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        List<NotificationItem> items = new ArrayList<>();
        int index = 1;
        for (String userId : unique) {
            items.add(new NotificationItem(userId, "NT-" + index++, now));
        }
        return new NotificationBatchResult(unique.size(), items);
    }
}
