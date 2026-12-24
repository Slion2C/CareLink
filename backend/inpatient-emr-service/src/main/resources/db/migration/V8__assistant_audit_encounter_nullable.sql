-- 助手审计不一定关联住院记录（如导航/知识库检索），encounter_id 改为可空
ALTER TABLE `ai_tool_call` MODIFY COLUMN `encounter_id` BIGINT NULL COMMENT '住院记录ID，助手通用调用可为空';
