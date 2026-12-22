package com.carelink.inpatient.infrastructure.persistence.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * S4 药房取药签到，对齐 Flyway V5 pharmacy_check_in（7 列）。
 */
@Data
@TableName("pharmacy_check_in")
public class PharmacyCheckInEntity {

    @TableId(type = IdType.ASSIGN_ID)
    private Long id;

    private Long registrationId;
    private Long prescriptionId;
    private String prescriptionNo;
    private Long patientId;
    private String checkInStatus;
    private LocalDateTime checkedInAt;
}
