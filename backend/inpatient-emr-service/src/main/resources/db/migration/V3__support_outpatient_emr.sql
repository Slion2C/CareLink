-- 支持住院/门诊双轨电子病历（方案 1）：
-- 住院病历 emr_category='INPATIENT' 必填 encounter_id；门诊病历 emr_category='OUTPATIENT' 必填 registration_id、encounter_id 可空。
ALTER TABLE `emr_record` MODIFY COLUMN `encounter_id` BIGINT NULL COMMENT '住院记录ID（住院病历必填，门诊病历可空）';
ALTER TABLE `emr_record` ADD COLUMN `emr_category` VARCHAR(16) NOT NULL DEFAULT 'INPATIENT' COMMENT '病历类别：INPATIENT/OUTPATIENT';
ALTER TABLE `emr_record` ADD COLUMN `registration_id` BIGINT NULL COMMENT '门诊挂号单ID（门诊病历必填，校验 R035）';
CREATE UNIQUE INDEX `uk_record_reg_type_date_seq` ON `emr_record` (`registration_id`, `record_type`, `record_date`, `record_seq`);
CREATE INDEX `idx_record_reg_status` ON `emr_record` (`registration_id`, `status`);
