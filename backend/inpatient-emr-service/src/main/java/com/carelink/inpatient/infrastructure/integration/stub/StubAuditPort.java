package com.carelink.inpatient.infrastructure.integration.stub;

import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.integration.port.AuditPort;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 住院域本地审计。事件不携带病历原文，必填字段缺失时拒绝记入。
 */
@Component
public class StubAuditPort implements AuditPort {

    private final CopyOnWriteArrayList<AuditEvent> events = new CopyOnWriteArrayList<>();

    @Override
    public void log(AuditEvent event) {
        if (event == null
                || isBlank(event.actorId())
                || isBlank(event.action())
                || isBlank(event.bizType())
                || isBlank(event.bizId())
                || isBlank(event.traceId())
                || event.occurredAt() == null) {
            throw new DomainExceptions.ValidationException("审计事件缺少操作者、动作、业务对象、追踪号或发生时间");
        }
        events.add(event);
    }

    public List<AuditEvent> events() {
        return List.copyOf(events);
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
