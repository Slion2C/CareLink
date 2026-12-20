package com.carelink.inpatient.infrastructure.persistence.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import lombok.EqualsAndHashCode;

@Data
@EqualsAndHashCode(callSuper = true)
@TableName("ward")
public class WardEntity extends AuditedEntity {

    private String wardCode;
    private String wardName;
    private Long departmentId;
    private String location;
    private String genderPolicy;
    private Integer isolationSupported;
    private String status;
    private Integer sortNo;
}
