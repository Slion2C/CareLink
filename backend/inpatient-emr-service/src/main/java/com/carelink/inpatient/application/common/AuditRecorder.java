package com.carelink.inpatient.application.common;

import com.carelink.inpatient.application.port.AuditPort;
import com.carelink.inpatient.infrastructure.security.ActorContext;
import com.carelink.inpatient.infrastructure.security.TraceContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;

/**
 * 关键写操作审计记录器（P2）：为 application 服务补齐 AuditPort 事件的
 * 操作者/追踪号/发生时间，调用点只需给动作编码与业务对象。
 *
 * <p>接入方式仿 DischargeService.setCompensationEnqueuer 的可选 setter 注入：
 * 服务字段默认 {@link #noop()}，生产由 Spring 注入本 Bean，手动构造的单测
 * 无需改构造器。审计失败不阻断主流程：本类再兜一层异常捕获并打 WARN
 * （落库实现 DbAuditPort 本身也不抛异常，双保险防未来实现变更）。
 *
 * <p>动作编码约定（大写下划线）：ADMISSION_ACCEPT 入院接收、
 * DISCHARGE_COMPLETE 出院完成、ORDER_SUBMIT 医嘱提交、
 * EMR_SIGN 病历签署、CHARGE_SUBMIT 费用结算提交、
 * ASSISTANT_CONFIRM 助手确认执行。事件不携带病历原文/患者姓名。
 */
@Component
public class AuditRecorder {

    private static final Logger log = LoggerFactory.getLogger(AuditRecorder.class);
    private static final AuditRecorder NOOP = new AuditRecorder(null, Clock.systemUTC());

    private final AuditPort auditPort;
    private final Clock clock;

    public AuditRecorder(AuditPort auditPort, Clock clock) {
        this.auditPort = auditPort;
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    /** 无审计实现时的空记录器（手动构造单测/未注入场景），record 为 no-op。 */
    public static AuditRecorder noop() {
        return NOOP;
    }

    /**
     * 记录一次关键写操作。bizId 为空时跳过（无业务对象可挂审计）；
     * 无登录上下文时操作者记 SYSTEM。
     */
    public void record(String action, String bizType, Object bizId) {
        if (auditPort == null || bizId == null || String.valueOf(bizId).isBlank()) {
            return;
        }
        try {
            String actorId = ActorContext.currentActor()
                    .map(actor -> actor.userId())
                    .filter(id -> id != null && !id.isBlank())
                    .orElse("SYSTEM");
            auditPort.log(new AuditPort.AuditEvent(
                    actorId,
                    action,
                    bizType,
                    String.valueOf(bizId),
                    TraceContext.currentTraceId(),
                    OffsetDateTime.now(clock.withZone(ZoneOffset.UTC))));
        } catch (RuntimeException ex) {
            log.warn("审计记录失败，已忽略 action={} bizType={} bizId={} error={}",
                    action, bizType, bizId, ex.toString());
        }
    }
}
