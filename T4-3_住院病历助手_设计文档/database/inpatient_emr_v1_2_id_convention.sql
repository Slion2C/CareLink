-- ============================================================
-- inpatient_emr v1.2：主键改为服务生成（移除 AUTO_INCREMENT）
-- 前置条件：先完成 v1.0→v1.1 迁移，或使用 v1.2 全量脚本。
-- 执行前请停止写入并备份；应用侧必须改为雪花 ID/MyBatis-Plus ASSIGN_ID。
-- 时间约定同时改为 UTC（通过连接串/数据库会话设置，不修改列类型）。
-- ============================================================
SET NAMES utf8mb4;

ALTER TABLE `ward` MODIFY COLUMN `id` BIGINT NOT NULL COMMENT '主键ID（服务生成）';
ALTER TABLE `room_type` MODIFY COLUMN `id` BIGINT NOT NULL COMMENT '主键ID（服务生成）';
ALTER TABLE `room` MODIFY COLUMN `id` BIGINT NOT NULL COMMENT '主键ID（服务生成）';
ALTER TABLE `bed` MODIFY COLUMN `id` BIGINT NOT NULL COMMENT '主键ID（服务生成）';
ALTER TABLE `care_level` MODIFY COLUMN `id` BIGINT NOT NULL COMMENT '主键ID（服务生成）';
ALTER TABLE `inpatient_application` MODIFY COLUMN `id` BIGINT NOT NULL COMMENT '主键ID（服务生成）';
ALTER TABLE `inpatient_encounter` MODIFY COLUMN `id` BIGINT NOT NULL COMMENT '主键ID（服务生成）';
ALTER TABLE `bed_assignment` MODIFY COLUMN `id` BIGINT NOT NULL COMMENT '主键ID（服务生成）';
ALTER TABLE `doctor_assignment` MODIFY COLUMN `id` BIGINT NOT NULL COMMENT '主键ID（服务生成）';
ALTER TABLE `ai_recommendation` MODIFY COLUMN `id` BIGINT NOT NULL COMMENT '主键ID（服务生成）';
ALTER TABLE `inpatient_order` MODIFY COLUMN `id` BIGINT NOT NULL COMMENT '主键ID（服务生成）';
ALTER TABLE `order_item` MODIFY COLUMN `id` BIGINT NOT NULL COMMENT '主键ID（服务生成）';
ALTER TABLE `order_execution_plan` MODIFY COLUMN `id` BIGINT NOT NULL COMMENT '主键ID（服务生成）';
ALTER TABLE `execution_task` MODIFY COLUMN `id` BIGINT NOT NULL COMMENT '主键ID（服务生成）';
ALTER TABLE `nurse_workload_daily` MODIFY COLUMN `id` BIGINT NOT NULL COMMENT '主键ID（服务生成）';
ALTER TABLE `inpatient_charge_item` MODIFY COLUMN `id` BIGINT NOT NULL COMMENT '主键ID（服务生成）';
ALTER TABLE `clinical_pathway` MODIFY COLUMN `id` BIGINT NOT NULL COMMENT '主键ID（服务生成）';
ALTER TABLE `pathway_item` MODIFY COLUMN `id` BIGINT NOT NULL COMMENT '主键ID（服务生成）';
ALTER TABLE `patient_pathway` MODIFY COLUMN `id` BIGINT NOT NULL COMMENT '主键ID（服务生成）';
ALTER TABLE `patient_pathway_item` MODIFY COLUMN `id` BIGINT NOT NULL COMMENT '主键ID（服务生成）';
ALTER TABLE `doctor_intent` MODIFY COLUMN `id` BIGINT NOT NULL COMMENT '主键ID（服务生成）';
ALTER TABLE `emr_template` MODIFY COLUMN `id` BIGINT NOT NULL COMMENT '主键ID（服务生成）';
ALTER TABLE `emr_record` MODIFY COLUMN `id` BIGINT NOT NULL COMMENT '主键ID（服务生成）';
ALTER TABLE `emr_record_version` MODIFY COLUMN `id` BIGINT NOT NULL COMMENT '主键ID（服务生成）';
ALTER TABLE `emr_evidence` MODIFY COLUMN `id` BIGINT NOT NULL COMMENT '主键ID（服务生成）';
ALTER TABLE `emr_ai_generation` MODIFY COLUMN `id` BIGINT NOT NULL COMMENT '主键ID（服务生成）';
ALTER TABLE `ai_context_snapshot` MODIFY COLUMN `id` BIGINT NOT NULL COMMENT '主键ID（服务生成）';
ALTER TABLE `ai_tool_call` MODIFY COLUMN `id` BIGINT NOT NULL COMMENT '主键ID（服务生成）';
ALTER TABLE `emr_signature` MODIFY COLUMN `id` BIGINT NOT NULL COMMENT '主键ID（服务生成）';
ALTER TABLE `emr_archive` MODIFY COLUMN `id` BIGINT NOT NULL COMMENT '主键ID（服务生成）';
ALTER TABLE `inpatient_discharge` MODIFY COLUMN `id` BIGINT NOT NULL COMMENT '主键ID（服务生成）';
ALTER TABLE `critical_value_alert` MODIFY COLUMN `id` BIGINT NOT NULL COMMENT '主键ID（服务生成）';
ALTER TABLE `ward_floor_layout` MODIFY COLUMN `id` BIGINT NOT NULL COMMENT '主键ID（服务生成）';
ALTER TABLE `nurse_zone` MODIFY COLUMN `id` BIGINT NOT NULL COMMENT '主键ID（服务生成）';
ALTER TABLE `nurse_zone_room` MODIFY COLUMN `id` BIGINT NOT NULL COMMENT '主键ID（服务生成）';
ALTER TABLE `emr_conflict` MODIFY COLUMN `id` BIGINT NOT NULL COMMENT '主键ID（服务生成）';
ALTER TABLE `rag_knowledge_doc` MODIFY COLUMN `id` BIGINT NOT NULL COMMENT '主键ID（服务生成）';
ALTER TABLE `rag_skill` MODIFY COLUMN `id` BIGINT NOT NULL COMMENT '主键ID（服务生成）';
