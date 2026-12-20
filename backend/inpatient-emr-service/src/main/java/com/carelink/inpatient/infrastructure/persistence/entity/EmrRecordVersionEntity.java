package com.carelink.inpatient.infrastructure.persistence.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName("emr_record_version")
public class EmrRecordVersionEntity {

    @TableId(type = IdType.ASSIGN_ID)
    private Long id;

    private Long recordId;
    private Integer versionNo;

    @TableField("content_json")
    private String contentJson;

    private String plainText;
    private String contentHash;
    private String source;
    private String changeReason;
    private Long aiGenerationId;
    private Long basedOnVersionId;
    private String versionStatus;

    @TableField("diff_segments_json")
    private String diffSegmentsJson;

    private Long createdBy;

    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createdAt;
}
