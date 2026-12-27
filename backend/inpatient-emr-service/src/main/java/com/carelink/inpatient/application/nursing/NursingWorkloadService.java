package com.carelink.inpatient.application.nursing;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.carelink.inpatient.application.admission.AdmissionRules;
import com.carelink.inpatient.application.common.PersistenceFailures;
import com.carelink.inpatient.application.nursing.NursingModels.NurseWorkload;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.application.port.StaffPort;
import com.carelink.inpatient.infrastructure.persistence.entity.ExecutionTaskEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.NurseWorkloadDailyEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.WardEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.ExecutionTaskMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.NurseWorkloadDailyMapper;
import com.carelink.inpatient.application.port.WardRepository;
import org.apache.ibatis.session.SqlSession;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 按唯一键重算工作量。已有行只在计数或点数变化时乐观更新；没有任务的维度单独删除。
 * 调用方必须处于事务中。进入聚合前先锁定病区行，避免并发插入同一统计键。
 */
@Service
public class NursingWorkloadService {

    private static final String DUPLICATE = "护士工作量统计冲突";
    private static final BigDecimal HALF = new BigDecimal("0.5");

    private final ExecutionTaskMapper taskMapper;
    private final NurseWorkloadDailyMapper workloadMapper;
    private final WardRepository wardRepository;
    private final StaffPort staffPort;
    private final SqlSession sqlSession;
    private final Clock clock;

    public NursingWorkloadService(
            ExecutionTaskMapper taskMapper,
            NurseWorkloadDailyMapper workloadMapper,
            WardRepository wardRepository,
            StaffPort staffPort,
            SqlSession sqlSession,
            Clock clock
    ) {
        this.taskMapper = taskMapper;
        this.workloadMapper = workloadMapper;
        this.wardRepository = wardRepository;
        this.staffPort = staffPort;
        this.sqlSession = sqlSession;
        this.clock = clock;
    }

    public void lockWard(long wardId) {
        sqlSession.flushStatements();
        sqlSession.clearCache();
        List<WardEntity> rows = wardRepository.selectList(new LambdaQueryWrapper<WardEntity>()
                .eq(WardEntity::getId, wardId)
                .last("FOR UPDATE"));
        if (rows.isEmpty()) {
            throw new DomainExceptions.ResourceNotFoundException("病区不存在");
        }
    }

    public List<NurseWorkload> recompute(long wardId, LocalDate date, String shiftCode, Long actorId) {
        upsert(wardId, date, shiftCode, null, actorId);
        return present(wardId, date, shiftCode);
    }

    /**
     * 只读工作量预览（GET 路径）：内存聚合当前任务计数，不锁病区/任务行、不写
     * nurse_workload_daily。落库统计仍由任务写路径 refreshBucket 维护，数字口径
     * 与 recompute 一致（同一 aggregate），generatedAt 为本次计算时刻。
     */
    public List<NurseWorkload> preview(long wardId, LocalDate date, String shiftCode) {
        Map<String, Bucket> groups = aggregate(wardId, date, shiftCode, null, false);
        java.time.OffsetDateTime generatedAt = java.time.OffsetDateTime.ofInstant(
                clock.instant(), java.time.ZoneOffset.UTC);
        List<NurseWorkload> views = new ArrayList<>();
        for (Bucket bucket : groups.values()) {
            if (bucket.total() <= 0) {
                continue;
            }
            views.add(new NurseWorkload(
                    Long.toString(wardId),
                    Long.toString(bucket.nurseId),
                    null,
                    date,
                    bucket.shiftCode,
                    bucket.total(),
                    bucket.completed,
                    bucket.skipped,
                    bucket.pending,
                    scaled(bucket),
                    generatedAt));
        }
        views.sort(Comparator.comparing(NurseWorkload::nurseId, Comparator.nullsLast(String::compareTo))
                .thenComparing(NurseWorkload::shiftCode, Comparator.nullsLast(String::compareTo)));
        return List.copyOf(views);
    }

    public void refreshBucket(long wardId, LocalDate date, Long nurseId, String shiftCode, Long actorId) {
        if (nurseId == null || shiftCode == null || shiftCode.isBlank()) {
            return;
        }
        upsert(wardId, date, shiftCode, nurseId, actorId);
    }

    private void upsert(long wardId, LocalDate date, String shiftCode, Long nurseId, Long actorId) {
        lockWard(wardId);
        sqlSession.flushStatements();
        sqlSession.clearCache();
        Map<String, Bucket> groups = aggregate(wardId, date, shiftCode, nurseId, true);
        Map<String, NurseWorkloadDailyEntity> existing = loadExisting(wardId, date, shiftCode, nurseId);
        for (Bucket bucket : groups.values()) {
            if (bucket.total() <= 0) {
                continue;
            }
            NurseWorkloadDailyEntity row = existing.remove(key(bucket.nurseId, bucket.shiftCode));
            if (row == null) {
                insertOrAdopt(wardId, date, bucket, actorId);
            } else if (changed(row, bucket)) {
                writeChanges(wardId, date, row, bucket, actorId);
            }
        }
        for (NurseWorkloadDailyEntity stale : existing.values()) {
            workloadMapper.deleteById(stale.getId());
        }
    }

    private Map<String, Bucket> aggregate(
            long wardId, LocalDate date, String shiftCode, Long nurseId, boolean lockRows) {
        LambdaQueryWrapper<ExecutionTaskEntity> query = new LambdaQueryWrapper<ExecutionTaskEntity>()
                .eq(ExecutionTaskEntity::getWardId, wardId)
                .ge(ExecutionTaskEntity::getPlannedAt, NursingRules.windowStart(date))
                .lt(ExecutionTaskEntity::getPlannedAt, NursingRules.windowEnd(date))
                .isNotNull(ExecutionTaskEntity::getAssignedNurseId)
                .isNotNull(ExecutionTaskEntity::getShiftCode)
                .ne(ExecutionTaskEntity::getStatus, "CANCELLED");
        if (shiftCode != null && !shiftCode.isBlank()) {
            query.eq(ExecutionTaskEntity::getShiftCode, shiftCode);
        }
        if (nurseId != null) {
            query.eq(ExecutionTaskEntity::getAssignedNurseId, nurseId);
        }
        if (lockRows) {
            query.last("FOR UPDATE");
        }
        Map<String, Bucket> groups = new HashMap<>();
        for (ExecutionTaskEntity task : taskMapper.selectList(query)) {
            if (task.getAssignedNurseId() == null || task.getShiftCode() == null || task.getShiftCode().isBlank()) {
                continue;
            }
            if (!date.equals(NursingRules.businessDate(task.getPlannedAt()))) {
                continue;
            }
            Bucket bucket = groups.computeIfAbsent(key(task.getAssignedNurseId(), task.getShiftCode()), ignored -> new Bucket(
                    task.getAssignedNurseId(),
                    task.getShiftCode()
            ));
            bucket.add(task);
        }
        return groups;
    }

    private Map<String, NurseWorkloadDailyEntity> loadExisting(
            long wardId,
            LocalDate date,
            String shiftCode,
            Long nurseId
    ) {
        LambdaQueryWrapper<NurseWorkloadDailyEntity> query = new LambdaQueryWrapper<NurseWorkloadDailyEntity>()
                .eq(NurseWorkloadDailyEntity::getWardId, wardId)
                .eq(NurseWorkloadDailyEntity::getStatDate, date);
        if (shiftCode != null && !shiftCode.isBlank()) {
            query.eq(NurseWorkloadDailyEntity::getShiftCode, shiftCode);
        }
        if (nurseId != null) {
            query.eq(NurseWorkloadDailyEntity::getNurseId, nurseId);
        }
        query.last("FOR UPDATE");
        Map<String, NurseWorkloadDailyEntity> rows = new HashMap<>();
        for (NurseWorkloadDailyEntity row : workloadMapper.selectList(query)) {
            if (row.getNurseId() == null || row.getShiftCode() == null) {
                continue;
            }
            rows.put(key(row.getNurseId(), row.getShiftCode()), row);
        }
        return rows;
    }

    private void insertOrAdopt(long wardId, LocalDate date, Bucket bucket, Long actorId) {
        NurseWorkloadDailyEntity row = newRow(wardId, date, bucket, actorId);
        try {
            int inserted = PersistenceFailures.insert(() -> workloadMapper.insert(row), DUPLICATE);
            if (inserted != 1) {
                throw new IllegalStateException("工作量统计没有写入一行");
            }
        } catch (DomainExceptions.StateConflictException ex) {
            if (!DUPLICATE.equals(ex.getMessage())) {
                throw ex;
            }
            NurseWorkloadDailyEntity current = lockOne(wardId, bucket.nurseId, date, bucket.shiftCode);
            if (current == null) {
                throw ex;
            }
            if (changed(current, bucket)) {
                apply(current, bucket, actorId);
                PersistenceFailures.update(() -> workloadMapper.updateById(current), DUPLICATE);
            }
        }
    }

    private void writeChanges(
            long wardId,
            LocalDate date,
            NurseWorkloadDailyEntity row,
            Bucket bucket,
            Long actorId
    ) {
        apply(row, bucket, actorId);
        try {
            PersistenceFailures.update(() -> workloadMapper.updateById(row), DUPLICATE);
        } catch (DomainExceptions.ConcurrencyConflictException ex) {
            NurseWorkloadDailyEntity fresh = lockOne(wardId, bucket.nurseId, date, bucket.shiftCode);
            if (fresh == null) {
                insertOrAdopt(wardId, date, bucket, actorId);
                return;
            }
            if (!changed(fresh, bucket)) {
                return;
            }
            apply(fresh, bucket, actorId);
            PersistenceFailures.update(() -> workloadMapper.updateById(fresh), DUPLICATE);
        }
    }

    private NurseWorkloadDailyEntity lockOne(long wardId, long nurseId, LocalDate date, String shiftCode) {
        sqlSession.flushStatements();
        sqlSession.clearCache();
        List<NurseWorkloadDailyEntity> rows = workloadMapper.selectList(new LambdaQueryWrapper<NurseWorkloadDailyEntity>()
                .eq(NurseWorkloadDailyEntity::getWardId, wardId)
                .eq(NurseWorkloadDailyEntity::getNurseId, nurseId)
                .eq(NurseWorkloadDailyEntity::getStatDate, date)
                .eq(NurseWorkloadDailyEntity::getShiftCode, shiftCode)
                .last("FOR UPDATE"));
        return rows.isEmpty() ? null : rows.get(0);
    }

    private NurseWorkloadDailyEntity newRow(long wardId, LocalDate date, Bucket bucket, Long actorId) {
        NurseWorkloadDailyEntity row = new NurseWorkloadDailyEntity();
        row.setWardId(wardId);
        row.setNurseId(bucket.nurseId);
        row.setStatDate(date);
        row.setShiftCode(bucket.shiftCode);
        row.setVersion(0);
        if (actorId != null) {
            row.setCreatedBy(actorId);
        }
        apply(row, bucket, actorId);
        return row;
    }

    private void apply(NurseWorkloadDailyEntity row, Bucket bucket, Long actorId) {
        row.setTaskTotal(bucket.total());
        row.setTaskCompleted(bucket.completed);
        row.setTaskSkipped(bucket.skipped);
        row.setTaskPending(bucket.pending);
        row.setWorkloadPoints(scaled(bucket));
        row.setGeneratedAt(AdmissionRules.utcNow(clock));
        if (actorId != null) {
            row.setUpdatedBy(actorId);
        }
    }

    private static boolean changed(NurseWorkloadDailyEntity row, Bucket bucket) {
        return !Objects.equals(row.getTaskTotal(), bucket.total())
                || !Objects.equals(row.getTaskCompleted(), bucket.completed)
                || !Objects.equals(row.getTaskSkipped(), bucket.skipped)
                || !Objects.equals(row.getTaskPending(), bucket.pending)
                || row.getWorkloadPoints() == null
                || row.getWorkloadPoints().compareTo(scaled(bucket)) != 0;
    }

    private static BigDecimal scaled(Bucket bucket) {
        return bucket.points.setScale(2, RoundingMode.HALF_UP);
    }

    private static String key(long nurseId, String shiftCode) {
        return nurseId + "|" + shiftCode;
    }

    private List<NurseWorkload> present(long wardId, LocalDate date, String shiftCode) {
        sqlSession.flushStatements();
        sqlSession.clearCache();
        LambdaQueryWrapper<NurseWorkloadDailyEntity> stored = new LambdaQueryWrapper<NurseWorkloadDailyEntity>()
                .eq(NurseWorkloadDailyEntity::getWardId, wardId)
                .eq(NurseWorkloadDailyEntity::getStatDate, date);
        if (shiftCode != null && !shiftCode.isBlank()) {
            stored.eq(NurseWorkloadDailyEntity::getShiftCode, shiftCode);
        }
        List<NurseWorkload> views = new ArrayList<>();
        for (NurseWorkloadDailyEntity row : workloadMapper.selectList(stored)) {
            views.add(NursingViews.workload(row, null));
        }
        views.sort(Comparator.comparing(NurseWorkload::nurseId, Comparator.nullsLast(String::compareTo))
                .thenComparing(NurseWorkload::shiftCode, Comparator.nullsLast(String::compareTo)));
        return List.copyOf(views);
    }

    /** 在持有病区锁的事务提交之后补护士姓名。 */
    public List<NurseWorkload> withNurseNames(List<NurseWorkload> rows) {
        if (rows == null || rows.isEmpty()) {
            return List.of();
        }
        Map<Long, String> names = new HashMap<>();
        List<NurseWorkload> named = new ArrayList<>(rows.size());
        for (NurseWorkload row : rows) {
            named.add(new NurseWorkload(
                    row.wardId(),
                    row.nurseId(),
                    nurseName(parseNurseId(row.nurseId()), names),
                    row.statDate(),
                    row.shiftCode(),
                    row.taskTotal(),
                    row.taskCompleted(),
                    row.taskSkipped(),
                    row.taskPending(),
                    row.workloadPoints(),
                    row.generatedAt()
            ));
        }
        return List.copyOf(named);
    }

    private static Long parseNurseId(String nurseId) {
        if (nurseId == null || nurseId.isBlank()) {
            return null;
        }
        try {
            return Long.valueOf(nurseId);
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private String nurseName(Long nurseId, Map<Long, String> names) {
        if (nurseId == null) {
            return null;
        }
        if (names.containsKey(nurseId)) {
            return names.get(nurseId);
        }
        String name = null;
        try {
            StaffPort.NurseBrief nurse = staffPort.getNurse(Long.toString(nurseId));
            if (nurse != null && nurse.nurseName() != null && !nurse.nurseName().isBlank()) {
                name = nurse.nurseName();
            }
        } catch (RuntimeException ex) {
            name = null;
        }
        names.put(nurseId, name);
        return name;
    }

    private static final class Bucket {
        private final long nurseId;
        private final String shiftCode;
        private int completed;
        private int skipped;
        private int pending;
        private BigDecimal points = BigDecimal.ZERO;

        private Bucket(long nurseId, String shiftCode) {
            this.nurseId = nurseId;
            this.shiftCode = shiftCode;
        }

        private void add(ExecutionTaskEntity task) {
            String status = task.getStatus();
            BigDecimal weight = task.getPoints() == null ? BigDecimal.ZERO : task.getPoints();
            if ("COMPLETED".equals(status)) {
                completed++;
                points = points.add(weight);
            } else if ("PARTIAL".equals(status)) {
                completed++;
                points = points.add(weight.multiply(HALF));
            } else if ("SKIPPED".equals(status) || "PATIENT_REFUSED".equals(status)) {
                skipped++;
            } else if ("PENDING".equals(status) || "ASSIGNED".equals(status)
                    || "IN_PROGRESS".equals(status) || "DELAYED".equals(status)) {
                pending++;
            }
        }

        private int total() {
            return completed + skipped + pending;
        }
    }
}
