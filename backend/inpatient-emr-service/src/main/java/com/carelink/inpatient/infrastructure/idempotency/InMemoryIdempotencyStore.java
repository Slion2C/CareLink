package com.carelink.inpatient.infrastructure.idempotency;


import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 单机幂等存储（进程内快路径/单测用）。生产装配为 {@link DbIdempotencyStore}（V15 落库），
 * 本类只作为其内存层，不再注册为 Bean。每 64 次写入或容量顶满时清扫过期快照。
 */
public class InMemoryIdempotencyStore implements IdempotencyStore {

    static final int DEFAULT_MAX_CAPACITY = 10_000;
    static final int SWEEP_EVERY_WRITES = 64;

    private final ConcurrentHashMap<Slot, IdempotencyRecord> records = new ConcurrentHashMap<>();
    private final int maxCapacity;
    private final Clock clock;
    private final AtomicInteger writes = new AtomicInteger();

    public InMemoryIdempotencyStore() {
        this(DEFAULT_MAX_CAPACITY, Clock.systemUTC());
    }

    public InMemoryIdempotencyStore(int maxCapacity) {
        this(maxCapacity, Clock.systemUTC());
    }

    public InMemoryIdempotencyStore(Clock clock) {
        this(DEFAULT_MAX_CAPACITY, clock);
    }

    public InMemoryIdempotencyStore(int maxCapacity, Clock clock) {
        if (maxCapacity < 1) {
            throw new IllegalArgumentException("幂等存储容量必须为正数");
        }
        if (clock == null) {
            throw new IllegalArgumentException("clock");
        }
        this.maxCapacity = maxCapacity;
        this.clock = clock;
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
    public synchronized Optional<IdempotencyRecord> claim(IdempotencyRecord pending, Instant now) {
        Slot slot = new Slot(pending.actor(), pending.operation(), pending.key());
        IdempotencyRecord existing = records.get(slot);
        if (existing != null && !expired(existing, now)) {
            return Optional.of(existing);
        }
        if (existing != null) {
            records.remove(slot, existing);
        }
        evictIfNeeded(slot);
        records.put(slot, pending);
        return Optional.empty();
    }

    @Override
    public synchronized boolean complete(IdempotencyRecord completed) {
        Slot slot = new Slot(completed.actor(), completed.operation(), completed.key());
        IdempotencyRecord existing = records.get(slot);
        if (existing == null || !existing.pending()
                || completed.claimToken() == null
                || !completed.claimToken().equals(existing.claimToken())) {
            return false;
        }
        records.put(slot, completed);
        return true;
    }

    @Override
    public synchronized void release(String actor, String operation, String key, String claimToken) {
        Slot slot = new Slot(actor, operation, key);
        IdempotencyRecord existing = records.get(slot);
        if (existing != null && existing.pending()
                && claimToken != null && claimToken.equals(existing.claimToken())) {
            records.remove(slot, existing);
        }
    }

    @Override
    public void save(IdempotencyRecord record) {
        Slot slot = new Slot(record.actor(), record.operation(), record.key());
        evictIfNeeded(slot);
        records.put(slot, record);
    }

    private void evictIfNeeded(Slot slot) {
        int writeCount = writes.incrementAndGet();
        boolean capacityPressure = records.size() >= maxCapacity && !records.containsKey(slot);
        if (Math.floorMod(writeCount, SWEEP_EVERY_WRITES) == 0 || capacityPressure) {
            evictExpired(clock.instant());
        }
        int guard = records.size();
        while (records.size() >= maxCapacity && !records.containsKey(slot) && guard-- > 0) {
            if (!evictOldest()) {
                break;
            }
        }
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
            if (entry.getValue().pending()) {
                // 执行中的占位不可驱逐，否则并发同键会重复执行。
                continue;
            }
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
