package com.carelink.inpatient.infrastructure.persistence.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.baomidou.mybatisplus.annotation.Version;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * S5 门诊处方头，对齐 Flyway V5 prescription（26 列）。
 */
@Data
@TableName("prescription")
public class PrescriptionEntity {

    @TableId(type = IdType.ASSIGN_ID)
    private Long id;

    private String prescriptionNo;
    private Long registrationId;
    private Long patientId;
    private Long doctorId;
    private Long departmentId;
    private String diagnosis;
    private Long examOrderId;
    private String previousPrescriptionNo;
    private String pharmacyStatus;
    private String payOrderNo;
    private String payStatus;
    private Long payerUserId;
    private String refundNo;
    private String shortages;
    private LocalDateTime checkInTime;
    private LocalDateTime callTime;
    private LocalDateTime arriveTime;
    private String reviewResult;
    private String reviewRemark;
    private String returnReason;
    private Long pharmacistId;
    private LocalDateTime dispensedAt;

    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createdAt;

    @TableField(fill = FieldFill.INSERT_UPDATE)
    private LocalDateTime updatedAt;

    @Version
    private Integer version;
}
