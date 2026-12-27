package com.carelink.inpatient.application.nursing;

import com.carelink.inpatient.application.nursing.NursingModels.TaskCompleteRequest;
import com.carelink.inpatient.application.nursing.InpatientNursePolicy;
import com.carelink.inpatient.infrastructure.idempotency.IdempotencyGuard;
import com.carelink.inpatient.application.port.StaffPort;
import com.carelink.inpatient.infrastructure.persistence.mapper.ExecutionTaskMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientChargeItemMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientOrderMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.NurseZoneMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.OrderExecutionPlanMapper;
import com.carelink.inpatient.application.port.WardRepository;
import com.carelink.inpatient.infrastructure.security.ActorAuthenticationToken;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.JwtTokenService;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.PlatformTransactionManager;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.is;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 护理任务规则与写事务回滚。不进入 contract，也不占用 AGY 幂等键。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class NursingCommandRulesTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private JwtTokenService jwtTokenService;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private ExecutionTaskMapper taskMapper;
    @Autowired private OrderExecutionPlanMapper planMapper;
    @Autowired private InpatientOrderMapper orderMapper;
    @Autowired private InpatientChargeItemMapper chargeMapper;
    @Autowired private WardRepository wardRepository;
    @Autowired private NurseZoneMapper zoneMapper;
    @Autowired private NursingWorkloadService workload;
    @Autowired private StaffPort staffPort;
    @Autowired private InpatientNursePolicy nursePolicy;
    @Autowired private IdempotencyGuard idempotencyGuard;
    @Autowired private org.apache.ibatis.session.SqlSession sqlSession;
    @Autowired private Clock clock;
    @Autowired private PlatformTransactionManager transactionManager;

    @AfterEach
    void cleanup() {
        SecurityContextHolder.clearContext();
        jdbcTemplate.queryForList(
                "SELECT id FROM inpatient_application WHERE admission_reason LIKE 'T3B-NUR-%'",
                Long.class
        ).forEach(this::deleteApplication);
        List<Long> wardIds = jdbcTemplate.queryForList(
                "SELECT id FROM ward WHERE ward_code LIKE 'W-T3B-%'", Long.class);
        for (Long wardId : wardIds) {
            jdbcTemplate.update("DELETE FROM nurse_workload_daily WHERE ward_id = ?", wardId);
            jdbcTemplate.update("DELETE FROM nurse_zone WHERE ward_id = ?", wardId);
            jdbcTemplate.update("DELETE FROM bed WHERE ward_id = ?", wardId);
            jdbcTemplate.update("DELETE FROM room WHERE ward_id = ?", wardId);
            jdbcTemplate.update("DELETE FROM ward WHERE id = ?", wardId);
        }
        jdbcTemplate.update("DELETE FROM room_type WHERE type_code LIKE 'RT_T3B_%'");
    }

    @Test
    @DisplayName("DELAYED 说明为空时拒绝，任务仍保持已分派")
    void delayedWithoutNoteIsRejected() throws Exception {
        Prepared prepared = prepare("NOTE", false, false);
        mockMvc.perform(post("/api/inpatient/v1/nursing-tasks/" + prepared.taskId + "/complete")
                        .header("Authorization", token("2011", RoleCode.NURSE, prepared.wardId))
                        .header("Idempotency-Key", "idem-t3b-note-blank")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"DELAYED\",\"note\":\"   \",\"version\":" + prepared.version + "}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code", is(50001)));
        assertThat(text("SELECT status FROM execution_task WHERE id = ?", prepared.taskKey)).isEqualTo("ASSIGNED");
        assertThat(number("SELECT version FROM execution_task WHERE id = ?", prepared.taskKey)).isEqualTo((int) prepared.version);
    }

    @Test
    @DisplayName("患者拒绝后计划跳过，未结算费用作废退费（Phase 5）")
    void patientRefusedSkipsPlanAndMarksRefund() throws Exception {
        Prepared prepared = prepare("REFU", false, true);
        mockMvc.perform(post("/api/inpatient/v1/nursing-tasks/" + prepared.taskId + "/complete")
                        .header("Authorization", token("2011", RoleCode.NURSE, prepared.wardId))
                        .header("Idempotency-Key", "idem-t3b-refused")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"PATIENT_REFUSED\",\"note\":\"患者拒绝治疗\",\"version\":" + prepared.version + "}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("PATIENT_REFUSED")));
        assertThat(text("SELECT status FROM order_execution_plan WHERE id = ?", prepared.planKey)).isEqualTo("SKIPPED");
        assertThat(text(
                "SELECT status FROM inpatient_charge_item WHERE source_type = 'ORDER_ITEM' AND source_id = ?",
                prepared.planKey
        )).isEqualTo("VOID");
        assertThat(count(
                "SELECT COUNT(*) FROM inpatient_charge_item WHERE source_type = 'ORDER_ITEM' AND source_id = ?",
                prepared.planKey
        )).isEqualTo(1L);
        assertThat(text("SELECT status FROM inpatient_order WHERE id = ?", prepared.orderKey)).isEqualTo("ACTIVE");
    }

    @Test
    @DisplayName("高危双核护士编号格式错误时拒绝，任务仍在执行中")
    void invalidDoubleCheckByIsRejected() throws Exception {
        Prepared prepared = prepare("DCHK", true, true);
        mockMvc.perform(post("/api/inpatient/v1/nursing-tasks/" + prepared.taskId + "/complete")
                        .header("Authorization", token("2011", RoleCode.NURSE, prepared.wardId))
                        .header("Idempotency-Key", "idem-t3b-dc-bad")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"status":"COMPLETED","note":"格式错误","result":{"doubleCheckBy":"abc"},"version":%d}
                                """.formatted(prepared.version)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code", is(50001)));
        assertThat(text("SELECT status FROM execution_task WHERE id = ?", prepared.taskKey)).isEqualTo("IN_PROGRESS");
        assertThat(text("SELECT status FROM order_execution_plan WHERE id = ?", prepared.planKey)).isEqualTo("TASK_CREATED");
    }

    @Test
    @DisplayName("执行登记写计划失败时任务、计划和费用一起回滚")
    void completeRollsBackTaskPlanAndCharge() throws Exception {
        Prepared prepared = prepare("ATOM", false, true);
        NursingCommandService local = service(failingPlans(planMapper));
        ObjectNode result = objectMapper.createObjectNode().put("pdaChecked", true);
        runAs("2011", RoleCode.NURSE, prepared.wardId, () -> assertThatThrownBy(() -> local.complete(
                prepared.taskId,
                "idem-t3b-atom-fail",
                new TaskCompleteRequest("COMPLETED", result, "模拟写入失败", prepared.version)
        )).isInstanceOf(IllegalStateException.class).hasMessage("模拟执行登记写入失败"));

        assertThat(text("SELECT status FROM execution_task WHERE id = ?", prepared.taskKey)).isEqualTo("IN_PROGRESS");
        assertThat(text("SELECT status FROM order_execution_plan WHERE id = ?", prepared.planKey)).isEqualTo("TASK_CREATED");
        assertThat(text(
                "SELECT status FROM inpatient_charge_item WHERE source_type = 'ORDER_ITEM' AND source_id = ?",
                prepared.planKey
        )).isEqualTo("UNBILLED");
        assertThat(number(
                "SELECT task_completed FROM nurse_workload_daily WHERE ward_id = ? AND nurse_id = 4011 AND shift_code = 'DAY'",
                prepared.wardKey
        )).isZero();
    }

    @Test
    @DisplayName("工作量行在数值不变时保持主键和版本，数值变化时只递增版本")
    void workloadRowKeepsIdentityUntilCountsChange() throws Exception {
        Prepared prepared = prepare("SAME", false, false);
        WorkloadRow assigned = workloadRow(prepared.wardKey, 4011L, "DAY");
        assertThat(assigned.pending()).isEqualTo(1);
        assertThat(assigned.completed()).isZero();

        mockMvc.perform(get("/api/inpatient/v1/wards/" + prepared.wardId + "/workload")
                        .header("Authorization", token("2011", RoleCode.NURSE, prepared.wardId))
                        .param("date", "2026-12-20"))
                .andExpect(status().isOk());
        WorkloadRow reread = workloadRow(prepared.wardKey, 4011L, "DAY");
        assertThat(reread.id()).isEqualTo(assigned.id());
        assertThat(reread.version()).isEqualTo(assigned.version());

        MvcResult started = mockMvc.perform(post("/api/inpatient/v1/nursing-tasks/" + prepared.taskId + "/start")
                        .header("Authorization", token("2011", RoleCode.NURSE, prepared.wardId))
                        .header("Idempotency-Key", "idem-t3b-same-sta")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":" + prepared.version + "}"))
                .andExpect(status().isOk())
                .andReturn();
        WorkloadRow afterStart = workloadRow(prepared.wardKey, 4011L, "DAY");
        assertThat(afterStart.id()).isEqualTo(assigned.id());
        assertThat(afterStart.version()).isEqualTo(assigned.version());
        assertThat(afterStart.pending()).isEqualTo(1);

        int taskVersion = objectMapper.readTree(started.getResponse().getContentAsString()).path("data").path("version").asInt();
        mockMvc.perform(post("/api/inpatient/v1/nursing-tasks/" + prepared.taskId + "/complete")
                        .header("Authorization", token("2011", RoleCode.NURSE, prepared.wardId))
                        .header("Idempotency-Key", "idem-t3b-same-done")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"COMPLETED\",\"note\":\"完成\",\"version\":" + taskVersion + "}"))
                .andExpect(status().isOk());
        WorkloadRow afterComplete = workloadRow(prepared.wardKey, 4011L, "DAY");
        assertThat(afterComplete.id()).isEqualTo(assigned.id());
        assertThat(afterComplete.version()).isEqualTo(assigned.version() + 1);
        assertThat(afterComplete.completed()).isEqualTo(1);
        assertThat(afterComplete.pending()).isZero();
    }

    @Test
    @DisplayName("改派后刷新旧班次和新班次，空桶被清掉")
    void reassignmentRefreshesOldAndNewBuckets() throws Exception {
        Prepared prepared = prepare("MOVE", false, false);
        assertThat(workloadRow(prepared.wardKey, 4011L, "DAY")).isNotNull();

        mockMvc.perform(post("/api/inpatient/v1/nursing-tasks/" + prepared.taskId + "/assign")
                        .header("Authorization", token("2010", RoleCode.HEAD_NURSE, prepared.wardId))
                        .header("Idempotency-Key", "idem-t3b-move-re")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"nurseId\":\"4012\",\"shiftCode\":\"EVENING\",\"comment\":\"班次调整改派\",\"version\":" + prepared.version + "}"))
                .andExpect(status().isOk());

        assertThat(count(
                "SELECT COUNT(*) FROM nurse_workload_daily WHERE ward_id = ? AND nurse_id = 4011 AND shift_code = 'DAY'",
                prepared.wardKey
        )).isZero();
        WorkloadRow moved = workloadRow(prepared.wardKey, 4012L, "EVENING");
        assertThat(moved).isNotNull();
        assertThat(moved.pending()).isEqualTo(1);
        assertThat(moved.completed()).isZero();
    }

    @Test
    @DisplayName("并发查询同一天工作量只读预览不写库且计数一致")
    void concurrentWorkloadReadsDoNotDuplicateRows() throws Exception {
        Prepared prepared = prepare("RACE", false, false);
        jdbcTemplate.update("DELETE FROM nurse_workload_daily WHERE ward_id = ?", prepared.wardKey);
        String nurse = token("2011", RoleCode.NURSE, prepared.wardId);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<MvcResult> left = pool.submit(() -> raceWorkload(nurse, prepared.wardId, ready, start));
            Future<MvcResult> right = pool.submit(() -> raceWorkload(nurse, prepared.wardId, ready, start));
            ready.await();
            start.countDown();
            MvcResult leftResult = left.get();
            MvcResult rightResult = right.get();
            assertOk(leftResult);
            assertOk(rightResult);
            // GET 只读预览：响应计数正确（待办 1 / 总计 1），并发读不落库、不产生重复行。
            for (MvcResult result : List.of(leftResult, rightResult)) {
                var rows = objectMapper.readTree(result.getResponse().getContentAsString()).path("data");
                assertThat(rows.size()).isEqualTo(1);
                assertThat(rows.get(0).path("nurseId").asText()).isEqualTo("4011");
                assertThat(rows.get(0).path("taskPending").asInt()).isEqualTo(1);
                assertThat(rows.get(0).path("taskTotal").asInt()).isEqualTo(1);
            }
        } finally {
            pool.shutdownNow();
        }
        assertThat(count("SELECT COUNT(*) FROM nurse_workload_daily WHERE ward_id = ?", prepared.wardKey)).isZero();
    }

    @Test
    @DisplayName("同一医嘱的两条计划先后完成时医嘱进入已完成")
    void sequentialPlanCompletionCompletesOrder() throws Exception {
        Prepared prepared = prepare("SEQ1", false, true);
        TaskRef second = otherTask(prepared);
        second = assignAndStart(prepared, second, "seq1");
        mockMvc.perform(post("/api/inpatient/v1/nursing-tasks/" + prepared.taskId + "/complete")
                        .header("Authorization", token("2011", RoleCode.NURSE, prepared.wardId))
                        .header("Idempotency-Key", "idem-t3b-seq1-a")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"COMPLETED\",\"note\":\"第一顿\",\"version\":" + prepared.version + "}"))
                .andExpect(status().isOk());
        assertThat(text("SELECT status FROM inpatient_order WHERE id = ?", prepared.orderKey)).isEqualTo("ACTIVE");

        mockMvc.perform(post("/api/inpatient/v1/nursing-tasks/" + second.taskId + "/complete")
                        .header("Authorization", token("2011", RoleCode.NURSE, prepared.wardId))
                        .header("Idempotency-Key", "idem-t3b-seq1-b")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"COMPLETED\",\"note\":\"第二顿\",\"version\":" + second.version + "}"))
                .andExpect(status().isOk());
        assertThat(text("SELECT status FROM inpatient_order WHERE id = ?", prepared.orderKey)).isEqualTo("COMPLETED");
    }

    @Test
    @DisplayName("同一医嘱的两条计划并发完成时医嘱仍进入已完成")
    void concurrentPlanCompletionCompletesOrder() throws Exception {
        Prepared prepared = prepare("CON2", false, true);
        TaskRef second = assignAndStart(prepared, otherTask(prepared), "con2");
        String nurse = token("2011", RoleCode.NURSE, prepared.wardId);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<MvcResult> left = pool.submit(() -> raceComplete(
                    nurse, prepared.taskId, prepared.version, "idem-t3b-con2-a", ready, start));
            Future<MvcResult> right = pool.submit(() -> raceComplete(
                    nurse, second.taskId, second.version, "idem-t3b-con2-b", ready, start));
            ready.await();
            start.countDown();
            assertOk(left.get());
            assertOk(right.get());
        } finally {
            pool.shutdownNow();
        }
        assertThat(text("SELECT status FROM inpatient_order WHERE id = ?", prepared.orderKey)).isEqualTo("COMPLETED");
        assertThat(jdbcTemplate.queryForList(
                "SELECT status FROM order_execution_plan WHERE order_id = ?",
                String.class,
                prepared.orderKey
        )).containsExactlyInAnyOrder("EXECUTED", "EXECUTED");
    }

    @Test
    @DisplayName("未开始任务完成与同一医嘱停嘱并发时不出现死锁或 500")
    void unstartedCompleteDoesNotDeadlockWithStop() throws Exception {
        raceAgainstStop("ST", false);
    }

    @Test
    @DisplayName("未开始任务跳过与同一医嘱停嘱并发时不出现死锁或 500")
    void unstartedSkipDoesNotDeadlockWithStop() throws Exception {
        raceAgainstStop("SK", true);
    }

    private void raceAgainstStop(String tag, boolean skip) throws Exception {
        Prepared prepared = prepare(tag, false, false);
        String nurse = token("2011", RoleCode.NURSE, prepared.wardId);
        String doctor = token("2001", RoleCode.RESIDENT, null);
        int orderVersion = number("SELECT version FROM inpatient_order WHERE id = ?", prepared.orderKey);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        MvcResult nursingResult;
        MvcResult stopResult;
        try {
            String nursingKey = "idem-t3b-" + tag + "-nur";
            Future<MvcResult> nursing = pool.submit(() -> skip
                    ? raceSkip(nurse, prepared.taskId, prepared.version, nursingKey, ready, start)
                    : raceComplete(nurse, prepared.taskId, prepared.version, nursingKey, ready, start));
            Future<MvcResult> stopping = pool.submit(() -> raceStop(
                    doctor,
                    Long.toString(prepared.orderKey),
                    orderVersion,
                    "idem-t3b-" + tag + "-stop",
                    ready,
                    start
            ));
            ready.await();
            start.countDown();
            nursingResult = nursing.get(30, TimeUnit.SECONDS);
            stopResult = stopping.get(30, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
        assertAcceptable(nursingResult);
        assertAcceptable(stopResult);
        assertThat(nursingResult.getResponse().getStatus() == 200 || stopResult.getResponse().getStatus() == 200)
                .withFailMessage(nursingResult.getResponse().getContentAsString()
                        + "\n"
                        + stopResult.getResponse().getContentAsString())
                .isTrue();
        if (nursingResult.getResponse().getStatus() == 200) {
            assertThat(objectMapper.readTree(nursingResult.getResponse().getContentAsString())
                    .path("data").path("assignedNurseName").asText()).isNotBlank();
        } else {
            retryNursing(prepared, nurse, tag, skip);
        }
        if (stopResult.getResponse().getStatus() != 200) {
            retryStop(prepared, doctor, tag);
        }
        assertThat(text("SELECT status FROM inpatient_order WHERE id = ?", prepared.orderKey)).isEqualTo("STOPPED");
        assertThat(text("SELECT status FROM execution_task WHERE id = ?", prepared.taskKey))
                .isIn("COMPLETED", "SKIPPED", "CANCELLED");
    }

    private void retryNursing(Prepared prepared, String nurse, String tag, boolean skip) throws Exception {
        String status = text("SELECT status FROM execution_task WHERE id = ?", prepared.taskKey);
        int version = number("SELECT version FROM execution_task WHERE id = ?", prepared.taskKey);
        String path = skip ? "/skip" : "/complete";
        String body = skip
                ? "{\"reason\":\"重试跳过\",\"version\":" + version + "}"
                : "{\"status\":\"COMPLETED\",\"note\":\"重试完成\",\"version\":" + version + "}";
        MvcResult retry = mockMvc.perform(post("/api/inpatient/v1/nursing-tasks/" + prepared.taskId + path)
                        .header("Authorization", nurse)
                        .header("Idempotency-Key", "idem-t3b-" + tag + "-nur2")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andReturn();
        if (NursingRules.SUBMITTABLE.contains(status)) {
            assertOk(retry);
            return;
        }
        assertAcceptable(retry);
    }

    private void retryStop(Prepared prepared, String doctor, String tag) throws Exception {
        String status = text("SELECT status FROM inpatient_order WHERE id = ?", prepared.orderKey);
        int version = number("SELECT version FROM inpatient_order WHERE id = ?", prepared.orderKey);
        MvcResult retry = mockMvc.perform(post("/api/inpatient/v1/orders/" + prepared.orderKey + "/stop")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-t3b-" + tag + "-stop2")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"重试停嘱\",\"version\":" + version + "}"))
                .andReturn();
        if ("ACTIVE".equals(status)) {
            assertOk(retry);
            return;
        }
        assertAcceptable(retry);
    }

    private Prepared prepare(String tag, boolean highRisk, boolean start) throws Exception {
        String admin = token("9001", RoleCode.ADMIN, null);
        String doctor = token("2001", RoleCode.RESIDENT, null);
        String headNurse = token("2010", RoleCode.HEAD_NURSE, null);
        Admitted admitted = admit(admin, doctor, headNurse, tag);
        String wardNurse = token("2010", RoleCode.HEAD_NURSE, admitted.wardId);
        String nurse = token("2011", RoleCode.NURSE, admitted.wardId);
        MvcResult created = mockMvc.perform(post("/api/inpatient/v1/encounters/" + admitted.encounterId + "/orders")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-t3b-" + tag + "-new")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "orderType": "LONG",
                                  "startTime": "2026-12-20T01:00:00Z",
                                  "source": "MANUAL",
                                  "items": [
                                    {
                                      "itemType": "DRUG",
                                      "itemCode": "DRUG-T3B-%s",
                                      "itemName": "T3B护理药%s",
                                      "quantity": 1.000,
                                      "unit": "瓶",
                                      "unitPrice": 10.00,
                                      "frequencyCode": "BID",
                                      "routeCode": "IVGTT",
                                      "durationDays": 1,
                                      "highRisk": %s
                                    }
                                  ]
                                }
                                """.formatted(tag, tag, highRisk)))
                .andExpect(status().isCreated())
                .andReturn();
        String orderId = objectMapper.readTree(created.getResponse().getContentAsString()).path("data").path("orderId").asText();
        mockMvc.perform(post("/api/inpatient/v1/orders/" + orderId + "/submit")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-t3b-" + tag + "-sub")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":0}"))
                .andExpect(status().isOk());
        mockMvc.perform(post("/api/inpatient/v1/orders/" + orderId + "/verify")
                        .header("Authorization", nurse)
                        .header("Idempotency-Key", "idem-t3b-" + tag + "-ver")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":1}"))
                .andExpect(status().isOk());
        MvcResult queue = mockMvc.perform(get("/api/inpatient/v1/wards/" + admitted.wardId + "/nursing-tasks")
                        .header("Authorization", wardNurse)
                        .param("date", "2026-12-20")
                        .param("status", "PENDING"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items", org.hamcrest.Matchers.hasSize(2)))
                .andReturn();
        var items = objectMapper.readTree(queue.getResponse().getContentAsString()).path("data").path("items");
        String taskId = items.get(0).path("taskId").asText();
        String planId = items.get(0).path("planId").asText();
        int version = items.get(0).path("version").asInt();
        MvcResult assigned = mockMvc.perform(post("/api/inpatient/v1/nursing-tasks/" + taskId + "/assign")
                        .header("Authorization", wardNurse)
                        .header("Idempotency-Key", "idem-t3b-" + tag + "-asg")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"nurseId\":\"4011\",\"shiftCode\":\"DAY\",\"version\":" + version + "}"))
                .andExpect(status().isOk())
                .andReturn();
        version = objectMapper.readTree(assigned.getResponse().getContentAsString()).path("data").path("version").asInt();
        if (start) {
            MvcResult started = mockMvc.perform(post("/api/inpatient/v1/nursing-tasks/" + taskId + "/start")
                            .header("Authorization", nurse)
                            .header("Idempotency-Key", "idem-t3b-" + tag + "-sta")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"version\":" + version + "}"))
                    .andExpect(status().isOk())
                    .andReturn();
            version = objectMapper.readTree(started.getResponse().getContentAsString()).path("data").path("version").asInt();
        }
        return new Prepared(
                admitted.wardId,
                Long.parseLong(admitted.wardId),
                taskId,
                Long.parseLong(taskId),
                Long.parseLong(planId),
                Long.parseLong(orderId),
                version
        );
    }

    private Admitted admit(String admin, String doctor, String headNurse, String tag) throws Exception {
        MvcResult roomType = mockMvc.perform(post("/api/inpatient/v1/config/room-types")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-t3b-rt-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"typeCode":"RT_T3B_%s","typeName":"护理规则房","bedCount":1,"dailyFee":80.00,"status":"ACTIVE"}
                                """.formatted(tag)))
                .andExpect(status().isCreated())
                .andReturn();
        String roomTypeId = objectMapper.readTree(roomType.getResponse().getContentAsString()).path("data").path("roomTypeId").asText();
        MvcResult ward = mockMvc.perform(post("/api/inpatient/v1/config/wards")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-t3b-ward-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"wardCode":"W-T3B-%s","wardName":"护理规则病区","departmentId":"1001","genderPolicy":"MIXED","isolationSupported":false,"status":"ACTIVE"}
                                """.formatted(tag)))
                .andExpect(status().isCreated())
                .andReturn();
        String wardId = objectMapper.readTree(ward.getResponse().getContentAsString()).path("data").path("wardId").asText();
        String roomNo = "8" + tag.substring(0, 2);
        mockMvc.perform(put("/api/inpatient/v1/config/wards/" + wardId + "/layout")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-t3b-lay-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"rooms":[{"roomNo":"%s","roomTypeId":"%s","floorNo":"8F","genderRestriction":"MIXED","isolationLevel":"NONE","beds":[{"bedCode":"%s-01","bedType":"STANDARD","status":"AVAILABLE"}]}]}
                                """.formatted(roomNo, roomTypeId, roomNo)))
                .andExpect(status().isOk());
        Long bedId = jdbcTemplate.queryForObject(
                "SELECT id FROM bed WHERE ward_id = ? AND bed_no = ?", Long.class, Long.parseLong(wardId), roomNo + "-01");
        MvcResult application = mockMvc.perform(post("/api/inpatient/v1/admission-applications")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-t3b-app-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"patientId":"10001","sourceType":"INTERNAL","targetDepartmentId":"1001","applicantDepartmentId":"1001","admissionReason":"T3B-NUR-%s"}
                                """.formatted(tag)))
                .andExpect(status().isCreated())
                .andReturn();
        String applicationId = objectMapper.readTree(application.getResponse().getContentAsString()).path("data").path("applicationId").asText();
        mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + applicationId + "/submit")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-t3b-appsub-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":0}"))
                .andExpect(status().isOk());
        MvcResult accepted = mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + applicationId + "/accept")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-t3b-acc-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"targetWardId\":\"" + wardId + "\"}"))
                .andExpect(status().isOk())
                .andReturn();
        String encounterId = objectMapper.readTree(accepted.getResponse().getContentAsString()).path("data").path("encounterId").asText();
        mockMvc.perform(post("/api/inpatient/v1/encounters/" + encounterId + "/admit")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-t3b-admit-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"bedId\":\"" + bedId + "\"}"))
                .andExpect(status().isOk());
        return new Admitted(wardId, encounterId);
    }

    private NursingCommandService service(OrderExecutionPlanMapper plans) {
        return new NursingCommandService(
                taskMapper,
                plans,
                orderMapper,
                chargeMapper,
                wardRepository,
                zoneMapper,
                workload,
                staffPort,
                nursePolicy,
                idempotencyGuard,
                objectMapper,
                sqlSession,
                clock,
                transactionManager
        );
    }

    private static OrderExecutionPlanMapper failingPlans(OrderExecutionPlanMapper delegate) {
        return (OrderExecutionPlanMapper) Proxy.newProxyInstance(
                OrderExecutionPlanMapper.class.getClassLoader(),
                new Class<?>[]{OrderExecutionPlanMapper.class},
                (proxy, method, args) -> {
                    if ("updateById".equals(method.getName())) {
                        throw new IllegalStateException("模拟执行登记写入失败");
                    }
                    try {
                        return args == null ? method.invoke(delegate) : method.invoke(delegate, args);
                    } catch (InvocationTargetException ex) {
                        Throwable cause = ex.getCause();
                        if (cause instanceof RuntimeException runtime) {
                            throw runtime;
                        }
                        if (cause instanceof Error error) {
                            throw error;
                        }
                        throw new IllegalStateException(cause);
                    }
                }
        );
    }

    private void deleteApplication(long applicationId) {
        jdbcTemplate.queryForList(
                "SELECT id FROM inpatient_encounter WHERE application_id = ?", Long.class, applicationId
        ).forEach(encounterId -> {
            jdbcTemplate.queryForList(
                    "SELECT id FROM inpatient_order WHERE encounter_id = ?", Long.class, encounterId
            ).forEach(orderId -> {
                List<Long> planIds = jdbcTemplate.queryForList(
                        "SELECT id FROM order_execution_plan WHERE order_id = ?", Long.class, orderId);
                for (Long planId : planIds) {
                    jdbcTemplate.update("DELETE FROM execution_task WHERE plan_id = ?", planId);
                    jdbcTemplate.update(
                            "DELETE FROM inpatient_charge_item WHERE source_type = 'ORDER_ITEM' AND source_id = ?",
                            planId
                    );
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

    private void runAs(String userId, RoleCode role, String wardId, Runnable action) {
        AuthenticatedActor actor = new AuthenticatedActor(
                userId, role.name().toLowerCase(), Set.of(role), Set.of(wardId), "1001", "JWT");
        SecurityContextHolder.getContext().setAuthentication(new ActorAuthenticationToken(actor));
        try {
            action.run();
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    private String token(String userId, RoleCode role, String wardId) {
        Set<String> wards = wardId == null ? Set.of("W01") : Set.of(wardId);
        return "Bearer " + jwtTokenService.issueToken(
                new AuthenticatedActor(userId, role.name().toLowerCase(), Set.of(role), wards, "1001", "JWT"),
                Duration.ofMinutes(30)
        );
    }

    private String text(String sql, long id) {
        return jdbcTemplate.queryForObject(sql, String.class, id);
    }

    private Integer number(String sql, long id) {
        return jdbcTemplate.queryForObject(sql, Integer.class, id);
    }

    private Long count(String sql, long id) {
        return jdbcTemplate.queryForObject(sql, Long.class, id);
    }

    private WorkloadRow workloadRow(long wardId, long nurseId, String shift) {
        List<WorkloadRow> rows = jdbcTemplate.query(
                """
                SELECT id, version, task_total, task_completed, task_pending
                FROM nurse_workload_daily
                WHERE ward_id = ? AND nurse_id = ? AND shift_code = ?
                """,
                (rs, rowNum) -> new WorkloadRow(
                        rs.getLong("id"),
                        rs.getInt("version"),
                        rs.getInt("task_total"),
                        rs.getInt("task_completed"),
                        rs.getInt("task_pending")
                ),
                wardId,
                nurseId,
                shift
        );
        if (rows.size() > 1) {
            throw new IllegalStateException("同一护士班次出现多行工作量");
        }
        return rows.isEmpty() ? null : rows.get(0);
    }

    private TaskRef otherTask(Prepared prepared) throws Exception {
        MvcResult queue = mockMvc.perform(get("/api/inpatient/v1/wards/" + prepared.wardId + "/nursing-tasks")
                        .header("Authorization", token("2010", RoleCode.HEAD_NURSE, prepared.wardId))
                        .param("date", "2026-12-20"))
                .andExpect(status().isOk())
                .andReturn();
        var items = objectMapper.readTree(queue.getResponse().getContentAsString()).path("data").path("items");
        for (var item : items) {
            if (!prepared.taskId.equals(item.path("taskId").asText())) {
                return new TaskRef(item.path("taskId").asText(), item.path("version").asInt(), item.path("planId").asText());
            }
        }
        throw new IllegalStateException("没有第二条护理任务");
    }

    private TaskRef assignAndStart(Prepared prepared, TaskRef task, String tag) throws Exception {
        MvcResult assigned = mockMvc.perform(post("/api/inpatient/v1/nursing-tasks/" + task.taskId + "/assign")
                        .header("Authorization", token("2010", RoleCode.HEAD_NURSE, prepared.wardId))
                        .header("Idempotency-Key", "idem-t3b-" + tag + "-asg2")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"nurseId\":\"4011\",\"shiftCode\":\"DAY\",\"version\":" + task.version + "}"))
                .andExpect(status().isOk())
                .andReturn();
        int version = objectMapper.readTree(assigned.getResponse().getContentAsString()).path("data").path("version").asInt();
        MvcResult started = mockMvc.perform(post("/api/inpatient/v1/nursing-tasks/" + task.taskId + "/start")
                        .header("Authorization", token("2011", RoleCode.NURSE, prepared.wardId))
                        .header("Idempotency-Key", "idem-t3b-" + tag + "-sta2")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":" + version + "}"))
                .andExpect(status().isOk())
                .andReturn();
        version = objectMapper.readTree(started.getResponse().getContentAsString()).path("data").path("version").asInt();
        return new TaskRef(task.taskId, version, task.planId);
    }

    private MvcResult raceWorkload(String nurse, String wardId, CountDownLatch ready, CountDownLatch start) throws Exception {
        ready.countDown();
        start.await();
        return mockMvc.perform(get("/api/inpatient/v1/wards/" + wardId + "/workload")
                        .header("Authorization", nurse)
                        .param("date", "2026-12-20"))
                .andReturn();
    }

    private MvcResult raceComplete(
            String nurse,
            String taskId,
            long version,
            String key,
            CountDownLatch ready,
            CountDownLatch start
    ) throws Exception {
        ready.countDown();
        start.await();
        return mockMvc.perform(post("/api/inpatient/v1/nursing-tasks/" + taskId + "/complete")
                        .header("Authorization", nurse)
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"COMPLETED\",\"note\":\"并发完成\",\"version\":" + version + "}"))
                .andReturn();
    }

    private MvcResult raceSkip(
            String nurse,
            String taskId,
            long version,
            String key,
            CountDownLatch ready,
            CountDownLatch start
    ) throws Exception {
        ready.countDown();
        start.await();
        return mockMvc.perform(post("/api/inpatient/v1/nursing-tasks/" + taskId + "/skip")
                        .header("Authorization", nurse)
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"并发跳过\",\"version\":" + version + "}"))
                .andReturn();
    }

    private MvcResult raceStop(
            String doctor,
            String orderId,
            long version,
            String key,
            CountDownLatch ready,
            CountDownLatch start
    ) throws Exception {
        ready.countDown();
        start.await();
        return mockMvc.perform(post("/api/inpatient/v1/orders/" + orderId + "/stop")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"并发停嘱\",\"version\":" + version + "}"))
                .andReturn();
    }

    private void assertAcceptable(MvcResult result) throws Exception {
        int status = result.getResponse().getStatus();
        String body = result.getResponse().getContentAsString();
        assertThat(status).withFailMessage(body).isIn(200, 409);
        if (status == 409) {
            int code = objectMapper.readTree(body).path("code").asInt();
            assertThat(code).withFailMessage(body).isIn(50005, 50007);
        }
    }

    private static void assertOk(MvcResult result) throws Exception {
        assertThat(result.getResponse().getStatus())
                .withFailMessage(result.getResponse().getContentAsString())
                .isEqualTo(200);
    }

    private record Admitted(String wardId, String encounterId) {
    }

    private record Prepared(
            String wardId,
            long wardKey,
            String taskId,
            long taskKey,
            long planKey,
            long orderKey,
            long version
    ) {
    }

    private record WorkloadRow(long id, int version, int total, int completed, int pending) {
    }

    private record TaskRef(String taskId, int version, String planId) {
    }
}
