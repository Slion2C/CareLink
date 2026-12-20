package com.carelink.inpatient.infrastructure.persistence.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.time.LocalDateTime;

@Data
@EqualsAndHashCode(callSuper = true)
@TableName("emr_archive")
public class EmrArchiveEntity extends AuditedEntity {

    private String archiveNo;
    private Long recordId;
    private Long versionId;
    private String archiveType;
    private String contentHash;
    private String storageUri;
    private Long fileId;
    private String archiveScope;
    private String status;
    private Long archivedBy;
    private LocalDateTime archivedAt;
    private Long toolCallId;
    private Long supersededByArchiveId;
    private Integer qcRevisionNotice;
}
