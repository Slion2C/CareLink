package com.carelink.inpatient.unit;

import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.JwtTokenService;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.is;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Phase 5 集成：跳过退费/延迟不退/完成不退/停嘱退费、并发校对乐观锁、
 * 批量草稿确认后校对拆解、住院检查回写最小入口。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class Phase5ExecutionRefundAndExamWritebackTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private JwtTokenService jwtTokenService;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JdbcTemplate jdbcTemplate;

    @AfterEach
    void cleanup() {
        jdbcTemplate.queryForList(
                "SELECT id FROM inpatient_application WHERE admission_reason LIKE 'P5-%'", Long.class
        ).forEach(this::deleteApplication);
        jdbcTemplate.queryForList("SELECT id FROM ward WHERE ward_code LIKE 'W-P5-%'", Long.class)
                .forEach(wardId -> {
                    jdbcTemplate.update("DELETE FROM nurse_workload_daily WHERE ward_id = ?", wardId);
                    jdbcTemplate.update("DELETE FROM nurse_zone WHERE ward_id = ?", wardId);
                    jdbcTemplate.update("DELETE FROM bed WHERE ward_id = ?", wardId);
                    jdbcTemplate.update("DELETE FROM room WHERE ward_id = ?", wardId);
                    jdbcTemplate.update("DELETE FROM ward WHERE id = ?", wardId);
                });
        jdbcTemplate.update("DELETE FROM room_type WHERE type_code LIKE 'RT_P5_%'");
    }

    @Test
    @DisplayName("跳过一次执行作废该次费用；已提交费用不退只记录")
    void skipVoidsUnbilledAndRecordsSubmitted() throws Exception {
        Prepared prepared = prepare("SKIP", "DRUG", "BID", 1);
        List<Long> taskIds = taskIds(prepared.orderId);
        List<Long> planIds = planIds(prepared.orderId);
        String nurse = token("2011", RoleCode.NURSE, prepared.wardId);

        mockMvc.perform(post("/api/inpatient/v1/nursing-tasks/" + taskIds.get(0) + "/skip")
                        .header("Authorization", nurse)
                        .header("Idempotency-Key", "idem-p5-skip-a")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"患者外出\",\"version\":0}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("SKIPPED")));
        assertThat(text("SELECT status FROM order_execution_plan WHERE id = ?", planIds.get(0)))
                .isEqualTo("SKIPPED");
        assertThat(chargeStatus(planIds.get(0))).isEqualTo("VOID");
        assertThat(text("SELECT void_reason FROM inpatient_charge_item "
                + "WHERE source_type = 'ORDER_ITEM' AND source_id = ?", planIds.get(0)))
                .contains("跳过未执行");
        // 作废不物理删除，费用行仍在。
        assertThat(count("SELECT COUNT(*) FROM inpatient_charge_item "
                + "WHERE source_type = 'ORDER_ITEM' AND source_id = ?", planIds.get(0))).isEqualTo(1L);

        jdbcTemplate.update("UPDATE inpatient_charge_item SET status = 'SUBMITTED' "
                + "WHERE source_type = 'ORDER_ITEM' AND source_id = ?", planIds.get(1));
        mockMvc.perform(post("/api/inpatient/v1/nursing-tasks/" + taskIds.get(1) + "/skip")
                        .header("Authorization", nurse)
                        .header("Idempotency-Key", "idem-p5-skip-b")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"患者外出\",\"version\":0}"))
                .andExpect(status().isOk());
        assertThat(chargeStatus(planIds.get(1))).isEqualTo("SUBMITTED");
        assertThat(text("SELECT void_reason FROM inpatient_charge_item "
                + "WHERE source_type = 'ORDER_ITEM' AND source_id = ?", planIds.get(1)))
                .contains("未自动退费");
    }

    @Test
    @DisplayName("延迟不退费，完成不退费")
    void delayedAndCompletedDoNotVoid() throws Exception {
        Prepared prepared = prepare("DELY", "DRUG", "BID", 1);
        List<Long> taskIds = taskIds(prepared.orderId);
        List<Long> planIds = planIds(prepared.orderId);
        String nurse = token("2011", RoleCode.NURSE, prepared.wardId);

        MvcResult delayed = mockMvc.perform(post("/api/inpatient/v1/nursing-tasks/" + taskIds.get(0) + "/complete")
                        .header("Authorization", nurse)
                        .header("Idempotency-Key", "idem-p5-delay")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"DELAYED\",\"note\":\"输液通路不畅，稍后执行\",\"version\":0}"))
                .andExpect(status().isOk())
                .andReturn();
        assertThat(text("SELECT status FROM order_execution_plan WHERE id = ?", planIds.get(0)))
                .isEqualTo("TASK_CREATED");
        assertThat(chargeStatus(planIds.get(0))).isEqualTo("UNBILLED");

        int version = objectMapper.readTree(delayed.getResponse().getContentAsString())
                .path("data").path("version").asInt();
        mockMvc.perform(post("/api/inpatient/v1/nursing-tasks/" + taskIds.get(0) + "/complete")
                        .header("Authorization", nurse)
                        .header("Idempotency-Key", "idem-p5-done")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"COMPLETED\",\"note\":\"已执行\",\"version\":" + version + "}"))
                .andExpect(status().isOk());
        assertThat(text("SELECT status FROM order_execution_plan WHERE id = ?", planIds.get(0)))
                .isEqualTo("EXECUTED");
        assertThat(chargeStatus(planIds.get(0))).isEqualTo("UNBILLED");
    }

    @Test
    @DisplayName("停嘱取消未执行计划并作废其费用，已执行保留")
    void stopVoidsUnexecutedPlans() throws Exception {
        Prepared prepared = prepare("STOP", "DRUG", "BID", 2);
        List<Long> taskIds = taskIds(prepared.orderId);
        List<Long> planIds = planIds(prepared.orderId);
        String nurse = token("2011", RoleCode.NURSE, prepared.wardId);
        mockMvc.perform(post("/api/inpatient/v1/nursing-tasks/" + taskIds.get(0) + "/complete")
                        .header("Authorization", nurse)
                        .header("Idempotency-Key", "idem-p5-stop-done")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"COMPLETED\",\"note\":\"已执行\",\"version\":0}"))
                .andExpect(status().isOk());

        int orderVersion = jdbcTemplate.queryForObject(
                "SELECT version FROM inpatient_order WHERE id = ?", Integer.class, prepared.orderId);
        mockMvc.perform(post("/api/inpatient/v1/orders/" + prepared.orderId + "/stop")
                        .header("Authorization", token("2001", RoleCode.RESIDENT, null))
                        .header("Idempotency-Key", "idem-p5-stop")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"病情好转停药\",\"version\":" + orderVersion + "}"))
                .andExpect(status().isOk());

        assertThat(chargeStatus(planIds.get(0))).isEqualTo("UNBILLED");
        for (int i = 1; i < planIds.size(); i++) {
            assertThat(text("SELECT status FROM order_execution_plan WHERE id = ?", planIds.get(i)))
                    .isEqualTo("CANCELLED");
            assertThat(chargeStatus(planIds.get(i))).isEqualTo("VOID");
        }
    }

    @Test
    @DisplayName("并发校对同一版本仅一成功，Q8H×5天拆 15 计划")
    void concurrentVerifyOnlyOneWins() throws Exception {
        Admitted admitted = admit("RACE");
        String doctor = token("2001", RoleCode.RESIDENT, null);
        long orderId = createOrder(admitted, doctor, "RACE", "DRUG", "Q8H", 5);
        submit(orderId, doctor, "race");
        String nurse = token("2011", RoleCode.NURSE, admitted.wardId);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<MvcResult> left = pool.submit(() -> raceVerify(nurse, orderId, "idem-p5-race-a", ready, start));
            Future<MvcResult> right = pool.submit(() -> raceVerify(nurse, orderId, "idem-p5-race-b", ready, start));
            ready.await();
            start.countDown();
            int leftStatus = left.get(30, TimeUnit.SECONDS).getResponse().getStatus();
            int rightStatus = right.get(30, TimeUnit.SECONDS).getResponse().getStatus();
            assertThat(List.of(leftStatus, rightStatus)).containsExactlyInAnyOrder(200, 409);
        } finally {
            pool.shutdownNow();
        }
        assertThat(count("SELECT COUNT(*) FROM order_execution_plan WHERE order_id = ?", orderId))
                .isEqualTo(15L);
        assertThat(count("SELECT COUNT(*) FROM execution_task WHERE plan_id IN "
                + "(SELECT id FROM order_execution_plan WHERE order_id = ?)", orderId)).isEqualTo(15L);
    }

    @Test
    @DisplayName("一段话输液 Q8H 5天只出草稿，确认落 DRAFT 后校对拆解")
    void batchDraftConfirmThenVerifySplits() throws Exception {
        Admitted admitted = admit("BATC");
        String doctor = token("2001", RoleCode.RESIDENT, admitted.wardId);
        MvcResult parsed = mockMvc.perform(post("/api/inpatient/v1/encounters/" + admitted.encounterId + "/ai/intents")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-p5-batch-parse")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"utterance\":\"输液 Q8H 5天\"}"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode intent = objectMapper.readTree(parsed.getResponse().getContentAsString()).path("data");
        JsonNode action = null;
        for (JsonNode node : intent.path("actions")) {
            if ("CREATE_ORDER_DRAFT".equals(node.path("type").asText())) {
                action = node;
            }
        }
        assertThat(action).isNotNull();
        assertThat(action.path("parameters").path("orderType").asText()).isEqualTo("LONG");
        assertThat(action.path("parameters").path("frequencyCode").asText()).isEqualTo("Q8H");
        assertThat(action.path("parameters").path("durationDays").asInt()).isEqualTo(5);
        // 解析阶段不落医嘱。
        assertThat(count("SELECT COUNT(*) FROM inpatient_order WHERE encounter_id = ?",
                Long.parseLong(admitted.encounterId))).isZero();

        mockMvc.perform(post("/api/inpatient/v1/ai/intents/" + intent.path("intentId").asText() + "/confirm")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-p5-batch-confirm")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"selectedActionIds\":[\"" + action.path("actionId").asText() + "\"]}"))
                .andExpect(status().isOk());
        Long orderId = jdbcTemplate.queryForObject(
                "SELECT id FROM inpatient_order WHERE encounter_id = ? AND status = 'DRAFT'",
                Long.class, Long.parseLong(admitted.encounterId));
        assertThat(text("SELECT frequency_code FROM order_item WHERE order_id = ?", orderId)).isEqualTo("Q8H");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT duration_days FROM order_item WHERE order_id = ?", Integer.class, orderId)).isEqualTo(5);
        assertThat(count("SELECT COUNT(*) FROM order_execution_plan WHERE order_id = ?", orderId)).isZero();

        submit(orderId, doctor, "batch");
        verify(orderId, token("2011", RoleCode.NURSE, admitted.wardId), "batch");
        assertThat(count("SELECT COUNT(*) FROM order_execution_plan WHERE order_id = ?", orderId))
                .isEqualTo(15L);
    }

    @Test
    @DisplayName("住院检查回写 DONE 推进计划与任务，非检查计划与无 scope 拒绝")
    void inpatientExamWriteback() throws Exception {
        Prepared exam = prepare("EXAM", "EXAM", "QD", 1);
        long planId = planIds(exam.orderId).get(0);
        String liWrite = token("8801", RoleCode.ADMIN, null, Set.of("shen.exam:write"));

        mockMvc.perform(post("/internal/shen/v1/inpatient-order-plans/" + planId + "/exam-execution")
                        .header("Authorization", token("8802", RoleCode.ADMIN, null))
                        .header("Idempotency-Key", "idem-p5-exam-noscope")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"examState\":\"DONE\",\"examResult\":\"未见异常\"}"))
                .andExpect(status().isForbidden());

        mockMvc.perform(post("/internal/shen/v1/inpatient-order-plans/" + planId + "/exam-execution")
                        .header("Authorization", liWrite)
                        .header("Idempotency-Key", "idem-p5-exam-done")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"examState\":\"DONE\",\"examResult\":\"未见异常\",\"executorDoctorId\":\"7001\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.planStatus", is("EXECUTED")))
                .andExpect(jsonPath("$.data.taskStatus", is("COMPLETED")))
                .andExpect(jsonPath("$.data.encounterId", is(exam.encounterId)));
        assertThat(text("SELECT result_json FROM execution_task WHERE plan_id = ?", planId))
                .contains("未见异常");

        // 终结计划重复回写（新幂等键）冲突，不覆盖结果。
        mockMvc.perform(post("/internal/shen/v1/inpatient-order-plans/" + planId + "/exam-execution")
                        .header("Authorization", liWrite)
                        .header("Idempotency-Key", "idem-p5-exam-again")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"examState\":\"DONE\",\"examResult\":\"覆盖\"}"))
                .andExpect(status().isConflict());

        // 重复住院拦截：第二轮收治前关闭第一轮住院记录。
        jdbcTemplate.update("UPDATE inpatient_encounter SET status = 'DISCHARGED' WHERE id = ?",
                Long.parseLong(exam.encounterId));
        Prepared drug = prepare("DRUG", "DRUG", "QD", 1);
        long drugPlanId = planIds(drug.orderId).get(0);
        mockMvc.perform(post("/internal/shen/v1/inpatient-order-plans/" + drugPlanId + "/exam-execution")
                        .header("Authorization", liWrite)
                        .header("Idempotency-Key", "idem-p5-exam-drug")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"examState\":\"DONE\"}"))
                .andExpect(status().isConflict());
    }

    // ------------------------------------------------------------------ helpers

    private record Admitted(String wardId, String encounterId) {
    }

    private record Prepared(String wardId, String encounterId, long orderId) {
    }

    private Prepared prepare(String tag, String itemType, String frequency, int days) throws Exception {
        Admitted admitted = admit(tag);
        String doctor = token("2001", RoleCode.RESIDENT, null);
        long orderId = createOrder(admitted, doctor, tag, itemType, frequency, days);
        submit(orderId, doctor, tag.toLowerCase());
        verify(orderId, token("2011", RoleCode.NURSE, admitted.wardId), tag.toLowerCase());
        return new Prepared(admitted.wardId, admitted.encounterId, orderId);
    }

    private long createOrder(Admitted admitted, String doctor, String tag,
                             String itemType, String frequency, int days) throws Exception {
        MvcResult created = mockMvc.perform(post("/api/inpatient/v1/encounters/" + admitted.encounterId + "/orders")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-p5-" + tag + "-new")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"orderType":"LONG","startTime":"2026-12-20T01:00:00Z","source":"MANUAL",
                                 "items":[{"itemType":"%s","itemCode":"P5-%s","itemName":"P5项目%s",
                                   "quantity":1.000,"unit":"次","unitPrice":10.00,
                                   "frequencyCode":"%s","routeCode":"IVGTT","durationDays":%d}]}
                                """.formatted(itemType, tag, tag, frequency, days)))
                .andExpect(status().isCreated())
                .andReturn();
        return Long.parseLong(objectMapper.readTree(created.getResponse().getContentAsString())
                .path("data").path("orderId").asText());
    }

    private void submit(long orderId, String doctor, String tag) throws Exception {
        mockMvc.perform(post("/api/inpatient/v1/orders/" + orderId + "/submit")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-p5-" + tag + "-sub")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":0}"))
                .andExpect(status().isOk());
    }

    private void verify(long orderId, String nurse, String tag) throws Exception {
        mockMvc.perform(post("/api/inpatient/v1/orders/" + orderId + "/verify")
                        .header("Authorization", nurse)
                        .header("Idempotency-Key", "idem-p5-" + tag + "-ver")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":1}"))
                .andExpect(status().isOk());
    }

    private MvcResult raceVerify(String nurse, long orderId, String key,
                                 CountDownLatch ready, CountDownLatch start) throws Exception {
        ready.countDown();
        start.await();
        return mockMvc.perform(post("/api/inpatient/v1/orders/" + orderId + "/verify")
                        .header("Authorization", nurse)
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":1}"))
                .andReturn();
    }

    private Admitted admit(String tag) throws Exception {
        String admin = token("9001", RoleCode.ADMIN, null);
        String doctor = token("2001", RoleCode.RESIDENT, null);
        String headNurse = token("2010", RoleCode.HEAD_NURSE, null);
        MvcResult roomType = mockMvc.perform(post("/api/inpatient/v1/config/room-types")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-p5-rt-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"typeCode\":\"RT_P5_" + tag + "\",\"typeName\":\"P5房\",\"bedCount\":1,"
                                + "\"dailyFee\":80.00,\"status\":\"ACTIVE\"}"))
                .andExpect(status().isCreated()).andReturn();
        String roomTypeId = objectMapper.readTree(roomType.getResponse().getContentAsString())
                .path("data").path("roomTypeId").asText();
        MvcResult ward = mockMvc.perform(post("/api/inpatient/v1/config/wards")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-p5-ward-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"wardCode\":\"W-P5-" + tag + "\",\"wardName\":\"P5病区\","
                                + "\"departmentId\":\"1001\",\"genderPolicy\":\"MIXED\","
                                + "\"isolationSupported\":false,\"status\":\"ACTIVE\"}"))
                .andExpect(status().isCreated()).andReturn();
        String wardId = objectMapper.readTree(ward.getResponse().getContentAsString())
                .path("data").path("wardId").asText();
        String roomNo = "9" + tag.substring(0, 2);
        mockMvc.perform(put("/api/inpatient/v1/config/wards/" + wardId + "/layout")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-p5-lay-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"rooms\":[{\"roomNo\":\"" + roomNo + "\",\"roomTypeId\":\"" + roomTypeId
                                + "\",\"floorNo\":\"9F\",\"genderRestriction\":\"MIXED\","
                                + "\"isolationLevel\":\"NONE\",\"beds\":[{\"bedCode\":\"" + roomNo
                                + "-01\",\"bedType\":\"STANDARD\",\"status\":\"AVAILABLE\"}]}]}"))
                .andExpect(status().isOk());
        Long bedId = jdbcTemplate.queryForObject(
                "SELECT id FROM bed WHERE ward_id = ? AND bed_no = ?",
                Long.class, Long.parseLong(wardId), roomNo + "-01");
        MvcResult application = mockMvc.perform(post("/api/inpatient/v1/admission-applications")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-p5-app-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"patientId\":\"10001\",\"sourceType\":\"INTERNAL\","
                                + "\"targetDepartmentId\":\"1001\",\"applicantDepartmentId\":\"1001\","
                                + "\"admissionReason\":\"P5-" + tag + "\"}"))
                .andExpect(status().isCreated()).andReturn();
        String applicationId = objectMapper.readTree(application.getResponse().getContentAsString())
                .path("data").path("applicationId").asText();
        mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + applicationId + "/submit")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-p5-appsub-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":0}"))
                .andExpect(status().isOk());
        MvcResult accepted = mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + applicationId + "/accept")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-p5-acc-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"targetWardId\":\"" + wardId + "\"}"))
                .andExpect(status().isOk()).andReturn();
        String encounterId = objectMapper.readTree(accepted.getResponse().getContentAsString())
                .path("data").path("encounterId").asText();
        mockMvc.perform(post("/api/inpatient/v1/encounters/" + encounterId + "/admit")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-p5-admit-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"bedId\":\"" + bedId + "\"}"))
                .andExpect(status().isOk());
        return new Admitted(wardId, encounterId);
    }

    private void deleteApplication(long applicationId) {
        jdbcTemplate.queryForList(
                "SELECT id FROM inpatient_encounter WHERE application_id = ?", Long.class, applicationId
        ).forEach(encounterId -> {
            jdbcTemplate.queryForList(
                    "SELECT id FROM doctor_intent WHERE encounter_id = ?", Long.class, encounterId
            ).forEach(intentId -> jdbcTemplate.update("DELETE FROM doctor_intent WHERE id = ?", intentId));
            jdbcTemplate.queryForList(
                    "SELECT id FROM inpatient_order WHERE encounter_id = ?", Long.class, encounterId
            ).forEach(orderId -> {
                List<Long> planIds = planIds(orderId);
                for (Long planId : planIds) {
                    jdbcTemplate.update("DELETE FROM execution_task WHERE plan_id = ?", planId);
                    jdbcTemplate.update("DELETE FROM inpatient_charge_item "
                            + "WHERE source_type = 'ORDER_ITEM' AND source_id = ?", planId);
                }
                jdbcTemplate.update("DELETE FROM order_execution_plan WHERE order_id = ?", orderId);
                jdbcTemplate.update("DELETE FROM order_item WHERE order_id = ?", orderId);
                jdbcTemplate.update("DELETE FROM inpatient_order WHERE id = ?", orderId);
            });
            jdbcTemplate.update("DELETE FROM inpatient_charge_item WHERE encounter_id = ?", encounterId);
            jdbcTemplate.update("DELETE FROM execution_task WHERE encounter_id = ?", encounterId);
            jdbcTemplate.update("UPDATE bed SET current_encounter_id = NULL WHERE current_encounter_id = ?", encounterId);
            jdbcTemplate.update("DELETE FROM bed_assignment WHERE encounter_id = ?", encounterId);
            jdbcTemplate.update("DELETE FROM doctor_assignment WHERE encounter_id = ?", encounterId);
            jdbcTemplate.update("DELETE FROM inpatient_encounter WHERE id = ?", encounterId);
        });
        jdbcTemplate.update("DELETE FROM inpatient_application WHERE id = ?", applicationId);
    }

    private List<Long> planIds(long orderId) {
        return jdbcTemplate.queryForList(
                "SELECT id FROM order_execution_plan WHERE order_id = ? ORDER BY plan_date, sequence_no",
                Long.class, orderId);
    }

    private List<Long> taskIds(long orderId) {
        return jdbcTemplate.queryForList(
                "SELECT t.id FROM execution_task t JOIN order_execution_plan p ON t.plan_id = p.id "
                        + "WHERE p.order_id = ? ORDER BY p.plan_date, p.sequence_no",
                Long.class, orderId);
    }

    private String chargeStatus(long planId) {
        return text("SELECT status FROM inpatient_charge_item "
                + "WHERE source_type = 'ORDER_ITEM' AND source_id = ?", planId);
    }

    private String token(String userId, RoleCode role, String wardId) {
        return token(userId, role, wardId, Set.of());
    }

    private String token(String userId, RoleCode role, String wardId, Set<String> scopes) {
        Set<String> wards = wardId == null ? Set.of("W01") : Set.of(wardId);
        return "Bearer " + jwtTokenService.issueToken(
                new AuthenticatedActor(userId, role.name().toLowerCase(), Set.of(role), wards, "1001", "JWT", scopes),
                Duration.ofMinutes(30));
    }

    private String text(String sql, long id) {
        return jdbcTemplate.queryForObject(sql, String.class, id);
    }

    private Long count(String sql, long id) {
        return jdbcTemplate.queryForObject(sql, Long.class, id);
    }
}
