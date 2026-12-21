-- ============================================================
-- inpatient_emr v1.4：重发住院号、门诊双轨电子病历与医生问病增量迁移脚本（v1.3 -> v1.4）
-- 适用前提：已完成 v1.3 联合设计全量/增量迁移（38 张表）。
-- 依据文档：T4-3_v1_4_医生问病流程设计草案.md（已评审定稿）及工程 Flyway V2/V3/V4。
-- 变更摘要：
--   1. inpatient_encounter（V2）：移除 uk_encounter_application，改普通索引 idx_encounter_application（支持作废重发住院号）；
--   2. emr_record（V3）：encounter_id 改可空，新增 emr_category / registration_id 及门诊唯一/查询索引，支持住院/门诊双轨电子病历；
--   3. consultation_record（V4）：新增第 39 张表医生问病记录（门诊 registration_id / 住院 encounter_id 各自唯一，不存患者主数据快照）；
--   4. emr_ai_generation / ai_context_snapshot（V4）：encounter_id 改可空，补充 emr_category / registration_id / consultation_id 及索引。
-- ============================================================
SET NAMES utf8mb4;

-- 1. 住院记录（V2：允许重发住院号，原记录标 CANCELLED）
ALTER TABLE `inpatient_encounter`
  DROP INDEX `uk_encounter_application`,
  ADD KEY `idx_encounter_application` (`application_id`);

-- 2. 电子病历主记录（V3：支持住院/门诊双轨电子病历）
ALTER TABLE `emr_record`
  MODIFY COLUMN `encounter_id` BIGINT NULL COMMENT '住院记录ID（住院病历必填，门诊病历可空）',
  MODIFY COLUMN `record_type` VARCHAR(40) NOT NULL COMMENT '类型：住院 ADMISSION/FIRST_COURSE/WARD_ROUND/DAILY_COURSE/RESCUE/DISCHARGE/SUMMARY；门诊 OUTPATIENT_INITIAL/OUTPATIENT_FOLLOWUP/EMERGENCY_NOTE',
  ADD COLUMN `emr_category` VARCHAR(16) NOT NULL DEFAULT 'INPATIENT' COMMENT '病历类别：INPATIENT/OUTPATIENT' AFTER `record_no`,
  ADD COLUMN `registration_id` BIGINT NULL COMMENT '门诊挂号单ID（门诊病历必填，校验 R035）' AFTER `encounter_id`,
  ADD UNIQUE KEY `uk_record_reg_type_date_seq` (`registration_id`, `record_type`, `record_date`, `record_seq`),
  ADD KEY `idx_record_reg_status` (`registration_id`, `status`);

-- 3. 医生问病记录（V4：第 39 张表）
CREATE TABLE IF NOT EXISTS `consultation_record` (
  `id` BIGINT NOT NULL COMMENT '主键ID（服务生成）',
  `consultation_no` VARCHAR(32) NOT NULL COMMENT '问诊号（服务生成，WZ 前缀）',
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
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='医生问病记录：门诊/住院医生问诊录入，作为 G-09 AI 病历草稿生成的前置来源。';

-- 4. AI 生成任务与上下文快照（V4：支持门诊问诊可空 encounter_id）
ALTER TABLE `emr_ai_generation`
  MODIFY COLUMN `encounter_id` BIGINT NULL COMMENT '住院记录ID（住院生成必填，门诊问诊可空）',
  ADD COLUMN `emr_category` VARCHAR(16) NOT NULL DEFAULT 'INPATIENT' COMMENT '病历类别：INPATIENT/OUTPATIENT' AFTER `generation_no`,
  ADD COLUMN `registration_id` BIGINT NULL COMMENT '门诊挂号单ID' AFTER `encounter_id`,
  ADD COLUMN `consultation_id` BIGINT NULL COMMENT '来源问诊记录ID（G-09 关联）' AFTER `registration_id`,
  ADD KEY `idx_generation_reg_status` (`registration_id`, `status`),
  ADD KEY `idx_generation_consultation` (`consultation_id`, `created_at`);

ALTER TABLE `ai_context_snapshot`
  MODIFY COLUMN `encounter_id` BIGINT NULL COMMENT '住院记录ID（住院生成必填，门诊问诊可空）',
  ADD COLUMN `registration_id` BIGINT NULL COMMENT '门诊挂号单ID' AFTER `encounter_id`,
  ADD COLUMN `consultation_id` BIGINT NULL COMMENT '来源问诊记录ID' AFTER `registration_id`;
