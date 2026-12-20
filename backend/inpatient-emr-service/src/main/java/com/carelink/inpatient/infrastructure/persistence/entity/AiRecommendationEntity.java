package com.carelink.inpatient.infrastructure.persistence.entity;

import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;
import java.time.LocalDateTime;

@Data
@EqualsAndHashCode(callSuper = true)
@TableName("ai_recommendation")
public class AiRecommendationEntity extends AuditedEntity {

    private Long encounterId;
    private Long applicationId;
    private String recommendationType;
    private String status;
    private String engine;
    private String modelName;
    private String promptVersion;

    @TableField("input_summary_json")
    private String inputSummaryJson;

    @TableField("candidates_json")
    private String candidatesJson;

    @TableField("recommended_json")
    private String recommendedJson;

    private String explanation;
    private LocalDateTime expiresAt;
    private Long acceptedBy;
    private LocalDateTime acceptedAt;
    private Long acceptedResultId;
    private Long orderId;
    private BigDecimal confidence;
}
