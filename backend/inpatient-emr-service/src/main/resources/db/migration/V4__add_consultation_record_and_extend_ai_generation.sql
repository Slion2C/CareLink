-- 医生问病（第 39 张表）以及 AI 生成、上下文快照对门诊问诊的可空关联。
-- 不使用 ON UPDATE CURRENT_TIMESTAMP，避免 H2 MODE=MySQL 拒绝；更新时间由应用写入。
CREATE TABLE IF NOT EXISTS `consultation_record` (
  `id` BIGINT NOT NULL COMMENT '主键ID（服务生成）',
  `consultation_no` VARCHAR(32) NOT NULL COMMENT '问诊号（服务生成）',
  `emr_category` VARCHAR(16) NOT NULL COMMENT '病历类别：INPATIENT/OUTPATIENT',
  `encounter_id` BIGINT NULL COMMENT '住院记录ID（住院必填）',
  `registration_id` BIGINT NULL COMMENT '挂号单ID（门诊必填）',
  `patient_id` BIGINT NOT NULL COMMENT '患者ID',
  `doctor_id` BIGINT NOT NULL COMMENT '问诊医生ID',
  `department_id` BIGINT NOT NULL COMMENT '问诊科室ID',
  `chief_complaint` VARCHAR(1000) NOT NULL COMMENT '主诉',
  `present_illness` VARCHAR(2000) NULL COMMENT '现病史',
  `past_history` VARCHAR(2000) NULL COMMENT '既往史',
  `physical_exam` VARCHAR(2000) NULL COMMENT '体格检查',
  `initial_diagnosis` VARCHAR(1000) NULL COMMENT '初步诊断',
  `note` VARCHAR(2000) NULL COMMENT '问诊备注',
  `status` VARCHAR(24) NOT NULL DEFAULT 'SAVED' COMMENT '状态：SAVED/RECORD_GENERATED/RECORD_SIGNED',
  `emr_record_id` BIGINT NULL COMMENT '关联电子病历ID',
  `ai_generation_id` BIGINT NULL COMMENT '最近一次AI生成任务ID',
  `created_by` BIGINT NULL COMMENT '创建人ID',
  `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '创建时间（UTC）',
  `updated_by` BIGINT NULL COMMENT '更新人ID',
  `updated_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '更新时间（UTC）',
  `version` INT NOT NULL DEFAULT 0 COMMENT '乐观锁版本',
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_consultation_no` (`consultation_no`),
  UNIQUE KEY `uk_consultation_registration` (`registration_id`),
  UNIQUE KEY `uk_consultation_encounter` (`encounter_id`),
  KEY `idx_consultation_patient_created` (`patient_id`, `created_at`),
  KEY `idx_consultation_doctor_status` (`doctor_id`, `status`),
  KEY `idx_consultation_emr_record` (`emr_record_id`),
  KEY `idx_consultation_ai_generation` (`ai_generation_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='医生问病记录';

ALTER TABLE `emr_ai_generation` MODIFY COLUMN `encounter_id` BIGINT NULL COMMENT '住院记录ID（住院生成必填，门诊问诊可空）';
ALTER TABLE `emr_ai_generation` ADD COLUMN `emr_category` VARCHAR(16) NOT NULL DEFAULT 'INPATIENT' COMMENT '病历类别：INPATIENT/OUTPATIENT';
ALTER TABLE `emr_ai_generation` ADD COLUMN `registration_id` BIGINT NULL COMMENT '门诊挂号单ID';
ALTER TABLE `emr_ai_generation` ADD COLUMN `consultation_id` BIGINT NULL COMMENT '问诊记录ID';
CREATE INDEX `idx_generation_reg_status` ON `emr_ai_generation` (`registration_id`, `status`);
CREATE INDEX `idx_generation_consultation` ON `emr_ai_generation` (`consultation_id`, `created_at`);

ALTER TABLE `ai_context_snapshot` MODIFY COLUMN `encounter_id` BIGINT NULL COMMENT '住院记录ID（住院生成必填，门诊问诊可空）';
ALTER TABLE `ai_context_snapshot` ADD COLUMN `registration_id` BIGINT NULL COMMENT '门诊挂号单ID';
ALTER TABLE `ai_context_snapshot` ADD COLUMN `consultation_id` BIGINT NULL COMMENT '问诊记录ID';
