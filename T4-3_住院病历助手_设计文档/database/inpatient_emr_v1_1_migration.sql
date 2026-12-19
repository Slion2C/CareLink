-- ============================================================
-- 住院病历助手（Inpatient EMR Assistant）数据库增量迁移脚本 v1.1
-- Schema: inpatient_emr   MySQL 8.0+ / InnoDB / utf8mb4
-- 日期: 2026-12-19  |  基于 v1.0 (31 张表) 增量演进
-- 目标:
--   1. 对齐前端原型真实医院闭环能力（危急值、CAD 平面图、责任分区、AI 医嘱预审、跨源冲突、RAG/Skill）
--   2. 固化已确认的 6 项业务规则（住院号重发、加床二次审批、医保与抢救欠费记账放行、RBAC 拆分、归档退回联动）
--   3. 注意：生产执行前请先备份 v1.0 库表；本脚本为增量幂等参考稿。
-- ============================================================
USE `inpatient_emr`;

SET NAMES utf8mb4;

-- ------------------------------------------------------------
-- 1. 新增表：危急值报告与限时处置闭环 (critical_value_alert)
-- ------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `critical_value_alert` (
  `id` BIGINT NOT NULL AUTO_INCREMENT COMMENT '主键ID',
  `alert_no` VARCHAR(40) NOT NULL COMMENT '危急值报告号',
  `encounter_id` BIGINT NOT NULL COMMENT '住院记录ID',
  `inpatient_no` VARCHAR(32) NOT NULL COMMENT '住院号快照',
  `bed_no` VARCHAR(16) COMMENT '床位号快照',
  `source_type` VARCHAR(16) NOT NULL DEFAULT 'LIS' COMMENT '来源：LIS/PACS',
  `item_name` VARCHAR(128) NOT NULL COMMENT '危急项名称',
  `value_text` VARCHAR(64) NOT NULL COMMENT '危急值结果文本',
  `ref_range` VARCHAR(64) COMMENT '参考范围',
  `reported_at` DATETIME(3) NOT NULL COMMENT '报告发出时间',
  `deadline_at` DATETIME(3) NOT NULL COMMENT '限时签收截止时间',
  `status` VARCHAR(16) NOT NULL DEFAULT 'UNACKED' COMMENT '状态：UNACKED/ACKED/CLOSED',
  `escalated` TINYINT(1) NOT NULL DEFAULT 0 COMMENT '是否已升级通知上级',
  `action_note` VARCHAR(1000) COMMENT '处置措施',
  `handled_by` BIGINT COMMENT '处置医生ID',
  `handled_at` DATETIME(3) COMMENT '处置时间',
  `linked_emr_record_id` BIGINT COMMENT '自动回写的病程记录ID',
  `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  `version` INT NOT NULL DEFAULT 0,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_cv_alert_no` (`alert_no`),
  KEY `idx_cv_encounter_status` (`encounter_id`, `status`),
  KEY `idx_cv_reported_at` (`reported_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='危急值报告与限时处置闭环';

-- ------------------------------------------------------------
-- 2. 新增表：病区楼层 CAD 平面图布局配置 (ward_floor_layout)
-- ------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `ward_floor_layout` (
  `id` BIGINT NOT NULL AUTO_INCREMENT COMMENT '主键ID',
  `ward_id` BIGINT NOT NULL COMMENT '病区ID',
  `floor_code` VARCHAR(16) NOT NULL COMMENT '楼层编码，如 3F/4F',
  `layout_version` INT NOT NULL DEFAULT 1 COMMENT '布局版本号',
  `layout_json` JSON NOT NULL COMMENT '房间坐标、编制人数(1-4)、床位坐标与固定比例配置',
  `is_active` TINYINT(1) NOT NULL DEFAULT 1 COMMENT '是否当前生效布局',
  `updated_by` BIGINT COMMENT '配置操作人ID',
  `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_ward_floor_ver` (`ward_id`, `floor_code`, `layout_version`),
  KEY `idx_ward_floor_active` (`ward_id`, `floor_code`, `is_active`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='病区 CAD 平面图与房间编制配置持久化';

-- ------------------------------------------------------------
-- 3. 新增表：责任护士分区及所辖病房 (nurse_zone / nurse_zone_room)
-- ------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `nurse_zone` (
  `id` BIGINT NOT NULL AUTO_INCREMENT COMMENT '主键ID',
  `ward_id` BIGINT NOT NULL COMMENT '病区ID',
  `zone_code` VARCHAR(16) NOT NULL COMMENT '分区编码：A/B/C',
  `zone_name` VARCHAR(32) NOT NULL COMMENT '分区名称：A区/B区/C区',
  `primary_nurse_id` BIGINT COMMENT '责任护士ID',
  `primary_nurse_name` VARCHAR(64) COMMENT '责任护士姓名快照',
  `allow_solo_high_risk` TINYINT(1) NOT NULL DEFAULT 0 COMMENT '是否具备高危药独立主核资质',
  `status` VARCHAR(16) NOT NULL DEFAULT 'ACTIVE' COMMENT '状态：ACTIVE/INACTIVE',
  `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_ward_zone` (`ward_id`, `zone_code`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='责任护士分区配置';

CREATE TABLE IF NOT EXISTS `nurse_zone_room` (
  `id` BIGINT NOT NULL AUTO_INCREMENT,
  `zone_id` BIGINT NOT NULL COMMENT '分区ID',
  `room_id` BIGINT NOT NULL COMMENT '病房ID',
  `room_no` VARCHAR(16) NOT NULL COMMENT '病房号快照',
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_zone_room` (`zone_id`, `room_id`),
  KEY `idx_nzr_room` (`room_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='责任分区所辖病房关联';

-- ------------------------------------------------------------
-- 4. 新增表：病历跨源事实冲突记录 (emr_conflict)
-- ------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `emr_conflict` (
  `id` BIGINT NOT NULL AUTO_INCREMENT,
  `record_id` BIGINT NOT NULL COMMENT '病历主记录ID',
  `version_id` BIGINT NOT NULL COMMENT '病历版本ID',
  `section_code` VARCHAR(64) NOT NULL COMMENT '冲突所在章节编码',
  `wrong_text` VARCHAR(500) NOT NULL COMMENT '正文冲突表述',
  `source_label` VARCHAR(128) NOT NULL COMMENT '冲突源标签（如护理生命体征单/LIS）',
  `actual_fact` VARCHAR(500) NOT NULL COMMENT '结构化实测事实',
  `suggested_fix` VARCHAR(500) NOT NULL COMMENT '建议替换文本',
  `resolved` TINYINT(1) NOT NULL DEFAULT 0 COMMENT '是否已解决',
  `resolved_by` BIGINT COMMENT '解决人ID',
  `resolved_at` DATETIME(3) COMMENT '解决时间',
  `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  KEY `idx_conflict_version` (`version_id`, `resolved`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='病历跨源事实冲突拦截记录';

-- ------------------------------------------------------------
-- 5. 新增表：RAG 知识库文档索引与 ClinicalSkill (rag_knowledge_doc / rag_skill)
--    说明：药学部/质控科上传，系统管理员维护，定期更新；
--          历史已签名病历的 emr_evidence 锁定引用版本，不随知识库更新漂移。
-- ------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `rag_knowledge_doc` (
  `id` BIGINT NOT NULL AUTO_INCREMENT,
  `doc_code` VARCHAR(64) NOT NULL COMMENT '知识文档编码',
  `doc_title` VARCHAR(255) NOT NULL COMMENT '文档标题',
  `source_type` VARCHAR(24) NOT NULL COMMENT '类型：GUIDELINE/DRUG_KB/EMR_HISTORY/QC_RULE',
  `version` VARCHAR(32) NOT NULL COMMENT '版本号',
  `abstract_text` VARCHAR(1000) NOT NULL COMMENT '轻量摘要（Stage 1 粗筛用）',
  `department_scope` VARCHAR(128) COMMENT '适用科室',
  `icd_codes_json` JSON COMMENT '关联 ICD-10 编码列表',
  `risk_tags_json` JSON COMMENT '风险标签列表',
  `authority_score` DECIMAL(4,3) NOT NULL DEFAULT 0.900 COMMENT '权威度权重 0-1',
  `owner_dept` VARCHAR(64) NOT NULL COMMENT '上传维护归属：药学部/质控科',
  `storage_uri` VARCHAR(500) COMMENT '对象存储原文件URI',
  `chroma_collection` VARCHAR(64) COMMENT 'Chroma 集合名',
  `chunk_count` INT NOT NULL DEFAULT 0 COMMENT '切片数量',
  `status` VARCHAR(16) NOT NULL DEFAULT 'ACTIVE' COMMENT '状态：DRAFT/ACTIVE/DEPRECATED',
  `uploaded_by` BIGINT COMMENT '上传人ID',
  `maintained_by` BIGINT COMMENT '管理员ID',
  `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_rag_doc_ver` (`doc_code`, `version`),
  KEY `idx_rag_doc_type_status` (`source_type`, `status`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='RAG 知识库文档与 Abstract 索引';

CREATE TABLE IF NOT EXISTS `rag_skill` (
  `id` BIGINT NOT NULL AUTO_INCREMENT,
  `skill_code` VARCHAR(64) NOT NULL COMMENT 'Skill 编码',
  `skill_name` VARCHAR(128) NOT NULL COMMENT 'Skill 名称',
  `abstract_text` VARCHAR(1000) NOT NULL COMMENT '轻量触发描述（先读判断是否相关）',
  `trigger_keywords_json` JSON NOT NULL COMMENT '精确触发关键词',
  `rag_scope_json` JSON NOT NULL COMMENT '检索知识范围数组',
  `top_k` TINYINT NOT NULL DEFAULT 5 COMMENT '默认召回条数',
  `min_score` DECIMAL(4,3) COMMENT '可选阈值（知识规范建议设阈值；病历/病史Top-K召回可为空）',
  `status` VARCHAR(16) NOT NULL DEFAULT 'ACTIVE' COMMENT '状态：ACTIVE/DISABLED',
  `maintained_by` BIGINT COMMENT '维护管理员ID',
  `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_rag_skill_code` (`skill_code`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='临床 RAG Skill 路由策略';

-- ------------------------------------------------------------
-- 6. 现有表增量字段扩展（ALTER TABLE）
-- ------------------------------------------------------------

-- 6.1 住院申请单：急诊绿通、待补资料、病情危重度、医保类型
ALTER TABLE `inpatient_application`
  ADD COLUMN `green_channel` TINYINT(1) NOT NULL DEFAULT 0 COMMENT '急诊绿色通道（先抢救后补资料）' AFTER `priority`,
  ADD COLUMN `missing_info_flag` TINYINT(1) NOT NULL DEFAULT 0 COMMENT '关键资料待补标识' AFTER `green_channel`,
  ADD COLUMN `severity` VARCHAR(16) NOT NULL DEFAULT 'STABLE' COMMENT '病情等级：STABLE/SERIOUS/CRITICAL' AFTER `missing_info_flag`,
  ADD COLUMN `insurance_type` VARCHAR(24) NOT NULL DEFAULT 'SELF_PAY' COMMENT '医保类型：EMPLOYEE_MI/RESIDENT_MI/SELF_PAY/COMMERCIAL/CROSS_PROVINCE' AFTER `severity`,
  ADD COLUMN `insurance_overridden` TINYINT(1) NOT NULL DEFAULT 0 COMMENT '是否人工修改过公共域读取的医保类型' AFTER `insurance_type`;

-- 6.2 住院记录：住院号作废重发关联、医保类型与欠费状态
ALTER TABLE `inpatient_encounter`
  ADD COLUMN `replaced_by_encounter_id` BIGINT NULL COMMENT '作废重发住院号后的新住院记录ID（仅无医嘱/费用前允许）' AFTER `close_reason`,
  ADD COLUMN `reissue_reason` VARCHAR(500) NULL COMMENT '住院号重新生成原因' AFTER `replaced_by_encounter_id`,
  ADD COLUMN `insurance_type` VARCHAR(24) NOT NULL DEFAULT 'SELF_PAY' COMMENT '医保类型：EMPLOYEE_MI/RESIDENT_MI/SELF_PAY/COMMERCIAL/CROSS_PROVINCE' AFTER `care_level_id`,
  ADD COLUMN `severity` VARCHAR(16) NOT NULL DEFAULT 'STABLE' COMMENT '病情等级：STABLE/SERIOUS/CRITICAL' AFTER `insurance_type`;

-- 6.3 床位与加床审批：隔离锁定与超上限二次审批
ALTER TABLE `bed`
  ADD COLUMN `is_locked` TINYINT(1) NOT NULL DEFAULT 0 COMMENT '是否手动/隔离锁定' AFTER `is_added_bed`,
  ADD COLUMN `lock_reason` VARCHAR(255) NULL COMMENT '锁定原因' AFTER `is_locked`,
  ADD COLUMN `archived_at` DATETIME(3) NULL COMMENT '临时加床归档时间' AFTER `cleaning_until`;

ALTER TABLE `bed_assignment`
  ADD COLUMN `approval_level` VARCHAR(24) NOT NULL DEFAULT 'HEAD_NURSE' COMMENT '审批层级：HEAD_NURSE/SECONDARY_REVIEW（超上限二次审批）' AFTER `recommendation_id`,
  ADD COLUMN `secondary_approved_by` BIGINT NULL COMMENT '超上限二次审批人ID（科主任/医务处）' AFTER `assigned_by`,
  ADD COLUMN `secondary_approved_at` DATETIME(3) NULL COMMENT '二次审批时间' AFTER `secondary_approved_by`;

-- 6.4 AI 推荐记录：支持医嘱预审 ORDER_PRE_REVIEW 并关联医嘱
ALTER TABLE `ai_recommendation`
  ADD COLUMN `order_id` BIGINT NULL COMMENT '关联医嘱ID（recommendation_type=ORDER_PRE_REVIEW）' AFTER `application_id`,
  ADD COLUMN `confidence` DECIMAL(4,3) NULL COMMENT '综合置信度 0-1' AFTER `recommended_json`;

-- 6.5 住院医嘱与明细：高危药、皮试锁、口头医嘱、护士校对/驳回、抢救欠费放行
ALTER TABLE `inpatient_order`
  ADD COLUMN `verified_by` BIGINT NULL COMMENT '校对护士ID' AFTER `submitted_at`,
  ADD COLUMN `verified_at` DATETIME(3) NULL COMMENT '校对通过时间' AFTER `verified_by`,
  ADD COLUMN `rejected_by` BIGINT NULL COMMENT '驳回护士ID' AFTER `verified_at`,
  ADD COLUMN `rejected_at` DATETIME(3) NULL COMMENT '驳回时间' AFTER `rejected_by`,
  ADD COLUMN `reject_reason` VARCHAR(500) NULL COMMENT '护士驳回原因' AFTER `rejected_at`,
  ADD COLUMN `debt_bypass_flag` TINYINT(1) NOT NULL DEFAULT 0 COMMENT '急抢救医嘱不受欠费阻断直接放行标识（仍正常记账）' AFTER `source`,
  ADD COLUMN `is_verbal` TINYINT(1) NOT NULL DEFAULT 0 COMMENT '是否口头抢救医嘱（须6h内补录）' AFTER `debt_bypass_flag`;

ALTER TABLE `order_item`
  ADD COLUMN `high_risk` TINYINT(1) NOT NULL DEFAULT 0 COMMENT '是否高警示药品（需双人核对）' AFTER `duration_days`,
  ADD COLUMN `skin_test_required` TINYINT(1) NOT NULL DEFAULT 0 COMMENT '是否需皮试' AFTER `high_risk`,
  ADD COLUMN `skin_test_result` VARCHAR(16) NULL COMMENT '皮试结果：NEGATIVE/POSITIVE/PENDING' AFTER `skin_test_required`;

-- 6.6 护理任务：高危双人核对与工作量点数快照
ALTER TABLE `execution_task`
  ADD COLUMN `high_risk` TINYINT(1) NOT NULL DEFAULT 0 COMMENT '高危药品/操作需双核' AFTER `task_type`,
  ADD COLUMN `double_check_by` BIGINT NULL COMMENT '双人核对护士ID' AFTER `assigned_nurse_id`,
  ADD COLUMN `double_check_at` DATETIME(3) NULL COMMENT '双核确认时间' AFTER `double_check_by`,
  ADD COLUMN `points` DECIMAL(6,2) NOT NULL DEFAULT 1.00 COMMENT '单任务工作量点数快照' AFTER `status`;

-- 6.7 费用项：医保/自费分类与停嘱待退费状态说明
ALTER TABLE `inpatient_charge_item`
  ADD COLUMN `self_pay_flag` TINYINT(1) NOT NULL DEFAULT 0 COMMENT '是否全自费/需自费告知项目' AFTER `amount`,
  ADD COLUMN `reimbursable_flag` TINYINT(1) NOT NULL DEFAULT 1 COMMENT '是否纳入医保报销范围' AFTER `self_pay_flag`;

-- 6.8 病历主表 / 版本表 / 证据表：三级审签、时效质控、差异留痕与知识库版本锁定
ALTER TABLE `emr_record`
  ADD COLUMN `review_stage` VARCHAR(24) NOT NULL DEFAULT 'RESIDENT_DRAFT' COMMENT '审签阶段：RESIDENT_DRAFT/ATTENDING_REVIEW/SIGNED/ARCHIVED/RETURNED_QC' AFTER `status`,
  ADD COLUMN `due_rule` VARCHAR(64) NULL COMMENT '书写时效规则说明' AFTER `review_stage`,
  ADD COLUMN `due_at` DATETIME(3) NULL COMMENT '法定/内控截止时间' AFTER `due_rule`,
  ADD COLUMN `qc_status` VARCHAR(16) NOT NULL DEFAULT 'ON_TIME' COMMENT '时效质控状态：ON_TIME/WARNING/OVERDUE' AFTER `due_at`,
  ADD COLUMN `qc_return_reason` VARCHAR(500) NULL COMMENT '质控退回整改原因' AFTER `qc_status`;

ALTER TABLE `emr_record_version`
  ADD COLUMN `version_status` VARCHAR(16) NOT NULL DEFAULT 'DRAFT' COMMENT '版本状态：DRAFT/SIGNED/ARCHIVED/SUPERSEDED' AFTER `source`,
  ADD COLUMN `diff_segments_json` JSON NULL COMMENT '红删蓝插 Track Changes 差异快照' AFTER `change_reason`;

ALTER TABLE `emr_evidence`
  ADD COLUMN `rag_doc_version` VARCHAR(32) NULL COMMENT '引用的知识库文档版本号（历史病历锁定当时版本，不随知识库更新漂移）' AFTER `source_version`,
  ADD COLUMN `support_status` VARCHAR(24) NOT NULL DEFAULT 'DIRECTLY_SUPPORTED' COMMENT 'DIRECTLY_SUPPORTED/RULE_SUPPORTED/MISSING/CONFLICTED' AFTER `locator`,
  ADD COLUMN `review_status` VARCHAR(16) NOT NULL DEFAULT 'PENDING' COMMENT 'REVIEWED/PENDING/REVOKED' AFTER `support_status`;

-- 6.9 归档表：质控退回后标记旧归档 SUPERSEDED 并记录替代关系
ALTER TABLE `emr_archive`
  ADD COLUMN `superseded_by_archive_id` BIGINT NULL COMMENT '新有效归档ID' AFTER `status`,
  ADD COLUMN `qc_revision_notice` TINYINT(1) NOT NULL DEFAULT 0 COMMENT '存在修订中版本提醒（供 /open/inpatient/v1 透出）' AFTER `superseded_by_archive_id`;

-- 6.10 出院流程：多类型出院、欠费预警、DRG 提示、未回结果随访责任人
ALTER TABLE `inpatient_discharge`
  ADD COLUMN `discharge_type` VARCHAR(24) NOT NULL DEFAULT 'IMPROVED' COMMENT 'IMPROVED/WITH_MEDS/PENDING_LAB/AGAINST_ADVICE/TRANSFER/DEATH' AFTER `status`,
  ADD COLUMN `debt_warning` TINYINT(1) NOT NULL DEFAULT 0 COMMENT '欠费预警标识' AFTER `settlement_status`,
  ADD COLUMN `drg_hint` VARCHAR(500) NULL COMMENT 'DRG/DIP 辅助提示（不替代编码员终审）' AFTER `debt_warning`,
  ADD COLUMN `follow_up_owner` VARCHAR(64) NULL COMMENT '未回结果出院随访责任人' AFTER `drg_hint`,
  ADD COLUMN `follow_up_phone` VARCHAR(32) NULL COMMENT '随访联系电话' AFTER `follow_up_owner`,
  ADD COLUMN `consent_doc_ref` VARCHAR(128) NULL COMMENT '自动出院/自费告知书签字引用' AFTER `follow_up_phone`;
