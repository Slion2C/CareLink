package com.carelink.inpatient.application.prescription;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.carelink.inpatient.application.emr.TreatmentPlanSyncService;
import com.carelink.inpatient.application.prescription.PrescriptionModels.PharmacyCheckInView;
import com.carelink.inpatient.application.prescription.PrescriptionModels.PharmacyStatusRequest;
import com.carelink.inpatient.application.prescription.PrescriptionModels.PrescriptionView;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.idempotency.IdempotencyGuard;
import com.carelink.inpatient.infrastructure.integration.port.NotificationPort;
import com.carelink.inpatient.infrastructure.integration.port.StaffPort;
import com.carelink.inpatient.infrastructure.persistence.entity.PharmacyCheckInEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.PrescriptionEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.PharmacyCheckInMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.PrescriptionMapper;
import com.carelink.inpatient.infrastructure.security.ActorContext;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.fasterxml.jackson.databind.JsonNode;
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
        return idempotencyGuard.execute(actor.userId(), "SH-CHK-03", idempotencyKey, body, () -> {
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
        return support.readView(rx.getId(), false, List.of());
    }

    public PrescriptionView updatePharmacyStatus(
            String prescriptionNo,
            String idempotencyKey,
            PharmacyStatusRequest command
    ) {
        AuthenticatedActor actor = ActorContext.requireStaff();
        PrescriptionDomainSupport.requireInternalScope(actor, Set.of(PrescriptionDomainSupport.SCOPE_RX_WRITE));
        String body = support.idempotentBody("SH-RX-07|" + PrescriptionDomainSupport.safeTrim(prescriptionNo), command);
        return idempotencyGuard.execute(actor.userId(), "SH-RX-07", idempotencyKey, body, () -> {
            ValidatedPharmacyStatus valid = validatePharmacyStatus(command);
            String rxNo = PrescriptionDomainSupport.requiredPrescriptionNo(prescriptionNo);
            PrescriptionEntity snapshot = support.findPrescriptionByNo(rxNo);
            if (snapshot == null) {
                throw new DomainExceptions.ResourceNotFoundException("处方不存在");
            }
            ReentrantLock lock = support.lockForRegistration(snapshot.getRegistrationId());
            lock.lock();
            try {
                PharmacyUpdateOutcome outcome = transactionTemplate.execute(status ->
                        applyPharmacyStatusInTx(rxNo, valid));
                if (outcome == null) {
                    throw new IllegalStateException("药房状态回写事务返回为空");
                }
                if ("REJECTED".equals(valid.pharmacyStatus()) || "RETURNED".equals(valid.pharmacyStatus())) {
                    notifyReturnOutcome(outcome, valid.returnReason());
                    // 病历草稿处理计划留痕：原处方被驳回/缺药，待医生按原方重开后以新方为准。
                    treatmentPlanSync.appendToDraft(snapshot.getRegistrationId(),
                            "处方 " + rxNo + ("REJECTED".equals(valid.pharmacyStatus()) ? " 已被药房驳回" : " 缺药退回")
                                    + (valid.returnReason() == null || valid.returnReason().isBlank()
                                            ? "" : "（" + valid.returnReason().trim() + "）")
                                    + "，待重开。",
                            Long.parseLong(actor.userId()));
                }
                return support.readView(outcome.prescriptionId(), false, List.of());
            } finally {
                lock.unlock();
            }
        });
    }

    private PharmacyUpdateOutcome applyPharmacyStatusInTx(String rxNo, ValidatedPharmacyStatus valid) {
        PrescriptionEntity rx = prescriptionMapper.selectByPrescriptionNoForUpdate(rxNo);
        if (rx == null) {
            throw new DomainExceptions.ResourceNotFoundException("处方不存在");
        }
        String current = rx.getPharmacyStatus();
        String target = valid.pharmacyStatus();
        if (current == null || PrescriptionDomainSupport.TERMINAL_PRESCRIPTION_STATUSES.contains(current)) {
            throw new DomainExceptions.StateConflictException("处方已处于终态，禁止继续推进");
        }
        if (!allowedPharmacyTransition(current, target)) {
            throw new DomainExceptions.StateConflictException(
                    "非法处方状态转换: " + current + " -> " + target);
        }
        String effectivePayStatus = valid.payStatus() != null ? valid.payStatus() : rx.getPayStatus();
        if ("DISPENSED".equals(target) && !"PAID".equals(effectivePayStatus)) {
            throw new DomainExceptions.StateConflictException("处方未缴费，不得发药");
        }
        LocalDateTime now = support.now();
        if ("CHECKED_IN".equals(target)) {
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
            notificationPort.sendBatch(
                    List.of(doctor.userId()),
                    template,
                    params,
                    NotificationPort.BIZ_TYPE_PRESCRIPTION,
                    Long.toString(outcome.prescriptionId())
            );
        } catch (RuntimeException ex) {
            log.warn("处方打回通知原医生失败，不阻断主流程 prescriptionId={} status={}",
                    outcome.prescriptionId(), outcome.targetStatus(), ex);
        }
    }

    private static boolean allowedPharmacyTransition(String current, String target) {
        if (current == null || target == null) {
            return false;
        }
        return switch (current) {
            case "CONFIRMED" -> "CHECKED_IN".equals(target);
            case "CHECKED_IN" -> "CALLED".equals(target)
                    || "REJECTED".equals(target) || "RETURNED".equals(target);
            case "CALLED" -> "REVIEWED".equals(target)
                    || "REJECTED".equals(target) || "RETURNED".equals(target);
            case "REVIEWED" -> "WAIT_PAY".equals(target)
                    || "REJECTED".equals(target) || "RETURNED".equals(target);
            case "WAIT_PAY" -> "DISPENSED".equals(target)
                    || "RETURNED".equals(target) || "REJECTED".equals(target);
            default -> false;
        };
    }

    private ValidatedPharmacyStatus validatePharmacyStatus(PharmacyStatusRequest command) {
        if (command == null) {
            throw new DomainExceptions.ValidationException("药房状态回写请求不能为空");
        }
        String target = PrescriptionDomainSupport.required(command.pharmacyStatus(), "pharmacyStatus");
        if (!PrescriptionDomainSupport.PHARMACY_WRITE_STATUSES.contains(target)) {
            throw new DomainExceptions.ValidationException("非法回写状态");
        }
        String returnReason = PrescriptionDomainSupport.optionalTrim(command.returnReason());
        if (("REJECTED".equals(target) || "RETURNED".equals(target))
                && (returnReason == null || returnReason.isBlank())) {
            throw new DomainExceptions.ValidationException("REJECTED/RETURNED 必须提供 returnReason");
        }
        if (returnReason != null && returnReason.length() > 500) {
            throw new DomainExceptions.ValidationException("returnReason 不能超过 500 字");
        }
        String reviewResult = PrescriptionDomainSupport.optionalTrim(command.reviewResult());
        if (reviewResult != null && !PrescriptionDomainSupport.REVIEW_RESULTS.contains(reviewResult)) {
            throw new DomainExceptions.ValidationException("reviewResult 仅允许 PASS 或 REJECT");
        }
        String reviewRemark = PrescriptionDomainSupport.optionalTrim(command.reviewRemark());
        if (reviewRemark != null && reviewRemark.length() > 500) {
            throw new DomainExceptions.ValidationException("reviewRemark 不能超过 500 字");
        }
        String payStatus = PrescriptionDomainSupport.optionalTrim(command.payStatus());
        if (payStatus != null && !PrescriptionDomainSupport.PAY_STATUSES.contains(payStatus)) {
            throw new DomainExceptions.ValidationException("payStatus 不在允许范围内");
        }
        String payOrderNo = PrescriptionDomainSupport.optionalTrim(command.payOrderNo());
        if (payOrderNo != null && payOrderNo.length() > 32) {
            throw new DomainExceptions.ValidationException("payOrderNo 不能超过 32 位");
        }
        String refundNo = PrescriptionDomainSupport.optionalTrim(command.refundNo());
        if (refundNo != null && refundNo.length() > 32) {
            throw new DomainExceptions.ValidationException("refundNo 不能超过 32 位");
        }
        Long payerUserId = PrescriptionDomainSupport.optionalPositiveLong(command.payerUserId(), "payerUserId");
        Long pharmacistId = PrescriptionDomainSupport.optionalPositiveLong(command.pharmacistId(), "pharmacistId");
        JsonNode shortages = command.shortages();
        if (shortages != null && (shortages.isNull() || shortages.isMissingNode())) {
            shortages = null;
        }
        if (shortages != null && !shortages.isArray()) {
            throw new DomainExceptions.ValidationException("shortages 必须为 JSON 数组");
        }
        LocalDateTime checkInTime = PrescriptionDomainSupport.parseOptionalTime(command.checkInTime(), "checkInTime");
        LocalDateTime callTime = PrescriptionDomainSupport.parseOptionalTime(command.callTime(), "callTime");
        LocalDateTime dispensedAt = PrescriptionDomainSupport.parseOptionalTime(command.dispensedAt(), "dispensedAt");
        return new ValidatedPharmacyStatus(
                target,
                payOrderNo,
                payStatus,
                payerUserId,
                refundNo,
                shortages,
                checkInTime,
                callTime,
                reviewResult,
                reviewRemark,
                returnReason,
                pharmacistId,
                dispensedAt
        );
    }

    private record ValidatedPharmacyStatus(
            String pharmacyStatus,
            String payOrderNo,
            String payStatus,
            Long payerUserId,
            String refundNo,
            JsonNode shortages,
            LocalDateTime checkInTime,
            LocalDateTime callTime,
            String reviewResult,
            String reviewRemark,
            String returnReason,
            Long pharmacistId,
            LocalDateTime dispensedAt
    ) {
    }

    private record PharmacyUpdateOutcome(long prescriptionId, Long doctorId, String prescriptionNo,
            String targetStatus) {
    }
}
