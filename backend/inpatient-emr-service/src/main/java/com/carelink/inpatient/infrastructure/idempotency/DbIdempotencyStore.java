package com.carelink.inpatient.infrastructure.idempotency;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.persistence.entity.IdempotencyRecordEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.IdempotencyRecordMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * DB 幂等存储（V15 idempotency_record）：快照落库，重启/多实例后 24 小时内仍可重放。
 * 进程内保留一层内存快路径（同 JVM 重放返回原对象，避免反序列化差异）；
 * 落库失败不阻断已成功的业务写（仅降级为内存幂等并记警告），
 * 结果不可序列化时同样只走内存。过期记录在 find 时删除、每 64 次写入批量清理。
 */
@Component
public class DbIdempotencyStore implements IdempotencyStore {

    private static final Logger log = LoggerFactory.getLogger(DbIdempotencyStore.class);
    private static final int SWEEP_EVERY_WRITES = 64;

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
        IdempotencyRecordEntity row;
        try {
            row = mapper.selectOne(new LambdaQueryWrapper<IdempotencyRecordEntity>()
                    .eq(IdempotencyRecordEntity::getActor, actor)
                    .eq(IdempotencyRecordEntity::getOperation, operation)
                    .eq(IdempotencyRecordEntity::getIdempotencyKey, key)
                    .last("LIMIT 1"));
        } catch (RuntimeException ex) {
            log.warn("幂等记录查询失败，降级为无快照: {}", ex.getMessage());
            return Optional.empty();
        }
        if (row == null) {
            return Optional.empty();
        }
        Instant expiresAt = toInstant(row.getExpiresAt());
        if (expiresAt == null || !now.isBefore(expiresAt)) {
            deleteQuietly(row.getId());
            return Optional.empty();
        }
        Object result = deserialize(row);
        if (result == null && row.getResultJson() != null && !"null".equals(row.getResultJson())) {
            // 快照不可还原时按同键冲突处理，避免重复执行写操作或返回空结果。
            throw new DomainExceptions.IdempotencyConflictException("幂等快照不可还原，请更换 Idempotency-Key 重试");
        }
        IdempotencyRecord record = new IdempotencyRecord(actor, operation, key,
                row.getRequestHash(), result, toInstant(row.getCreatedAt()), expiresAt);
        memory.save(record);
        return Optional.of(record);
    }

    @Override
    public void save(IdempotencyRecord record) {
        memory.save(record);
        if (!dbEnabled) {
            return;
        }
        try {
            String resultJson = record.result() == null
                    ? null
                    : objectMapper.writeValueAsString(record.result());
            IdempotencyRecordEntity row = new IdempotencyRecordEntity();
            row.setActor(record.actor());
            row.setOperation(record.operation());
            row.setIdempotencyKey(record.key());
            row.setRequestHash(record.requestHash());
            row.setResultType(record.result() == null ? null : record.result().getClass().getName());
            row.setResultJson(resultJson);
            row.setCreatedAt(toLocalDateTime(record.createdAt()));
            row.setExpiresAt(toLocalDateTime(record.expiresAt()));
            // 同键旧行（已过期或并发写入）先删后插，唯一键兜底。
            mapper.delete(new LambdaQueryWrapper<IdempotencyRecordEntity>()
                    .eq(IdempotencyRecordEntity::getActor, record.actor())
                    .eq(IdempotencyRecordEntity::getOperation, record.operation())
                    .eq(IdempotencyRecordEntity::getIdempotencyKey, record.key()));
            mapper.insert(row);
            if (Math.floorMod(writes.incrementAndGet(), SWEEP_EVERY_WRITES) == 0) {
                evictExpired(clock.instant());
            }
        } catch (Exception ex) {
            log.warn("幂等快照落库失败，降级为内存幂等 operation={}: {}", record.operation(), ex.getMessage());
        }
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

    private Object deserialize(IdempotencyRecordEntity row) {
        if (row.getResultJson() == null || row.getResultType() == null) {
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

    private void deleteQuietly(Long id) {
        if (id == null) {
            return;
        }
        try {
            mapper.deleteById(id);
        } catch (RuntimeException ignored) {
            // 过期清理失败不阻断请求，下次写入批量清理兜底。
        }
    }

    private static Instant toInstant(LocalDateTime value) {
        return value == null ? null : value.toInstant(ZoneOffset.UTC);
    }

    private static LocalDateTime toLocalDateTime(Instant value) {
        return value == null ? null : LocalDateTime.ofInstant(value, ZoneOffset.UTC);
    }
}
