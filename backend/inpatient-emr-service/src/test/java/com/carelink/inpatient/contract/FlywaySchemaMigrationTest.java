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
 * AGY 数据库迁移契约红灯测试（严禁 Grok 删改断言）：
 * 验证 Flyway V1__init_inpatient_emr_v1_3.sql 在测试库完整创建全部 38 张表，
 * 并包含 v1.3 联合设计新增字段、可空规则与默认值约束。
 */
@SpringBootTest
@ActiveProfiles("test")
class FlywaySchemaMigrationTest {

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    @DisplayName("Flyway 迁移后应存在全部 39 张住院与医生问病业务表（不含 flyway_schema_history）")
    void shouldCreateAll39InpatientTables() {
        List<String> tables = jdbcTemplate.queryForList(
                "SELECT LOWER(TABLE_NAME) FROM INFORMATION_SCHEMA.TABLES " +
                        "WHERE TABLE_SCHEMA = SCHEMA() AND LOWER(TABLE_NAME) <> 'flyway_schema_history'",
                String.class
        );
        assertThat(tables).hasSize(39);
        assertThat(tables).contains(
                "ward", "room_type", "room", "bed", "care_level",
                "inpatient_application", "inpatient_encounter", "bed_assignment", "doctor_assignment", "ai_recommendation",
                "inpatient_order", "order_item", "order_execution_plan", "execution_task", "nurse_workload_daily",
                "inpatient_charge_item", "clinical_pathway", "pathway_item", "patient_pathway", "patient_pathway_item",
                "doctor_intent", "emr_template", "emr_record", "emr_record_version", "emr_evidence",
                "emr_ai_generation", "ai_context_snapshot", "ai_tool_call", "emr_signature", "emr_archive",
                "inpatient_discharge", "critical_value_alert", "ward_floor_layout", "nurse_zone", "nurse_zone_room",
                "emr_conflict", "rag_knowledge_doc", "rag_skill", "consultation_record"
        );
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
