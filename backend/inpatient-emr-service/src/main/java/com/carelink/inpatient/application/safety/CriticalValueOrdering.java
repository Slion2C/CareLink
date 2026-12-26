package com.carelink.inpatient.application.safety;

import com.carelink.inpatient.infrastructure.persistence.entity.CriticalValueAlertEntity;

import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.List;

/**
 * 危急值统一队列排序（危急值队列页为准，助手工具/交接班告警/紧急播报共用，
 * 禁止各处自写上报时间倒序，否则最早上报、已超时升级的告警会被新上报沉底）：
 * 已升级/超时未签收优先 → 其余未签收 → 已签收/已关闭沉底；
 * 同级按签收截止升序（无截止沉底）→ 上报时间升序 → 编号升序。
 * 超时以服务端 UTC 时钟判定，不依赖数据库时区与升级任务是否已跑。
 */
public final class CriticalValueOrdering {

    static final String UNACKED = "UNACKED";

    private CriticalValueOrdering() {
    }

    public static Comparator<CriticalValueAlertEntity> queueComparator(LocalDateTime now) {
        return Comparator
                .comparingInt((CriticalValueAlertEntity row) -> queueTier(row, now))
                .thenComparing(CriticalValueAlertEntity::getDeadlineAt,
                        Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparing(CriticalValueAlertEntity::getReportedAt,
                        Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparing(CriticalValueAlertEntity::getId,
                        Comparator.nullsLast(Comparator.naturalOrder()));
    }

    /** 就地按队列顺序排序并返回原列表；now 为服务端 UTC 当前时间。 */
    public static List<CriticalValueAlertEntity> sortQueue(
            List<CriticalValueAlertEntity> rows, LocalDateTime now) {
        rows.sort(queueComparator(now));
        return rows;
    }

    static int queueTier(CriticalValueAlertEntity row, LocalDateTime now) {
        if (!UNACKED.equals(row.getStatus())) {
            return 2;
        }
        boolean escalated = row.getEscalated() != null && row.getEscalated() != 0;
        boolean overdue = row.getDeadlineAt() != null && now != null && row.getDeadlineAt().isBefore(now);
        return escalated || overdue ? 0 : 1;
    }
}
