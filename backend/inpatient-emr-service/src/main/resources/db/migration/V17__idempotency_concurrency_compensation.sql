-- 幂等/并发/补偿批次（V17）：写法兼容 H2（MySQL 模式）与 MySQL 8，参考 V14/V15。
-- 1) 幂等占位状态机：PENDING 占位先落库（fail-closed），COMPLETED 写结果快照；
--    claim_token 标识占位持有者，转完成/释放/接管均按令牌校验。存量行视为已完成。
ALTER TABLE `idempotency_record` ADD COLUMN `status` VARCHAR(16) NOT NULL DEFAULT 'COMPLETED' COMMENT 'PENDING占位执行中/COMPLETED快照可重放';
ALTER TABLE `idempotency_record` ADD COLUMN `claim_token` VARCHAR(64) NULL COMMENT '占位令牌，仅持有者可转完成或释放';

-- 2) 重复收住院 DB 唯一键：未出院（预住院/在院/待出院）患者生成列=patient_id，
--    已出院/已取消为 NULL 不占唯一键；并发收住院由唯一键仲裁，冲突转 409。
--    注意：存量若已有同患者多条未出院记录，本迁移会因唯一键冲突失败，
--    须先人工核对清理重复在院记录再执行（不自动删改临床数据）。
ALTER TABLE `inpatient_encounter` ADD COLUMN `active_patient_id` BIGINT GENERATED ALWAYS AS (CASE WHEN `status` IN ('PRE_ADMISSION', 'IN_HOSPITAL', 'PENDING_DISCHARGE') THEN `patient_id` ELSE NULL END) COMMENT '未出院患者ID生成列，唯一键防重复收住院';
ALTER TABLE `inpatient_encounter` ADD UNIQUE KEY `uk_encounter_active_patient` (`active_patient_id`);

-- 3) 床号自然序排序键：数字段补零至 16 位（2床<10床、501-2<501-10），
--    住院列表 DB 分页 ORDER BY 子查询取本列，不再全量载入内存排序截页。
--    新写床位由服务层 NaturalOrder.sortKey 维护，本处回填存量行。
ALTER TABLE `bed` ADD COLUMN `bed_no_sort_key` VARCHAR(255) NULL COMMENT '床号自然序排序键，数字段补零';
UPDATE `bed` SET `bed_no_sort_key` = REGEXP_REPLACE(REGEXP_REPLACE(REGEXP_REPLACE(REGEXP_REPLACE(REGEXP_REPLACE(REGEXP_REPLACE(REGEXP_REPLACE(REGEXP_REPLACE(REGEXP_REPLACE(REGEXP_REPLACE(REGEXP_REPLACE(REGEXP_REPLACE(REGEXP_REPLACE(REGEXP_REPLACE(REGEXP_REPLACE(`bed_no`, '(?<![0-9])([0-9]{15})(?![0-9])', '0$1'), '(?<![0-9])([0-9]{14})(?![0-9])', '00$1'), '(?<![0-9])([0-9]{13})(?![0-9])', '000$1'), '(?<![0-9])([0-9]{12})(?![0-9])', '0000$1'), '(?<![0-9])([0-9]{11})(?![0-9])', '00000$1'), '(?<![0-9])([0-9]{10})(?![0-9])', '000000$1'), '(?<![0-9])([0-9]{9})(?![0-9])', '0000000$1'), '(?<![0-9])([0-9]{8})(?![0-9])', '00000000$1'), '(?<![0-9])([0-9]{7})(?![0-9])', '000000000$1'), '(?<![0-9])([0-9]{6})(?![0-9])', '0000000000$1'), '(?<![0-9])([0-9]{5})(?![0-9])', '00000000000$1'), '(?<![0-9])([0-9]{4})(?![0-9])', '000000000000$1'), '(?<![0-9])([0-9]{3})(?![0-9])', '0000000000000$1'), '(?<![0-9])([0-9]{2})(?![0-9])', '00000000000000$1'), '(?<![0-9])([0-9]{1})(?![0-9])', '000000000000000$1') WHERE `bed_no` IS NOT NULL;

-- 4) 处理计划同步补偿（outbox）：检查/处方开立事务内落待同步任务，
--    事务后立即尝试，失败由补偿扫描按 next_retry_at 重试，dedupe_key 防重复同步。
CREATE TABLE IF NOT EXISTS `treatment_plan_sync_task` (
  `id` BIGINT NOT NULL COMMENT '主键ID（服务生成）',
  `dedupe_key` VARCHAR(160) NOT NULL COMMENT '去重键：业务类型:业务单号',
  `registration_id` BIGINT NOT NULL COMMENT '门诊挂号单ID',
  `sync_line` VARCHAR(1000) NOT NULL COMMENT '同步进处理计划的处置行',
  `actor_id` BIGINT NOT NULL COMMENT '开立医生账号ID',
  `status` VARCHAR(16) NOT NULL DEFAULT 'PENDING' COMMENT 'PENDING待同步/DONE已同步/FAILED多次失败待人工',
  `attempts` INT NOT NULL DEFAULT 0 COMMENT '已尝试次数',
  `last_error` VARCHAR(500) COMMENT '最近失败原因',
  `next_retry_at` DATETIME(3) NOT NULL COMMENT '下次重试时间（UTC）',
  `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '创建时间（UTC）',
  `updated_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '更新时间（UTC）',
  `version` INT NOT NULL DEFAULT 0 COMMENT '乐观锁版本',
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_treatment_sync_dedupe` (`dedupe_key`),
  KEY `idx_treatment_sync_retry` (`status`, `next_retry_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='检查/处方处置同步处理计划补偿任务：开立事务内落单，失败可重试不重复开单。';

-- 5) AI 生成队列重启恢复：持久化重排所需入参（病历日期/目标病历/附加来源），
--    QUEUED/RUNNING 超时任务由补偿扫描按本行重建 Job 重新派发或标记失败。
ALTER TABLE `emr_ai_generation` ADD COLUMN `record_date` DATE NULL COMMENT '生成病历日期，重启恢复重排用';
ALTER TABLE `emr_ai_generation` ADD COLUMN `existing_record_id` BIGINT NULL COMMENT '目标既有病历ID，重启恢复重排用';
ALTER TABLE `emr_ai_generation` ADD COLUMN `additional_source_ids` VARCHAR(2000) NULL COMMENT '附加来源ID JSON数组，重启恢复重排用';
