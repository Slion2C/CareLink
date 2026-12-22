package com.carelink.inpatient.infrastructure.persistence.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * S3 检查分项签到，对齐 Flyway V5 exam_check_in。
 */
@Data
@TableName("exam_check_in")
public class ExamCheckInEntity {

    @TableId(type = IdType.ASSIGN_ID)
    private Long id;

    private Long registrationId;
    private Long examOrderId;
    private Long examRequestId;
    private Long patientId;
    private String checkInStatus;
    private LocalDateTime checkedInAt;
    private Long operatorDoctorId;
}
