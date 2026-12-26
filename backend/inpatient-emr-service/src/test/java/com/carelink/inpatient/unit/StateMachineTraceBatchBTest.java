package com.carelink.inpatient.unit;

import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.JwtTokenService;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.fasterxml.jackson.databind.ObjectMapper;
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
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 批次 B 文档偏差修复覆盖：D-08 出院类型门禁、D-09 取消后重开、D-10 自动停长期医嘱+出院任务、
 * D-11 WAIT_BED/SUMMARY_PENDING/PENDING_DISCHARGE、D-12 护理改派历史、D-13 医生分配主任确认/拒接、
 * D-14 质控退回限定与版本/签名失效、皮试执行侧门禁、D-18 qc_status 按 dueAt 刷新。
 * （D-17 归档令牌 5 分钟在 EmrArchiveService.tokenHeld，靠既有归档契约测试回归。）
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Transactional
class StateMachineTraceBatchBTest {

    private static final AtomicLong SEQ = new AtomicLong(System.nanoTime() % 1_000_000_000L);

    @Autowired private MockMvc mockMvc;
    @Autowired private JwtTokenService jwtTokenService;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JdbcTemplate jdbcTemplate;

    private String token(String userId, RoleCode role, String wardScope) {
        return "Bearer " + jwtTokenService.issueToken(
                new AuthenticatedActor(userId, role.name().toLowerCase(), Set.of(role),
                        Set.of(wardScope), "1001", "JWT"),
                Duration.ofMinutes(30));
    }

    private long nextId() {
        return 9_200_000_000_000L + SEQ.incrementAndGet();
    }

    private String tag() {
        return "B" + SEQ.incrementAndGet();
    }

    private record Ctx(long encounterId, long wardId, String wardCode) {
    }

    private Ctx seedEncounter(String status) {
        String t = tag();
        long roomTypeId = nextId();
        jdbcTemplate.update("INSERT INTO room_type (id,type_code,type_name,bed_count,daily_fee,status) VALUES (?,?,?,?,?,?)",
                roomTypeId, "RT" + t, "批次B房型", 2, 80, "ACTIVE");
        long wardId = nextId();
        String wardCode = "W" + t;
        jdbcTemplate.update("INSERT INTO ward (id,ward_code,ward_name,department_id,gender_policy,isolation_supported,status) VALUES (?,?,?,?,?,?,?)",
                wardId, wardCode, "批次B病区", 1001, "MIXED", 1, "ACTIVE");
        long roomId = nextId();
        jdbcTemplate.update("INSERT INTO room (id,ward_id,room_no,room_type_id,gender_restriction,isolation_level,status) VALUES (?,?,?,?,?,?,?)",
                roomId, wardId, "902", roomTypeId, "MIXED", "NONE", "ACTIVE");
        long bedId = nextId();
        jdbcTemplate.update("INSERT INTO bed (id,ward_id,room_id,bed_no,status) VALUES (?,?,?,?,?)",
                bedId, wardId, roomId, "902-01", "OCCUPIED");
        long appId = nextId();
        jdbcTemplate.update("INSERT INTO inpatient_application (id,apply_no,patient_id,source_type,applicant_doctor_id,"
                        + "applicant_department_id,target_department_id,admission_reason,status) VALUES (?,?,?,?,?,?,?,?,?)",
                appId, "ZYSQ" + t, 10001, "INTERNAL", 3001, 1001, 1001, "批次B", "ADMITTED");
        long encounterId = nextId();
        jdbcTemplate.update("INSERT INTO inpatient_encounter (id,inpatient_no,application_id,patient_id,admitting_department_id,"
                        + "ward_id,room_id,bed_id,admission_type,status,severity) VALUES (?,?,?,?,?,?,?,?,?,?,?)",
                encounterId, "IP" + t, appId, 10001, 1001, wardId, roomId, bedId, "ELECTIVE", status, "STABLE");
        jdbcTemplate.update("UPDATE bed SET current_encounter_id = ? WHERE id = ?", encounterId, bedId);
        return new Ctx(encounterId, wardId, wardCode);
    }

    private String scalar(String sql, Object... args) {
        Object v = jdbcTemplate.queryForObject(sql, Object.class, args);
        return v == null ? null : v.toString();
    }

    private long count(String sql, Object... args) {
        Long v = jdbcTemplate.queryForObject(sql, Long.class, args);
        return v == null ? 0 : v;
    }

    private MvcResult initiate(Ctx ctx, String doctor, String body, String key) throws Exception {
        return mockMvc.perform(post("/api/inpatient/v1/encounters/" + ctx.encounterId() + "/discharge")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andReturn();
    }

    @Test
    @DisplayName("D-08 出院类型门禁：未回随访缺责任人/自动离院缺告知书/死亡缺原因/非法类型均拒绝，合规落类型")
    void dischargeTypeGates() throws Exception {
        Ctx ctx = seedEncounter("IN_HOSPITAL");
        String doctor = token("2001", RoleCode.RESIDENT, ctx.wardCode());
        String t = tag();

        mockMvc.perform(post("/api/inpatient/v1/encounters/" + ctx.encounterId() + "/discharge")
                        .header("Authorization", doctor).header("Idempotency-Key", "b-d08-a-" + t)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"dischargeType\":\"PENDING_LAB\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message", containsString("随访责任人")));
        mockMvc.perform(post("/api/inpatient/v1/encounters/" + ctx.encounterId() + "/discharge")
                        .header("Authorization", doctor).header("Idempotency-Key", "b-d08-b-" + t)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"dischargeType\":\"AGAINST_ADVICE\",\"reason\":\"患者坚持离院\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message", containsString("告知书")));
        mockMvc.perform(post("/api/inpatient/v1/encounters/" + ctx.encounterId() + "/discharge")
                        .header("Authorization", doctor).header("Idempotency-Key", "b-d08-c-" + t)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"dischargeType\":\"DEATH\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message", containsString("死亡")));
        mockMvc.perform(post("/api/inpatient/v1/encounters/" + ctx.encounterId() + "/discharge")
                        .header("Authorization", doctor).header("Idempotency-Key", "b-d08-d-" + t)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"dischargeType\":\"ESCAPED\"}"))
                .andExpect(status().isBadRequest());

        MvcResult ok = initiate(ctx, doctor,
                "{\"dischargeType\":\"PENDING_LAB\",\"followUpOwner\":\"王建军\",\"followUpPhone\":\"13800000000\"}",
                "b-d08-ok-" + t);
        assertThat(ok.getResponse().getStatus()).isEqualTo(201);
        assertThat(objectMapper.readTree(ok.getResponse().getContentAsString()).path("data").path("dischargeType").asText())
                .isEqualTo("PENDING_LAB");
        assertThat(scalar("SELECT follow_up_owner FROM inpatient_discharge WHERE encounter_id = ?", ctx.encounterId()))
                .isEqualTo("王建军");
        // D-11 发起即 SUMMARY_PENDING + 住院 PENDING_DISCHARGE
        assertThat(scalar("SELECT status FROM inpatient_discharge WHERE encounter_id = ?", ctx.encounterId()))
                .isEqualTo("SUMMARY_PENDING");
        assertThat(scalar("SELECT status FROM inpatient_encounter WHERE id = ?", ctx.encounterId()))
                .isEqualTo("PENDING_DISCHARGE");
    }

    @Test
    @DisplayName("D-09/D-10/D-11 发起自动停长期医嘱+生成出院任务，取消回在院，取消后可重新发起且留痕")
    void dischargeStopOrdersTasksCancelReopen() throws Exception {
        Ctx ctx = seedEncounter("IN_HOSPITAL");
        String doctor = token("2001", RoleCode.RESIDENT, ctx.wardCode());
        String t = tag();
        long orderId = nextId();
        jdbcTemplate.update("INSERT INTO inpatient_order (id,order_no,encounter_id,doctor_id,order_type,status,source,start_time) "
                        + "VALUES (?,?,?,?,?,?,?,CURRENT_TIMESTAMP)",
                orderId, "ORD" + t, ctx.encounterId(), 3001, "LONG", "ACTIVE", "MANUAL");
        long itemId = nextId();
        jdbcTemplate.update("INSERT INTO order_item (id,order_id,item_type,item_code,item_name,quantity,unit,unit_price,amount,status) "
                        + "VALUES (?,?,?,?,?,?,?,?,?,?)",
                itemId, orderId, "DRUG", "XY-ASP102", "阿司匹林", 1, "片", 10, 10, "ACTIVE");
        long planId = nextId();
        jdbcTemplate.update("INSERT INTO order_execution_plan (id,order_id,order_item_id,plan_date,planned_time,sequence_no,status) "
                        + "VALUES (?,?,?,CURRENT_DATE,CURRENT_TIMESTAMP,1,?)",
                planId, orderId, itemId, "TASK_CREATED");
        long taskId = nextId();
        jdbcTemplate.update("INSERT INTO execution_task (id,plan_id,encounter_id,ward_id,task_type,title,planned_at,status,points) "
                        + "VALUES (?,?,?,?,?,?,CURRENT_TIMESTAMP,?,1)",
                taskId, planId, ctx.encounterId(), ctx.wardId(), "MEDICATION", "阿司匹林给药", "PENDING");
        jdbcTemplate.update("INSERT INTO inpatient_charge_item (id,charge_key,encounter_id,source_type,source_id,item_code,item_name,"
                        + "quantity,unit_price,amount,charge_date,status) VALUES (?,?,?,?,?,?,?,?,?,?,CURRENT_DATE,?)",
                nextId(), "CHG-" + t, ctx.encounterId(), "ORDER_ITEM", planId, "XY-ASP102", "阿司匹林", 1, 10, 10, "UNBILLED");

        MvcResult ok = initiate(ctx, doctor, "{\"dischargeType\":\"IMPROVED\"}", "b-d10-init-" + t);
        assertThat(ok.getResponse().getStatus()).isEqualTo(201);
        String dischargeId = objectMapper.readTree(ok.getResponse().getContentAsString())
                .path("data").path("dischargeId").asText();
        assertThat(scalar("SELECT status FROM inpatient_order WHERE id = ?", orderId)).isEqualTo("STOPPED");
        assertThat(scalar("SELECT stop_reason FROM inpatient_order WHERE id = ?", orderId)).contains("自动停长期医嘱");
        assertThat(scalar("SELECT status FROM order_execution_plan WHERE id = ?", planId)).isEqualTo("CANCELLED");
        assertThat(scalar("SELECT status FROM execution_task WHERE id = ?", taskId)).isEqualTo("CANCELLED");
        assertThat(scalar("SELECT status FROM inpatient_charge_item WHERE encounter_id = ?", ctx.encounterId()))
                .isEqualTo("VOID");
        assertThat(count("SELECT COUNT(*) FROM execution_task WHERE encounter_id = ? AND plan_id IS NULL AND status = 'PENDING'",
                ctx.encounterId())).isEqualTo(3);

        long version = Long.parseLong(scalar("SELECT version FROM inpatient_discharge WHERE id = ?", Long.parseLong(dischargeId)));
        mockMvc.perform(post("/api/inpatient/v1/discharges/" + dischargeId + "/cancel")
                        .header("Authorization", doctor).header("Idempotency-Key", "b-d09-cancel-" + t)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"病情变化暂缓出院\",\"version\":" + version + "}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("CANCELLED")));
        assertThat(scalar("SELECT status FROM inpatient_encounter WHERE id = ?", ctx.encounterId()))
                .isEqualTo("IN_HOSPITAL");
        assertThat(count("SELECT COUNT(*) FROM execution_task WHERE encounter_id = ? AND plan_id IS NULL AND status = 'PENDING'",
                ctx.encounterId())).isZero();

        MvcResult reopened = initiate(ctx, doctor, "{\"dischargeType\":\"WITH_MEDS\"}", "b-d09-reopen-" + t);
        assertThat(reopened.getResponse().getStatus()).isEqualTo(201);
        var data = objectMapper.readTree(reopened.getResponse().getContentAsString()).path("data");
        assertThat(data.path("dischargeId").asText()).isEqualTo(dischargeId);
        assertThat(data.path("status").asText()).isEqualTo("SUMMARY_PENDING");
        assertThat(data.path("dischargeType").asText()).isEqualTo("WITH_MEDS");
        assertThat(scalar("SELECT reopen_count FROM inpatient_discharge WHERE id = ?", Long.parseLong(dischargeId)))
                .isEqualTo("1");
        assertThat(scalar("SELECT last_cancel_reason FROM inpatient_discharge WHERE id = ?", Long.parseLong(dischargeId)))
                .isEqualTo("病情变化暂缓出院");
        assertThat(count("SELECT COUNT(*) FROM execution_task WHERE encounter_id = ? AND plan_id IS NULL AND status = 'PENDING'",
                ctx.encounterId())).isEqualTo(3);
    }

    @Test
    @DisplayName("D-11 申请接收未预留床位落 WAIT_BED，分床后回 ACCEPTED")
    void applicationWaitBed() throws Exception {
        Ctx ctx = seedEncounter("PRE_ADMISSION");
        // seedEncounter 的申请为 ADMITTED，另造 SUBMITTED 申请走接收
        String t = tag();
        long appId = nextId();
        jdbcTemplate.update("INSERT INTO inpatient_application (id,apply_no,patient_id,source_type,applicant_doctor_id,"
                        + "applicant_department_id,target_department_id,admission_reason,status) VALUES (?,?,?,?,?,?,?,?,?)",
                appId, "ZYSQ" + t, 10002, "INTERNAL", 3001, 1001, 1001, "批次B待床", "SUBMITTED");
        String headNurse = token("2010", RoleCode.HEAD_NURSE, ctx.wardCode());
        MvcResult accepted = mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/accept")
                        .header("Authorization", headNurse).header("Idempotency-Key", "b-d11-acc-" + t)
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("WAIT_BED")))
                .andReturn();
        String encounterId = objectMapper.readTree(accepted.getResponse().getContentAsString())
                .path("data").path("encounterId").asText();
        assertThat(scalar("SELECT status FROM inpatient_application WHERE id = ?", appId)).isEqualTo("WAIT_BED");

        long bedId = nextId();
        long roomId = Long.parseLong(scalar("SELECT room_id FROM inpatient_encounter WHERE id = ?", ctx.encounterId()));
        jdbcTemplate.update("INSERT INTO bed (id,ward_id,room_id,bed_no,status) VALUES (?,?,?,?,?)",
                bedId, ctx.wardId(), roomId, "902-02", "AVAILABLE");
        mockMvc.perform(post("/api/inpatient/v1/encounters/" + encounterId + "/bed-assignments")
                        .header("Authorization", headNurse).header("Idempotency-Key", "b-d11-bed-" + t)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"bedId\":\"" + bedId + "\"}"))
                .andExpect(status().is2xxSuccessful());
        assertThat(scalar("SELECT status FROM inpatient_application WHERE id = ?", appId)).isEqualTo("ACCEPTED");
    }

    @Test
    @DisplayName("D-12 改派必填原因且历史落库；皮试阳性/待检执行侧拦截，阴性放行")
    void nursingReassignHistoryAndSkinGate() throws Exception {
        Ctx ctx = seedEncounter("IN_HOSPITAL");
        String t = tag();
        long orderId = nextId();
        jdbcTemplate.update("INSERT INTO inpatient_order (id,order_no,encounter_id,doctor_id,order_type,status,source,start_time) "
                        + "VALUES (?,?,?,?,?,?,?,CURRENT_TIMESTAMP)",
                orderId, "ORD" + t, ctx.encounterId(), 3001, "STAT", "ACTIVE", "MANUAL");
        long itemId = nextId();
        jdbcTemplate.update("INSERT INTO order_item (id,order_id,item_type,item_code,item_name,quantity,unit,unit_price,amount,status,"
                        + "skin_test_required,skin_test_result) VALUES (?,?,?,?,?,?,?,?,?,?,?,?)",
                itemId, orderId, "DRUG", "XY-CRO118", "注射用头孢曲松钠", 1, "支", 10, 10, "ACTIVE", 1, "POSITIVE");
        long planId = nextId();
        jdbcTemplate.update("INSERT INTO order_execution_plan (id,order_id,order_item_id,plan_date,planned_time,sequence_no,status) "
                        + "VALUES (?,?,?,CURRENT_DATE,CURRENT_TIMESTAMP,1,?)",
                planId, orderId, itemId, "TASK_CREATED");
        long taskId = nextId();
        jdbcTemplate.update("INSERT INTO execution_task (id,plan_id,encounter_id,ward_id,task_type,title,assigned_nurse_id,shift_code,"
                        + "planned_at,status,points) VALUES (?,?,?,?,?,?,?,?,CURRENT_TIMESTAMP,?,1)",
                taskId, planId, ctx.encounterId(), ctx.wardId(), "MEDICATION", "头孢曲松给药", 4011, "DAY", "ASSIGNED");
        String headNurse = token("2010", RoleCode.HEAD_NURSE, ctx.wardCode());
        String nurse = token("2011", RoleCode.NURSE, ctx.wardCode());

        // 改派无原因拒绝
        mockMvc.perform(post("/api/inpatient/v1/nursing-tasks/" + taskId + "/assign")
                        .header("Authorization", headNurse).header("Idempotency-Key", "b-d12-noreason-" + t)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"nurseId\":\"4012\",\"shiftCode\":\"EVENING\",\"version\":0}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message", containsString("改派原因")));
        // 改派有原因落历史
        mockMvc.perform(post("/api/inpatient/v1/nursing-tasks/" + taskId + "/assign")
                        .header("Authorization", headNurse).header("Idempotency-Key", "b-d12-ok-" + t)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"nurseId\":\"4012\",\"shiftCode\":\"EVENING\",\"comment\":\"夜班人力调整\",\"version\":0}"))
                .andExpect(status().isOk());
        assertThat(scalar("SELECT from_nurse_id FROM nursing_task_reassign_history WHERE task_id = ?", taskId))
                .isEqualTo("4011");
        assertThat(scalar("SELECT to_nurse_id FROM nursing_task_reassign_history WHERE task_id = ?", taskId))
                .isEqualTo("4012");
        assertThat(scalar("SELECT reason FROM nursing_task_reassign_history WHERE task_id = ?", taskId))
                .isEqualTo("夜班人力调整");
        assertThat(scalar("SELECT operator_id FROM nursing_task_reassign_history WHERE task_id = ?", taskId))
                .isEqualTo("2010");

        // 皮试阳性：执行护士（4012 账号 2012）开始任务被拦截
        String nurse4012 = token("2012", RoleCode.NURSE, ctx.wardCode());
        long taskVersion = Long.parseLong(scalar("SELECT version FROM execution_task WHERE id = ?", taskId));
        mockMvc.perform(post("/api/inpatient/v1/nursing-tasks/" + taskId + "/start")
                        .header("Authorization", nurse4012).header("Idempotency-Key", "b-skin-pos-" + t)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":" + taskVersion + "}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message", containsString("皮试阳性")));
        // 待检同样拦截
        jdbcTemplate.update("UPDATE order_item SET skin_test_result = NULL WHERE id = ?", itemId);
        mockMvc.perform(post("/api/inpatient/v1/nursing-tasks/" + taskId + "/start")
                        .header("Authorization", nurse4012).header("Idempotency-Key", "b-skin-pending-" + t)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":" + taskVersion + "}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message", containsString("皮试待检")));
        // 阴性放行
        jdbcTemplate.update("UPDATE order_item SET skin_test_result = 'NEGATIVE' WHERE id = ?", itemId);
        mockMvc.perform(post("/api/inpatient/v1/nursing-tasks/" + taskId + "/start")
                        .header("Authorization", nurse4012).header("Idempotency-Key", "b-skin-neg-" + t)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":" + taskVersion + "}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("IN_PROGRESS")));
        assertThat(nurse).isNotBlank();
    }

    @Test
    @DisplayName("D-13 分配 PENDING 主任确认后生效；拒接留痕后重新分配")
    void doctorAssignmentPendingConfirmReject() throws Exception {
        Ctx ctx = seedEncounter("IN_HOSPITAL");
        String t = tag();
        String headNurse = token("2010", RoleCode.HEAD_NURSE, ctx.wardCode());
        String chief = token("2004", RoleCode.CHIEF, ctx.wardCode());
        String attending = token("2003", RoleCode.ATTENDING, ctx.wardCode());

        MvcResult assigned = mockMvc.perform(post("/api/inpatient/v1/encounters/" + ctx.encounterId() + "/doctor-assignments")
                        .header("Authorization", headNurse).header("Idempotency-Key", "b-d13-assign-" + t)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"doctorId\":\"3003\",\"role\":\"ATTENDING\",\"reason\":\"专科对口\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.status", is("PENDING")))
                .andReturn();
        var a1 = objectMapper.readTree(assigned.getResponse().getContentAsString()).path("data");
        // 确认前住院记录责任医生未同步
        assertThat(scalar("SELECT attending_doctor_id FROM inpatient_encounter WHERE id = ?", ctx.encounterId()))
                .isNull();
        // 非主任不能确认
        mockMvc.perform(post("/api/inpatient/v1/doctor-assignments/" + a1.path("assignmentId").asText() + "/confirm")
                        .header("Authorization", headNurse).header("Idempotency-Key", "b-d13-confirm-forbid-" + t)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":" + a1.path("version").asLong() + "}"))
                .andExpect(status().isForbidden());
        // 被分配医生拒接（原因必填）
        mockMvc.perform(post("/api/inpatient/v1/doctor-assignments/" + a1.path("assignmentId").asText() + "/reject")
                        .header("Authorization", attending).header("Idempotency-Key", "b-d13-reject-noreason-" + t)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":" + a1.path("version").asLong() + "}"))
                .andExpect(status().isBadRequest());
        mockMvc.perform(post("/api/inpatient/v1/doctor-assignments/" + a1.path("assignmentId").asText() + "/reject")
                        .header("Authorization", attending).header("Idempotency-Key", "b-d13-reject-" + t)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"本周门诊排班冲突\",\"version\":" + a1.path("version").asLong() + "}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("REJECTED")))
                .andExpect(jsonPath("$.data.rejectReason", is("本周门诊排班冲突")));

        // 重新分配 + 主任确认生效
        MvcResult reassigned = mockMvc.perform(post("/api/inpatient/v1/encounters/" + ctx.encounterId() + "/doctor-assignments")
                        .header("Authorization", headNurse).header("Idempotency-Key", "b-d13-reassign-" + t)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"doctorId\":\"3004\",\"role\":\"ATTENDING\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.status", is("PENDING")))
                .andReturn();
        var a2 = objectMapper.readTree(reassigned.getResponse().getContentAsString()).path("data");
        mockMvc.perform(post("/api/inpatient/v1/doctor-assignments/" + a2.path("assignmentId").asText() + "/confirm")
                        .header("Authorization", chief).header("Idempotency-Key", "b-d13-confirm-" + t)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":" + a2.path("version").asLong() + "}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("ACTIVE")))
                .andExpect(jsonPath("$.data.confirmedBy", is("2004")));
        assertThat(scalar("SELECT attending_doctor_id FROM inpatient_encounter WHERE id = ?", ctx.encounterId()))
                .isEqualTo("3004");
        // 历史含 REJECTED + ACTIVE
        mockMvc.perform(get("/api/inpatient/v1/encounters/" + ctx.encounterId() + "/doctor-assignments")
                        .header("Authorization", headNurse))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()", is(2)));
    }

    @Test
    @DisplayName("D-14 质控退回限定已签/已归档，版本 SUPERSEDED + 签名 REVOKED；D-18 qc_status 按 dueAt 刷新")
    void qcReturnGateAndQcStatus() throws Exception {
        Ctx ctx = seedEncounter("IN_HOSPITAL");
        String t = tag();
        String qc = token("8001", RoleCode.QC_OFFICER, ctx.wardCode());
        long recordId = nextId();
        long versionId = nextId();
        jdbcTemplate.update("INSERT INTO emr_record (id,record_no,encounter_id,patient_id,emr_category,record_type,title,"
                        + "author_doctor_id,department_id,status,current_version_id,review_stage,due_at,qc_status,record_date,template_id,template_version) "
                        + "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,CURRENT_DATE,900001,'1.0')",
                recordId, "EMR" + t, ctx.encounterId(), 10001, "INPATIENT", "DAILY_COURSE", "日常病程",
                3001, 1001, "DRAFT", versionId, "RESIDENT_DRAFT",
                java.sql.Timestamp.from(java.time.Instant.now().minus(Duration.ofHours(2))), "ON_TIME");
        jdbcTemplate.update("INSERT INTO emr_record_version (id,record_id,version_no,content_json,plain_text,content_hash,source,version_status,created_by) "
                        + "VALUES (?,?,?,?,?,?,?,?,?)",
                versionId, recordId, 1, "{\"sections\":[]}", "正文", "hash" + t, "MANUAL", "DRAFT", 2001);

        // D-18 已过 dueAt 的草稿读侧 qcStatus=OVERDUE
        mockMvc.perform(get("/api/inpatient/v1/emr-records/" + recordId).header("Authorization", qc))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.qcStatus", is("OVERDUE")));

        // D-14 草稿不能质控退回
        mockMvc.perform(post("/api/inpatient/v1/emr-records/" + recordId + "/qc-return")
                        .header("Authorization", qc).header("Idempotency-Key", "b-d14-draft-" + t)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"草稿退回\",\"version\":0}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message", containsString("已签名或已归档")));

        // 置已签 + 有效签名后退回：版本 SUPERSEDED、签名 REVOKED、状态回草稿
        jdbcTemplate.update("UPDATE emr_record SET status='SIGNED', review_stage='SIGNED', signed_by=3003, signed_at=CURRENT_TIMESTAMP WHERE id=?",
                recordId);
        jdbcTemplate.update("UPDATE emr_record_version SET version_status='SIGNED' WHERE id=?", versionId);
        long signatureId = nextId();
        jdbcTemplate.update("INSERT INTO emr_signature (id,record_id,version_id,signer_id,signer_name,signer_role,signed_at,content_hash,"
                        + "signature_value,algorithm,attestation,status,created_by) VALUES (?,?,?,?,?,?,CURRENT_TIMESTAMP,?,?,?,?,?,?)",
                signatureId, recordId, versionId, 3003, "张志强", "ATTENDING", "hash" + t, "sig", "HMAC-SHA256", "确认", "VALID", 2003);
        mockMvc.perform(post("/api/inpatient/v1/emr-records/" + recordId + "/qc-return")
                        .header("Authorization", qc).header("Idempotency-Key", "b-d14-ok-" + t)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"查体记录不完整\",\"version\":0}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("DRAFT")))
                .andExpect(jsonPath("$.data.reviewStage", is("RETURNED_QC")));
        assertThat(scalar("SELECT version_status FROM emr_record_version WHERE id = ?", versionId))
                .isEqualTo("SUPERSEDED");
        assertThat(scalar("SELECT status FROM emr_signature WHERE id = ?", signatureId)).isEqualTo("REVOKED");
        assertThat(scalar("SELECT signed_by FROM emr_record WHERE id = ?", recordId)).isNull();
    }
}
