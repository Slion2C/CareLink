package com.carelink.inpatient.infrastructure.idempotency;

import java.time.Instant;
import java.util.Optional;

/**
 * 幂等结果存储。键空间是 (actor, operation, key)。
 *
 * <p>当前契约只覆盖单 JVM：{@link InMemoryIdempotencyStore} 把快照放在进程内 Map，
 * 同一三元组的互斥由 {@link IdempotencyGuard} 的固定分段锁完成。这个实现不能跨实例共享。
 *
 * <p>演进到 Redis 时，find 再 save 不能再分成两次往返。要先原子占位：{@code reserve}
 * 用 SET key NX PX 写入 requestHash 与 PENDING；业务成功后再 {@code complete} 写入结果。
 * 也可以把“比较 requestHash、拒绝同键异体、返回已完成结果”收成一段 Lua。
 * 非原子的 GET 再 SET 在多实例下仍会双执行。
 */
public interface IdempotencyStore {

    Optional<IdempotencyRecord> find(String actor, String operation, String key, Instant now);

    void save(IdempotencyRecord record);
}
