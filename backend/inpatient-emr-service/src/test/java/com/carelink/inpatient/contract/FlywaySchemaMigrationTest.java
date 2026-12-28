package com.carelink.inpatient.contract;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * AGY 数据库迁移契约测试（严禁 Grok 删改断言）：
 * 验证 Flyway V1~V17 在测试库完整创建全部 55 张沈组业务表（含 v1.3/v1.4 既有 39 张表、
 * v2.0 三组联合设计新增 9 张表 S1~S10，以及 V6~V17 增量新增 7 张表：assistant_session、
 * assistant_memory、outpatient_call_queue、care_level_assessment、nursing_task_reassign_history、
 * idempotency_record、treatment_plan_sync_task），并包含关键字段、可空规则与默认值约束。
 * V16 仅加索引、V17 另加列与唯一键，均不新增业务端点（端点口径不变，文档同步另行处理）。
 */
@SpringBootTest
@ActiveProfiles("test")
class FlywaySchemaMigrationTest {

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    @DisplayName("Flyway V1~V22 迁移后应存在全部 59 张沈组业务表（不含 flyway_schema_history）")
    void shouldCreateAll48InpatientTables() {
        List<String> tables = jdbcTemplate.queryForList(
                "SELECT LOWER(TABLE_NAME) FROM INFORMATION_SCHEMA.TABLES " +
                        "WHERE TABLE_SCHEMA = SCHEMA() AND LOWER(TABLE_NAME) <> 'flyway_schema_history'",
                String.class
        );
        assertThat(tables).hasSize(59); // v2.0 基线 48 + V7(2) + V9(1) + V11(1) + V14(1) + V15(1) + V17(1) + V19(2) + V20(1 audit_log) + V22(1 医生-日锁行) = 59
        assertThat(tables).contains(
                "ward", "room_type", "room", "bed", "care_level",
                "inpatient_application", "inpatient_encounter", "bed_assignment", "doctor_assignment", "ai_recommendation",
                "inpatient_order", "order_item", "order_execution_plan", "execution_task", "nurse_workload_daily",
                "inpatient_charge_item", "clinical_pathway", "pathway_item", "patient_pathway", "patient_pathway_item",
                "doctor_intent", "emr_template", "emr_record", "emr_record_version", "emr_evidence",
                "emr_ai_generation", "ai_context_snapshot", "ai_tool_call", "emr_signature", "emr_archive",
                "inpatient_discharge", "critical_value_alert", "ward_floor_layout", "nurse_zone", "nurse_zone_room",
                "emr_conflict", "rag_knowledge_doc", "rag_skill", "consultation_record",
                "exam_order", "exam_request", "exam_check_in", "pharmacy_check_in", "outpatient_call_queue",
                "prescription", "prescription_item", "allergy_profile", "patient_allergy", "allergy_event",
                "assistant_session", "assistant_memory", "care_level_assessment",
                "nursing_task_reassign_history", "idempotency_record", "treatment_plan_sync_task",
                "emr_export_file", "compensation_task", "audit_log"
        );
    }

    @Test
    @DisplayName("v2.0 三组联合设计 V5 新增 9 张表的关键字段与默认值必须生效")
    void shouldContainThreeGroupV5TablesAndConstraints() {
        Map<String, List<String>> expectedCols = Map.of(
                "exam_order", List.of("exam_order_no", "pay_order_no", "pay_status", "payer_user_id", "all_done", "advice_status", "cancel_state", "version"),
                "exam_request", List.of("exam_order_id", "medical_technology_id", "exam_type", "exam_state", "check_in_status", "executor_doctor_id", "result_file_id"),
                "exam_check_in", List.of("exam_request_id", "check_in_status", "operator_doctor_id"),
                "pharmacy_check_in", List.of("prescription_id", "prescription_no", "check_in_status"),
                "prescription", List.of("prescription_no", "previous_prescription_no", "pharmacy_status", "pay_order_no", "payer_user_id", "refund_no", "shortages", "pharmacist_id"),
                "prescription_item", List.of("prescription_id", "drug_id", "drug_name", "drug_usage", "drug_number", "drug_price", "amount"),
                "allergy_profile", List.of("patient_id", "allergy_status", "reviewed_by", "version"),
                "patient_allergy", List.of("patient_id", "allergy_type", "allergen_name", "severity", "source_type", "status", "recorded_by"),
                "allergy_event", List.of("patient_id", "allergy_id", "profile_version", "action", "actor_user_id", "snapshot")
        );
        for (Map.Entry<String, List<String>> entry : expectedCols.entrySet()) {
            List<String> actualCols = jdbcTemplate.queryForList(
                    "SELECT LOWER(COLUMN_NAME) FROM INFORMATION_SCHEMA.COLUMNS " +
                            "WHERE TABLE_SCHEMA = SCHEMA() AND LOWER(TABLE_NAME) = ?",
                    String.class, entry.getKey()
            );
            assertThat(actualCols).as("表 %s 字段完整性", entry.getKey()).containsAll(entry.getValue());
        }

        Map<String, Object> allergyStatusDefault = jdbcTemplate.queryForMap(
                "SELECT COLUMN_DEFAULT FROM INFORMATION_SCHEMA.COLUMNS " +
                        "WHERE TABLE_SCHEMA = SCHEMA() AND LOWER(TABLE_NAME) = 'allergy_profile' AND LOWER(COLUMN_NAME) = 'allergy_status'"
        );
        assertThat(allergyStatusDefault.get("COLUMN_DEFAULT").toString()).contains("UNKNOWN");
    }

    @Test
    @DisplayName("v1.3 联合设计关键字段、可空规则与默认值必须生效")
    void shouldContainV13JointDesignColumnsAndConstraints() {
        // 1. inpatient_application & inpatient_encounter: source_registration_id 存在，insurance_type 允许为空且不默认 SELF_PAY
        for (String table : List.of("inpatient_application", "inpatient_encounter")) {
            Map<String, Object> insCol = jdbcTemplate.queryForMap(
                    "SELECT IS_NULLABLE, COLUMN_DEFAULT FROM INFORMATION_SCHEMA.COLUMNS " +
                            "WHERE TABLE_SCHEMA = SCHEMA() AND LOWER(TABLE_NAME) = ? AND LOWER(COLUMN_NAME) = 'insurance_type'",
                    table
            );
            assertThat(insCol.get("IS_NULLABLE").toString()).isEqualToIgnoringCase("YES");
            assertThat(insCol.get("COLUMN_DEFAULT") == null ? "" : insCol.get("COLUMN_DEFAULT").toString())
                    .doesNotContain("SELF_PAY");

            Integer regColCount = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS " +
                            "WHERE TABLE_SCHEMA = SCHEMA() AND LOWER(TABLE_NAME) = ? AND LOWER(COLUMN_NAME) = 'source_registration_id'",
                    Integer.class, table
            );
            assertThat(regColCount).isEqualTo(1);
        }

        // 2. emr_archive: file_id 存在且 status 默认 PENDING_UPLOAD
        Map<String, Object> archiveStatus = jdbcTemplate.queryForMap(
                "SELECT COLUMN_DEFAULT FROM INFORMATION_SCHEMA.COLUMNS " +
                        "WHERE TABLE_SCHEMA = SCHEMA() AND LOWER(TABLE_NAME) = 'emr_archive' AND LOWER(COLUMN_NAME) = 'status'"
        );
        assertThat(archiveStatus.get("COLUMN_DEFAULT").toString()).contains("PENDING_UPLOAD");

        Integer archiveFileId = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS " +
                        "WHERE TABLE_SCHEMA = SCHEMA() AND LOWER(TABLE_NAME) = 'emr_archive' AND LOWER(COLUMN_NAME) = 'file_id'",
                Integer.class
        );
        assertThat(archiveFileId).isEqualTo(1);

        // 3. inpatient_discharge: pay_order_no & payer_user_id 存在
        Integer dischargePayCols = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS " +
                        "WHERE TABLE_SCHEMA = SCHEMA() AND LOWER(TABLE_NAME) = 'inpatient_discharge' " +
                        "AND LOWER(COLUMN_NAME) IN ('pay_order_no', 'payer_user_id')",
                Integer.class
        );
        assertThat(dischargePayCols).isEqualTo(2);

        // 4. inpatient_charge_item.pay_order_no & rag_knowledge_doc.file_id 存在
        Integer chargePayOrderNo = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS " +
                        "WHERE TABLE_SCHEMA = SCHEMA() AND LOWER(TABLE_NAME) = 'inpatient_charge_item' AND LOWER(COLUMN_NAME) = 'pay_order_no'",
                Integer.class
        );
        Integer ragFileId = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS " +
                        "WHERE TABLE_SCHEMA = SCHEMA() AND LOWER(TABLE_NAME) = 'rag_knowledge_doc' AND LOWER(COLUMN_NAME) = 'file_id'",
                Integer.class
        );
        assertThat(chargePayOrderNo).isEqualTo(1);
        assertThat(ragFileId).isEqualTo(1);
    }
}
