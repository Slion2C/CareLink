package com.carelink.inpatient.infrastructure.integration.stub;

import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.integration.port.IdempotencyKeys;
import com.carelink.inpatient.infrastructure.integration.port.OutpatientPort;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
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

    static final String REGISTRATION_ID = "REG-10001";
    static final String PATIENT_ID = "P-10001";
    static final String NUMERIC_REGISTRATION_ID = "50001";
    static final String NUMERIC_PATIENT_ID = "10001";
    private static final LocalDate VISIT_DATE = LocalDate.of(2026, 12, 20);
    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    private final Object lock = new Object();
    private final Map<String, QueueEntry> queue = new LinkedHashMap<>();

    public StubOutpatientPort() {
        resetQueueForDate(LocalDate.now(SHANGHAI));
    }

    /**
     * 测试辅助：重置指定日期的候诊队列为默认三条 RESERVED 预约挂号。
     */
    public void resetQueueForDate(LocalDate visitDate) {
        if (visitDate == null) {
            throw new DomainExceptions.ValidationException("重置队列日期不能为空");
        }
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
     */
    public void seedLocalDemoQueue(LocalDate visitDate) {
        if (visitDate == null) {
            throw new DomainExceptions.ValidationException("初始化演示队列日期不能为空");
        }
        OffsetDateTime checkedInAt = OffsetDateTime.now(ZoneOffset.UTC);
        synchronized (lock) {
            queue.entrySet().removeIf(entry -> visitDate.equals(entry.getValue().visitDate));
            queue.put("60001", checkedInEntry("60001", "10001", "3001", "1001", visitDate, 1, checkedInAt));
            queue.put("60002", checkedInEntry("60002", "10002", "3001", "1001", visitDate, 2, checkedInAt));
            queue.put("60003", new QueueEntry("60003", "10005", "3002", "1002", visitDate, 1, "RESERVED"));
            queue.put("60004", checkedInEntry("60004", "10005", "3001", "1001", visitDate, 3, checkedInAt));
            queue.put("60005", new QueueEntry("60005", "10001", "3001", "1001", visitDate, 4, "RESERVED"));
            queue.put("60011", checkedInEntry("60011", "10001", "3004", "1001", visitDate, 1, checkedInAt));
            queue.put("60012", new QueueEntry("60012", "10002", "3004", "1001", visitDate, 2, "RESERVED"));
        }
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
            return checkInView(entry);
        }
    }

    @Override
    public OutpatientCallQueueView getCallQueue(String doctorId, LocalDate visitDate) {
        String docId = requireText(doctorId, "医生编号");
        if (visitDate == null) {
            throw new DomainExceptions.ValidationException("就诊日期不能为空");
        }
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
            } else if ("IN_PROGRESS".equals(entry.status)) {
                entry.callCount = entry.callCount + 1;
            } else {
                throw new DomainExceptions.StateConflictException("当前挂号状态不可叫号（过号患者请先恢复候诊）");
            }
            entry.calledAt = OffsetDateTime.now(ZoneOffset.UTC);
            entry.calledBy = docId;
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
            entry.skipReason = reason == null || reason.isBlank() ? null : reason.trim();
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
            entry.calledAt = null;
            entry.calledBy = null;
            entry.callCount = 0;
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
                entry.skipReason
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
