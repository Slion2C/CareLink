package com.carelink.inpatient.infrastructure.integration.stub;

import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.integration.port.IdempotencyKeys;
import com.carelink.inpatient.infrastructure.integration.port.OutpatientPort;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Component
@ConditionalOnProperty(name = "carelink.integration.mode", havingValue = "local-stub", matchIfMissing = true)
public class StubOutpatientPort implements OutpatientPort {

    private static final Logger log = LoggerFactory.getLogger(StubOutpatientPort.class);

    static final String REGISTRATION_ID = "REG-10001";
    static final String PATIENT_ID = "P-10001";
    static final String NUMERIC_REGISTRATION_ID = "50001";
    static final String NUMERIC_PATIENT_ID = "10001";
    private static final LocalDate VISIT_DATE = LocalDate.of(2026, 12, 20);
    /** 历史处方挂号：患者 10005 三天前已就诊（种子历史处方挂此号，不挂今日候诊号）。 */
    static final String HISTORICAL_REGISTRATION_ID = "59004";
    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    private final Object lock = new Object();
    private final Map<String, QueueEntry> queue = new LinkedHashMap<>();
    private final JdbcTemplate jdbc;

    public StubOutpatientPort() {
        this((JdbcTemplate) null);
    }

    /**
     * 叫号/到诊状态写穿本地队列表（V9 outpatient_call_queue + V12 arrived_at），
     * 重登录经队列重载恢复当前叫号与到诊状态；无 JdbcTemplate 时纯内存（单测构造）。
     * 构造期只重置内存种子，不清库中已落的当日进度（重启恢复靠它）。
     */
    @Autowired
    public StubOutpatientPort(ObjectProvider<JdbcTemplate> jdbcProvider) {
        this(jdbcProvider == null ? null : jdbcProvider.getIfAvailable());
    }

    private StubOutpatientPort(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        resetMemoryQueueForDate(LocalDate.now(SHANGHAI));
    }

    /**
     * 测试辅助：重置指定日期的候诊队列为默认三条 RESERVED 预约挂号。
     */
    public void resetQueueForDate(LocalDate visitDate) {
        if (visitDate == null) {
            throw new DomainExceptions.ValidationException("重置队列日期不能为空");
        }
        clearPersistedForDate(visitDate);
        resetMemoryQueueForDate(visitDate);
    }

    private void resetMemoryQueueForDate(LocalDate visitDate) {
        synchronized (lock) {
            queue.entrySet().removeIf(entry -> visitDate.equals(entry.getValue().visitDate));
            queue.put("60001", new QueueEntry(
                    "60001", "10001", "3001", "1001", visitDate, 1, "RESERVED"));
            queue.put("60002", new QueueEntry(
                    "60002", "10002", "3001", "1001", visitDate, 2, "RESERVED"));
            queue.put("60003", new QueueEntry(
                    "60003", "10005", "3002", "1002", visitDate, 1, "RESERVED"));
        }
    }

    /**
     * 本地演示/沙箱辅助：初始化当日测试候诊队列（含已签到与未签到样本，保留 60003）。
     * 签到/候诊状态与当前时段自洽（上海时间）：
     * 开诊时段（08:00–17:30）已签到候诊、签到时刻为近半小时内错开；
     * 晚间（17:30 后）已签到者今日上午已就诊（VISITED），未签到者保持预约未到诊；
     * 清晨/深夜（08:00 前）今日门诊未开，全部为今日预约未签到（RESERVED），不出现深夜刚签到候诊。
     */
    public void seedLocalDemoQueue(LocalDate visitDate) {
        seedLocalDemoQueue(visitDate, LocalDateTime.now(SHANGHAI));
    }

    /** 指定上海当前时刻种队列（单测确定性入口）；visitDate 非今日时按该日开诊时段签到候诊锚定。 */
    public void seedLocalDemoQueue(LocalDate visitDate, LocalDateTime shanghaiNow) {
        if (visitDate == null) {
            throw new DomainExceptions.ValidationException("初始化演示队列日期不能为空");
        }
        LocalDateTime anchor = shanghaiNow == null ? LocalDateTime.now(SHANGHAI) : shanghaiNow;
        boolean sameDay = visitDate.equals(anchor.toLocalDate());
        LocalTime time = sameDay ? anchor.toLocalTime() : LocalTime.of(9, 30);
        clearPersistedForDate(visitDate);
        synchronized (lock) {
            queue.entrySet().removeIf(entry -> visitDate.equals(entry.getValue().visitDate));
            if (!sameDay || (time.isAfter(LocalTime.of(7, 59)) && !time.isAfter(LocalTime.of(17, 30)))) {
                // 开诊时段：签到时刻错开在近半小时内（不早于 07:45）
                OffsetDateTime base = sameDay
                        ? anchor.atZone(SHANGHAI).toOffsetDateTime().withOffsetSameInstant(ZoneOffset.UTC)
                        : visitDate.atTime(9, 30).atZone(SHANGHAI)
                                .toOffsetDateTime().withOffsetSameInstant(ZoneOffset.UTC);
                OffsetDateTime earliest = visitDate.atTime(7, 45).atZone(SHANGHAI)
                        .toOffsetDateTime().withOffsetSameInstant(ZoneOffset.UTC);
                queue.put("60001", checkedInEntry("60001", "10001", "3001", "1001", visitDate, 1,
                        maxOffset(earliest, base.minusMinutes(25))));
                queue.put("60002", checkedInEntry("60002", "10002", "3001", "1001", visitDate, 2,
                        maxOffset(earliest, base.minusMinutes(18))));
                queue.put("60003", new QueueEntry("60003", "10005", "3002", "1002", visitDate, 1, "RESERVED"));
                queue.put("60004", checkedInEntry("60004", "10005", "3001", "1001", visitDate, 3,
                        maxOffset(earliest, base.minusMinutes(8))));
                queue.put("60005", new QueueEntry("60005", "10001", "3001", "1001", visitDate, 4, "RESERVED"));
                queue.put("60011", checkedInEntry("60011", "10001", "3004", "1001", visitDate, 1,
                        maxOffset(earliest, base.minusMinutes(12))));
                queue.put("60012", new QueueEntry("60012", "10002", "3004", "1001", visitDate, 2, "RESERVED"));
            } else if (time.isAfter(LocalTime.of(17, 30))) {
                // 晚间：今日上午已就诊，签到/叫号/到诊锚定上午错开
                queue.put("60001", visitedEntry("60001", "10001", "3001", "1001", visitDate, 1, 8, 35));
                queue.put("60002", visitedEntry("60002", "10002", "3001", "1001", visitDate, 2, 8, 50));
                queue.put("60003", new QueueEntry("60003", "10005", "3002", "1002", visitDate, 1, "RESERVED"));
                queue.put("60004", visitedEntry("60004", "10005", "3001", "1001", visitDate, 3, 9, 5));
                queue.put("60005", new QueueEntry("60005", "10001", "3001", "1001", visitDate, 4, "RESERVED"));
                queue.put("60011", visitedEntry("60011", "10001", "3004", "1001", visitDate, 1, 8, 45));
                queue.put("60012", new QueueEntry("60012", "10002", "3004", "1001", visitDate, 2, "RESERVED"));
            } else {
                // 清晨/深夜：今日预约未签到，开诊后可签到演示
                queue.put("60001", new QueueEntry("60001", "10001", "3001", "1001", visitDate, 1, "RESERVED"));
                queue.put("60002", new QueueEntry("60002", "10002", "3001", "1001", visitDate, 2, "RESERVED"));
                queue.put("60003", new QueueEntry("60003", "10005", "3002", "1002", visitDate, 1, "RESERVED"));
                queue.put("60004", new QueueEntry("60004", "10005", "3001", "1001", visitDate, 3, "RESERVED"));
                queue.put("60005", new QueueEntry("60005", "10001", "3001", "1001", visitDate, 4, "RESERVED"));
                queue.put("60011", new QueueEntry("60011", "10001", "3004", "1001", visitDate, 1, "RESERVED"));
                queue.put("60012", new QueueEntry("60012", "10002", "3004", "1001", visitDate, 2, "RESERVED"));
            }
        }
    }

    private static OffsetDateTime maxOffset(OffsetDateTime left, OffsetDateTime right) {
        return left.isAfter(right) ? left : right;
    }

    private static QueueEntry visitedEntry(
            String registrationId,
            String patientId,
            String doctorId,
            String departmentId,
            LocalDate visitDate,
            int queueNo,
            int checkInHour,
            int checkInMinute
    ) {
        QueueEntry entry = new QueueEntry(
                registrationId, patientId, doctorId, departmentId, visitDate, queueNo, "VISITED");
        OffsetDateTime checkedInAt = visitDate.atTime(checkInHour, checkInMinute).atZone(SHANGHAI)
                .toOffsetDateTime().withOffsetSameInstant(ZoneOffset.UTC);
        entry.checkedInAt = checkedInAt;
        entry.calledAt = checkedInAt.plusMinutes(20);
        entry.calledBy = doctorId;
        entry.callCount = 1;
        entry.arrivedAt = checkedInAt.plusMinutes(22);
        return entry;
    }

    /**
     * 本地测试辅助：模拟余组患者端新挂号并可选自动签到。
     */
    @Override
    public RegistrationSummary findTodayRegistrationByPatient(String patientId) {
        if (patientId == null || patientId.isBlank()) return null;
        LocalDate today = LocalDate.now(SHANGHAI);
        synchronized (lock) {
            return queue.values().stream()
                    .filter(e -> today.equals(e.visitDate) && patientId.trim().equals(e.patientId))
                    .sorted(Comparator.comparing(e -> e.queueNo == null ? Integer.MAX_VALUE : e.queueNo))
                    .findFirst()
                    .map(e -> new RegistrationSummary(e.registrationId, e.patientId, e.doctorId,
                            e.departmentId, e.visitDate, null, null, e.status))
                    .orElse(null);
        }
    }

    public OutpatientCheckInView simulatePatientArrival(
            String doctorId,
            String departmentId,
            String patientId,
            LocalDate visitDate,
            boolean autoCheckIn
    ) {
        String docId = requireText(doctorId, "医生编号");
        String deptId = requireText(departmentId, "科室编号");
        String pid = requireText(patientId, "患者编号");
        if (visitDate == null) {
            throw new DomainExceptions.ValidationException("就诊日期不能为空");
        }
        synchronized (lock) {
            long candidate = 61001L;
            while (queue.containsKey(Long.toString(candidate))) {
                candidate++;
            }
            String registrationId = Long.toString(candidate);
            int maxQueueNo = entriesOf(docId, visitDate).stream()
                    .map(entry -> entry.queueNo == null ? 0 : entry.queueNo)
                    .max(Integer::compareTo)
                    .orElse(0);
            QueueEntry entry = new QueueEntry(
                    registrationId,
                    pid,
                    docId,
                    deptId,
                    visitDate,
                    maxQueueNo + 1,
                    autoCheckIn ? "CHECKED_IN" : "RESERVED"
            );
            if (autoCheckIn) {
                entry.checkedInAt = OffsetDateTime.now(ZoneOffset.UTC);
            }
            queue.put(registrationId, entry);
            persistLocked(entry);
            return checkInView(entry);
        }
    }

    /**
     * 本地测试辅助：返回指定日期全部队列项快照（含 RESERVED/CHECKED_IN/IN_PROGRESS/SKIPPED）。
     */
    public List<OutpatientCallView> listAllEntriesForDate(LocalDate visitDate) {
        if (visitDate == null) {
            return List.of();
        }
        synchronized (lock) {
            return queue.values().stream()
                    .filter(entry -> visitDate.equals(entry.visitDate))
                    .sorted(Comparator.comparing((QueueEntry entry) -> entry.doctorId)
                            .thenComparing(entry -> entry.queueNo == null ? Integer.MAX_VALUE : entry.queueNo)
                            .thenComparing(entry -> entry.registrationId))
                    .map(StubOutpatientPort::callView)
                    .toList();
        }
    }

    private static QueueEntry checkedInEntry(
            String registrationId,
            String patientId,
            String doctorId,
            String departmentId,
            LocalDate visitDate,
            int queueNo,
            OffsetDateTime checkedInAt
    ) {
        QueueEntry entry = new QueueEntry(
                registrationId, patientId, doctorId, departmentId, visitDate, queueNo, "CHECKED_IN");
        entry.checkedInAt = checkedInAt;
        return entry;
    }

    @Override
    public VisitValidity isVisitValid(String registrationId, String patientId, LocalDate visitDate) {
        if (NUMERIC_REGISTRATION_ID.equals(registrationId)) {
            if (NUMERIC_PATIENT_ID.equals(patientId)) {
                return new VisitValidity(true, NUMERIC_REGISTRATION_ID, NUMERIC_PATIENT_ID, "3001", "1001", VISIT_DATE, "SLOT-1", "VISITED");
            }
            return new VisitValidity(false, registrationId, patientId, null, null, visitDate, null, "MISMATCH");
        }
        if ("50005".equals(registrationId)) {
            if ("10005".equals(patientId)) {
                return new VisitValidity(true, "50005", "10005", "3001", "1001", VISIT_DATE, "SLOT-1", "VISITED");
            }
            return new VisitValidity(false, registrationId, patientId, null, null, visitDate, null, "MISMATCH");
        }
        if (HISTORICAL_REGISTRATION_ID.equals(registrationId)) {
            LocalDate historicalDate = LocalDate.now(SHANGHAI).minusDays(3);
            if ("10005".equals(patientId)
                    && (visitDate == null || historicalDate.equals(visitDate))) {
                return new VisitValidity(true, HISTORICAL_REGISTRATION_ID, "10005", "3001", "1001",
                        historicalDate, "SLOT-1", "VISITED");
            }
            return new VisitValidity(false, registrationId, patientId, null, null, visitDate, null, "MISMATCH");
        }
        synchronized (lock) {
            QueueEntry entry = queue.get(registrationId);
            if (entry != null) {
                if (entry.patientId.equals(patientId)
                        && (visitDate == null || entry.visitDate.equals(visitDate))) {
                    return new VisitValidity(true, entry.registrationId, entry.patientId,
                            entry.doctorId, entry.departmentId, entry.visitDate, "SLOT-1", entry.status);
                }
                return new VisitValidity(false, registrationId, patientId, null, null, visitDate, null, "MISMATCH");
            }
        }
        if (!REGISTRATION_ID.equals(registrationId) || !PATIENT_ID.equals(patientId)) {
            return new VisitValidity(false, registrationId, patientId, null, null, visitDate, null, "MISMATCH");
        }
        return new VisitValidity(true, REGISTRATION_ID, PATIENT_ID, "DOC-01", "D01", VISIT_DATE, "SLOT-1", "VISITED");
    }

    @Override
    public RegistrationSummary getRegistrationSummary(String registrationId, String patientId) {
        RegistrationSummary summary = summaryOf(registrationId);
        if (summary == null) {
            throw new DomainExceptions.ResourceNotFoundException("挂号单不存在: " + registrationId);
        }
        if (patientId == null || patientId.isBlank()) {
            return summary;
        }
        if (!summary.patientId().equals(patientId)) {
            throw new DomainExceptions.AccessDeniedForResourceException("挂号单与患者不匹配");
        }
        return summary;
    }

    @Override
    public OutpatientCheckInView checkIn(String registrationId, String doctorId, String idempotencyKey) {
        IdempotencyKeys.requireValid(idempotencyKey);
        String regId = requireRegistrationId(registrationId);
        String docId = requireText(doctorId, "医生编号");
        synchronized (lock) {
            QueueEntry entry = requireQueueEntry(regId);
            if (!entry.doctorId.equals(docId)) {
                throw new DomainExceptions.AccessDeniedForResourceException("挂号单不属于当前医生");
            }
            if ("CHECKED_IN".equals(entry.status)) {
                return checkInView(entry);
            }
            if (!"RESERVED".equals(entry.status)) {
                throw new DomainExceptions.StateConflictException("当前挂号状态不可签到");
            }
            entry.status = "CHECKED_IN";
            entry.checkedInAt = OffsetDateTime.now(ZoneOffset.UTC);
            persistLocked(entry);
            return checkInView(entry);
        }
    }

    @Override
    public OutpatientCallQueueView getCallQueue(String doctorId, LocalDate visitDate) {
        String docId = requireText(doctorId, "医生编号");
        if (visitDate == null) {
            throw new DomainExceptions.ValidationException("就诊日期不能为空");
        }
        // 重登录/重启恢复：先从本地队列表重载当日叫号与到诊状态（库中进度为准）
        reloadPersisted(docId, visitDate);
        // 跨日演示：查询今日队列但尚无当日种子时自动补种，避免次日打开门诊为空
        if (visitDate.equals(LocalDate.now(SHANGHAI))) {
            synchronized (lock) {
                boolean hasToday = queue.values().stream().anyMatch(e -> visitDate.equals(e.visitDate));
                if (!hasToday) {
                    seedLocalDemoQueue(visitDate);
                }
            }
        }
        synchronized (lock) {
            OutpatientCallView current = null;
            List<OutpatientCallView> waiting = new ArrayList<>();
            List<OutpatientCallView> skipped = new ArrayList<>();
            for (QueueEntry entry : entriesOf(docId, visitDate)) {
                if ("IN_PROGRESS".equals(entry.status)) {
                    OutpatientCallView view = callView(entry);
                    if (current == null) {
                        current = view;
                    }
                } else if ("CHECKED_IN".equals(entry.status)) {
                    waiting.add(callView(entry));
                } else if ("SKIPPED".equals(entry.status)) {
                    skipped.add(callView(entry));
                }
            }
            Comparator<OutpatientCallView> byQueueNo = Comparator.comparing((OutpatientCallView row) ->
                            row.queueNo() == null ? Integer.MAX_VALUE : row.queueNo())
                    .thenComparing(OutpatientCallView::registrationId);
            waiting.sort(byQueueNo);
            skipped.sort(byQueueNo);
            return new OutpatientCallQueueView(docId, visitDate, current, waiting, skipped);
        }
    }

    @Override
    public OutpatientCallView callNext(String doctorId, LocalDate visitDate, String idempotencyKey) {
        IdempotencyKeys.requireValid(idempotencyKey);
        String docId = requireText(doctorId, "医生编号");
        if (visitDate == null) {
            throw new DomainExceptions.ValidationException("就诊日期不能为空");
        }
        synchronized (lock) {
            List<QueueEntry> entries = entriesOf(docId, visitDate);
            for (QueueEntry entry : entries) {
                if ("IN_PROGRESS".equals(entry.status)) {
                    throw new DomainExceptions.StateConflictException("当前仍有候诊呼叫未结束");
                }
            }
            QueueEntry next = entries.stream()
                    .filter(entry -> "CHECKED_IN".equals(entry.status))
                    .min(Comparator.comparingInt((QueueEntry row) -> row.queueNo == null ? Integer.MAX_VALUE : row.queueNo)
                            .thenComparing(entry -> entry.registrationId))
                    .orElse(null);
            if (next == null) {
                return null;
            }
            next.status = "IN_PROGRESS";
            next.calledAt = OffsetDateTime.now(ZoneOffset.UTC);
            next.calledBy = docId;
            next.callCount = 1;
            next.arrivedAt = null;
            persistLocked(next);
            return callView(next);
        }
    }

    @Override
    public OutpatientCallView callPatient(String registrationId, String doctorId, String idempotencyKey) {
        IdempotencyKeys.requireValid(idempotencyKey);
        String regId = requireRegistrationId(registrationId);
        String docId = requireText(doctorId, "医生编号");
        synchronized (lock) {
            QueueEntry entry = requireQueueEntry(regId);
            if (!entry.doctorId.equals(docId)) {
                throw new DomainExceptions.AccessDeniedForResourceException("挂号单不属于当前医生");
            }
            if ("CHECKED_IN".equals(entry.status)) {
                boolean anotherInProgress = queue.values().stream()
                        .anyMatch(other -> other != entry
                                && other.doctorId.equals(docId)
                                && other.visitDate.equals(entry.visitDate)
                                && "IN_PROGRESS".equals(other.status));
                if (anotherInProgress) {
                    throw new DomainExceptions.StateConflictException("当前医生仍有未结束的候诊呼叫");
                }
                entry.status = "IN_PROGRESS";
                entry.callCount = 1;
                entry.arrivedAt = null;
            } else if ("IN_PROGRESS".equals(entry.status)) {
                entry.callCount = entry.callCount + 1;
            } else {
                throw new DomainExceptions.StateConflictException("当前挂号状态不可叫号（过号患者请先恢复候诊）");
            }
            entry.calledAt = OffsetDateTime.now(ZoneOffset.UTC);
            entry.calledBy = docId;
            persistLocked(entry);
            return callView(entry);
        }
    }

    @Override
    public OutpatientCallView skipPatient(String registrationId, String doctorId, String reason, String idempotencyKey) {
        IdempotencyKeys.requireValid(idempotencyKey);
        String regId = requireRegistrationId(registrationId);
        String docId = requireText(doctorId, "医生编号");
        synchronized (lock) {
            QueueEntry entry = requireQueueEntry(regId);
            if (!entry.doctorId.equals(docId)) {
                throw new DomainExceptions.AccessDeniedForResourceException("挂号单不属于当前医生");
            }
            if (!"CHECKED_IN".equals(entry.status) && !"IN_PROGRESS".equals(entry.status)) {
                throw new DomainExceptions.StateConflictException("当前挂号状态不可过号");
            }
            entry.status = "SKIPPED";
            entry.arrivedAt = null;
            entry.skipReason = reason == null || reason.isBlank() ? null : reason.trim();
            persistLocked(entry);
            return callView(entry);
        }
    }

    /** N-07 过号恢复：SKIPPED → CHECKED_IN，排到候诊队尾（新 queueNo 为当日最大号 + 1）。 */
    @Override
    public OutpatientCallView restoreSkipped(String registrationId, String doctorId, String idempotencyKey) {
        IdempotencyKeys.requireValid(idempotencyKey);
        String regId = requireRegistrationId(registrationId);
        String docId = requireText(doctorId, "医生编号");
        synchronized (lock) {
            QueueEntry entry = requireQueueEntry(regId);
            if (!entry.doctorId.equals(docId)) {
                throw new DomainExceptions.AccessDeniedForResourceException("挂号单不属于当前医生");
            }
            if (!"SKIPPED".equals(entry.status)) {
                throw new DomainExceptions.StateConflictException("当前挂号不是过号状态，不能恢复候诊");
            }
            int maxOtherQueueNo = entriesOf(docId, entry.visitDate).stream()
                    .filter(other -> other != entry)
                    .map(other -> other.queueNo == null ? 0 : other.queueNo)
                    .max(Integer::compareTo)
                    .orElse(0);
            if (maxOtherQueueNo > 0) {
                entry.queueNo = maxOtherQueueNo + 1;
            }
            entry.status = "CHECKED_IN";
            entry.skipReason = null;
            entry.arrivedAt = null;
            entry.calledAt = null;
            entry.calledBy = null;
            entry.callCount = 0;
            persistLocked(entry);
            return callView(entry);
        }
    }

    /**
     * N-08 确认到诊：仅当前叫号 IN_PROGRESS 可确认，arrivedAt 写穿落库，
     * 重登录经 N-02 队列恢复已到诊；重复确认幂等保留首次时刻。
     */
    @Override
    public OutpatientCallView confirmArrival(String registrationId, String doctorId, String idempotencyKey) {
        IdempotencyKeys.requireValid(idempotencyKey);
        String regId = requireRegistrationId(registrationId);
        String docId = requireText(doctorId, "医生编号");
        synchronized (lock) {
            QueueEntry entry = queue.get(regId);
            if (entry == null) {
                entry = loadPersisted(regId);
                if (entry != null) {
                    queue.put(regId, entry);
                }
            }
            if (entry == null) {
                throw new DomainExceptions.ResourceNotFoundException("挂号单不存在: " + regId);
            }
            if (!entry.doctorId.equals(docId)) {
                throw new DomainExceptions.AccessDeniedForResourceException("挂号单不属于当前医生");
            }
            if (!"IN_PROGRESS".equals(entry.status)) {
                throw new DomainExceptions.StateConflictException("当前挂号不是叫号中状态，不能确认到诊");
            }
            if (entry.arrivedAt == null) {
                entry.arrivedAt = OffsetDateTime.now(ZoneOffset.UTC)
                        .truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
            }
            persistLocked(entry);
            return callView(entry);
        }
    }

    /**
     * 本地演示/沙箱辅助：完成门诊接诊并释放诊位（等价虚拟 R021）。
     * 已完成时幂等返回；仅 IN_PROGRESS 可完成；指定医生时校验归属。
     */
    @Override
    public OutpatientCallView completeVisit(String registrationId, String doctorId, String idempotencyKey) {
        IdempotencyKeys.requireValid(idempotencyKey);
        return completeVisit(registrationId, doctorId);
    }

    public OutpatientCallView completeVisit(String registrationId, String doctorId) {
        String regId = requireRegistrationId(registrationId);
        String docId = doctorId == null || doctorId.isBlank() ? null : doctorId.trim();
        synchronized (lock) {
            QueueEntry entry = requireQueueEntry(regId);
            if (docId != null && !entry.doctorId.equals(docId)) {
                throw new DomainExceptions.AccessDeniedForResourceException("挂号单不属于当前医生");
            }
            if ("VISITED".equals(entry.status)) {
                return callView(entry);
            }
            if (!"IN_PROGRESS".equals(entry.status)) {
                throw new DomainExceptions.StateConflictException("当前挂号状态不可完成接诊");
            }
            entry.status = "VISITED";
            persistLocked(entry);
            return callView(entry);
        }
    }

    private List<QueueEntry> entriesOf(String doctorId, LocalDate visitDate) {
        return queue.values().stream()
                .filter(entry -> entry.doctorId.equals(doctorId) && entry.visitDate.equals(visitDate))
                .toList();
    }

    private QueueEntry requireQueueEntry(String registrationId) {
        QueueEntry entry = queue.get(registrationId);
        if (entry == null) {
            throw new DomainExceptions.ResourceNotFoundException("挂号单不存在: " + registrationId);
        }
        return entry;
    }

    private static OutpatientCheckInView checkInView(QueueEntry entry) {
        return new OutpatientCheckInView(
                entry.registrationId,
                entry.patientId,
                entry.doctorId,
                entry.departmentId,
                entry.visitDate,
                entry.queueNo,
                entry.status,
                entry.checkedInAt
        );
    }

    private static OutpatientCallView callView(QueueEntry entry) {
        return new OutpatientCallView(
                entry.registrationId,
                entry.patientId,
                entry.doctorId,
                entry.departmentId,
                entry.visitDate,
                entry.queueNo,
                entry.status,
                entry.calledAt,
                entry.calledBy,
                entry.callCount,
                entry.skipReason,
                entry.arrivedAt
        );
    }

    private RegistrationSummary summaryOf(String registrationId) {
        if (registrationId == null) {
            return null;
        }
        if (NUMERIC_REGISTRATION_ID.equals(registrationId)) {
            return new RegistrationSummary(
                    NUMERIC_REGISTRATION_ID, NUMERIC_PATIENT_ID, "3001", "1001", VISIT_DATE, "09:00", "09:15", "VISITED"
            );
        }
        if ("50005".equals(registrationId)) {
            return new RegistrationSummary(
                    "50005", "10005", "3001", "1001", VISIT_DATE, "09:00", "09:15", "VISITED"
            );
        }
        if (HISTORICAL_REGISTRATION_ID.equals(registrationId)) {
            return new RegistrationSummary(
                    HISTORICAL_REGISTRATION_ID, "10005", "3001", "1001",
                    LocalDate.now(SHANGHAI).minusDays(3), "09:00", "09:15", "VISITED"
            );
        }
        if ("50099".equals(registrationId)) {
            return new RegistrationSummary(
                    "50099", NUMERIC_PATIENT_ID, "3001", "1001", VISIT_DATE, "09:00", "09:15", "CANCELLED"
            );
        }
        if (REGISTRATION_ID.equals(registrationId)) {
            return new RegistrationSummary(
                    REGISTRATION_ID, PATIENT_ID, "DOC-01", "D01", VISIT_DATE, "09:00", "09:15", "VISITED"
            );
        }
        synchronized (lock) {
            QueueEntry entry = queue.get(registrationId);
            if (entry == null) {
                return null;
            }
            return new RegistrationSummary(
                    entry.registrationId,
                    entry.patientId,
                    entry.doctorId,
                    entry.departmentId,
                    entry.visitDate,
                    "09:00",
                    "09:15",
                    entry.status
            );
        }
    }

    // ---- 队列持久化（V9 outpatient_call_queue + V12 arrived_at，失败降级内存） ----

    /** 调用方须持有 lock。 */
    private void persistLocked(QueueEntry entry) {
        if (jdbc == null || entry.doctorId == null || entry.visitDate == null) {
            return;
        }
        try {
            jdbc.update("""
                    INSERT INTO outpatient_call_queue
                      (registration_id, patient_id, doctor_id, department_id, visit_date, queue_no,
                       status, checked_in_at, called_at, called_by, call_count, skip_reason,
                       check_in_synced, complete_synced, arrived_at, updated_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    ON DUPLICATE KEY UPDATE
                      patient_id = VALUES(patient_id), doctor_id = VALUES(doctor_id),
                      department_id = VALUES(department_id), visit_date = VALUES(visit_date),
                      queue_no = VALUES(queue_no), status = VALUES(status),
                      checked_in_at = VALUES(checked_in_at), called_at = VALUES(called_at),
                      called_by = VALUES(called_by), call_count = VALUES(call_count),
                      skip_reason = VALUES(skip_reason), arrived_at = VALUES(arrived_at),
                      updated_at = VALUES(updated_at)
                    """,
                    entry.registrationId, entry.patientId, entry.doctorId, entry.departmentId,
                    java.sql.Date.valueOf(entry.visitDate), entry.queueNo, entry.status,
                    toTimestamp(entry.checkedInAt), toTimestamp(entry.calledAt), entry.calledBy,
                    entry.callCount, entry.skipReason, 0, 0, toTimestamp(entry.arrivedAt),
                    Timestamp.valueOf(LocalDateTime.now(ZoneOffset.UTC)));
        } catch (RuntimeException ex) {
            log.warn("叫号队列落库失败，降级内存 registrationId={}: {}", entry.registrationId, ex.getMessage());
        }
    }

    private QueueEntry loadPersisted(String registrationId) {
        if (jdbc == null) {
            return null;
        }
        try {
            return jdbc.query(
                    "SELECT * FROM outpatient_call_queue WHERE registration_id = ?",
                    (rs, rowNum) -> fromRow(rs), registrationId).stream().findFirst().orElse(null);
        } catch (RuntimeException ex) {
            log.warn("叫号队列重载失败，降级内存 registrationId={}: {}", registrationId, ex.getMessage());
            return null;
        }
    }

    /** 队列操作前重载该医生当日条目：库中叫号/到诊进度覆盖内存，内存独有条目保留。 */
    private void reloadPersisted(String doctorId, LocalDate visitDate) {
        if (jdbc == null || doctorId == null || visitDate == null) {
            return;
        }
        try {
            var rows = jdbc.query(
                    "SELECT * FROM outpatient_call_queue WHERE doctor_id = ? AND visit_date = ?",
                    (rs, rowNum) -> fromRow(rs), doctorId, java.sql.Date.valueOf(visitDate));
            synchronized (lock) {
                for (QueueEntry row : rows) {
                    queue.put(row.registrationId, row);
                }
            }
        } catch (RuntimeException ex) {
            log.warn("叫号队列重载失败，降级内存 doctorId={} visitDate={}: {}",
                    doctorId, visitDate, ex.getMessage());
        }
    }

    /** 显式重置/重种演示队列时清当日落库进度，避免旧叫号/到诊状态被重载复活。 */
    private void clearPersistedForDate(LocalDate visitDate) {
        if (jdbc == null || visitDate == null) {
            return;
        }
        try {
            jdbc.update("DELETE FROM outpatient_call_queue WHERE visit_date = ?",
                    java.sql.Date.valueOf(visitDate));
        } catch (RuntimeException ex) {
            log.warn("叫号队列清表失败，降级内存 visitDate={}: {}", visitDate, ex.getMessage());
        }
    }

    private static QueueEntry fromRow(java.sql.ResultSet rs) throws java.sql.SQLException {
        QueueEntry entry = new QueueEntry(
                rs.getString("registration_id"),
                rs.getString("patient_id"),
                rs.getString("doctor_id"),
                rs.getString("department_id"),
                rs.getDate("visit_date") == null ? null : rs.getDate("visit_date").toLocalDate(),
                (Integer) rs.getObject("queue_no"),
                rs.getString("status"));
        entry.checkedInAt = toOffset(rs.getTimestamp("checked_in_at"));
        entry.calledAt = toOffset(rs.getTimestamp("called_at"));
        entry.calledBy = rs.getString("called_by");
        entry.callCount = rs.getInt("call_count");
        entry.skipReason = rs.getString("skip_reason");
        try {
            entry.arrivedAt = toOffset(rs.getTimestamp("arrived_at"));
        } catch (java.sql.SQLException ex) {
            entry.arrivedAt = null; // V12 前旧表无 arrived_at 列时降级
        }
        return entry;
    }

    private static Timestamp toTimestamp(OffsetDateTime value) {
        return value == null ? null
                : Timestamp.valueOf(value.withOffsetSameInstant(ZoneOffset.UTC).toLocalDateTime());
    }

    private static OffsetDateTime toOffset(Timestamp value) {
        return value == null ? null : value.toLocalDateTime().atOffset(ZoneOffset.UTC);
    }

    private static String requireRegistrationId(String raw) {
        return requireText(raw, "挂号单编号");
    }

    private static String requireText(String raw, String label) {
        if (raw == null || raw.isBlank()) {
            throw new DomainExceptions.ValidationException(label + "不能为空");
        }
        return raw.trim();
    }

    private static final class QueueEntry {
        private final String registrationId;
        private final String patientId;
        private final String doctorId;
        private final String departmentId;
        private final LocalDate visitDate;
        private Integer queueNo;
        private String status;
        private OffsetDateTime checkedInAt;
        private OffsetDateTime calledAt;
        private String calledBy;
        private int callCount;
        private String skipReason;
        private OffsetDateTime arrivedAt;

        private QueueEntry(
                String registrationId,
                String patientId,
                String doctorId,
                String departmentId,
                LocalDate visitDate,
                Integer queueNo,
                String status
        ) {
            this.registrationId = registrationId;
            this.patientId = patientId;
            this.doctorId = doctorId;
            this.departmentId = departmentId;
            this.visitDate = visitDate;
            this.queueNo = queueNo;
            this.status = status;
        }
    }
}
