package com.carelink.inpatient.application.discharge;

import com.carelink.inpatient.infrastructure.persistence.entity.InpatientChargeItemEntity;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Phase 5 未执行退费口径（跳过一次执行 / 停嘱取消未执行计划共用）：
 * 未执行不收费——仅 UNBILLED 行按 ChargeService 作废机制置 VOID 并写 voidReason，
 * 不物理删除，医保拆分列同步清零标 VOID，汇总时 VOID 行不计入；
 * SUBMITTED / SETTLED 行已进入缴费/结算，
 * 不自动退费，仅在 voidReason 记录待人工处理并打日志，避免静默改账。
 * 调用方负责在同一事务内持久化返回 true 的行（乐观锁 touch）。
 */
public final class ChargeVoidPolicy {

    private static final Logger log = LoggerFactory.getLogger(ChargeVoidPolicy.class);

    public enum Outcome {
        /** UNBILLED 已作废退费。 */
        VOIDED,
        /** 已提交/已结算，未退费，已记录待人工处理。 */
        RECORDED_NOT_REFUNDED,
        /** 已作废/退款处理中等状态，无需处理。 */
        UNCHANGED
    }

    private ChargeVoidPolicy() {
    }

    /**
     * @return 本次处理结果；VOIDED 与 RECORDED_NOT_REFUNDED 时实体已被修改，调用方须落库
     */
    public static Outcome apply(InpatientChargeItemEntity charge, String reason, Long actorId) {
        if (charge == null) {
            return Outcome.UNCHANGED;
        }
        String status = charge.getStatus();
        if (DischargeRules.UNBILLED.equals(status)) {
            charge.setStatus(DischargeRules.VOID);
            charge.setVoidReason(reason);
            // 拆分列清零标注 VOID，避免作废行残留自付/报销金额污染展示与汇总；
            // 与 InsuranceSplitService.applyVoid 同口径（此处无 Spring 依赖，静态清零）。
            java.math.BigDecimal zero = java.math.BigDecimal.ZERO.setScale(2);
            charge.setSelfPayAmount(zero);
            charge.setReimbursableAmount(zero);
            charge.setSplitStatus(InsuranceSplitService.SPLIT_VOID);
            charge.setSplitRuleSource(InsuranceSplitService.SPLIT_VOID);
            charge.setSelfPayFlag(0);
            charge.setReimbursableFlag(0);
            charge.setUpdatedBy(actorId);
            return Outcome.VOIDED;
        }
        if (DischargeRules.SUBMITTED.equals(status) || DischargeRules.SETTLED.equals(status)) {
            String record = reason + "；费用已" + (DischargeRules.SETTLED.equals(status) ? "结算" : "提交")
                    + "，未自动退费，需人工处理";
            if (!record.equals(charge.getVoidReason())) {
                charge.setVoidReason(record);
                charge.setUpdatedBy(actorId);
                log.warn("未执行费用未自动退费 chargeId={} status={} reason={}",
                        charge.getId(), status, reason);
                return Outcome.RECORDED_NOT_REFUNDED;
            }
            return Outcome.UNCHANGED;
        }
        return Outcome.UNCHANGED;
    }
}
