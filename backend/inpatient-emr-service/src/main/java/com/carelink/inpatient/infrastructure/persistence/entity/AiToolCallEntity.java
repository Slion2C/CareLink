package com.carelink.inpatient.infrastructure.persistence.entity;

import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.time.LocalDateTime;

@Data
@EqualsAndHashCode(callSuper = true)
@TableName("ai_tool_call")
public class AiToolCallEntity extends AuditedEntity {

    private String traceId;
    private Long generationId;
    private Long doctorIntentId;
    private Long encounterId;
    private String toolName;
    private String toolVersion;
    private String callMode;

    @TableField("request_args_json")
    private String requestArgsJson;

    @TableField("response_summary_json")
    private String responseSummaryJson;

    private String status;
    private String confirmationId;
    private Long confirmedBy;
    private LocalDateTime startedAt;
    private LocalDateTime finishedAt;
    private Integer durationMs;
    private String errorCode;
}
