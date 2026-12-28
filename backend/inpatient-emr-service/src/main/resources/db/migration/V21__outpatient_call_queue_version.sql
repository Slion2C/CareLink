-- 门诊叫号队列乐观锁：joint 多实例并发写走 version CAS 条件更新，防全字段覆盖丢更新
ALTER TABLE outpatient_call_queue ADD COLUMN version BIGINT NOT NULL DEFAULT 0;
