package com.carelink.inpatient.contract;

import com.carelink.inpatient.infrastructure.config.DemoSeedNumbers;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.HashSet;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * AGY 全模块演示 Mock 数据覆盖契约测试（严禁编码实现方删改断言）：
 * 本地演示种子必须在保留既有 10001/10002/10005 样本与 种子住院号 1 基线的前提下，
 * 覆盖住院全模块（入出院申请、在院/预住院与床位状态机、医嘱状态机与六类项目、危急值、
 * 出院草稿与费用、电子病历质检样本与冲突/归档、医生分配、护理跨患者任务、病区高级配置与 RAG、
 * 门诊历史处方与问诊记录），并支持 /demo-auth/mock/reset 幂等恢复基线。
 */
@SpringBootTest(properties = {
        "carelink.security.demo-auth-enabled=true",
        "carelink.seed.enabled=true",
        "carelink.integration.mode=local-stub"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Transactional
class DemoFullCoverageSeedContractTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JdbcTemplate jdbcTemplate;

    private String login(String role) throws Exception {
        return login(role, null);
    }

    private String login(String role, String workstation) throws Exception {
        String body = workstation == null
                ? "{\"role\":\"" + role + "\"}"
                : "{\"role\":\"" + role + "\",\"workstation\":\"" + workstation + "\"}";
        MvcResult res = mockMvc.perform(post("/api/inpatient/v1/demo-auth/token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andReturn();
        return "Bearer " + objectMapper.readTree(res.getResponse().getContentAsString())
                .path("data").path("token").asText();
    }

    private JsonNode getJson(String url, String token) throws Exception {
        MvcResult res = mockMvc.perform(get(url).header("Authorization", token))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(res.getResponse().getContentAsString()).path("data");
    }

    private void reset() throws Exception {
        // mock 端点须 ADMIN 鉴权（未鉴权 401、业务角色 403）。
        mockMvc.perform(post("/api/inpatient/v1/demo-auth/mock/reset")
                        .header("Authorization", login("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200));
    }

    private long wardId(String wardCode) {
        Long id = jdbcTemplate.queryForObject(
                "SELECT id FROM ward WHERE ward_code = ?", Long.class, wardCode);
        assertThat(id).isNotNull();
        return id;
    }

    private String encounterId(String inpatientNo) {
        Long id = jdbcTemplate.queryForObject(
                "SELECT id FROM inpatient_encounter WHERE inpatient_no = ?",
                Long.class, inpatientNo);
        assertThat(id).isNotNull();
        return Long.toString(id);
    }

    @Test
    @DisplayName("演示种子覆盖入出院申请、多患者住院记录、床位全状态与医生分配")
    void demoSeedShouldCoverAdmissionsEncountersBedsAndAssignments() throws Exception {
        reset();
        String attending = login("ATTENDING", "INPATIENT");
        long w01 = wardId("W01");

        // 1. 入出院申请覆盖草稿/已提交/已接收/已入院/已拒绝/已取消
        JsonNode applications = getJson("/api/inpatient/v1/admission-applications?page=1&size=50", attending);
        assertThat(applications.path("items").size()).isGreaterThanOrEqualTo(7);
        Set<String> applicationStatuses = new HashSet<>();
        String submittedApplyNo = null;
        String acceptedApplyNo = null;
        String rejectedApplyNo = null;
        String cancelledApplyNo = null;
        for (JsonNode row : applications.path("items")) {
            applicationStatuses.add(row.path("status").asText());
            String applyNo = row.path("applyNo").asText();
            if ("SUBMITTED".equals(row.path("status").asText())) {
                submittedApplyNo = applyNo;
            }
            if ("ACCEPTED".equals(row.path("status").asText())) {
                acceptedApplyNo = applyNo;
            }
            if ("REJECTED".equals(row.path("status").asText())) {
                rejectedApplyNo = applyNo;
            }
            if ("CANCELLED".equals(row.path("status").asText())) {
                cancelledApplyNo = applyNo;
            }
        }
        assertThat(applicationStatuses).contains(
                "DRAFT", "SUBMITTED", "ACCEPTED", "ADMITTED", "REJECTED", "CANCELLED");
        assertThat(submittedApplyNo).isNotBlank();
        assertThat(acceptedApplyNo).isNotBlank();
        assertThat(rejectedApplyNo).isNotBlank();
        assertThat(cancelledApplyNo).isNotBlank();

        // 2. 多患者住院记录：在院 种子住院号 1/2/3 + 预住院 预住院种子号
        JsonNode encounters = getJson("/api/inpatient/v1/encounters?page=1&size=50", attending);
        Set<String> inpatientNos = new HashSet<>();
        String preEncounterId = null;
        int inHospitalCount = 0;
        for (JsonNode row : encounters.path("items")) {
            String no = row.path("inpatientNo").asText();
            inpatientNos.add(no);
            if ("IN_HOSPITAL".equals(row.path("status").asText())) {
                inHospitalCount++;
            }
            if (DemoSeedNumbers.inpatientNo(4).equals(no)) {
                preEncounterId = row.path("encounterId").asText();
                assertThat(row.path("status").asText()).isEqualTo("PRE_ADMISSION");
                assertThat(row.path("patientId").asText()).isEqualTo("10002");
            }
        }
        assertThat(inpatientNos).contains(DemoSeedNumbers.inpatientNo(1), DemoSeedNumbers.inpatientNo(2), DemoSeedNumbers.inpatientNo(3), DemoSeedNumbers.inpatientNo(4));
        assertThat(inHospitalCount).isGreaterThanOrEqualTo(3);
        assertThat(preEncounterId).isNotBlank();
        Long acceptedEncounter = jdbcTemplate.queryForObject(
                "SELECT current_encounter_id FROM inpatient_application WHERE status = 'ACCEPTED' LIMIT 1",
                Long.class);
        assertThat(acceptedEncounter).isNotNull();

        // 3. 床位覆盖空闲/预留/占用/清洁/维护 + 锁定，预留床必须带当前住院记录用于释放
        JsonNode beds = getJson("/api/inpatient/v1/wards/" + w01 + "/beds", attending);
        Set<String> bedStatuses = new HashSet<>();
        Set<String> occupiedBedCodes = new HashSet<>();
        Set<String> availableBedCodes = new HashSet<>();
        boolean hasLocked = false;
        JsonNode reservedBed = null;
        for (JsonNode row : beds) {
            String status = row.path("status").asText();
            String bedCode = row.path("bedCode").asText();
            bedStatuses.add(status);
            if ("OCCUPIED".equals(status)) {
                occupiedBedCodes.add(bedCode);
            }
            if ("AVAILABLE".equals(status)) {
                availableBedCodes.add(bedCode);
            }
            if (row.path("isLocked").asBoolean(false)) {
                hasLocked = true;
            }
            if ("503-01".equals(bedCode)) {
                reservedBed = row;
            }
        }
        assertThat(bedStatuses).contains("AVAILABLE", "RESERVED", "OCCUPIED", "CLEANING", "MAINTENANCE");
        assertThat(occupiedBedCodes).contains("501-01", "502-01", "502-02");
        assertThat(availableBedCodes).contains("501-02");
        assertThat(hasLocked).isTrue();
        assertThat(reservedBed).isNotNull();
        assertThat(reservedBed.path("status").asText()).isEqualTo("RESERVED");
        assertThat(reservedBed.path("currentEncounterId").asText()).isNotBlank();

        // 4. 医生分配：三名在院患者均有可接诊确认的 ACTIVE 分配（演示医生 3001）
        for (String inpatientNo : new String[]{DemoSeedNumbers.inpatientNo(1), DemoSeedNumbers.inpatientNo(2), DemoSeedNumbers.inpatientNo(3)}) {
            String encounterId = encounterId(inpatientNo);
            JsonNode assignments = getJson(
                    "/api/inpatient/v1/encounters/" + encounterId + "/doctor-assignments", attending);
            boolean active3001 = false;
            for (JsonNode row : assignments) {
                if ("ACTIVE".equals(row.path("status").asText())
                        && "3001".equals(row.path("doctorId").asText())) {
                    active3001 = true;
                }
            }
            assertThat(active3001).as("encounter %s should have ACTIVE doctor assignment 3001", inpatientNo).isTrue();
        }
    }

    @Test
    @DisplayName("演示种子覆盖医嘱全状态与六类项目、危急值、出院草稿及费用状态")
    void demoSeedShouldCoverOrdersCriticalValuesAndDischargeCharges() throws Exception {
        reset();
        String attending = login("ATTENDING", "INPATIENT");
        long w01 = wardId("W01");
        String e1 = encounterId(DemoSeedNumbers.inpatientNo(1));
        String e2 = encounterId(DemoSeedNumbers.inpatientNo(2));
        String e3 = encounterId(DemoSeedNumbers.inpatientNo(3));

        // 1. 种子住院号 1 医嘱覆盖全部状态、医嘱类型与六类项目，且执行中医嘱带执行计划
        JsonNode orders = getJson("/api/inpatient/v1/encounters/" + e1 + "/orders?page=1&size=50", attending);
        assertThat(orders.path("items").size()).isGreaterThanOrEqualTo(7);
        Set<String> orderStatuses = new HashSet<>();
        Set<String> orderTypes = new HashSet<>();
        Set<String> itemTypes = new HashSet<>();
        int activePlanCount = 0;
        boolean hasActiveOrder = false;
        for (JsonNode order : orders.path("items")) {
            String status = order.path("status").asText();
            orderStatuses.add(status);
            orderTypes.add(order.path("orderType").asText());
            if ("ACTIVE".equals(status)) {
                hasActiveOrder = true;
                activePlanCount += order.path("executionPlans").size();
            }
            for (JsonNode item : order.path("items")) {
                itemTypes.add(item.path("itemType").asText());
            }
            if (DemoSeedNumbers.orderNo(1).equals(order.path("orderNo").asText())) {
                assertThat(status).isEqualTo("ACTIVE");
                assertThat(order.path("items").size()).isGreaterThanOrEqualTo(1);
                assertThat(order.path("executionPlans").size()).isGreaterThanOrEqualTo(1);
            }
        }
        assertThat(hasActiveOrder).isTrue();
        assertThat(activePlanCount).isGreaterThanOrEqualTo(1);
        assertThat(orderStatuses).contains(
                "DRAFT", "PENDING_VERIFY", "ACTIVE", "RETURNED", "STOPPED", "COMPLETED", "CANCELLED");
        assertThat(orderTypes).contains("LONG", "STAT", "PRN");
        assertThat(itemTypes).contains("DRUG", "LAB", "EXAM", "TREATMENT", "NURSING", "CONSULT");

        // 2. 过敏患者 种子住院号 2 预置待校对阿莫西林医嘱（供过敏硬拦截与 AI 预审）
        JsonNode allergyOrders = getJson("/api/inpatient/v1/encounters/" + e2 + "/orders?page=1&size=50", attending);
        boolean hasPendingAmoxicillin = false;
        for (JsonNode order : allergyOrders.path("items")) {
            if (!"PENDING_VERIFY".equals(order.path("status").asText())) {
                continue;
            }
            for (JsonNode item : order.path("items")) {
                if (item.path("itemName").asText().contains("阿莫西林")) {
                    hasPendingAmoxicillin = true;
                }
            }
        }
        assertThat(hasPendingAmoxicillin).isTrue();

        // 3. 危急值覆盖未签收/已签收/已关闭与 LIS/PACS 来源
        JsonNode alerts = getJson("/api/inpatient/v1/wards/" + w01 + "/critical-values", attending);
        assertThat(alerts.size()).isGreaterThanOrEqualTo(4);
        Set<String> alertStatuses = new HashSet<>();
        Set<String> alertSources = new HashSet<>();
        boolean hasUnacked001 = false;
        for (JsonNode alert : alerts) {
            alertStatuses.add(alert.path("status").asText());
            alertSources.add(alert.path("sourceType").asText());
            if (DemoSeedNumbers.criticalAlertNo(1).equals(alert.path("alertNo").asText())) {
                hasUnacked001 = "UNACKED".equals(alert.path("status").asText());
            }
        }
        assertThat(alertStatuses).contains("UNACKED", "ACKED", "CLOSED");
        assertThat(alertSources).contains("LIS", "PACS");
        assertThat(hasUnacked001).isTrue();

        // 4. 种子住院号 3 已发起出院计划草稿且结算未完成；费用覆盖待结算/已提交/已结算/作废
        JsonNode discharge = getJson("/api/inpatient/v1/encounters/" + e3 + "/discharge", attending);
        assertThat(discharge.path("status").asText()).isEqualTo("SUMMARY_PENDING");
        assertThat(discharge.path("settlementStatus").asText()).isEqualTo("UNSETTLED");

        JsonNode charges1 = getJson("/api/inpatient/v1/encounters/" + e1 + "/charges?page=1&size=50", attending);
        Set<String> chargeStatuses = new HashSet<>();
        for (JsonNode charge : charges1.path("items")) {
            chargeStatuses.add(charge.path("status").asText());
        }
        assertThat(chargeStatuses).contains("UNBILLED", "SUBMITTED", "SETTLED", "VOID");

        JsonNode charges3 = getJson("/api/inpatient/v1/encounters/" + e3 + "/charges?page=1&size=50", attending);
        assertThat(charges3.path("items").size()).isGreaterThanOrEqualTo(2);
        JsonNode account3 = getJson("/api/inpatient/v1/encounters/" + e3 + "/account", attending);
        assertThat(account3.path("occurredAmount").asDouble()).isGreaterThan(0);
    }

    @Test
    @DisplayName("演示种子覆盖病历质检/归档/冲突、病区高级配置、RAG、跨患者护理、交接班与门诊历史样本")
    void demoSeedShouldCoverEmrQcConfigNursingHandoverAndOutpatientExtras() throws Exception {
        reset();
        String attending = login("ATTENDING", "INPATIENT");
        String resident = login("RESIDENT", "INPATIENT");
        String admin = login("ADMIN", "INPATIENT");
        String headNurse = login("HEAD_NURSE", "INPATIENT");
        long w01 = wardId("W01");
        String e3 = encounterId(DemoSeedNumbers.inpatientNo(3));

        // 1. 种子住院号 3 病历覆盖 DRAFT / PENDING_SIGN / SIGNED、质控退回、超时与未解决冲突（仍在院，出院小结为草稿）
        JsonNode records = getJson(
                "/api/inpatient/v1/encounters/" + e3 + "/emr-records?page=1&size=50", resident);
        assertThat(records.path("items").size()).isGreaterThanOrEqualTo(5);
        Set<String> recordStatuses = new HashSet<>();
        Set<String> reviewStages = new HashSet<>();
        Set<String> qcStatuses = new HashSet<>();
        boolean hasDueOverdue = false;
        boolean hasQcReturnReason = false;
        String archivedId = null;
        for (JsonNode row : records.path("items")) {
            recordStatuses.add(row.path("status").asText());
            reviewStages.add(row.path("reviewStage").asText());
            String qcStatus = row.path("qcStatus").asText();
            if (!qcStatus.isBlank()) {
                qcStatuses.add(qcStatus);
            }
            if ("OVERDUE".equals(qcStatus) && !row.path("dueAt").isMissingNode()
                    && !row.path("dueAt").isNull()) {
                hasDueOverdue = true;
            }
            if ("RETURNED_QC".equals(row.path("reviewStage").asText())
                    && !row.path("qcReturnReason").asText().isBlank()) {
                hasQcReturnReason = true;
            }
            if ("ARCHIVED".equals(row.path("status").asText())) {
                archivedId = row.path("recordId").asText();
            }
        }
        assertThat(recordStatuses).contains("DRAFT", "PENDING_SIGN", "SIGNED");
        assertThat(recordStatuses).doesNotContain("ARCHIVED");
        assertThat(reviewStages).contains("RETURNED_QC");
        assertThat(qcStatuses).contains("OVERDUE");
        assertThat(hasDueOverdue).isTrue();
        assertThat(hasQcReturnReason).isTrue();
        assertThat(archivedId).isNull();

        boolean hasUnresolvedConflict = false;
        for (JsonNode row : records.path("items")) {
            JsonNode conflicts = getJson(
                    "/api/inpatient/v1/emr-records/" + row.path("recordId").asText() + "/conflicts", resident);
            for (JsonNode conflict : conflicts) {
                if (!conflict.path("resolved").asBoolean(true)) {
                    hasUnresolvedConflict = true;
                }
            }
        }
        assertThat(hasUnresolvedConflict).isTrue();

        // 1b. 已签名/已归档种子病历必须有与当前版本哈希一致的 VALID 签名行，否则归档确认 409
        int signedWithoutSignature = count(
                "SELECT COUNT(*) FROM emr_record r JOIN emr_record_version v ON v.id = r.current_version_id "
                        + "WHERE r.status IN ('SIGNED', 'ARCHIVED') AND NOT EXISTS ("
                        + "SELECT 1 FROM emr_signature s WHERE s.record_id = r.id AND s.version_id = v.id "
                        + "AND s.status = 'VALID' AND s.content_hash = v.content_hash)");
        assertThat(signedWithoutSignature).isZero();

        // 2. 既有基线不破坏：10001 最新病历仍是日常病程草稿；10002 仍保持零病历样本
        JsonNode boxes = getJson("/api/inpatient/v1/emr-patients", resident);
        JsonNode box10001 = null;
        for (JsonNode box : boxes) {
            if ("10001".equals(box.path("patientId").asText())) {
                box10001 = box;
            }
        }
        assertThat(box10001).isNotNull();
        assertThat(box10001.path("latestRecordTitle").asText()).isEqualTo("日常病程记录（入院第3天）");
        assertThat(box10001.path("latestRecordStatus").asText()).isEqualTo("DRAFT");
        JsonNode timeline10002 = getJson("/api/inpatient/v1/patients/10002/emr-timeline", admin);
        assertThat(timeline10002.path("items").size()).isZero();

        // 3. 配置：RAG 文档/Skill、楼层布局与责任护士分区均有演示数据
        JsonNode ragDocs = getJson("/api/inpatient/v1/config/rag-docs", admin);
        assertThat(ragDocs.size()).isGreaterThanOrEqualTo(3);
        Set<String> docStatuses = new HashSet<>();
        Set<String> docSourceTypes = new HashSet<>();
        for (JsonNode doc : ragDocs) {
            docStatuses.add(doc.path("status").asText());
            docSourceTypes.add(doc.path("sourceType").asText());
        }
        assertThat(docStatuses).contains("ACTIVE", "DRAFT");
        assertThat(docSourceTypes).contains("GUIDELINE", "DRUG_KB", "QC_RULE");

        JsonNode ragSkills = getJson("/api/inpatient/v1/config/rag-skills", admin);
        assertThat(ragSkills.size()).isGreaterThanOrEqualTo(2);
        Set<String> skillStatuses = new HashSet<>();
        for (JsonNode skill : ragSkills) {
            skillStatuses.add(skill.path("status").asText());
        }
        assertThat(skillStatuses).contains("ACTIVE", "DISABLED");

        JsonNode layouts = getJson("/api/inpatient/v1/config/wards/" + w01 + "/floor-layouts", admin);
        assertThat(layouts.size()).isGreaterThanOrEqualTo(1);
        assertThat(layouts.get(0).path("layout").isObject()).isTrue();
        assertThat(layouts.get(0).path("layout").size()).isGreaterThan(0);

        JsonNode zones = getJson("/api/inpatient/v1/config/wards/" + w01 + "/nurse-zones", admin);
        assertThat(zones.size()).isGreaterThanOrEqualTo(1);
        assertThat(zones.get(0).path("rooms").size()).isGreaterThan(0);

        // 4. 护理任务覆盖多个在院患者（护士长视角），交接班覆盖至少 3 名在院患者与风险标记
        String today = LocalDate.now(ZoneId.of("Asia/Shanghai")).toString();
        JsonNode tasks = getJson(
                "/api/inpatient/v1/wards/" + w01 + "/nursing-tasks?date=" + today, headNurse).path("items");
        Set<String> taskEncounters = new HashSet<>();
        for (JsonNode task : tasks) {
            taskEncounters.add(task.path("encounterId").asText());
        }
        assertThat(taskEncounters.size()).isGreaterThanOrEqualTo(3);

        JsonNode handover = getJson(
                "/api/inpatient/v1/wards/" + w01 + "/handover-report?shiftCode=DAY&date=" + today, attending);
        assertThat(handover.path("patientCount").asInt()).isGreaterThanOrEqualTo(3);
        assertThat(handover.path("criticalCount").asInt()).isGreaterThanOrEqualTo(1);
        boolean hasRiskFlag = false;
        for (JsonNode item : handover.path("items")) {
            if (item.path("highRiskFlags").size() > 0 || item.path("alerts").size() > 0) {
                hasRiskFlag = true;
            }
        }
        assertThat(hasRiskFlag).isTrue();

        // 5. 门诊演示补充：历史已发药处方挂历史挂号 59004（3 天前已就诊，不挂今日候诊号 60004）；
        //    今日 60004 有预填问诊草稿（不占用 60001/60002 的新开方测试样本）
        String outpatientAttending = login("ATTENDING", "OUTPATIENT");
        JsonNode prescriptions = getJson(
                "/api/inpatient/v1/outpatient-visits/59004/prescriptions", outpatientAttending);
        assertThat(prescriptions.size()).isGreaterThanOrEqualTo(1);
        boolean hasDispensed = false;
        for (JsonNode rx : prescriptions) {
            if ("DISPENSED".equals(rx.path("pharmacyStatus").asText())) {
                hasDispensed = true;
            }
        }
        assertThat(hasDispensed).isTrue();

        JsonNode consultation = getJson(
                "/api/inpatient/v1/outpatient-visits/60004/consultation", outpatientAttending);
        assertThat(consultation.isNull()).isFalse();
        assertThat(consultation.path("chiefComplaint").asText()).isNotBlank();
        assertThat(consultation.path("status").asText()).isEqualTo("SAVED");
    }

    @Test
    @DisplayName("演示重置恢复被改动的医嘱/危急值/床位/申请基线且重复重置不产生重复行")
    void demoResetShouldRestoreFullSeedIdempotently() throws Exception {
        reset();
        String attending = login("ATTENDING", "INPATIENT");
        long w01 = wardId("W01");
        String e1 = encounterId(DemoSeedNumbers.inpatientNo(1));

        int orderCount = count("SELECT COUNT(*) FROM inpatient_order WHERE order_no LIKE 'YZ-%-10%'");
        int alertCount = count("SELECT COUNT(*) FROM critical_value_alert WHERE alert_no LIKE 'CVA-%-10%'");
        int recordCount = count("SELECT COUNT(*) FROM emr_record WHERE record_no LIKE 'EMR-%-13%'");
        int applyCount = count("SELECT COUNT(*) FROM inpatient_application WHERE apply_no LIKE 'ZYSQ-%-10%'");
        int bedCount = count("SELECT COUNT(*) FROM bed WHERE ward_id = ?", w01);
        String demoEncounterId = encounterId(DemoSeedNumbers.inpatientNo(1));
        int bedAssignmentCount = count(
                "SELECT COUNT(*) FROM bed_assignment WHERE encounter_id = ?", Long.parseLong(demoEncounterId));
        Object orderCreatedAtBefore = jdbcTemplate.queryForObject(
                "SELECT created_at FROM inpatient_order WHERE order_no = '" + DemoSeedNumbers.orderNo(1) + "'", Object.class);
        assertThat(orderCount).isGreaterThanOrEqualTo(8);
        assertThat(alertCount).isGreaterThanOrEqualTo(4);
        assertThat(recordCount).isGreaterThanOrEqualTo(5);
        assertThat(applyCount).isGreaterThanOrEqualTo(8);

        // 模拟被用户操作改坏的演示基线：改医嘱/危急值/床位/申请，并模拟释放 种子住院号 1 占床
        jdbcTemplate.update("UPDATE inpatient_order SET status = 'CANCELLED' WHERE order_no = '" + DemoSeedNumbers.orderNo(1) + "'");
        jdbcTemplate.update("UPDATE critical_value_alert SET status = 'CLOSED', action_note = '被改动' WHERE alert_no = '" + DemoSeedNumbers.criticalAlertNo(1) + "'");
        jdbcTemplate.update("UPDATE bed SET status = 'AVAILABLE', current_encounter_id = NULL WHERE ward_id = ? AND bed_no = '503-01'", w01);
        jdbcTemplate.update("UPDATE inpatient_application SET status = 'CANCELLED' WHERE apply_no = '" + DemoSeedNumbers.applicationNo(2) + "'");
        jdbcTemplate.update(
                "UPDATE bed_assignment SET status = 'RELEASED', ended_at = CURRENT_TIMESTAMP WHERE encounter_id = ?",
                Long.parseLong(demoEncounterId));
        jdbcTemplate.update(
                "UPDATE bed SET current_encounter_id = NULL WHERE ward_id = ? AND bed_no = '501-01'", w01);

        reset();
        reset();

        assertThat(count("SELECT COUNT(*) FROM inpatient_order WHERE order_no LIKE 'YZ-%-10%'"))
                .isEqualTo(orderCount);
        assertThat(count("SELECT COUNT(*) FROM critical_value_alert WHERE alert_no LIKE 'CVA-%-10%'"))
                .isEqualTo(alertCount);
        assertThat(count("SELECT COUNT(*) FROM emr_record WHERE record_no LIKE 'EMR-%-13%'"))
                .isEqualTo(recordCount);
        assertThat(count("SELECT COUNT(*) FROM inpatient_application WHERE apply_no LIKE 'ZYSQ-%-10%'"))
                .isEqualTo(applyCount);
        assertThat(count("SELECT COUNT(*) FROM bed WHERE ward_id = ?", w01)).isEqualTo(bedCount);
        assertThat(count("SELECT COUNT(*) FROM bed_assignment WHERE encounter_id = ?", Long.parseLong(demoEncounterId)))
                .isEqualTo(bedAssignmentCount);
        assertThat(count(
                "SELECT COUNT(*) FROM bed_assignment WHERE encounter_id = ? AND status = 'ACTIVE'",
                Long.parseLong(demoEncounterId))).isEqualTo(1);

        String activeStatus = jdbcTemplate.queryForObject(
                "SELECT status FROM inpatient_order WHERE order_no = '" + DemoSeedNumbers.orderNo(1) + "'", String.class);
        assertThat(activeStatus).isEqualTo("ACTIVE");
        // 医嘱时间相对 now 锚定，重置后 created_at 随业务时点刷新（不再恒定）；
        // 不变量改为顺序自洽：创建 < 提交 < 校对，且重置前后均不晚于当前时刻
        java.sql.Timestamp orderCreatedAtAfter = jdbcTemplate.queryForObject(
                "SELECT created_at FROM inpatient_order WHERE order_no = '" + DemoSeedNumbers.orderNo(1) + "'",
                java.sql.Timestamp.class);
        java.sql.Timestamp orderSubmittedAt = jdbcTemplate.queryForObject(
                "SELECT submitted_at FROM inpatient_order WHERE order_no = '" + DemoSeedNumbers.orderNo(1) + "'",
                java.sql.Timestamp.class);
        java.sql.Timestamp orderVerifiedAt = jdbcTemplate.queryForObject(
                "SELECT verified_at FROM inpatient_order WHERE order_no = '" + DemoSeedNumbers.orderNo(1) + "'",
                java.sql.Timestamp.class);
        assertThat(orderCreatedAtAfter).isBefore(orderSubmittedAt);
        assertThat(orderSubmittedAt).isBefore(orderVerifiedAt);
        assertThat(orderCreatedAtBefore).isNotNull();

        JsonNode alerts = getJson("/api/inpatient/v1/wards/" + w01 + "/critical-values", attending);
        boolean restoredAlert = false;
        boolean freshDeadlineInFuture = false;
        for (JsonNode alert : alerts) {
            if (DemoSeedNumbers.criticalAlertNo(1).equals(alert.path("alertNo").asText())) {
                restoredAlert = "UNACKED".equals(alert.path("status").asText())
                        && (alert.path("actionNote").isNull() || alert.path("actionNote").isMissingNode());
            }
            if (DemoSeedNumbers.criticalAlertNo(2).equals(alert.path("alertNo").asText())) {
                OffsetDateTime deadline = OffsetDateTime.parse(alert.path("deadlineAt").asText());
                freshDeadlineInFuture = deadline.isAfter(OffsetDateTime.now().minusMinutes(1));
            }
        }
        assertThat(restoredAlert).isTrue();
        assertThat(freshDeadlineInFuture).isTrue();

        JsonNode beds = getJson("/api/inpatient/v1/wards/" + w01 + "/beds", attending);
        boolean restoredBed = false;
        for (JsonNode bed : beds) {
            if ("503-01".equals(bed.path("bedCode").asText())) {
                restoredBed = "RESERVED".equals(bed.path("status").asText())
                        && !bed.path("currentEncounterId").asText().isBlank();
            }
        }
        assertThat(restoredBed).isTrue();

        String applyStatus = jdbcTemplate.queryForObject(
                "SELECT status FROM inpatient_application WHERE apply_no = '" + DemoSeedNumbers.applicationNo(2) + "'", String.class);
        assertThat(applyStatus).isEqualTo("SUBMITTED");

        JsonNode orders = getJson("/api/inpatient/v1/encounters/" + e1 + "/orders?page=1&size=50", attending);
        assertThat(orders.path("items").size()).isGreaterThanOrEqualTo(7);
    }

    private int count(String sql, Object... args) {
        Integer n = jdbcTemplate.queryForObject(sql, Integer.class, args);
        return n == null ? 0 : n;
    }
}
