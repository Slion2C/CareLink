package com.carelink.inpatient.infrastructure.persistence.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName("emr_signature")
public class EmrSignatureEntity {

    @TableId(type = IdType.ASSIGN_ID)
    private Long id;

    private Long recordId;
    private Long versionId;
    private Long signerId;
    private String signerRole;
    private String signerName;
    private LocalDateTime signedAt;
    private String contentHash;
    private String signatureValue;
    private String algorithm;
    private String certificateRef;
    private String ip;
    private String userAgent;
    private String attestation;
    private String status;
    private Long createdBy;

    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createdAt;
}
