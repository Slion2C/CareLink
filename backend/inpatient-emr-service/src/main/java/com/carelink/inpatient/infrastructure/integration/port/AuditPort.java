package com.carelink.inpatient.infrastructure.integration.port;

import java.time.OffsetDateTime;

/**
 * 住院域本地审计端口。首期不走余组通知接口。事件不得携带病历原文。
 */
public interface AuditPort {

    void log(AuditEvent event);

    record AuditEvent(
            String actorId,
            String action,
            String bizType,
            String bizId,
            String traceId,
            OffsetDateTime occurredAt
    ) {
    }
}
