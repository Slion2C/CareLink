package com.carelink.inpatient.application.prescription;

import com.carelink.inpatient.application.prescription.PrescriptionModels.PharmacyStatusRequest;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.fasterxml.jackson.databind.JsonNode;

import java.time.LocalDateTime;

/**
 * 药房状态回写（SH-RX-07）入参校验与状态机转换判定：纯校验无副作用，
 * 从 PrescriptionPharmacyCallbackService 抽出，回调编排只负责幂等/锁/事务/通知。
 */
final class PrescriptionPharmacyStatusValidator {

    private PrescriptionPharmacyStatusValidator() {
    }

    static boolean allowedTransition(String current, String target) {
        if (current == null || target == null) {
            return false;
        }
        // 跨组宽容：李组药房内部叫号等中间态不一定逐个回写沈组，
        // 药师直接提交最终决定时可能从 CHECKED_IN 直达 REVIEWED。
        // 只禁止倒退与终态后推进，向前跳级放行（发药仍另查缴费）。
        if ("REJECTED".equals(target) || "RETURNED".equals(target)) {
            return rank(current) >= 0 && rank(current) < 5;
        }
        int from = rank(current);
        int to = rank(target);
        return from >= 0 && to > from;
    }

    private static int rank(String status) {
        return switch (status) {
            case "CONFIRMED" -> 0;
            case "CHECKED_IN" -> 1;
            case "CALLED" -> 2;
            case "REVIEWED" -> 3;
            case "WAIT_PAY" -> 4;
            case "DISPENSED" -> 5;
            default -> -1;
        };
    }

    static ValidatedPharmacyStatus validate(PharmacyStatusRequest command) {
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

    record ValidatedPharmacyStatus(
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
}
