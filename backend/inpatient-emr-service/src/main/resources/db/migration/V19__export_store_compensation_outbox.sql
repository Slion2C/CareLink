-- 数据/补偿 P1（V19）：写法兼容 H2（MySQL 模式）与 MySQL 8，参考 V17。
-- 1) 病历导出文件落库：原 EmrExportStore 单机内存，重启/多实例下载 404；
--    改为 DB 存储（15 分钟过期，读取时惰性清理过期行），任意实例可下载。
CREATE TABLE IF NOT EXISTS `emr_export_file` (
  `export_id` VARCHAR(64) NOT NULL COMMENT '导出ID（服务生成）',
  `encounter_id` BIGINT NOT NULL COMMENT '住院记录ID，门诊为0',
  `record_id` BIGINT NOT NULL COMMENT '病历ID',
  `format` VARCHAR(16) NOT NULL COMMENT '导出格式 PDF/JSON',
  `file_name` VARCHAR(255) NOT NULL COMMENT '下载文件名',
  `content_type` VARCHAR(128) NOT NULL COMMENT 'MIME类型',
  `content` MEDIUMBLOB NOT NULL COMMENT '导出文件内容（过期清理）',
  `expires_at` DATETIME(3) NOT NULL COMMENT '过期时间（UTC）',
  `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '创建时间（UTC）',
  PRIMARY KEY (`export_id`),
  KEY `idx_emr_export_expires` (`expires_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='病历导出文件：落库共享，过期惰性清理，不再单机内存。';

-- 2) 通用补偿 outbox：归档上传/退款/通知等部分失败落单重试。
--    dedupe_key 防重复落单（同业务同键只重试一份）；status 状态机
--    PENDING待重试/RUNNING执行中（CAS抢占）/DONE完成/FAILED死信待人工；
--    失败指数退避 next_retry_at，超限转 FAILED 并打死信告警日志。
CREATE TABLE IF NOT EXISTS `compensation_task` (
  `id` BIGINT NOT NULL COMMENT '主键ID（服务生成）',
  `task_type` VARCHAR(32) NOT NULL COMMENT 'ARCHIVE_UPLOAD/REFUND_DISCHARGE/REFUND_EXAM/NOTIFICATION',
  `dedupe_key` VARCHAR(191) NOT NULL COMMENT '去重键：业务类型:业务单号',
  `payload_json` TEXT NOT NULL COMMENT '恢复所需入参JSON（不含病历原文/令牌明文）',
  `status` VARCHAR(16) NOT NULL DEFAULT 'PENDING' COMMENT 'PENDING/RUNNING/DONE/FAILED死信',
  `attempts` INT NOT NULL DEFAULT 0 COMMENT '已尝试次数',
  `last_error` VARCHAR(500) COMMENT '最近失败原因',
  `next_retry_at` DATETIME(3) NOT NULL COMMENT '下次重试时间（UTC，指数退避）',
  `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '创建时间（UTC）',
  `updated_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '更新时间（UTC）',
  `version` INT NOT NULL DEFAULT 0 COMMENT '乐观锁版本（CAS抢占）',
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_compensation_dedupe` (`dedupe_key`),
  KEY `idx_compensation_retry` (`status`, `next_retry_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='通用补偿任务outbox：归档/退款/通知部分失败落单，指数退避重试，超限死信告警。';

-- 3) 确认令牌哈希存库：ai_tool_call.confirmation_id 改存 SHA-256 十六进制哈希
--    （64 位，恰好 fits 既有 VARCHAR(64)，无需扩列）；校验时对入参令牌哈希后比对。
--    存量明文行过渡：校验双读（哈希优先、明文兜底），新签发只写哈希；
--    助手令牌 10 分钟、归档令牌 5 分钟过期，部署后一个 TTL 内明文行自然失效，
--    无需回填改写（回填会把已泄漏面扩大到迁移脚本日志）。本处仅补查询索引。
CREATE INDEX `idx_tool_confirmation` ON `ai_tool_call` (`confirmation_id`);

-- 4) 床位列表 DB 分页按 bed_no_sort_key 排序：回填存量空排序键（同 V17 口径）。
UPDATE `bed` SET `bed_no_sort_key` = REGEXP_REPLACE(REGEXP_REPLACE(REGEXP_REPLACE(REGEXP_REPLACE(REGEXP_REPLACE(REGEXP_REPLACE(REGEXP_REPLACE(REGEXP_REPLACE(REGEXP_REPLACE(REGEXP_REPLACE(REGEXP_REPLACE(REGEXP_REPLACE(REGEXP_REPLACE(REGEXP_REPLACE(REGEXP_REPLACE(`bed_no`, '(?<![0-9])([0-9]{15})(?![0-9])', '0$1'), '(?<![0-9])([0-9]{14})(?![0-9])', '00$1'), '(?<![0-9])([0-9]{13})(?![0-9])', '000$1'), '(?<![0-9])([0-9]{12})(?![0-9])', '0000$1'), '(?<![0-9])([0-9]{11})(?![0-9])', '00000$1'), '(?<![0-9])([0-9]{10})(?![0-9])', '000000$1'), '(?<![0-9])([0-9]{9})(?![0-9])', '0000000$1'), '(?<![0-9])([0-9]{8})(?![0-9])', '00000000$1'), '(?<![0-9])([0-9]{7})(?![0-9])', '000000000$1'), '(?<![0-9])([0-9]{6})(?![0-9])', '0000000000$1'), '(?<![0-9])([0-9]{5})(?![0-9])', '00000000000$1'), '(?<![0-9])([0-9]{4})(?![0-9])', '000000000000$1'), '(?<![0-9])([0-9]{3})(?![0-9])', '0000000000000$1'), '(?<![0-9])([0-9]{2})(?![0-9])', '00000000000000$1'), '(?<![0-9])([0-9]{1})(?![0-9])', '000000000000000$1') WHERE `bed_no` IS NOT NULL AND `bed_no_sort_key` IS NULL;
