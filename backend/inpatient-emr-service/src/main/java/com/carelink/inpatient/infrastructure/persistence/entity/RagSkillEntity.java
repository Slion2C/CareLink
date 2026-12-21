package com.carelink.inpatient.infrastructure.persistence.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;

@Data
@TableName("rag_skill")
public class RagSkillEntity {

    @TableId(type = IdType.ASSIGN_ID)
    private Long id;

    private String skillCode;
    private String skillName;
    private String abstractText;

    @TableField("trigger_keywords_json")
    private String triggerKeywordsJson;

    @TableField("rag_scope_json")
    private String ragScopeJson;

    private Integer topK;
    private BigDecimal minScore;
    private String status;
    private Long maintainedBy;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
}
