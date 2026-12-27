package com.carelink.inpatient.infrastructure.idempotency;

import java.time.Instant;
import java.util.Optional;

/**
 * 幂等结果存储。键空间是 (actor, operation, key)，operation 必须含目标实体标识
 * （如 {@code D-01:<encounterId>}、{@code charge.submit:<encounterId>}），
 * 避免同 actor 同键作用于不同患者/实体时互相重放或冲突。
 *
 * <p>生产实现 {@link DbIdempotencyStore} 把占位与快照落库（V15/V17，24h 过期清理），
 * 进程内内存层作快路径；跨实例同键并发由 DB 唯一键
 * {@code uk_idempotency_actor_op_key} 兜底，占位插入失败即 fail-closed，
 * 不再先删后插、不再吞落库异常降级。</p>
 */
public interface IdempotencyStore {

    Optional<IdempotencyRecord> find(String actor, String operation, String key, Instant now);

    /**
     * 原子占位：键不存在（或已过期）时写入 PENDING 记录并返回空；
     * 键已存在时不覆盖，返回既有记录（COMPLETED 供重放，PENDING 表示执行中/待接管）。
     * 存储不可用时抛异常（fail-closed），调用方不得继续执行业务写。
     */
    Optional<IdempotencyRecord> claim(IdempotencyRecord pending, Instant now);

    /**
     * 占位转完成：仅当既有记录仍为本 claimToken 的 PENDING 时写入结果快照。
     * 返回 false 表示占位已被接管/释放（结果快照未落库），调用方应报错让客户端同键重试，
     * 重试将重放接管者的结果或重新执行，不会静默丢失幂等保护。
     */
    boolean complete(IdempotencyRecord completed);

    /** 释放本 claimToken 的 PENDING 占位（业务失败后同键可重试）；不删除他人/已完成记录。 */
    void release(String actor, String operation, String key, String claimToken);

    /** 直接保存已完成快照（兼容既有调用与单测）；唯一键冲突时抛异常，不先删后插。 */
    void save(IdempotencyRecord record);
}
