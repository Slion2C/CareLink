package com.carelink.inpatient.infrastructure.integration.joint;

import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.integration.joint.RegistrationInternalFeignClient.OperatorRequest;
import com.carelink.inpatient.infrastructure.integration.joint.RegistrationInternalFeignClient.RegistrationOrderPage;
import com.carelink.inpatient.infrastructure.integration.joint.RegistrationInternalFeignClient.RegistrationOrderView;
import com.carelink.inpatient.application.port.IdempotencyKeys;
import com.carelink.inpatient.application.port.OutpatientPort;
import com.carelink.inpatient.application.port.OutpatientSyncCompensationPort;
import com.carelink.inpatient.application.port.OutpatientSyncRetryPort;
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
 * 同步失败保留本地状态不阻断门诊流程，但不再静默降级假绿：落通用补偿 outbox
 * （compensation_task，PENDING 可见）由扫描器指数退避重试、超限死信告警，
 * 本地条目同步标记保持未同步；幂等重放（重复签到/重复完成）也会重试。
 *
 * <p>队列落库走 version 列 CAS（V21）：条件更新 {@code WHERE version = ?}，
 * 多实例并发写冲突时以库中状态为准收敛内存并抛状态冲突，不全字段覆盖丢更新。
 * callNext/callPatient/restoreSkipped 另经医生-日 DB 锁行（V22，
 * {@link JointQueueLockSupport}）跨实例互斥临界区，保单 IN_PROGRESS 与
 * 恢复 queueNo 不变量；锁表未迁移/无库时回落本地锁 + CAS 降级。
 */
@Component
@ConditionalOnProperty(name = "carelink.integration.mode", havingValue = "joint")
public class JointOutpatientAdapter implements OutpatientPort, OutpatientSyncRetryPort {

    private static final Logger log = LoggerFactory.getLogger(JointOutpatientAdapter.class);
    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final Set<String> TERMINAL_STATUSES =
            Set.of("VISITED", "CANCELLED", "SUSPENDED_CANCELLED", "NO_SHOW");
    private static final Set<String> TODAY_REGISTRATION_STATUSES =
            Set.of("RESERVED", "CHECKED_IN", "VISITED");

    private final RegistrationInternalFeignClient registration;
    private final JdbcTemplate jdbc;
    private final OutpatientSyncCompensationPort compensation;
    private final JointQueueLockSupport queueLock;
    private final Object lock = new Object();
    private final Map<String, JointQueueEntry> queue = new LinkedHashMap<>();
    /** V21 未迁移的旧库无 version 列时回落旧 upsert（滚动部署/旧测试表），探测一次后记住。 */
    private volatile boolean versionColumnMissing;

    @Autowired
    public JointOutpatientAdapter(RegistrationInternalFeignClient registration, JdbcTemplate jdbc,
                                  OutpatientSyncCompensationPort compensation) {
        this.registration = registration;
        this.jdbc = jdbc;
        this.compensation = compensation;
        this.queueLock = new JointQueueLockSupport(jdbc);
    }

    /** 单测构造：无补偿入队（同步失败仅 error 日志 + 未同步标记）。 */
    public JointOutpatientAdapter(RegistrationInternalFeignClient registration, JdbcTemplate jdbc) {
        this(registration, jdbc, null);
    }

    /** 单测/无库环境：纯内存队列。 */
    public JointOutpatientAdapter(RegistrationInternalFeignClient registration) {
        this(registration, null, null);
    }

    @Override
    public VisitValidity isVisitValid(String registrationId, String patientId, LocalDate visitDate) {
        JointOutpatientSupport.requireText(registrationId, "挂号单编号");
        JointOutpatientSupport.requireText(patientId, "患者编号");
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
        // 无医生提示时以当前登录 actor 作为今日订单查询提示（actor 即接诊医生时可解死结）。
        return getRegistrationSummary(registrationId, patientId, currentActorUserId(null));
    }

    @Override
    public RegistrationSummary getRegistrationSummary(
            String registrationId, String patientId, String doctorIdHint) {
        JointOutpatientSupport.requireText(registrationId, "挂号单编号");
        // 第二阶段清单：R035 挂号摘要 patientId 必传。调用方未带时先从本地叫号队列/
        // 持久化条目解析，再经 R024 按医生（提示或当前 actor）今日订单解析，
        // 仍解析不到明确报错，不再省略参数发请求。首次签到本地无记录可由此走通。
        String pid = patientId == null || patientId.isBlank()
                ? resolvePatientIdByDoctorOrders(registrationId, doctorIdHint) : patientId.trim();
        if (pid == null || pid.isBlank()) {
            throw new DomainExceptions.ValidationException(
                    "挂号摘要查询必须提供患者编号（patientId），本地队列与医生今日订单亦无该挂号单的患者记录");
        }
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
        try {
            return seedTodayRegistration(pid);
        } catch (RuntimeException ex) {
            log.error("R024 按患者查今日挂号失败，降级返回 null 并落补偿重试 patientId={}: {}",
                    pid, ex.getMessage());
            if (compensation != null) {
                compensation.enqueuePatientTodaySync(pid);
            }
            return null;
        }
    }

    /** R024 按患者查今日挂号并种子本地队列；查询失败抛错（补偿重试用严格版）。 */
    private RegistrationSummary seedTodayRegistration(String pid) {
        LocalDate today = LocalDate.now(SHANGHAI);
        List<RegistrationOrderView> orders = queryOrders(pid, null, today);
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
        String regId = JointOutpatientSupport.requiredText(registrationId, "挂号单编号");
        String docId = JointOutpatientSupport.requiredText(doctorId, "医生编号");
        JointQueueEntry entry = ensureEntry(regId, docId);
        boolean needSync;
        synchronized (lock) {
            JointOutpatientSupport.requireOwnership(entry, docId);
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
            return JointOutpatientSupport.checkInView(entry);
        }
    }

    /** N-02 候诊队列：先经 R024（doctorId + visitDate）种子/刷新，失败降级本地队列。 */
    @Override
    public OutpatientCallQueueView getCallQueue(String doctorId, LocalDate visitDate) {
        String docId = JointOutpatientSupport.requiredText(doctorId, "医生编号");
        if (visitDate == null) {
            throw new DomainExceptions.ValidationException("就诊日期不能为空");
        }
        reloadPersisted(docId, visitDate);
        refreshQueueFromRemote(docId, visitDate);
        synchronized (lock) {
            OutpatientCallView current = null;
            List<OutpatientCallView> waiting = new ArrayList<>();
            List<OutpatientCallView> skipped = new ArrayList<>();
            for (JointQueueEntry entry : entriesOf(docId, visitDate)) {
                if ("IN_PROGRESS".equals(entry.status)) {
                    OutpatientCallView view = JointOutpatientSupport.callView(entry);
                    if (current == null || JointOutpatientSupport.queueNoOf(view) < JointOutpatientSupport.queueNoOf(current)) {
                        current = view;
                    }
                } else if ("CHECKED_IN".equals(entry.status)) {
                    waiting.add(JointOutpatientSupport.callView(entry));
                } else if ("SKIPPED".equals(entry.status)) {
                    skipped.add(JointOutpatientSupport.callView(entry));
                }
            }
            Comparator<OutpatientCallView> byQueueNo = Comparator
                    .comparingInt(JointOutpatientSupport::queueNoOf)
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
        String docId = JointOutpatientSupport.requiredText(doctorId, "医生编号");
        if (visitDate == null) {
            throw new DomainExceptions.ValidationException("就诊日期不能为空");
        }
        reloadPersisted(docId, visitDate);
        refreshQueueFromRemote(docId, visitDate);
        // 医生-日锁行临界区：锁内重载库状态再校验单 IN_PROGRESS 并落库，
        // 跨实例同时 callNext 不同患者也只放行一个（远程刷新在锁外）。
        return queueLock.withDoctorDayLock(docId, visitDate, () -> {
            reloadPersisted(docId, visitDate);
            synchronized (lock) {
                List<JointQueueEntry> entries = entriesOf(docId, visitDate);
                for (JointQueueEntry entry : entries) {
                    if ("IN_PROGRESS".equals(entry.status)) {
                        throw new DomainExceptions.StateConflictException("当前仍有候诊呼叫未结束");
                    }
                }
                JointQueueEntry next = entries.stream()
                        .filter(entry -> "CHECKED_IN".equals(entry.status))
                        .min(Comparator.comparingInt((JointQueueEntry row) -> row.queueNo == null ? Integer.MAX_VALUE : row.queueNo)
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
                return JointOutpatientSupport.callView(next);
            }
        });
    }

    /** N-04 指定叫号/重呼：本地状态机（余组无叫号接口，不同步）。 */
    @Override
    public OutpatientCallView callPatient(String registrationId, String doctorId, String idempotencyKey) {
        IdempotencyKeys.requireValid(idempotencyKey);
        String regId = JointOutpatientSupport.requiredText(registrationId, "挂号单编号");
        String docId = JointOutpatientSupport.requiredText(doctorId, "医生编号");
        JointQueueEntry ensured = ensureEntry(regId, docId);
        // 医生-日锁行临界区：锁内重载后校验单 IN_PROGRESS（重呼同患者亦串行，callCount 不丢）。
        return queueLock.withDoctorDayLock(docId, ensured.visitDate, () -> {
            reloadPersisted(docId, ensured.visitDate);
            synchronized (lock) {
                JointQueueEntry entry = queue.getOrDefault(regId, ensured);
                JointOutpatientSupport.requireOwnership(entry, docId);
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
                return JointOutpatientSupport.callView(entry);
            }
        });
    }

    /** N-05 过号跳过：本地状态机（余组无跳号接口，不同步；不调 R022 爽约，语义不同）。 */
    @Override
    public OutpatientCallView skipPatient(String registrationId, String doctorId, String reason, String idempotencyKey) {
        IdempotencyKeys.requireValid(idempotencyKey);
        String regId = JointOutpatientSupport.requiredText(registrationId, "挂号单编号");
        String docId = JointOutpatientSupport.requiredText(doctorId, "医生编号");
        JointQueueEntry entry = ensureEntry(regId, docId);
        synchronized (lock) {
            JointOutpatientSupport.requireOwnership(entry, docId);
            if (!"CHECKED_IN".equals(entry.status) && !"IN_PROGRESS".equals(entry.status)) {
                throw new DomainExceptions.StateConflictException("当前挂号状态不可过号");
            }
            entry.status = "SKIPPED";
            entry.arrivedAt = null;
            entry.skipReason = reason == null || reason.isBlank() ? null : reason.trim();
            persistLocked(entry);
            return JointOutpatientSupport.callView(entry);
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
        String regId = JointOutpatientSupport.requiredText(registrationId, "挂号单编号");
        String docId = JointOutpatientSupport.requiredText(doctorId, "医生编号");
        JointQueueEntry ensured = ensureEntry(regId, docId);
        // 医生-日锁行临界区：锁内重载后取当日最大 queueNo+1，跨实例恢复不撞号。
        return queueLock.withDoctorDayLock(docId, ensured.visitDate, () -> {
            reloadPersisted(docId, ensured.visitDate);
            synchronized (lock) {
                JointQueueEntry entry = queue.getOrDefault(regId, ensured);
                JointOutpatientSupport.requireOwnership(entry, docId);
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
                return JointOutpatientSupport.callView(entry);
            }
        });
    }

    /**
     * N-08 确认到诊：仅当前叫号 IN_PROGRESS 可确认，arrivedAt 写穿落库
     * （outpatient_call_queue.arrived_at），重登录/重启经 N-02 队列恢复；
     * 重复确认幂等保留首次时刻。余组无对应接口，不同步。
     */
    @Override
    public OutpatientCallView confirmArrival(String registrationId, String doctorId, String idempotencyKey) {
        IdempotencyKeys.requireValid(idempotencyKey);
        String regId = JointOutpatientSupport.requiredText(registrationId, "挂号单编号");
        String docId = JointOutpatientSupport.requiredText(doctorId, "医生编号");
        JointQueueEntry ensured = ensureEntry(regId, docId);
        reloadPersisted(docId, ensured.visitDate);
        synchronized (lock) {
            JointQueueEntry entry = queue.getOrDefault(regId, ensured);
            JointOutpatientSupport.requireOwnership(entry, docId);
            if (!"IN_PROGRESS".equals(entry.status)) {
                throw new DomainExceptions.StateConflictException("当前挂号不是叫号中状态，不能确认到诊");
            }
            if (entry.arrivedAt == null) {
                entry.arrivedAt = OffsetDateTime.now(ZoneOffset.UTC)
                        .truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
            }
            persistLocked(entry);
            return JointOutpatientSupport.callView(entry);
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
        String regId = JointOutpatientSupport.requiredText(registrationId, "挂号单编号");
        String docId = doctorId == null || doctorId.isBlank() ? null : doctorId.trim();
        JointQueueEntry entry = ensureEntry(regId, docId);
        boolean needSync;
        synchronized (lock) {
            if (docId != null) {
                JointOutpatientSupport.requireOwnership(entry, docId);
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
            return JointOutpatientSupport.callView(entry);
        }
    }

    // ---- 余组同步（失败保留本地状态 + 落补偿重试，不假绿） ----

    private void syncCheckIn(JointQueueEntry entry, String doctorId) {
        String actorUserId = currentActorUserId(doctorId);
        try {
            syncCheckInOrThrow(entry, doctorId, actorUserId);
        } catch (RuntimeException ex) {
            log.error("R020 签到同步失败，本地 CHECKED_IN 未同步并落补偿重试 registrationId={}: {}",
                    entry.registrationId, ex.getMessage());
            if (compensation != null) {
                compensation.enqueueCheckInSync(entry.registrationId, doctorId, actorUserId);
            }
        }
    }

    private void syncCheckInOrThrow(JointQueueEntry entry, String doctorId, String actorUserId) {
        // R020 操作人身份：X-Actor-User-Id 与 operatorId 均为实际操作人账号，
        // remark 区分患者自助（PATIENT）与医生代签（DOCTOR）；补偿重试无登录
        // 上下文时 remark 为空、operatorId 回落已记录的操作人/医生编号。
        String operatorId = actorUserId == null || actorUserId.isBlank() ? doctorId : actorUserId;
        RemoteEnvelope<RegistrationOrderView> envelope = registration.checkInOrder(
                entry.registrationId,
                IdempotencyKeys.fit("shen-check-in-" + entry.registrationId),
                operatorId,
                new OperatorRequest(operatorId, currentOperatorType()));
        RegistrationOrderView order = unwrapOrder(envelope);
        synchronized (lock) {
            JointOutpatientSupport.mergeOrderMetadata(entry, order);
            if (order.effectiveCheckedInAt() != null) {
                entry.checkedInAt = order.effectiveCheckedInAt();
            }
            entry.checkInSynced = true;
        }
    }

    private void syncVisitComplete(JointQueueEntry entry, String doctorId) {
        String actorUserId = currentActorUserId(doctorId);
        try {
            syncVisitCompleteOrThrow(entry, doctorId, actorUserId);
        } catch (RuntimeException ex) {
            log.error("R021 完成就诊同步失败，本地 VISITED 未同步并落补偿重试 registrationId={}: {}",
                    entry.registrationId, ex.getMessage());
            if (compensation != null) {
                compensation.enqueueVisitCompleteSync(entry.registrationId, doctorId, actorUserId);
            }
        }
    }

    private void syncVisitCompleteOrThrow(JointQueueEntry entry, String doctorId, String actorUserId) {
        RemoteEnvelope<RegistrationOrderView> envelope = registration.visitCompleteOrder(
                entry.registrationId,
                IdempotencyKeys.fit("shen-visit-complete-" + entry.registrationId),
                actorUserId == null || actorUserId.isBlank() ? doctorId : actorUserId,
                new OperatorRequest(doctorId, null));
        RegistrationOrderView order = unwrapOrder(envelope);
        synchronized (lock) {
            JointOutpatientSupport.mergeOrderMetadata(entry, order);
            entry.completeSynced = true;
            entry.checkInSynced = true;
        }
    }

    // ---- 补偿重试入口（严格版：仍失败抛错，由 outbox 退避/死信） ----

    @Override
    public void retryCheckInSync(String registrationId, String doctorId, String actorUserId) {
        JointQueueEntry entry = ensureEntry(JointOutpatientSupport.requiredText(registrationId, "挂号单编号"), doctorId);
        synchronized (lock) {
            if (entry.checkInSynced) {
                return;
            }
        }
        syncCheckInOrThrow(entry, doctorId, actorUserId);
        persist(entry);
    }

    @Override
    public void retryVisitCompleteSync(String registrationId, String doctorId, String actorUserId) {
        JointQueueEntry entry = ensureEntry(JointOutpatientSupport.requiredText(registrationId, "挂号单编号"), doctorId);
        synchronized (lock) {
            if (entry.completeSynced) {
                return;
            }
        }
        syncVisitCompleteOrThrow(entry, doctorId, actorUserId);
        persist(entry);
    }

    @Override
    public void retryQueueRefreshSync(String doctorId, LocalDate visitDate) {
        refreshQueueFromRemoteOrThrow(JointOutpatientSupport.requiredText(doctorId, "医生编号"), visitDate);
    }

    @Override
    public void retryPatientTodaySync(String patientId) {
        seedTodayRegistration(JointOutpatientSupport.requiredText(patientId, "患者编号"));
    }

    private void refreshQueueFromRemote(String doctorId, LocalDate visitDate) {
        try {
            refreshQueueFromRemoteOrThrow(doctorId, visitDate);
        } catch (RuntimeException ex) {
            log.error("R024 队列刷新失败，降级为本地队列并落补偿重试 doctorId={} visitDate={}: {}",
                    doctorId, visitDate, ex.getMessage());
            if (compensation != null) {
                compensation.enqueueQueueRefreshSync(doctorId, visitDate);
            }
        }
    }

    private void refreshQueueFromRemoteOrThrow(String doctorId, LocalDate visitDate) {
        List<RegistrationOrderView> orders = queryOrders(null, doctorId, visitDate);
        synchronized (lock) {
            for (RegistrationOrderView order : orders) {
                if (order.registrationId() == null || order.registrationId().isBlank()) {
                    continue;
                }
                if (order.visitDate() != null && !visitDate.equals(order.visitDate())) {
                    continue;
                }
                // GET 刷新只写变更行：合并前后快照比对，无变化且已落库则不 persist
                // （避免每次轮询全行 version+1/updated_at 刷新，干扰 CAS 与存量扫描时效）。
                JointQueueEntry before = queue.get(order.registrationId());
                JointQueueEntry snapshot = before == null ? null : before.copy();
                mergeRemoteOrder(order, visitDate);
                JointQueueEntry merged = queue.get(order.registrationId());
                if (merged != null && (snapshot == null || !merged.persistedKnown
                        || !merged.samePersistedStateAs(snapshot))) {
                    persistLocked(merged, false);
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
    private JointQueueEntry ensureEntry(String registrationId, String doctorIdHint) {
        synchronized (lock) {
            JointQueueEntry existing = queue.get(registrationId);
            if (existing != null) {
                // 其他实例已落库更新时以库为准收敛，避免拿旧状态做状态机判断再覆盖。
                JointQueueEntry db = loadPersisted(registrationId);
                if (db != null && db.version > existing.version) {
                    JointOutpatientSupport.adopt(existing, db);
                }
                return existing;
            }
        }
        JointQueueEntry persisted = loadPersisted(registrationId);
        if (persisted != null) {
            synchronized (lock) {
                JointQueueEntry existing = queue.putIfAbsent(persisted.registrationId, persisted);
                return existing == null ? persisted : existing;
            }
        }
        JointQueueEntry seeded;
        try {
            // patientId 必传：先经 R024 按医生今日订单解析患者，解析不到走占位降级。
            String knownPid = resolvePatientIdByDoctorOrders(registrationId, doctorIdHint);
            if (knownPid == null) {
                throw new DomainExceptions.ExternalServiceException("本地与今日订单均无该挂号单患者记录");
            }
            RemoteEnvelope<RegistrationSummary> envelope = registration.summary(registrationId, knownPid);
            if (envelope == null) {
                throw new DomainExceptions.ExternalServiceException("挂号系统返回空响应");
            }
            RegistrationSummary summary = JointErrorMapper.unwrap(envelope.code(), envelope.message(), envelope.data());
            if (summary.registrationId() == null || summary.registrationId().isBlank()) {
                throw new DomainExceptions.ExternalServiceException("挂号系统返回空摘要");
            }
            seeded = new JointQueueEntry(
                    summary.registrationId(),
                    summary.patientId(),
                    summary.doctorId() == null ? doctorIdHint : summary.doctorId(),
                    summary.departmentId(),
                    summary.visitDate() == null ? LocalDate.now(SHANGHAI) : summary.visitDate(),
                    null,
                    JointOutpatientSupport.normalizeStatus(summary.status()));
            seeded.checkInSynced = "CHECKED_IN".equals(seeded.status) || "VISITED".equals(seeded.status);
            seeded.completeSynced = "VISITED".equals(seeded.status);
        } catch (RuntimeException ex) {
            log.warn("R035 挂号摘要种子失败，降级为本地占位条目 registrationId={}: {}",
                    registrationId, ex.getMessage());
            seeded = new JointQueueEntry(
                    registrationId, null, doctorIdHint, null,
                    LocalDate.now(SHANGHAI), null, "RESERVED");
        }
        synchronized (lock) {
            JointQueueEntry existing = queue.putIfAbsent(seeded.registrationId, seeded);
            JointQueueEntry entry = existing == null ? seeded : existing;
            if (entry.queueNo == null) {
                entry.queueNo = nextQueueNo(entry.doctorId, entry.visitDate);
            }
            persistLocked(entry, false);
            return entry;
        }
    }

    /** 把 R024 订单合并进本地队列：本地叫号进度（IN_PROGRESS/SKIPPED）不被余组旧状态覆盖。 */
    private void mergeRemoteOrder(RegistrationOrderView order, LocalDate fallbackDate) {
        String remoteStatus = JointOutpatientSupport.normalizeStatus(order.status());
        JointQueueEntry entry = queue.get(order.registrationId());
        if (entry == null) {
            entry = new JointQueueEntry(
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
        JointOutpatientSupport.mergeOrderMetadata(entry, order);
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


    private int nextQueueNo(String doctorId, LocalDate visitDate) {
        return queue.values().stream()
                .filter(entry -> doctorId != null && doctorId.equals(entry.doctorId)
                        && visitDate != null && visitDate.equals(entry.visitDate))
                .map(entry -> entry.queueNo == null ? 0 : entry.queueNo)
                .max(Integer::compareTo)
                .orElse(0) + 1;
    }

    private List<JointQueueEntry> entriesOf(String doctorId, LocalDate visitDate) {
        return queue.values().stream()
                .filter(entry -> doctorId.equals(entry.doctorId) && visitDate.equals(entry.visitDate))
                .toList();
    }


    // ---- 队列持久化（V9 outpatient_call_queue + V21 version CAS，失败降级内存） ----

    private void persist(JointQueueEntry entry) {
        synchronized (lock) {
            persistLocked(entry);
        }
    }

    /** 调用方须持有 lock（保证落库快照与内存一致）；用户动作冲突抛状态冲突。 */
    private void persistLocked(JointQueueEntry entry) {
        persistLocked(entry, true);
    }

    /**
     * CAS 落库：条件更新 WHERE registration_id = ? AND version = ?，成功 version+1；
     * 行不存在则 INSERT version=0；版本冲突（其他实例已更新）时以库中状态收敛
     * 内存条目，failOnConflict 时抛状态冲突让调用方刷新重试，绝不全字段覆盖。
     * 旧库无 version 列（V21 未迁移）回落旧 upsert 并记住探测结果。
     * 其他落库失败降级内存并 warn，不阻断门诊流程。
     */
    private void persistLocked(JointQueueEntry entry, boolean failOnConflict) {
        if (jdbc == null || entry.doctorId == null || entry.visitDate == null) {
            return;
        }
        if (versionColumnMissing) {
            legacyUpsert(entry);
            return;
        }
        try {
            int updated = jdbc.update("""
                    UPDATE outpatient_call_queue SET
                      patient_id = ?, doctor_id = ?, department_id = ?, visit_date = ?,
                      queue_no = ?, status = ?, checked_in_at = ?, called_at = ?,
                      called_by = ?, call_count = ?, skip_reason = ?,
                      check_in_synced = ?, complete_synced = ?, arrived_at = ?,
                      version = version + 1, updated_at = ?
                    WHERE registration_id = ? AND version = ?
                    """,
                    entry.patientId, entry.doctorId, entry.departmentId,
                    java.sql.Date.valueOf(entry.visitDate), entry.queueNo, entry.status,
                    JointOutpatientSupport.toTimestamp(entry.checkedInAt), JointOutpatientSupport.toTimestamp(entry.calledAt), entry.calledBy,
                    entry.callCount, entry.skipReason,
                    entry.checkInSynced ? 1 : 0, entry.completeSynced ? 1 : 0,
                    JointOutpatientSupport.toTimestamp(entry.arrivedAt),
                    Timestamp.valueOf(LocalDateTime.now(ZoneOffset.UTC)),
                    entry.registrationId, entry.version);
            if (updated == 1) {
                entry.version++;
                entry.persistedKnown = true;
                return;
            }
            JointQueueEntry db = loadPersisted(entry.registrationId);
            if (db == null) {
                try {
                    jdbc.update("""
                            INSERT INTO outpatient_call_queue
                              (registration_id, patient_id, doctor_id, department_id, visit_date, queue_no,
                               status, checked_in_at, called_at, called_by, call_count, skip_reason,
                               check_in_synced, complete_synced, arrived_at, version, updated_at)
                            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0, ?)
                            """,
                            entry.registrationId, entry.patientId, entry.doctorId, entry.departmentId,
                            java.sql.Date.valueOf(entry.visitDate), entry.queueNo, entry.status,
                            JointOutpatientSupport.toTimestamp(entry.checkedInAt), JointOutpatientSupport.toTimestamp(entry.calledAt), entry.calledBy,
                            entry.callCount, entry.skipReason,
                            entry.checkInSynced ? 1 : 0, entry.completeSynced ? 1 : 0,
                            JointOutpatientSupport.toTimestamp(entry.arrivedAt),
                            Timestamp.valueOf(LocalDateTime.now(ZoneOffset.UTC)));
                    entry.version = 0;
                    entry.persistedKnown = true;
                    return;
                } catch (org.springframework.dao.DuplicateKeyException race) {
                    db = loadPersisted(entry.registrationId);
                    if (db == null) {
                        throw race;
                    }
                }
            }
            // 版本冲突：其他实例/终端已更新，以库中状态为准收敛，不覆盖丢更新。
            log.warn("叫号队列并发冲突 registrationId={} localVersion={} dbVersion={} dbStatus={}",
                    entry.registrationId, entry.version, db.version, db.status);
            JointOutpatientSupport.adopt(entry, db);
            if (failOnConflict) {
                throw new DomainExceptions.StateConflictException(
                        "叫号队列已被其他终端更新，请刷新后重试");
            }
        } catch (DomainExceptions.StateConflictException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            if (JointOutpatientSupport.isMissingVersionColumn(ex)) {
                versionColumnMissing = true;
                log.warn("叫号队列表无 version 列（V21 未迁移），回落旧 upsert 落库");
                legacyUpsert(entry);
                return;
            }
            log.warn("叫号队列落库失败，降级内存 registrationId={}: {}", entry.registrationId, ex.getMessage());
        }
    }


    /** V21 前旧表落库（无 version 列）：全字段 upsert，仅作滚动部署兼容。 */
    private void legacyUpsert(JointQueueEntry entry) {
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
                    JointOutpatientSupport.toTimestamp(entry.checkedInAt), JointOutpatientSupport.toTimestamp(entry.calledAt), entry.calledBy,
                    entry.callCount, entry.skipReason,
                    entry.checkInSynced ? 1 : 0, entry.completeSynced ? 1 : 0,
                    JointOutpatientSupport.toTimestamp(entry.arrivedAt),
                    Timestamp.valueOf(LocalDateTime.now(ZoneOffset.UTC)));
            entry.persistedKnown = true;
        } catch (RuntimeException ex) {
            log.warn("叫号队列落库失败，降级内存 registrationId={}: {}", entry.registrationId, ex.getMessage());
        }
    }

    /** 当前登录操作人 userId；无登录上下文（补偿/同步线程）时回落操作医生编号。 */
    private static String currentActorUserId(String fallbackDoctorId) {
        return com.carelink.inpatient.infrastructure.security.ActorContext.currentActor()
                .map(actor -> actor.userId())
                .filter(id -> id != null && !id.isBlank())
                .orElse(fallbackDoctorId);
    }

    /** 当前操作人类型：患者自助 PATIENT、医生代签 DOCTOR、无登录上下文 null。 */
    private static String currentOperatorType() {
        return com.carelink.inpatient.infrastructure.security.ActorContext.currentActor()
                .map(actor -> actor.hasRole(
                        com.carelink.inpatient.infrastructure.security.RoleCode.PATIENT)
                        ? "PATIENT" : "DOCTOR")
                .orElse(null);
    }

    /** 从本地队列内存/持久化条目解析挂号单患者编号，找不到返回 null。 */
    private String resolveKnownPatientId(String registrationId) {
        synchronized (lock) {
            JointQueueEntry entry = queue.get(registrationId);
            if (entry != null && entry.patientId != null && !entry.patientId.isBlank()) {
                return entry.patientId;
            }
        }
        JointQueueEntry persisted = loadPersisted(registrationId);
        return persisted == null || persisted.patientId == null || persisted.patientId.isBlank()
                ? null : persisted.patientId;
    }

    /** 经 R024 按医生今日订单解析挂号单患者编号，失败返回 null（占位降级）。 */
    private String resolvePatientIdByDoctorOrders(String registrationId, String doctorIdHint) {
        String known = resolveKnownPatientId(registrationId);
        if (known != null || doctorIdHint == null || doctorIdHint.isBlank()) {
            return known;
        }
        try {
            for (RegistrationOrderView order : queryOrders(null, doctorIdHint, LocalDate.now(SHANGHAI))) {
                if (registrationId.equals(order.registrationId())
                        && order.patientId() != null && !order.patientId().isBlank()) {
                    return order.patientId();
                }
            }
        } catch (RuntimeException ex) {
            log.warn("R024 解析挂号患者失败 registrationId={}: {}", registrationId, ex.getMessage());
        }
        return null;
    }

    private JointQueueEntry loadPersisted(String registrationId) {
        if (jdbc == null) {
            return null;
        }
        try {
            return jdbc.query(
                    "SELECT * FROM outpatient_call_queue WHERE registration_id = ?",
                    (rs, rowNum) -> JointOutpatientSupport.fromRow(rs), registrationId).stream().findFirst().orElse(null);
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
                    (rs, rowNum) -> JointOutpatientSupport.fromRow(rs), doctorId, java.sql.Date.valueOf(visitDate));
            synchronized (lock) {
                for (JointQueueEntry row : rows) {
                    queue.put(row.registrationId, row);
                }
            }
        } catch (RuntimeException ex) {
            log.warn("叫号队列重载失败，降级内存 doctorId={} visitDate={}: {}",
                    doctorId, visitDate, ex.getMessage());
        }
    }


}