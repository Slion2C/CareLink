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
 * S2 单个检查/检验项目分项，对齐 Flyway V5 exam_request。
 */
@Data
@TableName("exam_request")
public class ExamRequestEntity {

    @TableId(type = IdType.ASSIGN_ID)
    private Long id;

    private Long examOrderId;
    private Long medicalTechnologyId;
    private String examType;
    private String requestInfo;
    private String itemName;
    private BigDecimal itemPrice;
    private BigDecimal quantity;
    private String examState;
    private String checkInStatus;
    private Long equipmentId;
    private String assignReason;
    private String examResult;
    private Long resultFileId;
    private LocalDateTime finishTime;
    private Long executorDoctorId;

    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createdAt;

    @TableField(fill = FieldFill.INSERT_UPDATE)
    private LocalDateTime updatedAt;

    @Version
    private Integer version;
}
