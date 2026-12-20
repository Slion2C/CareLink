package com.carelink.inpatient.infrastructure.persistence.entity;

import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.time.LocalDate;

@Data
@EqualsAndHashCode(callSuper = true)
@TableName("emr_template")
public class EmrTemplateEntity extends AuditedEntity {

    private String code;
    private String recordType;
    private String name;
    private String templateVersion;

    @TableField("section_schema_json")
    private String sectionSchemaJson;

    private String promptCode;

    @TableField("default_content_json")
    private String defaultContentJson;

    private String status;
    private LocalDate effectiveFrom;
    private String description;
}
