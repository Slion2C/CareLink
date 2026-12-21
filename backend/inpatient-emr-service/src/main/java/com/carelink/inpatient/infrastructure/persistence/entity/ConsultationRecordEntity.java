package com.carelink.inpatient.infrastructure.persistence.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import lombok.EqualsAndHashCode;

@Data
@EqualsAndHashCode(callSuper = true)
@TableName("consultation_record")
public class ConsultationRecordEntity extends AuditedEntity {

    private String consultationNo;
    private String emrCategory;
    private Long encounterId;
    private Long registrationId;
    private Long patientId;
    private Long doctorId;
    private Long departmentId;
    private String chiefComplaint;
    private String presentIllness;
    private String pastHistory;
    private String physicalExam;
    private String initialDiagnosis;
    private String note;
    private String status;
    private Long emrRecordId;
    private Long aiGenerationId;
}
