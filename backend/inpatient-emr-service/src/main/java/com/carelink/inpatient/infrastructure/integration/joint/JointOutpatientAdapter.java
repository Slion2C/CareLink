package com.carelink.inpatient.infrastructure.integration.joint;

import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.integration.joint.RegistrationInternalFeignClient.OperatorRequest;
import com.carelink.inpatient.infrastructure.integration.joint.RegistrationInternalFeignClient.RegistrationOrderPage;
import com.carelink.inpatient.infrastructure.integration.joint.RegistrationInternalFeignClient.RegistrationOrderView;
import com.carelink.inpatient.infrastructure.integration.port.IdempotencyKeys;
import com.carelink.inpatient.infrastructure.integration.port.OutpatientPort;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * joint 门诊签到叫号（N-01～N-05）：本地队列状态机 + 同步余组已有接口，目标余组零新增接口。
 *
 * <p>语义与 local-stub（StubOutpatientPort）一致：仅 RESERVED 可签到、签到幂等、
 * 叫号置 IN_PROGRESS、过号 SKIPPED、已有 IN_PROGRESS 时再叫号冲突、重呼 callCount+1、
 * 候诊队列按 queueNo 升序。返回结构与 stub/前端契约不变。
 *
 * <p>本地队列持久化（V9 {@code outpatient_call_queue}）：每次状态变更写穿落库，
 * 队列操作前从库重载当日条目合并（库中叫号进度为准），重启恢复
 * 签到/叫号/过号/callCount，多实例经共享库互可见。落库/重载失败降级为
 * 进程内存并 warn，不阻断门诊流程。无 JdbcTemplate 时（单测构造）纯内存。
 *
 * <p>同步余组已有接口：签到调 R020、完成就诊调 R021、队列种子与按患者查今日挂号用
 * R024（单条种子用 R035 summary）。R020/R021/R024 只有 Web 路径、无内部版，
 * <b>待余组确认服务身份调用</b>（见 RegistrationInternalFeignClient 注释）；
 * 同步失败一律降级为本地状态并记录 warn 日志，不抛「尚未开放」、不阻断门诊流程，
 * 幂等重放（重复签到/重复完成）时会重试未成功的同步。
 */
@Component
@ConditionalOnProperty(name = "carelink.integration.mode", havingValue = "joint")
public class JointOutpatientAdapter implements OutpatientPort {

    private static final Logger log = LoggerFactory.getLogger(JointOutpatientAdapter.class);
    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final Set<String> TERMINAL_STATUSES =
            Set.of("VISITED", "CANCELLED", "SUSPENDED_CANCELLED", "NO_SHOW");
    private static final Set<String> TODAY_REGISTRATION_STATUSES =
            Set.of("RESERVED", "CHECKED_IN", "VISITED");

    private final RegistrationInternalFeignClient registration;
    private final JdbcTemplate jdbc;
    private final Object lock = new Object();
    private final Map<String, QueueEntry> queue = new LinkedHashMap<>();

    @Autowired
    public JointOutpatientAdapter(RegistrationInternalFeignClient registration, JdbcTemplate jdbc) {
        this.registration = registration;
        this.jdbc = jdbc;
    }

    /** 单测/无库环境：纯内存队列。 */
    public JointOutpatientAdapter(RegistrationInternalFeignClient registration) {
        this(registration, null);
    }

    @Override
    public VisitValidity isVisitValid(String registrationId, String patientId, LocalDate visitDate) {
        requireText(registrationId, "挂号单编号");
        requireText(patientId, "患者编号");
        RemoteEnvelope<VisitValidity> envelope = registration.visitValid(registrationId, patientId, visitDate);
        VisitValidity result = JointErrorMapper.unwrap(envelope.code(), envelope.message(), envelope.data());
        // R026 错配只认 valid=false，不依赖 status="MISMATCH"（余组错配时 status 可为任意/空值）；
        // 反之 status=MISMATCH 时即使 valid 误报 true 也按错配降级，fail-closed。
        if (result.valid() && "MISMATCH".equals(result.status())) {
            return new VisitValidity(false, result.registrationId(), result.patientId(),
                    result.doctorId(), result.departmentId(), result.visitDate(), result.slotId(), result.status());
        }
        return result;
    }

    @Override
    public RegistrationSummary getRegistrationSummary(String registrationId, String patientId) {
        requireText(registrationId, "挂号单编号");
        // R035 文档 patientId 必填，但沈组多处调用方靠 summary 反查 patientId；
        // 适配原则：有则传并复核归属，无则省略参数请求（余组若强制必填将返回错误码，
        // 由 JointErrorMapper 映射），不在本地 fail-fast 打断 joint 流程。
        String pid = patientId == null || patientId.isBlank() ? null : patientId.trim();
        RemoteEnvelope<RegistrationSummary> envelope = registration.summary(registrationId, pid);
        RegistrationSummary summary = JointErrorMapper.unwrap(envelope.code(), envelope.message(), envelope.data());
        if (pid != null && summary.patientId() != null && !summary.patientId().equals(pid)) {
            throw new DomainExceptions.AccessDeniedForResourceException("挂号单与患者不匹配");
        }
        return summary;
    }

    /**
     * 按患者查今日挂号：R024（patientId + visitDate=今日，Asia/Shanghai）实现，
     * 取 queueNo 最小的一条有效挂号（RESERVED/CHECKED_IN/VISITED）并种子本地队列；
     * 查询失败降级返回 null（入院申请自动带入静默缺失，不阻断手工填写）。
     */
    @Override
    public RegistrationSummary findTodayRegistrationByPatient(String patientId) {
        if (patientId == null || patientId.isBlank()) {
            return null;
        }
        String pid = patientId.trim();
        LocalDate today = LocalDate.now(SHANGHAI);
        List<RegistrationOrderView> orders;
        try {
            orders = queryOrders(pid, null, today);
        } catch (RuntimeException ex) {
            log.warn("R024 按患者查今日挂号失败，降级返回 null: {}", ex.getMessage());
            return null;
        }
        RegistrationOrderView chosen = orders.stream()
                .filter(order -> order.registrationId() != null && !order.registrationId().isBlank())
                .filter(order -> order.visitDate() == null || today.equals(order.visitDate()))
                .filter(order -> order.status() != null && TODAY_REGISTRATION_STATUSES.contains(order.status()))
                .min(Comparator.comparingInt(
                                (RegistrationOrderView order) -> order.queueNo() == null ? Integer.MAX_VALUE : order.queueNo())
                        .thenComparing(RegistrationOrderView::registrationId))
                .orElse(null);
        if (chosen == null) {
            return null;
        }
        synchronized (lock) {
            mergeRemoteOrder(chosen, today);
        }
        return new RegistrationSummary(
                chosen.registrationId(),
                chosen.patientId() == null ? pid : chosen.patientId(),
                chosen.doctorId(),
                chosen.effectiveDepartmentId(),
                chosen.visitDate() == null ? today : chosen.visitDate(),
                chosen.startTime(),
                chosen.endTime(),
                chosen.status()
        );
    }

    /** N-01 签到：本地状态机先行，同步 R020；同步失败降级本地 CHECKED_IN。 */
    @Override
    public OutpatientCheckInView checkIn(String registrationId, String doctorId, String idempotencyKey) {
        IdempotencyKeys.requireValid(idempotencyKey);
        String regId = requiredText(registrationId, "挂号单编号");
        String docId = requiredText(doctorId, "医生编号");
        QueueEntry entry = ensureEntry(regId, docId);
        boolean needSync;
        synchronized (lock) {
            requireOwnership(entry, docId);
            if ("CHECKED_IN".equals(entry.status)) {
                needSync = !entry.checkInSynced;
            } else if ("RESERVED".equals(entry.status)) {
                entry.status = "CHECKED_IN";
                if (entry.checkedInAt == null) {
                    entry.checkedInAt = OffsetDateTime.now(ZoneOffset.UTC);
                }
                needSync = true;
            } else {
                throw new DomainExceptions.StateConflictException("当前挂号状态不可签到");
            }
        }
        if (needSync) {
            syncCheckIn(entry, docId);
        }
        persist(entry);
        synchronized (lock) {
            return checkInView(entry);
        }
    }

    /** N-02 候诊队列：先经 R024（doctorId + visitDate）种子/刷新，失败降级本地队列。 */
    @Override
    public OutpatientCallQueueView getCallQueue(String doctorId, LocalDate visitDate) {
        String docId = requiredText(doctorId, "医生编号");
        if (visitDate == null) {
            throw new DomainExceptions.ValidationException("就诊日期不能为空");
        }
        reloadPersisted(docId, visitDate);
        refreshQueueFromRemote(docId, visitDate);
        synchronized (lock) {
            OutpatientCallView current = null;
            List<OutpatientCallView> waiting = new ArrayList<>();
            List<OutpatientCallView> skipped = new ArrayList<>();
            for (QueueEntry entry : entriesOf(docId, visitDate)) {
                if ("IN_PROGRESS".equals(entry.status)) {
                    OutpatientCallView view = callView(entry);
                    if (current == null || queueNoOf(view) < queueNoOf(current)) {
                        current = view;
                    }
                } else if ("CHECKED_IN".equals(entry.status)) {
                    waiting.add(callView(entry));
                } else if ("SKIPPED".equals(entry.status)) {
                    skipped.add(callView(entry));
                }
            }
            Comparator<OutpatientCallView> byQueueNo = Comparator
                    .comparingInt(JointOutpatientAdapter::queueNoOf)
                    .thenComparing(OutpatientCallView::registrationId);
            waiting.sort(byQueueNo);
            skipped.sort(byQueueNo);
            return new OutpatientCallQueueView(docId, visitDate, current, waiting, skipped);
        }
    }

    /** N-03 叫下一位：先经 R024 刷新种子，再走本地状态机（余组无叫号接口，不同步）。 */
    @Override
    public OutpatientCallView callNext(String doctorId, LocalDate visitDate, String idempotencyKey) {
        IdempotencyKeys.requireValid(idempotencyKey);
        String docId = requiredText(doctorId, "医生编号");
        if (visitDate == null) {
            throw new DomainExceptions.ValidationException("就诊日期不能为空");
        }
        reloadPersisted(docId, visitDate);
        refreshQueueFromRemote(docId, visitDate);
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

    /** N-04 指定叫号/重呼：本地状态机（余组无叫号接口，不同步）。 */
    @Override
    public OutpatientCallView callPatient(String registrationId, String doctorId, String idempotencyKey) {
        IdempotencyKeys.requireValid(idempotencyKey);
        String regId = requiredText(registrationId, "挂号单编号");
        String docId = requiredText(doctorId, "医生编号");
        QueueEntry ensured = ensureEntry(regId, docId);
        reloadPersisted(docId, ensured.visitDate);
        synchronized (lock) {
            QueueEntry entry = queue.getOrDefault(regId, ensured);
            requireOwnership(entry, docId);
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

    /** N-05 过号跳过：本地状态机（余组无跳号接口，不同步；不调 R022 爽约，语义不同）。 */
    @Override
    public OutpatientCallView skipPatient(String registrationId, String doctorId, String reason, String idempotencyKey) {
        IdempotencyKeys.requireValid(idempotencyKey);
        String regId = requiredText(registrationId, "挂号单编号");
        String docId = requiredText(doctorId, "医生编号");
        QueueEntry entry = ensureEntry(regId, docId);
        synchronized (lock) {
            requireOwnership(entry, docId);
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

    /**
     * N-07 过号恢复：SKIPPED → CHECKED_IN，排到候诊队尾
     * （新 queueNo 为同医生当日最大号 + 1，无其他候诊保留原号）。
     * 本地状态机（余组无恢复接口，不同步；挂号本身仍为已签到），落库持久化。
     */
    @Override
    public OutpatientCallView restoreSkipped(String registrationId, String doctorId, String idempotencyKey) {
        IdempotencyKeys.requireValid(idempotencyKey);
        String regId = requiredText(registrationId, "挂号单编号");
        String docId = requiredText(doctorId, "医生编号");
        QueueEntry ensured = ensureEntry(regId, docId);
        reloadPersisted(docId, ensured.visitDate);
        synchronized (lock) {
            QueueEntry entry = queue.getOrDefault(regId, ensured);
            requireOwnership(entry, docId);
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
     * N-08 确认到诊：仅当前叫号 IN_PROGRESS 可确认，arrivedAt 写穿落库
     * （outpatient_call_queue.arrived_at），重登录/重启经 N-02 队列恢复；
     * 重复确认幂等保留首次时刻。余组无对应接口，不同步。
     */
    @Override
    public OutpatientCallView confirmArrival(String registrationId, String doctorId, String idempotencyKey) {
        IdempotencyKeys.requireValid(idempotencyKey);
        String regId = requiredText(registrationId, "挂号单编号");
        String docId = requiredText(doctorId, "医生编号");
        QueueEntry ensured = ensureEntry(regId, docId);
        reloadPersisted(docId, ensured.visitDate);
        synchronized (lock) {
            QueueEntry entry = queue.getOrDefault(regId, ensured);
            requireOwnership(entry, docId);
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
     * N-06 完成就诊并释放叫号位：本地置 VISITED 后同步 R021；
     * 同步失败降级本地并 warn，重复调用幂等且会重试未成功的同步。
     * 本地允许 IN_PROGRESS/CHECKED_IN 完成（R021 允许 RESERVED/CHECKED_IN；
     * CHECKED_IN 兼容叫号进度恢复场景），RESERVED/SKIPPED/终态拒绝。
     */
    @Override
    public OutpatientCallView completeVisit(String registrationId, String doctorId, String idempotencyKey) {
        IdempotencyKeys.requireValid(idempotencyKey);
        return completeVisit(registrationId, doctorId);
    }

    public OutpatientCallView completeVisit(String registrationId, String doctorId) {
        String regId = requiredText(registrationId, "挂号单编号");
        String docId = doctorId == null || doctorId.isBlank() ? null : doctorId.trim();
        QueueEntry entry = ensureEntry(regId, docId);
        boolean needSync;
        synchronized (lock) {
            if (docId != null) {
                requireOwnership(entry, docId);
            }
            if ("VISITED".equals(entry.status)) {
                needSync = !entry.completeSynced;
            } else if ("IN_PROGRESS".equals(entry.status) || "CHECKED_IN".equals(entry.status)) {
                entry.status = "VISITED";
                needSync = true;
            } else {
                throw new DomainExceptions.StateConflictException("当前挂号状态不可完成接诊");
            }
        }
        if (needSync) {
            syncVisitComplete(entry, docId);
        }
        persist(entry);
        synchronized (lock) {
            return callView(entry);
        }
    }

    // ---- 余组同步（全部失败降级，不抛错） ----

    private void syncCheckIn(QueueEntry entry, String doctorId) {
        try {
            RemoteEnvelope<RegistrationOrderView> envelope = registration.checkInOrder(
                    entry.registrationId,
                    IdempotencyKeys.fit("shen-check-in-" + entry.registrationId),
                    new OperatorRequest(doctorId, null));
            RegistrationOrderView order = unwrapOrder(envelope);
            synchronized (lock) {
                mergeOrderMetadata(entry, order);
                if (order.effectiveCheckedInAt() != null) {
                    entry.checkedInAt = order.effectiveCheckedInAt();
                }
                entry.checkInSynced = true;
            }
        } catch (RuntimeException ex) {
            log.warn("R020 签到同步失败，降级为本地 CHECKED_IN registrationId={}: {}",
                    entry.registrationId, ex.getMessage());
        }
    }

    private void syncVisitComplete(QueueEntry entry, String doctorId) {
        try {
            RemoteEnvelope<RegistrationOrderView> envelope = registration.visitCompleteOrder(
                    entry.registrationId,
                    IdempotencyKeys.fit("shen-visit-complete-" + entry.registrationId),
                    new OperatorRequest(doctorId, null));
            RegistrationOrderView order = unwrapOrder(envelope);
            synchronized (lock) {
                mergeOrderMetadata(entry, order);
                entry.completeSynced = true;
                entry.checkInSynced = true;
            }
        } catch (RuntimeException ex) {
            log.warn("R021 完成就诊同步失败，降级为本地 VISITED registrationId={}: {}",
                    entry.registrationId, ex.getMessage());
        }
    }

    private void refreshQueueFromRemote(String doctorId, LocalDate visitDate) {
        List<RegistrationOrderView> orders;
        try {
            orders = queryOrders(null, doctorId, visitDate);
        } catch (RuntimeException ex) {
            log.warn("R024 队列刷新失败，降级为本地队列 doctorId={} visitDate={}: {}",
                    doctorId, visitDate, ex.getMessage());
            return;
        }
        synchronized (lock) {
            for (RegistrationOrderView order : orders) {
                if (order.registrationId() == null || order.registrationId().isBlank()) {
                    continue;
                }
                if (order.visitDate() != null && !visitDate.equals(order.visitDate())) {
                    continue;
                }
                mergeRemoteOrder(order, visitDate);
                QueueEntry merged = queue.get(order.registrationId());
                if (merged != null) {
                    persistLocked(merged);
                }
            }
        }
    }

    private List<RegistrationOrderView> queryOrders(String patientId, String doctorId, LocalDate visitDate) {
        RemoteEnvelope<RegistrationOrderPage> envelope = registration.orders(
                patientId, doctorId, visitDate, visitDate, visitDate, null, 1, 100);
        if (envelope == null) {
            throw new DomainExceptions.ExternalServiceException("挂号系统返回空响应");
        }
        RegistrationOrderPage page = JointErrorMapper.unwrap(envelope.code(), envelope.message(), envelope.data());
        return page.items() == null ? List.of() : page.items();
    }

    private static RegistrationOrderView unwrapOrder(RemoteEnvelope<RegistrationOrderView> envelope) {
        if (envelope == null) {
            throw new DomainExceptions.ExternalServiceException("挂号系统返回空响应");
        }
        return JointErrorMapper.unwrap(envelope.code(), envelope.message(), envelope.data());
    }

    // ---- 本地队列种子与合并（merge* 调用方须持有 lock） ----

    /**
     * 取本地条目；缺失时经 R035 summary 种子（直调 Feign，patientId 可选，
     * 不走 Port 的 patientId 必填校验），summary 失败则建占位条目
     * （doctorId=调用方、visitDate=今日、status=RESERVED、患者/科室未知）降级不阻断，
     * 后续 R020/R024 同步成功时会回填元数据。占位条目可能与余组真实状态不一致，
     * 属同步降级的已知代价，靠 warn 日志与幂等重试收敛。
     */
    private QueueEntry ensureEntry(String registrationId, String doctorIdHint) {
        synchronized (lock) {
            QueueEntry existing = queue.get(registrationId);
            if (existing != null) {
                return existing;
            }
        }
        QueueEntry persisted = loadPersisted(registrationId);
        if (persisted != null) {
            synchronized (lock) {
                QueueEntry existing = queue.putIfAbsent(persisted.registrationId, persisted);
                return existing == null ? persisted : existing;
            }
        }
        QueueEntry seeded;
        try {
            RemoteEnvelope<RegistrationSummary> envelope = registration.summary(registrationId, null);
            if (envelope == null) {
                throw new DomainExceptions.ExternalServiceException("挂号系统返回空响应");
            }
            RegistrationSummary summary = JointErrorMapper.unwrap(envelope.code(), envelope.message(), envelope.data());
            if (summary.registrationId() == null || summary.registrationId().isBlank()) {
                throw new DomainExceptions.ExternalServiceException("挂号系统返回空摘要");
            }
            seeded = new QueueEntry(
                    summary.registrationId(),
                    summary.patientId(),
                    summary.doctorId() == null ? doctorIdHint : summary.doctorId(),
                    summary.departmentId(),
                    summary.visitDate() == null ? LocalDate.now(SHANGHAI) : summary.visitDate(),
                    null,
                    normalizeStatus(summary.status()));
            seeded.checkInSynced = "CHECKED_IN".equals(seeded.status) || "VISITED".equals(seeded.status);
            seeded.completeSynced = "VISITED".equals(seeded.status);
        } catch (RuntimeException ex) {
            log.warn("R035 挂号摘要种子失败，降级为本地占位条目 registrationId={}: {}",
                    registrationId, ex.getMessage());
            seeded = new QueueEntry(
                    registrationId, null, doctorIdHint, null,
                    LocalDate.now(SHANGHAI), null, "RESERVED");
        }
        synchronized (lock) {
            QueueEntry existing = queue.putIfAbsent(seeded.registrationId, seeded);
            QueueEntry entry = existing == null ? seeded : existing;
            if (entry.queueNo == null) {
                entry.queueNo = nextQueueNo(entry.doctorId, entry.visitDate);
            }
            persistLocked(entry);
            return entry;
        }
    }

    /** 把 R024 订单合并进本地队列：本地叫号进度（IN_PROGRESS/SKIPPED）不被余组旧状态覆盖。 */
    private void mergeRemoteOrder(RegistrationOrderView order, LocalDate fallbackDate) {
        String remoteStatus = normalizeStatus(order.status());
        QueueEntry entry = queue.get(order.registrationId());
        if (entry == null) {
            entry = new QueueEntry(
                    order.registrationId(),
                    order.patientId(),
                    order.doctorId(),
                    order.effectiveDepartmentId(),
                    order.visitDate() == null ? fallbackDate : order.visitDate(),
                    order.queueNo(),
                    remoteStatus);
            entry.checkedInAt = order.effectiveCheckedInAt();
            entry.checkInSynced = "CHECKED_IN".equals(remoteStatus) || "VISITED".equals(remoteStatus);
            entry.completeSynced = "VISITED".equals(remoteStatus);
            queue.put(entry.registrationId, entry);
            if (entry.queueNo == null) {
                entry.queueNo = nextQueueNo(entry.doctorId, entry.visitDate);
            }
            return;
        }
        mergeOrderMetadata(entry, order);
        if (TERMINAL_STATUSES.contains(remoteStatus)) {
            // 余组终态（已就诊/取消/爽约）覆盖本地非终态；本地已 VISITED 时同步标记收敛。
            if (!"VISITED".equals(entry.status)) {
                entry.status = remoteStatus;
            }
            if ("VISITED".equals(remoteStatus)) {
                entry.completeSynced = true;
                entry.checkInSynced = true;
            }
        } else if ("CHECKED_IN".equals(remoteStatus) && "RESERVED".equals(entry.status)) {
            entry.status = "CHECKED_IN";
            if (entry.checkedInAt == null) {
                entry.checkedInAt = order.effectiveCheckedInAt();
            }
            entry.checkInSynced = true;
        }
        // 余组 RESERVED 不降级本地 CHECKED_IN/IN_PROGRESS/SKIPPED（本地进度领先或同步未达）。
    }

    private static void mergeOrderMetadata(QueueEntry entry, RegistrationOrderView order) {
        if (order.patientId() != null && !order.patientId().isBlank()) {
            entry.patientId = order.patientId();
        }
        if (order.doctorId() != null && !order.doctorId().isBlank()) {
            entry.doctorId = order.doctorId();
        }
        if (order.effectiveDepartmentId() != null && !order.effectiveDepartmentId().isBlank()) {
            entry.departmentId = order.effectiveDepartmentId();
        }
        if (order.visitDate() != null) {
            entry.visitDate = order.visitDate();
        }
        // 本地 queueNo 已定（含过号恢复排到队尾的新号）时不被余组原号覆盖
        if (entry.queueNo == null && order.queueNo() != null) {
            entry.queueNo = order.queueNo();
        }
    }

    private int nextQueueNo(String doctorId, LocalDate visitDate) {
        return queue.values().stream()
                .filter(entry -> doctorId != null && doctorId.equals(entry.doctorId)
                        && visitDate != null && visitDate.equals(entry.visitDate))
                .map(entry -> entry.queueNo == null ? 0 : entry.queueNo)
                .max(Integer::compareTo)
                .orElse(0) + 1;
    }

    private List<QueueEntry> entriesOf(String doctorId, LocalDate visitDate) {
        return queue.values().stream()
                .filter(entry -> doctorId.equals(entry.doctorId) && visitDate.equals(entry.visitDate))
                .toList();
    }

    private static void requireOwnership(QueueEntry entry, String doctorId) {
        if (entry.doctorId == null || !entry.doctorId.equals(doctorId)) {
            throw new DomainExceptions.AccessDeniedForResourceException("挂号单不属于当前医生");
        }
    }

    private static String normalizeStatus(String status) {
        return status == null || status.isBlank() ? "RESERVED" : status.trim();
    }

    private static int queueNoOf(OutpatientCallView view) {
        return view.queueNo() == null ? Integer.MAX_VALUE : view.queueNo();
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

    private static void requireText(String value, String label) {
        if (value == null || value.isBlank()) {
            throw new DomainExceptions.ValidationException(label + "不能为空");
        }
    }

    private static String requiredText(String raw, String label) {
        requireText(raw, label);
        return raw.trim();
    }


    // ---- 队列持久化（V9 outpatient_call_queue，失败降级内存） ----

    private void persist(QueueEntry entry) {
        synchronized (lock) {
            persistLocked(entry);
        }
    }

    /** 调用方须持有 lock（保证落库快照与内存一致）。 */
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
                      skip_reason = VALUES(skip_reason), check_in_synced = VALUES(check_in_synced),
                      complete_synced = VALUES(complete_synced), arrived_at = VALUES(arrived_at),
                      updated_at = VALUES(updated_at)
                    """,
                    entry.registrationId, entry.patientId, entry.doctorId, entry.departmentId,
                    java.sql.Date.valueOf(entry.visitDate), entry.queueNo, entry.status,
                    toTimestamp(entry.checkedInAt), toTimestamp(entry.calledAt), entry.calledBy,
                    entry.callCount, entry.skipReason,
                    entry.checkInSynced ? 1 : 0, entry.completeSynced ? 1 : 0,
                    toTimestamp(entry.arrivedAt),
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

    /** 操作前重载该医生当日队列：库中条目覆盖内存（多实例/重启恢复），内存独有条目保留。 */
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
        entry.checkInSynced = rs.getInt("check_in_synced") != 0;
        entry.completeSynced = rs.getInt("complete_synced") != 0;
        return entry;
    }

    private static Timestamp toTimestamp(OffsetDateTime value) {
        return value == null ? null : Timestamp.valueOf(value.withOffsetSameInstant(ZoneOffset.UTC).toLocalDateTime());
    }

    private static OffsetDateTime toOffset(Timestamp value) {
        return value == null ? null : value.toLocalDateTime().atOffset(ZoneOffset.UTC);
    }

    private static final class QueueEntry {
        private final String registrationId;
        private String patientId;
        private String doctorId;
        private String departmentId;
        private LocalDate visitDate;
        private Integer queueNo;
        private String status;
        private OffsetDateTime checkedInAt;
        private OffsetDateTime calledAt;
        private String calledBy;
        private int callCount;
        private String skipReason;
        private OffsetDateTime arrivedAt;
        private boolean checkInSynced;
        private boolean completeSynced;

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
