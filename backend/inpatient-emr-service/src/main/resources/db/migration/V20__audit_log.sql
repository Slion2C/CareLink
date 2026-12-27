-- 架构 P2（V20）：AuditPort 落库。写法兼容 H2（MySQL 模式）与 MySQL 8，参考 V19。
-- 住院域本地审计表：只记操作者/动作/业务对象/追踪号/发生时间，
-- 不携带病历原文、患者姓名或令牌明文（与 AuditPort 契约一致）。
-- 审计写入失败不阻断主流程（DbAuditPort 捕获后打日志），故本表不设业务外键、
-- 不参与业务事务一致性校验；biz_id 为业务对象编号字符串（住院/医嘱/病历等）。
CREATE TABLE IF NOT EXISTS `audit_log` (
  `id` BIGINT NOT NULL COMMENT '主键ID（服务生成）',
  `actor_id` VARCHAR(64) NOT NULL COMMENT '操作者账号ID，系统动作为SYSTEM',
  `action` VARCHAR(64) NOT NULL COMMENT '动作编码，如ADMISSION_ACCEPT/DISCHARGE_COMPLETE',
  `biz_type` VARCHAR(32) NOT NULL COMMENT '业务类型，如ENCOUNTER/ORDER/EMR_RECORD',
  `biz_id` VARCHAR(64) NOT NULL COMMENT '业务对象编号',
  `trace_id` VARCHAR(64) NOT NULL COMMENT '请求追踪号',
  `occurred_at` DATETIME(3) NOT NULL COMMENT '发生时间（UTC）',
  `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '落库时间（UTC）',
  PRIMARY KEY (`id`),
  KEY `idx_audit_biz` (`biz_type`, `biz_id`, `occurred_at`),
  KEY `idx_audit_actor` (`actor_id`, `occurred_at`),
  KEY `idx_audit_trace` (`trace_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='住院域本地审计：关键写操作留痕，不含病历原文。';
