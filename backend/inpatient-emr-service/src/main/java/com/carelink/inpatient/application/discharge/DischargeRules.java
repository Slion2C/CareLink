package com.carelink.inpatient.application.discharge;

import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientChargeItemEntity;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.ZoneId;

public final class DischargeRules {

    public static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Shanghai");
    public static final BigDecimal ONE_DAY = new BigDecimal("1.000");
    public static final BigDecimal MAX_QUANTITY = new BigDecimal("999999999.999");
    public static final BigDecimal MAX_MONEY = new BigDecimal("9999999999.99");
    private static final java.util.regex.Pattern PAYER_ID = java.util.regex.Pattern.compile("^[1-9][0-9]{0,18}$");
    public static final String UNIT_DAY = "日";
    public static final String BED_DAILY = "BED_DAILY";
    public static final String CARE_DAILY = "CARE_DAILY";
    public static final String UNBILLED = "UNBILLED";
    public static final String SUBMITTED = "SUBMITTED";
    public static final String REFUND_PENDING = "REFUND_PENDING";
    public static final String SETTLED = "SETTLED";
    public static final String VOID = "VOID";
    public static final String UNSETTLED = "UNSETTLED";
    public static final String SETTLING = "SETTLING";
    public static final String PLANNED = "PLANNED";
    public static final String SETTLEMENT_PENDING = "SETTLEMENT_PENDING";
    public static final String COMPLETED = "COMPLETED";
    public static final String CANCELLED = "CANCELLED";
    public static final String IN_HOSPITAL = "IN_HOSPITAL";
    public static final String DISCHARGED = "DISCHARGED";

    private DischargeRules() {
    }

    public static String bedChargeKey(long encounterId, LocalDate date) {
        return "BED:" + encounterId + ":" + date;
    }

    public static String careChargeKey(long encounterId, LocalDate date) {
        return "CARE:" + encounterId + ":" + date;
    }

    public static void requireDateRange(LocalDate fromDate, LocalDate toDate) {
        if (fromDate == null || toDate == null) {
            throw new DomainExceptions.ValidationException("fromDate 与 toDate 不能为空");
        }
        if (fromDate.isAfter(toDate)) {
            throw new DomainExceptions.ValidationException("fromDate 不能晚于 toDate");
        }
    }

    public static BigDecimal money(BigDecimal value) {
        if (value == null) {
            throw new DomainExceptions.ValidationException("金额不能为空");
        }
        return value.setScale(2, RoundingMode.HALF_UP);
    }

    /** 调整入口预校验：quantity/unitPrice/amount 至少传一个，已传字段本身合法。 */
    public static void requireAdjustableProvided(BigDecimal quantity, BigDecimal unitPrice, BigDecimal amount) {
        if (quantity == null && unitPrice == null && amount == null) {
            throw new DomainExceptions.ValidationException("quantity、unitPrice、amount 至少传一个");
        }
        if (unitPrice != null && (unitPrice.signum() < 0 || unitPrice.scale() > 2
                || unitPrice.compareTo(MAX_MONEY) > 0)) {
            throw new DomainExceptions.ValidationException("单价必须大于等于 0 且最多两位小数");
        }
        if (quantity != null && (quantity.signum() <= 0 || quantity.scale() > 3
                || quantity.compareTo(MAX_QUANTITY) > 0)) {
            throw new DomainExceptions.ValidationException("数量必须大于 0 且最多三位小数");
        }
        if (amount != null && (amount.signum() < 0 || amount.scale() > 2
                || amount.compareTo(MAX_MONEY) > 0)) {
            throw new DomainExceptions.ValidationException("金额必须大于等于 0、最多两位小数且不能超出精度上限");
        }
    }

    /** 三值齐全时的分项校验（不含勾稽），反算补齐后用。 */
    public static void requireAdjustableValues(BigDecimal quantity, BigDecimal unitPrice, BigDecimal amount) {
        if (unitPrice == null || unitPrice.signum() < 0 || unitPrice.scale() > 2) {
            throw new DomainExceptions.ValidationException("单价必须大于等于 0 且最多两位小数");
        }
        if (quantity == null || quantity.signum() <= 0 || quantity.scale() > 3) {
            throw new DomainExceptions.ValidationException("数量必须大于 0 且最多三位小数");
        }
        if (quantity.compareTo(MAX_QUANTITY) > 0 || unitPrice.compareTo(MAX_MONEY) > 0) {
            throw new DomainExceptions.ValidationException("数量或单价超出数据库精度上限");
        }
        if (amount == null || amount.signum() < 0 || amount.scale() > 2 || amount.compareTo(MAX_MONEY) > 0) {
            throw new DomainExceptions.ValidationException("金额必须大于等于 0、最多两位小数且不能超出精度上限");
        }
        BigDecimal expected = unitPrice.multiply(quantity).setScale(2, RoundingMode.HALF_UP);
        if (expected.compareTo(MAX_MONEY) > 0) {
            throw new DomainExceptions.ValidationException("单价乘数量超出金额精度上限");
        }
    }

    public static void requireAdjustable(BigDecimal quantity, BigDecimal unitPrice, BigDecimal amount) {
        requireAdjustableValues(quantity, unitPrice, amount);
        BigDecimal expected = unitPrice.multiply(quantity).setScale(2, RoundingMode.HALF_UP);
        if (amount.compareTo(expected) != 0) {
            throw new DomainExceptions.ValidationException("金额必须等于单价乘数量并四舍五入到分");
        }
    }

    public static void requireReason(String reason) {
        if (reason == null || reason.isBlank()) {
            throw new DomainExceptions.ValidationException("原因不能为空");
        }
        if (reason.trim().length() > 500) {
            throw new DomainExceptions.ValidationException("原因长度不能超过 500");
        }
    }

    public static void requireVersion(Integer version) {
        if (version == null) {
            throw new DomainExceptions.ValidationException("version 不能为空");
        }
    }

    public static long requirePayerUserId(String payerUserId, AuthenticatedActor actor) {
        if (payerUserId == null || !PAYER_ID.matcher(payerUserId).matches()) {
            throw new DomainExceptions.ValidationException("payerUserId 必须为不含前导零的正整数");
        }
        if (actor != null && PAYER_ID.matcher(actor.userId() == null ? "" : actor.userId()).matches()
                && Long.parseLong(payerUserId) == Long.parseLong(actor.userId())) {
            throw new DomainExceptions.AccessDeniedForResourceException("不能使用当前登录账号代付住院费用");
        }
        try {
            return Long.parseLong(payerUserId);
        } catch (NumberFormatException ex) {
            throw new DomainExceptions.ValidationException("payerUserId 必须为数字账号");
        }
    }

    public static boolean doctorOrChief(AuthenticatedActor actor) {
        return actor.hasRole(RoleCode.RESIDENT) || actor.hasRole(RoleCode.ATTENDING) || actor.hasRole(RoleCode.CHIEF);
    }

    public static boolean dischargeOperator(AuthenticatedActor actor) {
        return doctorOrChief(actor) || actor.hasRole(RoleCode.HEAD_NURSE);
    }

    public static BigDecimal sum(Iterable<InpatientChargeItemEntity> rows) {
        BigDecimal total = BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);
        if (rows == null) {
            return total;
        }
        for (InpatientChargeItemEntity row : rows) {
            if (row != null && row.getAmount() != null) {
                total = total.add(money(row.getAmount()));
                if (total.compareTo(MAX_MONEY) > 0) {
                    throw new DomainExceptions.ValidationException("费用合计超出金额精度上限");
                }
            }
        }
        return total;
    }
}
