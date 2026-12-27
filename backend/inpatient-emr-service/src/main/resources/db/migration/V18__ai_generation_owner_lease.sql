-- AI 生成队列所有权令牌（V18）：派发/恢复 claim 写入 owner_token + lease_expires_at，
-- 双实例同扫/同派只有一个 claim 成功；写回校验令牌，已被接管的旧执行放弃写回防双写。
-- 租约未过期的任务恢复扫描不接管；终态清空令牌与租约。写法兼容 H2（MySQL 模式）与 MySQL 8。
ALTER TABLE `emr_ai_generation` ADD COLUMN `owner_token` VARCHAR(64) NULL COMMENT '所有权令牌，claim时写入，写回校验防双写';
ALTER TABLE `emr_ai_generation` ADD COLUMN `lease_expires_at` DATETIME(3) NULL COMMENT '所有权租约到期（UTC），未过期恢复扫描不接管';
