-- CareLink T4-3 v1.4 -> v2.0（三组联合设计，39 表 -> 48 表）增量迁移脚本
-- 对应 Flyway V5__three_group_outpatient_and_allergy.sql
-- 权威依据：upstream/yu docs/三组联合设计/01_三组总体实体类与字段.md（8071c06）

USE `inpatient_emr`;

CREATE TABLE IF NOT EXISTS `exam_order` (
  `id` BIGINT NOT NULL COMMENT '主键ID（examOrderId，服务生成）',
  `exam_order_no` VARCHAR(32) NOT NULL COMMENT '检查检验申请总单号',
  `registration_id` BIGINT NOT NULL COMMENT '余组挂号单ID',
  `patient_id` BIGINT NOT NULL COMMENT '患者ID',
  `doctor_id` BIGINT NOT NULL COMMENT '开单门诊医生ID',
  `department_id` BIGINT NOT NULL COMMENT '开单科室ID',
  `clinical_diagnosis` VARCHAR(1000) NULL COMMENT '临床诊断',
  `pay_order_no` VARCHAR(32) NULL COMMENT '余组缴费单号',
  `pay_status` VARCHAR(24) NULL COMMENT '余组支付状态：PENDING_PAYMENT/PAID/CLOSED/REFUNDED',
  `payer_user_id` BIGINT NULL COMMENT '付款账号ID（患者或授权代办，禁止医生账号）',
  `total_amount` DECIMAL(12,2) NOT NULL COMMENT '总金额快照（元）',
  `item_count` INT NOT NULL COMMENT '项目数',
  `all_done` TINYINT(1) NOT NULL DEFAULT 0 COMMENT '是否全部完成',
  `advice_status` VARCHAR(16) NOT NULL DEFAULT 'NONE' COMMENT 'AI诊断建议状态：NONE/READY/FAILED',
  `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '创建时间（UTC）',
  `updated_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '更新时间（UTC）',
  `version` INT NOT NULL DEFAULT 0 COMMENT '乐观锁版本',
  `cancel_state` VARCHAR(16) NOT NULL DEFAULT 'NONE' COMMENT '撤销状态：NONE/REQUESTED/STOPPED/CANCELLED',
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_exam_order_no` (`exam_order_no`),
  KEY `idx_exam_order_registration` (`registration_id`),
  KEY `idx_exam_order_pay_order_no` (`pay_order_no`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='S1 门诊检查/检验申请总单';

CREATE TABLE IF NOT EXISTS `exam_request` (
  `id` BIGINT NOT NULL COMMENT '主键ID（examRequestId，服务生成）',
  `exam_order_id` BIGINT NOT NULL COMMENT '所属总单ID',
  `medical_technology_id` BIGINT NOT NULL COMMENT '李组检查检验项目字典ID',
  `exam_type` VARCHAR(16) NOT NULL COMMENT '项目类型：CHECK/INSPECTION',
  `request_info` VARCHAR(500) NOT NULL COMMENT '检查/检验目的',
  `item_name` VARCHAR(128) NOT NULL COMMENT '项目名称快照',
  `item_price` DECIMAL(12,2) NOT NULL COMMENT '单价快照（元）',
  `quantity` DECIMAL(12,3) NOT NULL DEFAULT 1.000 COMMENT '数量',
  `exam_state` VARCHAR(16) NOT NULL DEFAULT 'OPENED' COMMENT '业务状态：OPENED/PENDING_PAY/PAID/CHECKED_IN/ASSIGNED/EXECUTING/DONE/CANCELLED',
  `check_in_status` VARCHAR(16) NOT NULL DEFAULT 'NOT_CHECKED_IN' COMMENT '签到状态：NOT_CHECKED_IN/CHECKED_IN',
  `equipment_id` BIGINT NULL COMMENT '李组回写的分诊仪器ID',
  `assign_reason` VARCHAR(500) NULL COMMENT '分诊原因',
  `exam_result` TEXT NULL COMMENT '检查检验结果正文',
  `result_file_id` BIGINT NULL COMMENT '报告受控文件ID（COM-12）',
  `finish_time` DATETIME(3) NULL COMMENT '完成时间（UTC）',
  `executor_doctor_id` BIGINT NULL COMMENT '实际执行医生ID（SH-EXAM-05回写）',
  `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '创建时间（UTC）',
  `updated_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '更新时间（UTC）',
  `version` INT NOT NULL DEFAULT 0 COMMENT '乐观锁版本',
  PRIMARY KEY (`id`),
  KEY `idx_exam_request_order` (`exam_order_id`),
  KEY `idx_exam_request_tech` (`medical_technology_id`),
  KEY `idx_exam_request_state` (`exam_state`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='S2 单个检查/检验项目分项';

CREATE TABLE IF NOT EXISTS `exam_check_in` (
  `id` BIGINT NOT NULL COMMENT '主键ID（服务生成）',
  `registration_id` BIGINT NOT NULL COMMENT '挂号单ID',
  `exam_order_id` BIGINT NOT NULL COMMENT '申请总单ID',
  `exam_request_id` BIGINT NOT NULL COMMENT '检查分项ID',
  `patient_id` BIGINT NOT NULL COMMENT '患者ID',
  `check_in_status` VARCHAR(16) NOT NULL DEFAULT 'CHECKED_IN' COMMENT '签到状态：CHECKED_IN',
  `checked_in_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '签到时间（UTC）',
  `operator_doctor_id` BIGINT NULL COMMENT '办理签到的医生ID',
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_exam_check_in_request` (`exam_request_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='S3 检查分项签到（未缴费成功不得签到）';

CREATE TABLE IF NOT EXISTS `pharmacy_check_in` (
  `id` BIGINT NOT NULL COMMENT '主键ID（服务生成）',
  `registration_id` BIGINT NOT NULL COMMENT '挂号单ID',
  `prescription_id` BIGINT NOT NULL COMMENT '沈组处方ID',
  `prescription_no` VARCHAR(32) NOT NULL COMMENT '处方号',
  `patient_id` BIGINT NOT NULL COMMENT '患者ID',
  `check_in_status` VARCHAR(16) NOT NULL DEFAULT 'CHECKED_IN' COMMENT '签到状态：CHECKED_IN',
  `checked_in_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '签到时间（UTC）',
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_pharmacy_check_in_rx_no` (`prescription_no`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='S4 药房取药签到（仅 CONFIRMED 有效处方可签到）';

CREATE TABLE IF NOT EXISTS `prescription` (
  `id` BIGINT NOT NULL COMMENT '主键ID（prescriptionId，服务生成）',
  `prescription_no` VARCHAR(32) NOT NULL COMMENT '处方号（CF前缀）',
  `registration_id` BIGINT NOT NULL COMMENT '挂号单ID',
  `patient_id` BIGINT NOT NULL COMMENT '患者ID',
  `doctor_id` BIGINT NOT NULL COMMENT '开方门诊医生ID',
  `department_id` BIGINT NOT NULL COMMENT '科室ID',
  `diagnosis` VARCHAR(1000) NULL COMMENT '诊断快照',
  `exam_order_id` BIGINT NULL COMMENT '关联检查总单ID',
  `previous_prescription_no` VARCHAR(32) NULL COMMENT '驳回或重开前的原处方号',
  `pharmacy_status` VARCHAR(16) NOT NULL DEFAULT 'CONFIRMED' COMMENT '药房状态：CONFIRMED/CHECKED_IN/CALLED/REVIEWED/WAIT_PAY/DISPENSED/REJECTED/RETURNED/CANCELLED/LEGACY',
  `pay_order_no` VARCHAR(32) NULL COMMENT '药费缴费单号（李组回写）',
  `pay_status` VARCHAR(24) NULL COMMENT '余组支付状态：PENDING_PAYMENT/PAID/CLOSED/REFUNDED',
  `payer_user_id` BIGINT NULL COMMENT '李组建药费单后回写核验过的付款账号ID',
  `refund_no` VARCHAR(32) NULL COMMENT '已付退方全额退款回执号',
  `shortages` JSON NULL COMMENT '缺药明细数组（prescriptionItemId/drugId/requiredQuantity/stockQuantity）',
  `check_in_time` DATETIME(3) NULL COMMENT '药房签到时间（UTC）',
  `call_time` DATETIME(3) NULL COMMENT '叫号时间（UTC）',
  `arrive_time` DATETIME(3) NULL COMMENT '先到先得时间（UTC，取签到或叫号时间）',
  `review_result` VARCHAR(16) NULL COMMENT '药师最终决定：PASS/REJECT',
  `review_remark` VARCHAR(500) NULL COMMENT '审方说明',
  `return_reason` VARCHAR(500) NULL COMMENT '驳回或缺药原因',
  `pharmacist_id` BIGINT NULL COMMENT '最终决定的药师 doctorId',
  `dispensed_at` DATETIME(3) NULL COMMENT '发药时间（UTC）',
  `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '创建时间（UTC）',
  `updated_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '更新时间（UTC）',
  `version` INT NOT NULL DEFAULT 0 COMMENT '乐观锁版本',
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_prescription_no` (`prescription_no`),
  KEY `idx_prescription_reg_status` (`registration_id`, `pharmacy_status`),
  KEY `idx_prescription_patient_created` (`patient_id`, `created_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='S5 门诊处方头表';

CREATE TABLE IF NOT EXISTS `prescription_item` (
  `id` BIGINT NOT NULL COMMENT '主键ID（prescriptionItemId，服务生成，作药费明细sourceId）',
  `prescription_id` BIGINT NOT NULL COMMENT '所属处方头ID',
  `drug_id` BIGINT NOT NULL COMMENT '李组药品ID',
  `drug_name` VARCHAR(128) NOT NULL COMMENT '药名快照',
  `drug_usage` VARCHAR(255) NOT NULL COMMENT '用法用量',
  `drug_number` DECIMAL(12,3) NOT NULL COMMENT '数量',
  `drug_price` DECIMAL(12,2) NOT NULL COMMENT '单价快照（元）',
  `amount` DECIMAL(12,2) NOT NULL COMMENT '小计（元）',
  PRIMARY KEY (`id`),
  KEY `idx_prescription_item_rx` (`prescription_id`),
  KEY `idx_prescription_item_drug` (`drug_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='S6 处方药品明细（字段按李组规范）';

CREATE TABLE IF NOT EXISTS `allergy_profile` (
  `patient_id` BIGINT NOT NULL COMMENT '余组患者ID（主键）',
  `allergy_status` VARCHAR(16) NOT NULL DEFAULT 'UNKNOWN' COMMENT '过敏状态摘要：UNKNOWN/NONE_KNOWN/HAS_ALLERGY',
  `reviewed_by` BIGINT NULL COMMENT '最近复核医生账号ID',
  `reviewed_at` DATETIME(3) NULL COMMENT '最近复核时间（UTC）',
  `version` INT NOT NULL DEFAULT 0 COMMENT '患者过敏档案乐观锁版本',
  `updated_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '更新时间（UTC）',
  PRIMARY KEY (`patient_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='S8 患者过敏状态摘要（归沈组主写）';

CREATE TABLE IF NOT EXISTS `patient_allergy` (
  `id` BIGINT NOT NULL COMMENT '主键ID（服务生成）',
  `patient_id` BIGINT NOT NULL COMMENT '余组患者ID',
  `allergy_type` VARCHAR(16) NOT NULL COMMENT '过敏类型：DRUG/FOOD/OTHER',
  `allergen_name` VARCHAR(128) NOT NULL COMMENT '过敏原名称',
  `reaction` VARCHAR(500) NULL COMMENT '反应描述',
  `severity` VARCHAR(16) NOT NULL DEFAULT 'UNKNOWN' COMMENT '严重度：MILD/MODERATE/SEVERE/UNKNOWN',
  `source_type` VARCHAR(16) NOT NULL COMMENT '来源：SELF_REPORTED/STAFF_RECORDED',
  `status` VARCHAR(16) NOT NULL DEFAULT 'PENDING' COMMENT '核实状态：PENDING/CONFIRMED/EXCLUDED',
  `recorded_by` BIGINT NOT NULL COMMENT '录入账号ID',
  `reviewed_by` BIGINT NULL COMMENT '最近复核账号ID',
  `reviewed_at` DATETIME(3) NULL COMMENT '最近复核时间（UTC）',
  `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '创建时间（UTC）',
  `updated_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '更新时间（UTC）',
  PRIMARY KEY (`id`),
  KEY `idx_patient_allergy_patient_status` (`patient_id`, `status`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='S9 患者过敏明细（归沈组主写）';

CREATE TABLE IF NOT EXISTS `allergy_event` (
  `id` BIGINT NOT NULL COMMENT '主键ID（服务生成）',
  `patient_id` BIGINT NOT NULL COMMENT '余组患者ID',
  `allergy_id` BIGINT NULL COMMENT '过敏明细ID（患者级操作可空）',
  `profile_version` INT NOT NULL COMMENT '变更后的过敏档案版本',
  `action` VARCHAR(32) NOT NULL COMMENT '操作类型',
  `actor_user_id` BIGINT NOT NULL COMMENT '操作账号ID',
  `reason` VARCHAR(500) NULL COMMENT '变更原因',
  `snapshot` JSON NOT NULL COMMENT '变更后的摘要与相关明细快照（仅追加）',
  `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '创建时间（UTC）',
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_allergy_event_patient_ver` (`patient_id`, `profile_version`),
  KEY `idx_allergy_event_allergy` (`allergy_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='S10 过敏史变更审计历史（仅追加）';
