package com.carelink.inpatient.infrastructure.integration;

import com.carelink.inpatient.domain.exception.DomainExceptions;

import java.time.Duration;

/**
 * 单请求出站调用总预算：一个入站请求内所有出站调用（Feign/文件/缴费/通知/AI）
 * 共享同一截止时间，串行多调用不能各自吃满单次超时把线程拖到分钟级。
 *
 * <p>入站由 {@link OutboundBudgetFilter} 按
 * {@code carelink.integration.request-budget-ms}（默认 90s，覆盖单次 AI 60s 上限）
 * 开启；补偿扫描按单任务开启。预算耗尽后新出站调用直接失败（外部服务不可用），
 * 已开始的调用由 Feign 客户端把读/连接超时收敛到剩余预算，总耗时封顶。</p>
 */
public final class OutboundCallBudget {

    private static final ThreadLocal<Long> DEADLINE_NANOS = new ThreadLocal<>();

    private OutboundCallBudget() {
    }

    public static Scope begin(Duration budget) {
        Long previous = DEADLINE_NANOS.get();
        long millis = budget == null ? 0L : Math.max(1L, budget.toMillis());
        DEADLINE_NANOS.set(System.nanoTime() + millis * 1_000_000L);
        return new Scope(previous);
    }

    public static boolean active() {
        return DEADLINE_NANOS.get() != null;
    }

    /** 剩余预算毫秒；未开启返回 -1，已耗尽返回 0。 */
    public static long remainingMillis() {
        Long deadline = DEADLINE_NANOS.get();
        if (deadline == null) {
            return -1L;
        }
        return Math.max(0L, (deadline - System.nanoTime()) / 1_000_000L);
    }

    public static void checkOrThrow(String label) {
        if (active() && remainingMillis() <= 0L) {
            throw new DomainExceptions.ExternalServiceException(
                    "外部服务调用总预算已耗尽，未再发起" + (label == null ? "出站调用" : label));
        }
    }

    /** 把单次调用超时收敛到剩余预算；未开启预算时原样返回，耗尽时抛错。 */
    public static long capTimeoutMs(long configuredMs, String label) {
        checkOrThrow(label);
        long remaining = remainingMillis();
        if (remaining < 0L) {
            return configuredMs;
        }
        return Math.max(1L, Math.min(configuredMs, remaining));
    }

    public static final class Scope implements AutoCloseable {
        private final Long previous;
        private boolean closed;

        private Scope(Long previous) {
            this.previous = previous;
        }

        @Override
        public void close() {
            if (closed) {
                return;
            }
            closed = true;
            if (previous == null) {
                DEADLINE_NANOS.remove();
            } else {
                DEADLINE_NANOS.set(previous);
            }
        }
    }
}
