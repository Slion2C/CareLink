-- Phase 4（issue #23）护理级别分期评估：按病情阶段（EARLY/PROGRESSIVE/LATE）记录护理级别评估，
-- 护理费按日取当日生效评估的级别日费分段计费；表数 51 -> 52。
-- 主键 ASSIGN_ID 服务生成（禁用 AUTO_INCREMENT），时间 UTC 由 UtcAuditMetaObjectHandler 填充，
-- 写法兼容 H2（MySQL 模式）与 MySQL 8，参考 V1 care_level / V9 outpatient_call_queue。
CREATE TABLE IF NOT EXISTS `care_level_assessment` (
  `id` BIGINT NOT NULL COMMENT '主键ID（服务生成）',
  `encounter_id` BIGINT NOT NULL COMMENT '住院记录ID',
  `care_level_id` BIGINT NOT NULL COMMENT '评估护理级别ID（care_level）',
  `stage` VARCHAR(16) NOT NULL COMMENT '病情分期：EARLY/PROGRESSIVE/LATE',
  `basis` VARCHAR(500) NOT NULL COMMENT '评估依据（中文说明）',
  `effective_date` DATE NOT NULL COMMENT '生效日期（院内业务日期 Asia/Shanghai），护理费按日分段以此为准',
  `assessor_id` BIGINT NOT NULL COMMENT '评估人登录账号ID',
  `assessed_at` DATETIME(3) NOT NULL COMMENT '评估时间（UTC）',
  `created_by` BIGINT COMMENT '创建人ID',
  `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '创建时间',
  `updated_by` BIGINT COMMENT '更新人ID',
  `updated_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '更新时间',
  `version` INT NOT NULL DEFAULT 0 COMMENT '乐观锁版本',
  PRIMARY KEY (`id`),
  KEY `idx_care_level_assessment_encounter_date` (`encounter_id`, `effective_date`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='护理级别分期评估：一次住院可多次评估，最新评估同步 encounter.care_level_id，历史用于护理费按日分段。';

-- Phase 4 按病情服务推荐确认后生成的护理任务不源于医嘱执行计划（order_execution_plan 必须绑定医嘱），
-- execution_task.plan_id 改为可空：医嘱来源任务仍填 plan_id 并受 uk_task_plan 唯一约束，
-- 推荐来源任务 plan_id 为空（MySQL/H2 唯一索引允许多行 NULL），任务说明中记录推荐来源。
-- 现有 NursingCommandService.linkPlan/lockParentOrder 已对 plan_id 为空做跳过处理。
ALTER TABLE `execution_task` MODIFY COLUMN `plan_id` BIGINT NULL COMMENT '执行计划ID（医嘱来源必填；护理服务推荐确认生成的任务为空）';
