-- 门诊确认到诊落库：叫号/到诊状态跨会话恢复（重登录经候诊队列带回 arrived_at）
ALTER TABLE outpatient_call_queue ADD COLUMN arrived_at DATETIME(3) NULL;
