-- 文档偏差批次 C（D9 幂等持久化）：写操作幂等快照落库，重启/多实例可重放。
-- 键空间 (actor, operation, idempotency_key) 唯一；result_json 为结果 JSON 快照，
-- result_type 为结果类名（重放时反序列化）；expires_at = created_at + 24h，过期清理。
-- 主键 ASSIGN_ID 服务生成，写法兼容 H2（MySQL 模式）与 MySQL 8，参考 V14。
CREATE TABLE IF NOT EXISTS `idempotency_record` (
  `id` BIGINT NOT NULL COMMENT '主键ID（服务生成）',
  `actor` VARCHAR(128) NOT NULL COMMENT '调用者标识（登录账号ID）',
  `operation` VARCHAR(160) NOT NULL COMMENT '操作编码（如 D-01:住院记录ID）',
  `idempotency_key` VARCHAR(64) NOT NULL COMMENT 'Idempotency-Key（1~64）',
  `request_hash` VARCHAR(64) NOT NULL COMMENT '请求体 SHA-256',
  `result_type` VARCHAR(255) COMMENT '结果类名（重放反序列化用）',
  `result_json` TEXT COMMENT '结果 JSON 快照',
  `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '创建时间（UTC）',
  `expires_at` DATETIME(3) NOT NULL COMMENT '过期时间（创建时间+24h，UTC）',
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_idempotency_actor_op_key` (`actor`, `operation`, `idempotency_key`),
  KEY `idx_idempotency_expires` (`expires_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='写操作幂等快照：24 小时内同键同体重放原结果，同键异体冲突。';
