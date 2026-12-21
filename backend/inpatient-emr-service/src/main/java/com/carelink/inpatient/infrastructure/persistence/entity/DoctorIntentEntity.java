package com.carelink.inpatient.infrastructure.persistence.entity;

import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.time.LocalDateTime;

@Data
@EqualsAndHashCode(callSuper = true)
@TableName("doctor_intent")
public class DoctorIntentEntity extends AuditedEntity {

    private Long encounterId;
    private Long doctorId;
    private String utterance;
    private String intentType;
    private String status;

    @TableField("parsed_json")
    private String parsedJson;

    @TableField("result_json")
    private String resultJson;

    private String modelName;
    private String promptVersion;
    private LocalDateTime expiresAt;
    private LocalDateTime confirmedAt;
    private LocalDateTime executedAt;
    private String failureReason;
    private Long relatedPatientPathwayId;
}
