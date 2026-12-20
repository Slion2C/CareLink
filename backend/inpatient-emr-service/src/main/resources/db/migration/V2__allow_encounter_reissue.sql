-- 重发住院号会为同一申请再插入一条住院记录，原记录改为 CANCELLED。
-- 同一申请同时最多一条非 CANCELLED 记录，由接收/重发写事务里的乐观锁和计数保证，不再依赖唯一索引。
ALTER TABLE `inpatient_encounter` DROP INDEX `uk_encounter_application`;
CREATE INDEX `idx_encounter_application` ON `inpatient_encounter` (`application_id`);
