package com.carelink.inpatient.infrastructure.persistence.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.time.LocalDateTime;

@Data
@EqualsAndHashCode(callSuper = true)
@TableName("patient_pathway_item")
public class PatientPathwayItemEntity extends AuditedEntity {

    private Long patientPathwayId;
    private Long pathwayItemId;
    private String title;
    private String category;
    private LocalDateTime dueAt;
    private String status;
    private Long relatedOrderId;
    private LocalDateTime completedAt;
    private String note;
}
