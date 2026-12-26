-- D-01/D-03 安全门禁审计列：欠费绕过/急诊抢救/口头医嘱例外理由落库审计；
-- 皮试结果录入人/时间留痕。debt_bypass_flag/is_verbal 改服务端判定后仍用原列。
ALTER TABLE inpatient_order ADD COLUMN bypass_reason VARCHAR(500) NULL;
ALTER TABLE order_item ADD COLUMN skin_test_recorded_by BIGINT NULL;
ALTER TABLE order_item ADD COLUMN skin_test_recorded_at DATETIME(3) NULL;
