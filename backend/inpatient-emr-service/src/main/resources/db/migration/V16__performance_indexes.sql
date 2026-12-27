-- 性能批次：补高频查询缺失索引（写法兼容 H2 MySQL 模式与 MySQL 8，参考 V2/V3）。
-- 1) 住院医师责任范围：myPatients/医生推荐负荷按 resident_doctor_id 过滤，
--    既有只有 attending_doctor_id 索引（idx_enc_attending）。
CREATE INDEX `idx_enc_resident_status` ON `inpatient_encounter` (`resident_doctor_id`, `status`);
-- 2) 收治科室范围：myPatients 本科室在院、住院列表科室过滤按 admitting_department_id 过滤。
CREATE INDEX `idx_enc_admitting_dept_status` ON `inpatient_encounter` (`admitting_department_id`, `status`);
-- 3) 护理任务按住院记录查询：出院门禁/费用退费同步/交接按 encounter_id 过滤，
--    既有只有病区班次与护士索引。
CREATE INDEX `idx_task_encounter_status` ON `execution_task` (`encounter_id`, `status`);
-- 4) 危急值超时升级扫描：status=UNACKED AND escalated=0 AND deadline_at<now，
--    既有只有 encounter/status 与 reported_at 索引。
CREATE INDEX `idx_cv_escalation_scan` ON `critical_value_alert` (`status`, `escalated`, `deadline_at`);
