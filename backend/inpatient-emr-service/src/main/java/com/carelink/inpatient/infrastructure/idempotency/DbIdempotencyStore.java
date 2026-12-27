package com.carelink.inpatient.infrastructure.idempotency;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.persistence.entity.IdempotencyRecordEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.IdempotencyRecordMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * DB 幂等存储（V15 快照 + V17 占位状态机）：执行前 PENDING 占位落库，
 * 成功后转 COMPLETED 写结果快照，重启/多实例后 24 小时内仍可重放。
 *
 * <p>fail-closed：占位/查询/完成落库失败直接抛错，不降级为无保护执行，
 * 也不先删后插覆盖既有记录；同键并发由唯一键
 * {@code uk_idempotency_actor_op_key} 仲裁，冲突方读取既有占位/快照。
 * 进程内内存层只缓存本实例占位与已完成快照作快路径，
 * 他实例的 PENDING 不入缓存，避免完成状态被旧占位遮蔽。</p>
 */
@Component
public class DbIdempotencyStore implements IdempotencyStore {

    private static final Logger log = LoggerFactory.getLogger(DbIdempotencyStore.class);
    private static final int SWEEP_EVERY_WRITES = 64;
    /** 结果不可序列化时的落库标记：重启后同键按快照不可还原冲突处理，不重复执行。 */
    static final String UNSERIALIZABLE_TYPE = "UNSERIALIZABLE";

    private final IdempotencyRecordMapper mapper;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final InMemoryIdempotencyStore memory;
    private final AtomicInteger writes = new AtomicInteger();
    private final boolean dbEnabled;

    public DbIdempotencyStore(IdempotencyRecordMapper mapper, ObjectMapper objectMapper, Clock clock) {
        this(mapper, objectMapper, clock, true);
    }

    @Autowired
    public DbIdempotencyStore(
            IdempotencyRecordMapper mapper,
            ObjectMapper objectMapper,
            Clock clock,
            @Value("${carelink.idempotency.db-enabled:true}") boolean dbEnabled
    ) {
        this.mapper = mapper;
        this.objectMapper = objectMapper;
        this.clock = clock;
        this.memory = new InMemoryIdempotencyStore(clock);
        this.dbEnabled = dbEnabled;
    }

    @Override
    public Optional<IdempotencyRecord> find(String actor, String operation, String key, Instant now) {
        Optional<IdempotencyRecord> cached = memory.find(actor, operation, key, now);
        if (cached.isPresent() || !dbEnabled) {
            return cached;
        }
        IdempotencyRecordEntity row = selectRow(actor, operation, key);
        if (row == null) {
            return Optional.empty();
        }
        if (expired(row, now)) {
            deleteRowById(row.getId());
            return Optional.empty();
        }
        IdempotencyRecord record = toRecord(row);
        if (!record.pending()) {
            memory.save(record);
        }
        return Optional.of(record);
    }

    @Override
    public Optional<IdempotencyRecord> claim(IdempotencyRecord pending, Instant now) {
        if (!dbEnabled) {
            return memory.claim(pending, now);
        }
        // 本实例已有占位/快照时直接仲裁，避免无谓的唯一键冲突往返；
        // 内存为空不代表 DB 为空，仍以 DB 插入唯一键为准。
        Optional<IdempotencyRecord> cached = memory.find(pending.actor(), pending.operation(), pending.key(), now);
        if (cached.isPresent()) {
            return cached;
        }
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                mapper.insert(toRow(pending));
                memory.save(pending);
                sweepIfDue();
                return Optional.empty();
            } catch (RuntimeException ex) {
                if (!isDuplicate(ex)) {
                    throw unavailable("幂等占位落库失败，写操作未执行，请重试", ex);
                }
                IdempotencyRecordEntity row = selectRow(pending.actor(), pending.operation(), pending.key());
                if (row == null) {
                    // 冲突方刚释放/过期清理，重新占位。
                    continue;
                }
                if (expired(row, now)) {
                    deleteRowById(row.getId());
                    continue;
                }
                IdempotencyRecord existing = toRecord(row);
                if (!existing.pending()) {
                    memory.save(existing);
                }
                return Optional.of(existing);
            }
        }
        throw new DomainExceptions.IdempotencyConflictException("幂等占位竞争失败，请以相同 Idempotency-Key 重试");
    }

    @Override
    public boolean complete(IdempotencyRecord completed) {
        if (!dbEnabled) {
            return memory.complete(completed);
        }
        // 先转内存快照：DB 更新瞬时失败时同实例同键重试仍可重放，不重复执行业务。
        boolean memoryCompleted = memory.complete(completed);
        String resultJson;
        String resultType;
        if (completed.result() == null) {
            resultJson = null;
            resultType = null;
        } else {
            try {
                resultJson = objectMapper.writeValueAsString(completed.result());
                resultType = completed.result().getClass().getName();
            } catch (Exception ex) {
                log.warn("幂等结果不可序列化，仅内存重放 operation={}: {}", completed.operation(), ex.getMessage());
                resultJson = null;
                resultType = UNSERIALIZABLE_TYPE;
            }
        }
        int rows;
        try {
            rows = mapper.update(null, new LambdaUpdateWrapper<IdempotencyRecordEntity>()
                    .eq(IdempotencyRecordEntity::getActor, completed.actor())
                    .eq(IdempotencyRecordEntity::getOperation, completed.operation())
                    .eq(IdempotencyRecordEntity::getIdempotencyKey, completed.key())
                    .eq(IdempotencyRecordEntity::getStatus, IdempotencyRecord.Status.PENDING.name())
                    .eq(IdempotencyRecordEntity::getClaimToken, completed.claimToken())
                    .set(IdempotencyRecordEntity::getStatus, IdempotencyRecord.Status.COMPLETED.name())
                    .set(IdempotencyRecordEntity::getResultType, resultType)
                    .set(IdempotencyRecordEntity::getResultJson, resultJson)
                    .set(IdempotencyRecordEntity::getExpiresAt, toLocalDateTime(completed.expiresAt())));
        } catch (RuntimeException ex) {
            throw unavailable("幂等结果快照落库失败，请以相同 Idempotency-Key 重试", ex);
        }
        if (rows == 1) {
            if (!memoryCompleted) {
                memory.save(completed);
            }
            return true;
        }
        // 占位已被接管/释放：DB 快照未写入。内存若已转完成会遮蔽接管者结果，先清掉。
        if (memoryCompleted) {
            memory.release(completed.actor(), completed.operation(), completed.key(), completed.claimToken());
            // release 只删 PENDING；已转 COMPLETED 的内存快照用过期记录覆盖清除。
            memory.save(new IdempotencyRecord(completed.actor(), completed.operation(), completed.key(),
                    completed.requestHash(), null, completed.createdAt(), completed.createdAt()));
        }
        return false;
    }

    @Override
    public void release(String actor, String operation, String key, String claimToken) {
        memory.release(actor, operation, key, claimToken);
        if (!dbEnabled || claimToken == null) {
            return;
        }
        try {
            mapper.delete(new LambdaQueryWrapper<IdempotencyRecordEntity>()
                    .eq(IdempotencyRecordEntity::getActor, actor)
                    .eq(IdempotencyRecordEntity::getOperation, operation)
                    .eq(IdempotencyRecordEntity::getIdempotencyKey, key)
                    .eq(IdempotencyRecordEntity::getStatus, IdempotencyRecord.Status.PENDING.name())
                    .eq(IdempotencyRecordEntity::getClaimToken, claimToken));
        } catch (RuntimeException ex) {
            // 释放失败靠占位租约过期接管，不掩盖业务原始结果/异常。
            log.warn("幂等占位释放失败 operation={}: {}", operation, ex.getMessage());
        }
    }

    @Override
    public void save(IdempotencyRecord record) {
        if (!dbEnabled) {
            memory.save(record);
            return;
        }
        try {
            mapper.insert(toRow(record));
        } catch (RuntimeException ex) {
            if (!isDuplicate(ex)) {
                throw unavailable("幂等快照落库失败，请重试", ex);
            }
            IdempotencyRecordEntity row = selectRow(record.actor(), record.operation(), record.key());
            if (row != null && expired(row, clock.instant())) {
                deleteRowById(row.getId());
                try {
                    mapper.insert(toRow(record));
                } catch (RuntimeException retryEx) {
                    if (isDuplicate(retryEx)) {
                        throw new DomainExceptions.IdempotencyConflictException("幂等键已被占用");
                    }
                    throw unavailable("幂等快照落库失败，请重试", retryEx);
                }
            } else if (row == null || !record.requestHash().equals(row.getRequestHash())
                    || IdempotencyRecord.Status.PENDING.name().equals(row.getStatus())) {
                // 不先删后插覆盖既有占位/快照。
                throw new DomainExceptions.IdempotencyConflictException("幂等键已被占用");
            }
            // 同键同体已完成快照重复保存视为幂等成功。
        }
        memory.save(record);
        sweepIfDue();
    }

    /** 删除已过期快照（24h），返回删除条数。 */
    public int evictExpired(Instant now) {
        try {
            return mapper.delete(new LambdaQueryWrapper<IdempotencyRecordEntity>()
                    .le(IdempotencyRecordEntity::getExpiresAt, toLocalDateTime(now)));
        } catch (RuntimeException ex) {
            log.warn("幂等过期清理失败: {}", ex.getMessage());
            return 0;
        }
    }

    private IdempotencyRecordEntity selectRow(String actor, String operation, String key) {
        try {
            return mapper.selectOne(new LambdaQueryWrapper<IdempotencyRecordEntity>()
                    .eq(IdempotencyRecordEntity::getActor, actor)
                    .eq(IdempotencyRecordEntity::getOperation, operation)
                    .eq(IdempotencyRecordEntity::getIdempotencyKey, key)
                    .last("LIMIT 1"));
        } catch (RuntimeException ex) {
            throw unavailable("幂等记录查询失败，写操作未执行，请重试", ex);
        }
    }

    private void deleteRowById(Long id) {
        if (id == null) {
            return;
        }
        try {
            mapper.deleteById(id);
        } catch (RuntimeException ex) {
            throw unavailable("幂等过期记录清理失败，请重试", ex);
        }
    }

    private IdempotencyRecord toRecord(IdempotencyRecordEntity row) {
        boolean pending = IdempotencyRecord.Status.PENDING.name().equals(row.getStatus());
        Object result = pending ? null : deserialize(row);
        if (!pending && result == null && row.getResultJson() != null && !"null".equals(row.getResultJson())) {
            // 快照不可还原时按同键冲突处理，避免重复执行写操作或返回空结果。
            throw new DomainExceptions.IdempotencyConflictException("幂等快照不可还原，请更换 Idempotency-Key 重试");
        }
        if (!pending && UNSERIALIZABLE_TYPE.equals(row.getResultType())) {
            throw new DomainExceptions.IdempotencyConflictException("幂等快照不可还原，请更换 Idempotency-Key 重试");
        }
        return new IdempotencyRecord(row.getActor(), row.getOperation(), row.getIdempotencyKey(),
                row.getRequestHash(), result, toInstant(row.getCreatedAt()), toInstant(row.getExpiresAt()),
                pending ? IdempotencyRecord.Status.PENDING : IdempotencyRecord.Status.COMPLETED,
                row.getClaimToken());
    }

    private IdempotencyRecordEntity toRow(IdempotencyRecord record) {
        IdempotencyRecordEntity row = new IdempotencyRecordEntity();
        row.setActor(record.actor());
        row.setOperation(record.operation());
        row.setIdempotencyKey(record.key());
        row.setRequestHash(record.requestHash());
        row.setStatus(record.status() == null
                ? IdempotencyRecord.Status.COMPLETED.name() : record.status().name());
        row.setClaimToken(record.claimToken());
        if (record.result() == null) {
            row.setResultType(null);
            row.setResultJson(null);
        } else {
            try {
                row.setResultJson(objectMapper.writeValueAsString(record.result()));
                row.setResultType(record.result().getClass().getName());
            } catch (Exception ex) {
                row.setResultType(UNSERIALIZABLE_TYPE);
                row.setResultJson(null);
            }
        }
        row.setCreatedAt(toLocalDateTime(record.createdAt()));
        row.setExpiresAt(toLocalDateTime(record.expiresAt()));
        return row;
    }

    private Object deserialize(IdempotencyRecordEntity row) {
        if (row.getResultJson() == null || row.getResultType() == null
                || UNSERIALIZABLE_TYPE.equals(row.getResultType())) {
            return null;
        }
        try {
            Class<?> type = Class.forName(row.getResultType());
            return objectMapper.readValue(row.getResultJson(), type);
        } catch (Exception ex) {
            log.warn("幂等快照反序列化失败 operation={}: {}", row.getOperation(), ex.getMessage());
            return null;
        }
    }

    private void sweepIfDue() {
        if (Math.floorMod(writes.incrementAndGet(), SWEEP_EVERY_WRITES) == 0) {
            evictExpired(clock.instant());
        }
    }

    private static boolean expired(IdempotencyRecordEntity row, Instant now) {
        Instant expiresAt = toInstant(row.getExpiresAt());
        return expiresAt == null || !now.isBefore(expiresAt);
    }

    private static boolean isDuplicate(Throwable error) {
        Throwable current = error;
        while (current != null) {
            if (current instanceof DuplicateKeyException) {
                return true;
            }
            String text = current.getMessage();
            if (text != null) {
                String lower = text.toLowerCase();
                if (lower.contains("duplicate") || lower.contains("unique index")
                        || lower.contains("unique constraint") || text.contains("23505")) {
                    return true;
                }
            }
            current = current.getCause();
        }
        return false;
    }

    private static DomainExceptions.ExternalServiceException unavailable(String message, RuntimeException cause) {
        return new DomainExceptions.ExternalServiceException(message, cause);
    }

    private static Instant toInstant(LocalDateTime value) {
        return value == null ? null : value.toInstant(ZoneOffset.UTC);
    }

    private static LocalDateTime toLocalDateTime(Instant value) {
        return value == null ? null : LocalDateTime.ofInstant(value, ZoneOffset.UTC);
    }
}
