package com.carelink.inpatient.infrastructure.persistence;

import com.carelink.inpatient.application.port.AuditPort;
import com.carelink.inpatient.infrastructure.persistence.entity.AuditLogEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.AuditLogMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.time.ZoneOffset;

/**
 * {@link AuditPort} 的落库实现（P2 替代原 StubAuditPort 内存桩，local-stub 与
 * joint 两种模式共用：审计是住院域本地能力，不走余组通知接口）。
 *
 * <p>审计失败不阻断主流程：事件字段缺失或落库异常只打 WARN 日志后吞没，
 * 绝不向业务调用方抛异常。代价是审计为尽力而为（best-effort），不是强一致
 * 审计；与调用方同事务时业务回滚会连带回滚审计行。事件不得携带病历原文。
 */
@Component
public class DbAuditPort implements AuditPort {

    private static final Logger log = LoggerFactory.getLogger(DbAuditPort.class);

    private final AuditLogMapper auditLogMapper;

    public DbAuditPort(AuditLogMapper auditLogMapper) {
        this.auditLogMapper = auditLogMapper;
    }

    @Override
    public void log(AuditEvent event) {
        try {
            if (event == null
                    || isBlank(event.actorId())
                    || isBlank(event.action())
                    || isBlank(event.bizType())
                    || isBlank(event.bizId())
                    || isBlank(event.traceId())
                    || event.occurredAt() == null) {
                log.warn("审计事件字段缺失，已丢弃 action={} bizType={} bizId={}",
                        event == null ? null : event.action(),
                        event == null ? null : event.bizType(),
                        event == null ? null : event.bizId());
                return;
            }
            AuditLogEntity entity = new AuditLogEntity();
            entity.setActorId(truncate(event.actorId(), 64));
            entity.setAction(truncate(event.action(), 64));
            entity.setBizType(truncate(event.bizType(), 32));
            entity.setBizId(truncate(event.bizId(), 64));
            entity.setTraceId(truncate(event.traceId(), 64));
            entity.setOccurredAt(LocalDateTime.ofInstant(event.occurredAt().toInstant(), ZoneOffset.UTC));
            auditLogMapper.insert(entity);
        } catch (RuntimeException ex) {
            // 审计落库失败只告警，不阻断主流程（见类注释的 best-effort 口径）。
            log.warn("审计落库失败，已忽略 action={} bizType={} bizId={} error={}",
                    event == null ? null : event.action(),
                    event == null ? null : event.bizType(),
                    event == null ? null : event.bizId(),
                    ex.toString());
        }
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private static String truncate(String value, int maxLength) {
        String trimmed = value.trim();
        return trimmed.length() <= maxLength ? trimmed : trimmed.substring(0, maxLength);
    }
}
