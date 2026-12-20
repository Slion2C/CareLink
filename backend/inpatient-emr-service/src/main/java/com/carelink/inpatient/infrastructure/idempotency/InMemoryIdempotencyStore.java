package com.carelink.inpatient.infrastructure.idempotency;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 单机幂等存储。写入前清扫已过期快照，并用容量上限丢掉最旧记录。多实例部署需替换为 Redis。
 */
@Component
public class InMemoryIdempotencyStore implements IdempotencyStore {

    static final int DEFAULT_MAX_CAPACITY = 10_000;

    private final ConcurrentHashMap<Slot, IdempotencyRecord> records = new ConcurrentHashMap<>();
    private final int maxCapacity;

    @Autowired
    public InMemoryIdempotencyStore() {
        this(DEFAULT_MAX_CAPACITY);
    }

    public InMemoryIdempotencyStore(int maxCapacity) {
        if (maxCapacity < 1) {
            throw new IllegalArgumentException("幂等存储容量必须为正数");
        }
        this.maxCapacity = maxCapacity;
    }

    @Override
    public Optional<IdempotencyRecord> find(String actor, String operation, String key, Instant now) {
        Slot slot = new Slot(actor, operation, key);
        IdempotencyRecord record = records.get(slot);
        if (record == null) {
            return Optional.empty();
        }
        if (expired(record, now)) {
            records.remove(slot, record);
            return Optional.empty();
        }
        return Optional.of(record);
    }

    @Override
    public void save(IdempotencyRecord record) {
        Instant now = record.createdAt() == null ? Instant.now() : record.createdAt();
        evictExpired(now);
        Slot slot = new Slot(record.actor(), record.operation(), record.key());
        int guard = records.size();
        while (records.size() >= maxCapacity && !records.containsKey(slot) && guard-- > 0) {
            if (!evictOldest()) {
                break;
            }
        }
        records.put(slot, record);
    }

    /**
     * 删除 expiresAt 不晚于 {@code now} 的记录。返回实际删除条数。
     */
    public int evictExpired(Instant now) {
        int removed = 0;
        for (var entry : records.entrySet()) {
            if (expired(entry.getValue(), now) && records.remove(entry.getKey(), entry.getValue())) {
                removed++;
            }
        }
        return removed;
    }

    public int size() {
        return records.size();
    }

    private boolean evictOldest() {
        Map.Entry<Slot, IdempotencyRecord> oldest = null;
        for (var entry : records.entrySet()) {
            if (oldest == null) {
                oldest = entry;
                continue;
            }
            Instant left = entry.getValue().createdAt();
            Instant right = oldest.getValue().createdAt();
            if (right == null || (left != null && left.isBefore(right))) {
                oldest = entry;
            }
        }
        if (oldest == null) {
            return false;
        }
        return records.remove(oldest.getKey(), oldest.getValue());
    }

    private static boolean expired(IdempotencyRecord record, Instant now) {
        return record.expiresAt() == null || !now.isBefore(record.expiresAt());
    }

    private record Slot(String actor, String operation, String key) {
    }
}
