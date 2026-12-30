package com.carelink.inpatient.application.prescription;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.carelink.inpatient.application.common.PageResult;
import com.carelink.inpatient.application.compensation.CompensationEnqueuer;
import com.carelink.inpatient.application.emr.TreatmentPlanSyncService;
import com.carelink.inpatient.application.port.IdempotencyKeys;
import com.carelink.inpatient.application.prescription.PrescriptionModels.PharmacyCheckInListItemView;
import com.carelink.inpatient.application.prescription.PrescriptionModels.PharmacyCheckInView;
import com.carelink.inpatient.application.prescription.PrescriptionModels.PharmacyStatusRequest;
import com.carelink.inpatient.application.prescription.PrescriptionModels.PrescriptionView;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.idempotency.IdempotencyGuard;
import com.carelink.inpatient.application.port.NotificationPort;
import com.carelink.inpatient.application.port.StaffPort;
import com.carelink.inpatient.infrastructure.persistence.entity.PharmacyCheckInEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.PrescriptionEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.PharmacyCheckInMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.PrescriptionMapper;
import com.carelink.inpatient.infrastructure.security.ActorContext;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.concurrent.locks.ReentrantLock;

@Service
public class PrescriptionPharmacyCallbackService {

    private static final Logger log = LoggerFactory.getLogger(PrescriptionPharmacyCallbackService.class);

    private final PrescriptionDomainSupport support;
    private final PrescriptionMapper prescriptionMapper;
    private final PharmacyCheckInMapper checkInMapper;
    private final NotificationPort notificationPort;
    private final StaffPort staffPort;
    private final IdempotencyGuard idempotencyGuard;
    private final TransactionTemplate transactionTemplate;
    private final TreatmentPlanSyncService treatmentPlanSync;
    private CompensationEnqueuer compensationEnqueuer;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setCompensationEnqueuer(CompensationEnqueuer compensationEnqueuer) {
        this.compensationEnqueuer = compensationEnqueuer;
    }

    public PrescriptionPharmacyCallbackService(PrescriptionDomainSupport support) {
        this.support = support;
        this.prescriptionMapper = support.prescriptionMapper;
        this.checkInMapper = support.checkInMapper;
        this.notificationPort = support.notificationPort;
        this.staffPort = support.staffPort;
        this.idempotencyGuard = support.idempotencyGuard;
        this.transactionTemplate = support.transactionTemplate;
        this.treatmentPlanSync = support.treatmentPlanSync;
    }

    public PharmacyCheckInView checkInPrescription(String prescriptionNo, String idempotencyKey) {
        AuthenticatedActor actor = ActorContext.requireActor();
        String body = "SH-CHK-03|" + PrescriptionDomainSupport.safeTrim(prescriptionNo);
        return idempotencyGuard.execute(actor.userId(), "SH-CHK-03:" + PrescriptionDomainSupport.safeTrim(prescriptionNo), idempotencyKey, body, () -> {
            String rxNo = PrescriptionDomainSupport.requiredPrescriptionNo(prescriptionNo);
            PrescriptionEntity snapshot = support.findPrescriptionByNo(rxNo);
            if (snapshot == null) {
                throw new DomainExceptions.ResourceNotFoundException("处方不存在");
            }
            support.authorizePrescriptionCheckIn(actor, snapshot);
            ReentrantLock lock = support.lockForRegistration(snapshot.getRegistrationId());
            lock.lock();
            try {
                return transactionTemplate.execute(status -> checkInInTx(rxNo));
            } finally {
                lock.unlock();
            }
        });
    }

    private PharmacyCheckInView checkInInTx(String rxNo) {
        PrescriptionEntity rx = prescriptionMapper.selectByPrescriptionNoForUpdate(rxNo);
        if (rx == null) {
            throw new DomainExceptions.ResourceNotFoundException("处方不存在");
        }
        if (!"CONFIRMED".equals(rx.getPharmacyStatus())) {
            throw new DomainExceptions.StateConflictException(
                    "仅 CONFIRMED 处方可以签到，当前状态: " + rx.getPharmacyStatus());
        }
        LocalDateTime now = support.now();
        PharmacyCheckInEntity checkIn = new PharmacyCheckInEntity();
        checkIn.setRegistrationId(rx.getRegistrationId());
        checkIn.setPrescriptionId(rx.getId());
        checkIn.setPrescriptionNo(rx.getPrescriptionNo());
        checkIn.setPatientId(rx.getPatientId());
        checkIn.setCheckInStatus("CHECKED_IN");
        checkIn.setCheckedInAt(now);
        try {
            checkInMapper.insert(checkIn);
        } catch (DuplicateKeyException ex) {
            throw new DomainExceptions.StateConflictException("处方已签到");
        }
        int rxVersion = rx.getVersion() == null ? 0 : rx.getVersion();
        int updated = prescriptionMapper.update(null, new LambdaUpdateWrapper<PrescriptionEntity>()
                .eq(PrescriptionEntity::getId, rx.getId())
                .eq(PrescriptionEntity::getVersion, rxVersion)
                .set(PrescriptionEntity::getPharmacyStatus, "CHECKED_IN")
                .set(PrescriptionEntity::getCheckInTime, now)
                .set(PrescriptionEntity::getArriveTime, now)
                .set(PrescriptionEntity::getVersion, rxVersion + 1)
                .set(PrescriptionEntity::getUpdatedAt, now));
        if (updated != 1) {
            throw DomainExceptions.ConcurrencyConflictException.versionConflict("处方已被并发修改");
        }
        return new PharmacyCheckInView(
                PrescriptionDomainSupport.idText(rx.getId()),
                rx.getPrescriptionNo(),
                PrescriptionDomainSupport.idText(rx.getRegistrationId()),
                PrescriptionDomainSupport.idText(rx.getPatientId()),
                "CHECKED_IN",
                PrescriptionDomainSupport.toOffset(now),
                "CHECKED_IN"
        );
    }

    public PharmacyCheckInView internalGetCheckIn(String prescriptionNo) {
        AuthenticatedActor actor = ActorContext.requireStaff();
        PrescriptionDomainSupport.requireInternalScope(actor, Set.of(PrescriptionDomainSupport.SCOPE_RX_READ, PrescriptionDomainSupport.SCOPE_EMR_READ));
        String rxNo = PrescriptionDomainSupport.requiredPrescriptionNo(prescriptionNo);
        PrescriptionEntity rx = support.findPrescriptionByNo(rxNo);
        if (rx == null) {
            throw new DomainExceptions.ResourceNotFoundException("处方不存在");
        }
        PharmacyCheckInEntity checkIn = checkInMapper.selectOne(new LambdaQueryWrapper<PharmacyCheckInEntity>()
                .eq(PharmacyCheckInEntity::getPrescriptionNo, rxNo)
                .last("LIMIT 1"));
        if (checkIn == null) {
            return new PharmacyCheckInView(
                    PrescriptionDomainSupport.idText(rx.getId()),
                    rx.getPrescriptionNo(),
                    PrescriptionDomainSupport.idText(rx.getRegistrationId()),
                    PrescriptionDomainSupport.idText(rx.getPatientId()),
                    "NOT_CHECKED_IN",
                    null,
                    rx.getPharmacyStatus()
            );
        }
        return new PharmacyCheckInView(
                PrescriptionDomainSupport.idText(rx.getId()),
                rx.getPrescriptionNo(),
                PrescriptionDomainSupport.idText(rx.getRegistrationId()),
                PrescriptionDomainSupport.idText(rx.getPatientId()),
                checkIn.getCheckInStatus(),
                PrescriptionDomainSupport.toOffset(checkIn.getCheckedInAt()),
                rx.getPharmacyStatus()
        );
    }

    /**
     * 药房待入队处方列表（李组药房队列发现用）：按三组公共接口规范返回标准分页对象
     * PageResult（items / page / size / total），默认 pharmacyStatus=CHECKED_IN、page=1、size=20（上限 100）；
     * 支持可选 checkInStatus 与兼容旧 limit 参数，按签到时间升序。鉴权与单张签到查询一致。
     */
    public PageResult<PharmacyCheckInListItemView> internalListPharmacyCheckIns(
            String checkInStatus,
            String pharmacyStatus,
            Integer page,
            Integer size,
            Integer limit
    ) {
        AuthenticatedActor actor = ActorContext.requireStaff();
        PrescriptionDomainSupport.requireInternalScope(
                actor, Set.of(PrescriptionDomainSupport.SCOPE_RX_READ, PrescriptionDomainSupport.SCOPE_EMR_READ));
        String status = pharmacyStatus == null || pharmacyStatus.isBlank()
                ? "CHECKED_IN" : pharmacyStatus.trim().toUpperCase();
        if (!Set.of("CONFIRMED", "CHECKED_IN", "CALLED", "REVIEWED", "WAIT_PAY").contains(status)) {
            throw new DomainExceptions.ValidationException("pharmacyStatus 不在允许范围内");
        }
        String normalizedCheckIn = checkInStatus == null || checkInStatus.isBlank()
                ? null : checkInStatus.trim().toUpperCase();
        int safePage = page == null ? 1 : page;
        int safeSize = size != null ? size : (limit != null ? Math.min(Math.max(limit, 1), 100) : 20);
        if (safePage < 1 || safeSize < 1 || safeSize > 100) {
            throw new DomainExceptions.ValidationException("分页参数无效：page 须 >= 1，size 须在 1～100 之间");
        }
        List<PrescriptionEntity> rows = prescriptionMapper.selectList(new LambdaQueryWrapper<PrescriptionEntity>()
                .eq(PrescriptionEntity::getPharmacyStatus, status)
                .orderByAsc(PrescriptionEntity::getCheckInTime)
                .orderByAsc(PrescriptionEntity::getCreatedAt)
                .orderByAsc(PrescriptionEntity::getId));
        if (rows == null || rows.isEmpty()) {
            return PageResult.of(List.of(), safePage, safeSize, 0L);
        }
        Map<String, PharmacyCheckInEntity> checkIns = checkInMapper.selectList(
                        new LambdaQueryWrapper<PharmacyCheckInEntity>()
                                .in(PharmacyCheckInEntity::getPrescriptionNo,
                                        rows.stream().map(PrescriptionEntity::getPrescriptionNo).toList()))
                .stream().collect(Collectors.toMap(
                        PharmacyCheckInEntity::getPrescriptionNo, Function.identity(), (a, b) -> a));
        List<PharmacyCheckInListItemView> matched = new java.util.ArrayList<>();
        for (PrescriptionEntity rx : rows) {
            PharmacyCheckInEntity checkIn = checkIns.get(rx.getPrescriptionNo());
            String resolvedCheckIn = checkIn != null ? checkIn.getCheckInStatus()
                    : ("CHECKED_IN".equals(status) ? "CHECKED_IN" : "NOT_CHECKED_IN");
            if (normalizedCheckIn != null && !normalizedCheckIn.equalsIgnoreCase(resolvedCheckIn)) {
                continue;
            }
            matched.add(new PharmacyCheckInListItemView(
                    PrescriptionDomainSupport.idText(rx.getId()),
                    rx.getPrescriptionNo(),
                    PrescriptionDomainSupport.idText(rx.getRegistrationId()),
                    PrescriptionDomainSupport.idText(rx.getPatientId()),
                    PrescriptionDomainSupport.idText(rx.getDoctorId()),
                    PrescriptionDomainSupport.idText(rx.getDepartmentId()),
                    resolvedCheckIn,
                    PrescriptionDomainSupport.toOffset(
                            checkIn != null && checkIn.getCheckedInAt() != null
                                    ? checkIn.getCheckedInAt() : rx.getCheckInTime()),
                    rx.getPharmacyStatus(),
                    rx.getPayStatus(),
                    PrescriptionDomainSupport.toOffset(rx.getCreatedAt())));
        }
        long total = matched.size();
        int from = (safePage - 1) * safeSize;
        if (from >= matched.size()) {
            return PageResult.of(List.of(), safePage, safeSize, total);
        }
        return PageResult.of(List.copyOf(matched.subList(from, Math.min(from + safeSize, matched.size()))),
                safePage, safeSize, total);
    }

    // ---------------------------------------------------------------------
    // SH-RX-06 / SH-RX-07 对李组内部接口
    // ---------------------------------------------------------------------

    public PrescriptionView internalGetPrescription(String prescriptionNo) {
        AuthenticatedActor actor = ActorContext.requireStaff();
        PrescriptionDomainSupport.requireInternalScope(actor, Set.of(PrescriptionDomainSupport.SCOPE_RX_READ, PrescriptionDomainSupport.SCOPE_EMR_READ));
        String rxNo = PrescriptionDomainSupport.requiredPrescriptionNo(prescriptionNo);
        PrescriptionEntity rx = support.findPrescriptionByNo(rxNo);
        if (rx == null) {
            throw new DomainExceptions.ResourceNotFoundException("处方不存在");
        }
        return support.readInternalView(rx.getId());
    }

    public PrescriptionView updatePharmacyStatus(
            String prescriptionNo,
            String idempotencyKey,
            PharmacyStatusRequest command
    ) {
        AuthenticatedActor actor = ActorContext.requireStaff();
        PrescriptionDomainSupport.requireInternalScope(actor, Set.of(PrescriptionDomainSupport.SCOPE_RX_WRITE));
        String body = support.idempotentBody("SH-RX-07|" + PrescriptionDomainSupport.safeTrim(prescriptionNo), command);
        return idempotencyGuard.execute(actor.userId(), "SH-RX-07:" + PrescriptionDomainSupport.safeTrim(prescriptionNo), idempotencyKey, body, () -> {
            PrescriptionPharmacyStatusValidator.ValidatedPharmacyStatus valid =
                        PrescriptionPharmacyStatusValidator.validate(command);
            String rxNo = PrescriptionDomainSupport.requiredPrescriptionNo(prescriptionNo);
            PrescriptionEntity snapshot = support.findPrescriptionByNo(rxNo);
            if (snapshot == null) {
                throw new DomainExceptions.ResourceNotFoundException("处方不存在");
            }
            ReentrantLock lock = support.lockForRegistration(snapshot.getRegistrationId());
            lock.lock();
            try {
                boolean returned = "REJECTED".equals(valid.pharmacyStatus())
                        || "RETURNED".equals(valid.pharmacyStatus());
                String syncKey = "RX-RETURN:" + rxNo + ":" + valid.pharmacyStatus();
                PharmacyUpdateOutcome outcome = transactionTemplate.execute(status -> {
                    PharmacyUpdateOutcome applied = applyPharmacyStatusInTx(rxNo, valid);
                    if (returned) {
                        // 病历草稿处理计划留痕补偿任务与状态回写同事务落单，失败可重试。
                        treatmentPlanSync.enqueue(syncKey, snapshot.getRegistrationId(),
                                "处方 " + rxNo + ("REJECTED".equals(valid.pharmacyStatus()) ? " 已被药房驳回" : " 缺药退回")
                                        + (valid.returnReason() == null || valid.returnReason().isBlank()
                                                ? "" : "（" + valid.returnReason().trim() + "）")
                                        + "，待重开。",
                                Long.parseLong(actor.userId()));
                    }
                    return applied;
                });
                if (outcome == null) {
                    throw new IllegalStateException("药房状态回写事务返回为空");
                }
                if (returned) {
                    notifyReturnOutcome(outcome, valid.returnReason());
                    treatmentPlanSync.attempt(syncKey);
                }
                return support.readInternalView(outcome.prescriptionId());
            } finally {
                lock.unlock();
            }
        });
    }

    private PharmacyUpdateOutcome applyPharmacyStatusInTx(String rxNo,
            PrescriptionPharmacyStatusValidator.ValidatedPharmacyStatus valid) {
        PrescriptionEntity rx = prescriptionMapper.selectByPrescriptionNoForUpdate(rxNo);
        if (rx == null) {
            throw new DomainExceptions.ResourceNotFoundException("处方不存在");
        }
        String current = rx.getPharmacyStatus();
        String target = valid.pharmacyStatus();
        if (current == null || PrescriptionDomainSupport.TERMINAL_PRESCRIPTION_STATUSES.contains(current)) {
            throw new DomainExceptions.StateConflictException("处方已处于终态，禁止继续推进");
        }
        if (!PrescriptionPharmacyStatusValidator.allowedTransition(current, target)) {
            throw new DomainExceptions.StateConflictException(
                    "非法处方状态转换: " + current + " -> " + target);
        }
        String effectivePayStatus = valid.payStatus() != null ? valid.payStatus() : rx.getPayStatus();
        if ("DISPENSED".equals(target) && !"PAID".equals(effectivePayStatus)) {
            throw new DomainExceptions.StateConflictException("处方未缴费，不得发药");
        }
        LocalDateTime now = support.now();
        if (!"CONFIRMED".equals(target) && !"REJECTED".equals(target) && !"RETURNED".equals(target)) {
            // 跳级回写（如直达 REVIEWED）也补签到行，保持签到查询口径一致。
            LocalDateTime checkInTime = valid.checkInTime() != null ? valid.checkInTime() : now;
            ensureCheckInRow(rx, checkInTime);
        }
        LambdaUpdateWrapper<PrescriptionEntity> update = new LambdaUpdateWrapper<PrescriptionEntity>()
                .eq(PrescriptionEntity::getId, rx.getId())
                .eq(PrescriptionEntity::getVersion, rx.getVersion() == null ? 0 : rx.getVersion())
                .set(PrescriptionEntity::getPharmacyStatus, target)
                .set(PrescriptionEntity::getVersion, (rx.getVersion() == null ? 0 : rx.getVersion()) + 1)
                .set(PrescriptionEntity::getUpdatedAt, now);
        if (valid.payOrderNo() != null) {
            update.set(PrescriptionEntity::getPayOrderNo, valid.payOrderNo());
        }
        if (valid.payStatus() != null) {
            update.set(PrescriptionEntity::getPayStatus, valid.payStatus());
        }
        if (valid.payerUserId() != null) {
            update.set(PrescriptionEntity::getPayerUserId, valid.payerUserId());
        }
        if (valid.refundNo() != null) {
            update.set(PrescriptionEntity::getRefundNo, valid.refundNo());
        }
        if (valid.shortages() != null) {
            update.set(PrescriptionEntity::getShortages, support.serializeJson(valid.shortages()));
        }
        if ("CHECKED_IN".equals(target)) {
            LocalDateTime checkInTime = valid.checkInTime() != null ? valid.checkInTime() : now;
            update.set(PrescriptionEntity::getCheckInTime, checkInTime)
                    .set(PrescriptionEntity::getArriveTime, checkInTime);
        } else if (valid.checkInTime() != null) {
            update.set(PrescriptionEntity::getCheckInTime, valid.checkInTime());
        }
        if (valid.callTime() != null) {
            update.set(PrescriptionEntity::getCallTime, valid.callTime());
        } else if ("CALLED".equals(target)) {
            update.set(PrescriptionEntity::getCallTime, now);
        }
        if (valid.reviewResult() != null) {
            update.set(PrescriptionEntity::getReviewResult, valid.reviewResult());
        }
        if (valid.reviewRemark() != null) {
            update.set(PrescriptionEntity::getReviewRemark, valid.reviewRemark());
        }
        if (valid.returnReason() != null) {
            update.set(PrescriptionEntity::getReturnReason, valid.returnReason());
        }
        if (valid.pharmacistId() != null) {
            update.set(PrescriptionEntity::getPharmacistId, valid.pharmacistId());
        }
        if ("DISPENSED".equals(target)) {
            update.set(PrescriptionEntity::getDispensedAt,
                    valid.dispensedAt() != null ? valid.dispensedAt() : now);
        } else if (valid.dispensedAt() != null) {
            update.set(PrescriptionEntity::getDispensedAt, valid.dispensedAt());
        }
        int updated = prescriptionMapper.update(null, update);
        if (updated != 1) {
            throw DomainExceptions.ConcurrencyConflictException.versionConflict("处方已被并发修改");
        }
        return new PharmacyUpdateOutcome(
                rx.getId(),
                rx.getDoctorId(),
                rx.getPrescriptionNo(),
                target
        );
    }

    private void ensureCheckInRow(PrescriptionEntity rx, LocalDateTime checkedInAt) {
        PharmacyCheckInEntity existing = checkInMapper.selectOne(new LambdaQueryWrapper<PharmacyCheckInEntity>()
                .eq(PharmacyCheckInEntity::getPrescriptionNo, rx.getPrescriptionNo())
                .last("LIMIT 1"));
        if (existing != null) {
            return;
        }
        PharmacyCheckInEntity row = new PharmacyCheckInEntity();
        row.setRegistrationId(rx.getRegistrationId());
        row.setPrescriptionId(rx.getId());
        row.setPrescriptionNo(rx.getPrescriptionNo());
        row.setPatientId(rx.getPatientId());
        row.setCheckInStatus("CHECKED_IN");
        row.setCheckedInAt(checkedInAt);
        try {
            checkInMapper.insert(row);
        } catch (DuplicateKeyException ignored) {
            // 并发下已有签到记录，保持幂等。
        }
    }

    private void notifyReturnOutcome(PharmacyUpdateOutcome outcome, String returnReason) {
        String[] notifyKey = new String[1];
        java.util.List<String>[] notifyUsers = new java.util.List[1];
        String[] notifyTemplate = new String[1];
        Map<String, String>[] notifyParams = new Map[1];
        try {
            StaffPort.DoctorBrief doctor = staffPort.getDoctor(PrescriptionDomainSupport.idText(outcome.doctorId()), null);
            if (doctor == null || doctor.userId() == null || doctor.userId().isBlank()) {
                log.warn("处方打回通知跳过：原医生缺少 userId prescriptionId={}", outcome.prescriptionId());
                return;
            }
            String template = "REJECTED".equals(outcome.targetStatus())
                    ? NotificationPort.TEMPLATE_RX_REJECTED
                    : NotificationPort.TEMPLATE_RX_RETURNED;
            Map<String, String> params = new LinkedHashMap<>();
            params.put("eventType", template);
            params.put("prescriptionNo", outcome.prescriptionNo());
            params.put("pharmacyStatus", outcome.targetStatus());
            params.put("returnReason", returnReason == null ? "" : returnReason);
            notifyKey[0] = IdempotencyKeys.fit(template + ":PRESCRIPTION:" + outcome.prescriptionId()
                    + ":" + java.util.UUID.randomUUID().toString().replace("-", ""));
            notifyUsers[0] = List.of(doctor.userId());
            notifyTemplate[0] = template;
            notifyParams[0] = params;
            notificationPort.sendBatch(
                    notifyUsers[0],
                    template,
                    params,
                    NotificationPort.BIZ_TYPE_PRESCRIPTION,
                    Long.toString(outcome.prescriptionId()),
                    notifyKey[0]
            );
        } catch (RuntimeException ex) {
            // 通知失败落补偿单同键重试，不阻断药房回调主流程。
            if (compensationEnqueuer != null && notifyKey[0] != null) {
                compensationEnqueuer.enqueueNotification(notifyUsers[0], notifyTemplate[0],
                        notifyParams[0], NotificationPort.BIZ_TYPE_PRESCRIPTION,
                        Long.toString(outcome.prescriptionId()), notifyKey[0]);
            }
            log.warn("处方打回通知原医生失败，不阻断主流程 prescriptionId={} status={}",
                    outcome.prescriptionId(), outcome.targetStatus(), ex);
        }
    }

    private record PharmacyUpdateOutcome(long prescriptionId, Long doctorId, String prescriptionNo,
            String targetStatus) {
    }
}
