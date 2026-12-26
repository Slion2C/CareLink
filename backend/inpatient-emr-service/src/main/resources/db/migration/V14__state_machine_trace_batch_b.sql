-- 文档偏差批次 B（状态机/留痕）：护理改派历史、医生分配主任确认/拒接留痕、出院取消后重开留痕。
-- 主键 ASSIGN_ID 服务生成（禁用 AUTO_INCREMENT），时间 UTC 由 UtcAuditMetaObjectHandler 填充，
-- 写法兼容 H2（MySQL 模式）与 MySQL 8，参考 V11 care_level_assessment。
-- 出院取消后可重新发起：uk_discharge_encounter 唯一键保留，服务层复用已取消行重置，
-- 上一次取消原因/时间/操作者与重开次数落下列留痕列，不丢审计。

-- D-12 护理改派历史：每次分派/改派落一行（原/新执行人、原/新班次、原因、操作者、时间）。
CREATE TABLE IF NOT EXISTS `nursing_task_reassign_history` (
  `id` BIGINT NOT NULL COMMENT '主键ID（服务生成）',
  `task_id` BIGINT NOT NULL COMMENT '护理执行任务ID（execution_task）',
  `encounter_id` BIGINT COMMENT '住院记录ID快照',
  `from_nurse_id` BIGINT COMMENT '原执行护士ID（首次分派为空）',
  `to_nurse_id` BIGINT NOT NULL COMMENT '新执行护士ID',
  `from_shift_code` VARCHAR(16) COMMENT '原班次：DAY/EVENING/NIGHT',
  `to_shift_code` VARCHAR(16) COMMENT '新班次：DAY/EVENING/NIGHT',
  `reason` VARCHAR(500) COMMENT '分派/改派原因（改派必填，首次分派可空）',
  `operator_id` BIGINT NOT NULL COMMENT '操作者登录账号ID（护士长）',
  `created_by` BIGINT COMMENT '创建人ID',
  `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '创建时间（UTC）',
  `updated_by` BIGINT COMMENT '更新人ID',
  `updated_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '更新时间',
  `version` INT NOT NULL DEFAULT 0 COMMENT '乐观锁版本',
  PRIMARY KEY (`id`),
  KEY `idx_nursing_reassign_task` (`task_id`, `created_at`),
  KEY `idx_nursing_reassign_encounter` (`encounter_id`, `created_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='护理任务分派/改派历史：原/新执行人、班次、原因、操作者与时间全量留痕。';

-- D-13 医生分配 PENDING 主任确认后生效；被分配医生拒接 + 原因留痕，重新分配另起一行。
ALTER TABLE `doctor_assignment` ADD COLUMN `confirmed_by` BIGINT NULL COMMENT '主任确认人登录账号ID（PENDING→ACTIVE）';
ALTER TABLE `doctor_assignment` ADD COLUMN `confirmed_at` DATETIME(3) NULL COMMENT '主任确认时间（UTC）';
ALTER TABLE `doctor_assignment` ADD COLUMN `rejected_by` BIGINT NULL COMMENT '拒接医生登录账号ID';
ALTER TABLE `doctor_assignment` ADD COLUMN `rejected_at` DATETIME(3) NULL COMMENT '拒接时间（UTC）';
ALTER TABLE `doctor_assignment` ADD COLUMN `reject_reason` VARCHAR(500) NULL COMMENT '拒接原因';

-- D-09 出院取消后重新发起：复用取消行重置时保留上一次取消留痕与重开计数。
ALTER TABLE `inpatient_discharge` ADD COLUMN `last_cancel_reason` VARCHAR(500) NULL COMMENT '上一次取消出院原因（重开后保留）';
ALTER TABLE `inpatient_discharge` ADD COLUMN `last_cancelled_at` DATETIME(3) NULL COMMENT '上一次取消出院时间（UTC）';
ALTER TABLE `inpatient_discharge` ADD COLUMN `last_cancelled_by` BIGINT NULL COMMENT '上一次取消出院操作者登录账号ID';
ALTER TABLE `inpatient_discharge` ADD COLUMN `reopen_count` INT NOT NULL DEFAULT 0 COMMENT '取消后重新发起次数';

-- D-08 发起出院原因落库（死亡/转院/自动离院必填，完成时按类型复检）。
ALTER TABLE `inpatient_discharge` ADD COLUMN `initiate_reason` VARCHAR(500) NULL COMMENT '发起出院原因/说明';
