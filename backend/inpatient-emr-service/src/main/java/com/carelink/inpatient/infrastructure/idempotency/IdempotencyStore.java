package com.carelink.inpatient.infrastructure.idempotency;

import java.time.Instant;
import java.util.Optional;

/**
 * 幂等结果存储。键空间是 (actor, operation, key)。
 *
 * <p>生产实现 {@link DbIdempotencyStore} 把快照落库（V15，24h 过期清理），
 * 进程内内存层作快路径；同一三元组的互斥由 {@link IdempotencyGuard} 的分段锁完成，
 * 跨实例同键并发由 DB 唯一键兜底。
 */
public interface IdempotencyStore {

    Optional<IdempotencyRecord> find(String actor, String operation, String key, Instant now);

    void save(IdempotencyRecord record);
}
