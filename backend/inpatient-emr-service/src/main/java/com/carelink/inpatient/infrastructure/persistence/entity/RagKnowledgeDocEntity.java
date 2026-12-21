package com.carelink.inpatient.infrastructure.persistence.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * {@code version} 是文档版本号，不是乐观锁。
 */
@Data
@TableName("rag_knowledge_doc")
public class RagKnowledgeDocEntity {

    @TableId(type = IdType.ASSIGN_ID)
    private Long id;

    private String docCode;
    private String docTitle;
    private String sourceType;
    private String version;
    private String abstractText;
    private String departmentScope;

    @TableField("icd_codes_json")
    private String icdCodesJson;

    @TableField("risk_tags_json")
    private String riskTagsJson;

    private BigDecimal authorityScore;
    private String ownerDept;
    private Long fileId;
    private String chromaCollection;
    private Integer chunkCount;
    private String status;
    private Long uploadedBy;
    private Long maintainedBy;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
}
