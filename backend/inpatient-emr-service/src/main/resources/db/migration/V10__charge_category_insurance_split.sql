-- Phase 3（issue #22）费用目录与医保/自费拆分：inpatient_charge_item 新增分类与拆分列，表数不变。
-- 存量行仅按 source_type（ORDER_ITEM 再看 item_code 前缀）回填 category；
-- 拆分列留空待重算，展示/汇总时由 InsuranceSplitService 按当前规则即时补算，不在此猜测医保类型。
ALTER TABLE `inpatient_charge_item` ADD COLUMN `category` VARCHAR(32) NULL COMMENT '费用目录分类：BED/CARE/EXAM/LAB/PROCEDURE/TREATMENT/DRUG/NURSING_SERVICE/CONSULT/OTHER';
ALTER TABLE `inpatient_charge_item` ADD COLUMN `self_pay_amount` DECIMAL(12,2) NULL COMMENT '拆分自付金额，医保待确认时为空';
ALTER TABLE `inpatient_charge_item` ADD COLUMN `reimbursable_amount` DECIMAL(12,2) NULL COMMENT '拆分医保报销金额，医保待确认时为空';
ALTER TABLE `inpatient_charge_item` ADD COLUMN `split_status` VARCHAR(24) NULL COMMENT '拆分状态：CONFIRMED/PENDING_INSURANCE，存量未拆分为空';
ALTER TABLE `inpatient_charge_item` ADD COLUMN `split_rule_source` VARCHAR(64) NULL COMMENT '拆分规则来源，如 EMPLOYEE_MI:0.8/NON_REIMBURSABLE/PENDING_INSURANCE:COMMERCIAL';
UPDATE `inpatient_charge_item` SET `category` = CASE
  WHEN `source_type` = 'BED_DAILY' THEN 'BED'
  WHEN `source_type` = 'CARE_DAILY' THEN 'CARE'
  WHEN `source_type` IN ('PROCEDURE', 'EXECUTION') THEN 'PROCEDURE'
  WHEN `item_code` LIKE 'BED%' THEN 'BED'
  WHEN `item_code` LIKE 'CARE%' THEN 'CARE'
  WHEN `item_code` LIKE 'EXAM%' THEN 'EXAM'
  WHEN `item_code` LIKE 'LAB%' THEN 'LAB'
  WHEN `item_code` LIKE 'DRUG%' THEN 'DRUG'
  WHEN `item_code` LIKE 'CONSULT%' THEN 'CONSULT'
  WHEN `item_code` LIKE 'NURSING%' THEN 'NURSING_SERVICE'
  WHEN `item_code` LIKE 'PROCEDURE%' THEN 'PROCEDURE'
  WHEN `item_code` LIKE 'TREATMENT%' THEN 'TREATMENT'
  ELSE 'OTHER'
END
WHERE `category` IS NULL;
