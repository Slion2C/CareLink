package com.carelink.inpatient.infrastructure.persistence.entity;

import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.time.LocalDateTime;

@Data
@EqualsAndHashCode(callSuper = true)
@TableName("inpatient_order")
public class InpatientOrderEntity extends AuditedEntity {

    private String orderNo;
    private Long encounterId;
    private Long doctorId;
    private String orderType;
    private String status;
    private String source;
    private Long relatedIntentId;
    private LocalDateTime startTime;
    private LocalDateTime stopTime;
    private Long stoppedBy;
    private String stopReason;
    private LocalDateTime submittedAt;
    private LocalDateTime cancelledAt;
    private String cancelReason;
    private Long verifiedBy;
    private LocalDateTime verifiedAt;
    private Long rejectedBy;
    private LocalDateTime rejectedAt;
    private String rejectReason;
    private Integer debtBypassFlag;
    /** D-01 服务端门禁审计理由（欠费绕过/急诊抢救/口头医嘱例外）。 */
    private String bypassReason;

    @TableField("is_verbal")
    private Integer isVerbal;
}
