-- ============================================================
-- inpatient_emr v1.3：余沈两组联合设计对齐增量迁移脚本（v1.2 -> v1.3）
-- 适用前提：已完成 v1.0->v1.1 与 v1.1->v1.2 迁移，或基于 v1.2 全量表结构执行。
-- 依据文档：main 分支 docs/余沈两组联合设计/01_总体实体类与字段.md & 02_服务间接口.md
-- 变更摘要：
--   1. inpatient_application / inpatient_encounter 新增 source_registration_id，insurance_type 允许为 NULL（未知留空，禁止默认 SELF_PAY）；
--   2. inpatient_charge_item 新增 pay_order_no，对齐 status / settlement_no 注释；
--   3. inpatient_discharge 新增 pay_order_no、payer_user_id 及唯一索引 uk_discharge_settlement_no、uk_discharge_pay_order_no；
--   4. emr_archive / rag_knowledge_doc 新增受控文件 file_id（COM-12），emr_archive.status 默认值调整为 PENDING_UPLOAD；
--   5. 对齐 inpatient_order / execution_task / emr_record / ai_tool_call 枚举字段注释。
-- ============================================================
SET NAMES utf8mb4;

-- 1. 住院申请单（IP-E06）
ALTER TABLE `inpatient_application`
  MODIFY COLUMN `status` VARCHAR(32) NOT NULL DEFAULT 'DRAFT' COMMENT '状态：DRAFT/SUBMITTED/ACCEPTED/WAIT_BED/ADMITTED/DISCHARGED/REJECTED/CANCELLED',
  MODIFY COLUMN `insurance_type` VARCHAR(24) NULL DEFAULT NULL COMMENT 'COM-02 医保类型快照：EMPLOYEE_MI/RESIDENT_MI/SELF_PAY/COMMERCIAL/CROSS_PROVINCE；未知留空，禁止默认自费',
  ADD COLUMN `source_registration_id` BIGINT NULL COMMENT '来源挂号单ID（余组挂号单；门诊转入关联，急诊或院内申请可空）' AFTER `insurance_overridden`;

-- 2. 住院记录（IP-E07）
ALTER TABLE `inpatient_encounter`
  MODIFY COLUMN `inpatient_no` VARCHAR(32) NOT NULL COMMENT '住院号，以 IP 开头，如 IP20261219001',
  MODIFY COLUMN `insurance_type` VARCHAR(24) NULL DEFAULT NULL COMMENT 'COM-02 医保类型快照：EMPLOYEE_MI/RESIDENT_MI/SELF_PAY/COMMERCIAL/CROSS_PROVINCE；未知留空，禁止默认自费',
  ADD COLUMN `source_registration_id` BIGINT NULL COMMENT '来源挂号单ID（余组挂号单；门诊转入关联，急诊或院内申请可空）' AFTER `severity`;

-- 3. 住院医嘱（IP-E11）与护理执行任务（IP-E14）注释对齐
ALTER TABLE `inpatient_order`
  MODIFY COLUMN `order_type` VARCHAR(16) NOT NULL COMMENT '类型：LONG/STAT/PRN',
  MODIFY COLUMN `status` VARCHAR(16) NOT NULL DEFAULT 'DRAFT' COMMENT '状态：DRAFT/PENDING_VERIFY/ACTIVE/RETURNED/STOPPED/COMPLETED/CANCELLED';

ALTER TABLE `execution_task`
  MODIFY COLUMN `status` VARCHAR(16) NOT NULL DEFAULT 'PENDING' COMMENT '状态：PENDING/ASSIGNED/IN_PROGRESS/COMPLETED/PARTIAL/PATIENT_REFUSED/DELAYED/SKIPPED/CANCELLED';

-- 4. 住院费用项（IP-E16）
ALTER TABLE `inpatient_charge_item`
  MODIFY COLUMN `status` VARCHAR(16) NOT NULL DEFAULT 'UNBILLED' COMMENT '状态：UNBILLED/SUBMITTED/REFUND_PENDING/SETTLED/VOID',
  MODIFY COLUMN `external_batch_no` VARCHAR(64) NULL COMMENT '原外部财务批次号（保留兼容；当前用 settlement_no 关联余组公共缴费）',
  MODIFY COLUMN `settlement_no` VARCHAR(64) NULL COMMENT '住院结算批次号 batchNo（与余组 PAY-C01 的 bizOrderNo 一致）',
  ADD COLUMN `pay_order_no` VARCHAR(32) NULL COMMENT '该费用批次对应的公共缴费单号（PAY-C01 返回）' AFTER `settlement_no`;

-- 5. 病历主记录（IP-E23）与 AI 工具调用（IP-E28）注释对齐
ALTER TABLE `emr_record`
  MODIFY COLUMN `record_type` VARCHAR(40) NOT NULL COMMENT '类型：ADMISSION/FIRST_COURSE/WARD_ROUND/DAILY_COURSE/RESCUE/DISCHARGE/SUMMARY';

ALTER TABLE `ai_tool_call`
  MODIFY COLUMN `status` VARCHAR(16) NOT NULL DEFAULT 'PENDING_CONFIRM' COMMENT '状态：PENDING_CONFIRM/SUCCEEDED/FAILED/BLOCKED/SUPERSEDED';

-- 6. 病历归档（IP-E30）
ALTER TABLE `emr_archive`
  MODIFY COLUMN `storage_uri` VARCHAR(500) NULL COMMENT '原存储URI（仅兼容历史记录，新文件使用 file_id，禁止对外暴露）',
  ADD COLUMN `file_id` BIGINT NULL COMMENT 'COM-12 返回的受控文件ID，未上传时可空' AFTER `storage_uri`,
  MODIFY COLUMN `status` VARCHAR(16) NOT NULL DEFAULT 'PENDING_UPLOAD' COMMENT '状态：PENDING_UPLOAD/ACTIVE/SUPERSEDED/VOID（新建 PENDING_UPLOAD，COM-12 成功并校验版本后置 ACTIVE）';

-- 7. 出院流程（IP-E31）
ALTER TABLE `inpatient_discharge`
  MODIFY COLUMN `settlement_no` VARCHAR(64) NULL COMMENT '住院结算批次号 batchNo（单次出院唯一，与 PAY-C01 的 bizOrderNo 一致）',
  ADD COLUMN `pay_order_no` VARCHAR(32) NULL COMMENT 'PAY-C01 返回的公共缴费单号' AFTER `settlement_no`,
  ADD COLUMN `payer_user_id` BIGINT NULL COMMENT '已校验授权的付款账号ID（非患者主键）' AFTER `pay_order_no`,
  ADD UNIQUE KEY `uk_discharge_settlement_no` (`settlement_no`),
  ADD UNIQUE KEY `uk_discharge_pay_order_no` (`pay_order_no`);

-- 8. RAG 知识文档（IP-E37）
ALTER TABLE `rag_knowledge_doc`
  MODIFY COLUMN `storage_uri` VARCHAR(500) NULL COMMENT '原存储URI（仅兼容历史记录，新文件使用 file_id，禁止对外暴露）',
  ADD COLUMN `file_id` BIGINT NULL COMMENT 'COM-12 返回的受控文件ID，未上传时可空' AFTER `storage_uri`;
