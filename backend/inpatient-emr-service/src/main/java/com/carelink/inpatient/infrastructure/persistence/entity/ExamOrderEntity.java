package com.carelink.inpatient.infrastructure.persistence.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.baomidou.mybatisplus.annotation.Version;
import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * S1 门诊检查/检验申请总单，对齐 Flyway V5 exam_order。
 */
@Data
@TableName("exam_order")
public class ExamOrderEntity {

    @TableId(type = IdType.ASSIGN_ID)
    private Long id;

    private String examOrderNo;
    private Long registrationId;
    private Long patientId;
    private Long doctorId;
    private Long departmentId;
    private String clinicalDiagnosis;
    private String payOrderNo;
    private String payStatus;
    private Long payerUserId;
    private BigDecimal totalAmount;
    private Integer itemCount;
    private Integer allDone;
    private String adviceStatus;

    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createdAt;

    @TableField(fill = FieldFill.INSERT_UPDATE)
    private LocalDateTime updatedAt;

    @Version
    private Integer version;

    private String cancelState;
}
