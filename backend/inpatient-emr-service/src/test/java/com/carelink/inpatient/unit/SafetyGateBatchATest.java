package com.carelink.inpatient.unit;

import com.carelink.inpatient.application.bed.BedAllocationService;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.security.ActorAuthenticationToken;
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
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 批次A 文档偏差修复覆盖：D-01 欠费/PRE_ADMISSION、D-03 皮试/高危派生、
 * D-04 隔离硬约束、D-05 PENDING_SIGN 锁定、D-06 过敏事实优先、D-07 SBAR 三态、D-15 提交预检。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Transactional
class SafetyGateBatchATest {

    private static final AtomicLong SEQ = new AtomicLong(System.nanoTime() % 1_000_000_000L);

    @Autowired private MockMvc mockMvc;
    @Autowired private JwtTokenService jwtTokenService;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private BedAllocationService bedAllocationService;

    private String token(String userId, RoleCode role) {
        return "Bearer " + jwtTokenService.issueToken(
                new AuthenticatedActor(userId, role.name().toLowerCase(), Set.of(role), Set.of("W01"), "1001", "JWT"),
                Duration.ofMinutes(30));
    }

    private long nextId() {
        return 9_100_000_000_000L + SEQ.incrementAndGet();
    }

    private String tag() {
        return "A" + SEQ.incrementAndGet();
    }

    /** 直插 ward/room/bed/application/encounter，返回 encounterId。
     *  V17 在院唯一键：同测试多例轮换桩目录已知患者（均无过敏拦截），避免未出院撞键。 */
    private static final long[] PATIENT_POOL = {10001L, 10006L, 10007L};
    private static final java.util.concurrent.atomic.AtomicInteger PATIENT_SEQ =
            new java.util.concurrent.atomic.AtomicInteger();

    private long seedEncounter(String status, String admissionType, boolean isolation, String isolationType) {
        long patientId = PATIENT_POOL[Math.floorMod(PATIENT_SEQ.getAndIncrement(), PATIENT_POOL.length)];
        return seedEncounter(status, admissionType, isolation, isolationType, patientId);
    }

    private long seedEncounter(String status, String admissionType, boolean isolation, String isolationType,
                               long patientId) {
        String t = tag();
        long roomTypeId = nextId();
        jdbcTemplate.update("INSERT INTO room_type (id,type_code,type_name,bed_count,daily_fee,status) VALUES (?,?,?,?,?,?)",
                roomTypeId, "RT" + t, "批次A房型", 2, 80, "ACTIVE");
        long wardId = nextId();
        jdbcTemplate.update("INSERT INTO ward (id,ward_code,ward_name,department_id,gender_policy,isolation_supported,status) VALUES (?,?,?,?,?,?,?)",
                wardId, "W" + t, "批次A病区", 1001, "MIXED", 1, "ACTIVE");
        long roomId = nextId();
        jdbcTemplate.update("INSERT INTO room (id,ward_id,room_no,room_type_id,gender_restriction,isolation_level,status) VALUES (?,?,?,?,?,?,?)",
                roomId, wardId, "901", roomTypeId, "MIXED", isolation ? isolationType : "NONE", "ACTIVE");
        long bedId = nextId();
        jdbcTemplate.update("INSERT INTO bed (id,ward_id,room_id,bed_no,status) VALUES (?,?,?,?,?)",
                bedId, wardId, roomId, "901-01", "AVAILABLE");
        long appId = nextId();
        jdbcTemplate.update("INSERT INTO inpatient_application (id,apply_no,patient_id,source_type,applicant_doctor_id,"
                        + "applicant_department_id,target_department_id,admission_reason,isolation_required,isolation_type,status) "
                        + "VALUES (?,?,?,?,?,?,?,?,?,?,?)",
                appId, "ZYSQ" + t, patientId, "INTERNAL", 3001, 1001, 1001, "批次A", isolation ? 1 : 0,
                isolation ? isolationType : null, "ACCEPTED");
        long encounterId = nextId();
        jdbcTemplate.update("INSERT INTO inpatient_encounter (id,inpatient_no,application_id,patient_id,admitting_department_id,"
                        + "ward_id,room_id,bed_id,admission_type,status,severity) VALUES (?,?,?,?,?,?,?,?,?,?,?)",
                encounterId, "IP" + t, appId, patientId, 1001, wardId, roomId, bedId, admissionType, status, "STABLE");
        return encounterId;
    }

    private void seedDebt(long encounterId) {
        jdbcTemplate.update("INSERT INTO inpatient_charge_item (id,charge_key,encounter_id,source_type,item_code,item_name,"
                        + "quantity,unit_price,amount,charge_date,status) VALUES (?,?,?,?,?,?,?,?,?,CURRENT_DATE,?)",
                nextId(), "DEBT-" + tag(), encounterId, "OTHER", "X", "已提交费用", 1, 500, 500, "SUBMITTED");
    }

    private MvcResult createOrder(String doctor, long encounterId, String body, String key) throws Exception {
        return mockMvc.perform(post("/api/inpatient/v1/encounters/" + encounterId + "/orders")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andReturn();
    }

    private String orderBody(String type, String itemCode, String itemName, String extra) {
        return """
                {"orderType":"%s","source":"MANUAL","startTime":"2026-12-26T02:00:00Z",%s
                 "items":[{"itemType":"DRUG","itemCode":"%s","itemName":"%s","quantity":1,"unit":"支",
                           "unitPrice":10.00,"frequencyCode":"BID","routeCode":"IVGTT","durationDays":2}]}
                """.formatted(type, extra, itemCode, itemName);
    }

    @Test
    @DisplayName("D-01 欠费：普通医嘱阻断、STAT 须主治授权+理由才打标审计、无欠费自报拒绝")
    void debtGateServerDecided() throws Exception {
        long encounterId = seedEncounter("IN_HOSPITAL", "ELECTIVE", false, null);
        seedDebt(encounterId);
        String resident = token("2001", RoleCode.RESIDENT);
        String attending = token("2001", RoleCode.ATTENDING);

        // 普通长期医嘱被欠费阻断
        assertThat(createOrder(resident, encounterId,
                orderBody("LONG", "XY-ASP102", "阿司匹林肠溶片", ""), "a-debt-long-" + tag())
                .getResponse().getStatus()).isEqualTo(409);
        // STAT 住院医师无授权 -> 403
        assertThat(createOrder(resident, encounterId,
                orderBody("STAT", "XY-ASP102", "阿司匹林肠溶片", "\"debtBypassReason\":\"抢救用药\","),
                "a-debt-res-" + tag()).getResponse().getStatus()).isEqualTo(403);
        // STAT 主治无理由 -> 422
        assertThat(createOrder(attending, encounterId,
                orderBody("STAT", "XY-ASP102", "阿司匹林肠溶片", ""), "a-debt-noreason-" + tag())
                .getResponse().getStatus()).isEqualTo(400);
        // STAT 主治+理由 -> 放行打标且理由审计落库（客户端未自报 flag 也由服务端判定）
        MvcResult ok = createOrder(attending, encounterId,
                orderBody("STAT", "XY-ASP102", "阿司匹林肠溶片", "\"debtBypassReason\":\"急抢救先行用药\","),
                "a-debt-ok-" + tag());
        assertThat(ok.getResponse().getStatus()).isEqualTo(201);
        long orderId = Long.parseLong(objectMapper.readTree(ok.getResponse().getContentAsString())
                .path("data").path("orderId").asText());
        assertThat(jdbcTemplate.queryForObject(
                "SELECT debt_bypass_flag FROM inpatient_order WHERE id = ?", Integer.class, orderId)).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT bypass_reason FROM inpatient_order WHERE id = ?", String.class, orderId))
                .contains("急抢救先行用药");

        // 无欠费事实自报 debtBypassFlag -> 拒绝
        long clean = seedEncounter("IN_HOSPITAL", "ELECTIVE", false, null);
        assertThat(createOrder(attending, clean,
                orderBody("STAT", "XY-ASP102", "阿司匹林肠溶片",
                        "\"debtBypassFlag\":true,\"debtBypassReason\":\"自报\","),
                "a-debt-claim-" + tag()).getResponse().getStatus()).isEqualTo(409);
    }

    @Test
    @DisplayName("D-01 PRE_ADMISSION：普通医嘱拒绝，STAT 抢救须理由；口头医嘱仅抢救场景")
    void preAdmissionAndVerbalGate() throws Exception {
        long pre = seedEncounter("PRE_ADMISSION", "EMERGENCY", false, null);
        String resident = token("2001", RoleCode.RESIDENT);
        assertThat(createOrder(resident, pre,
                orderBody("LONG", "XY-ASP102", "阿司匹林肠溶片", ""), "a-pre-long-" + tag())
                .getResponse().getStatus()).isEqualTo(409);
        assertThat(createOrder(resident, pre,
                orderBody("STAT", "XY-ASP102", "阿司匹林肠溶片", ""), "a-pre-noreason-" + tag())
                .getResponse().getStatus()).isEqualTo(400);
        MvcResult ok = createOrder(resident, pre,
                orderBody("STAT", "XY-ASP102", "阿司匹林肠溶片",
                        "\"isVerbal\":true,\"emergencyReason\":\"急诊抢救口头医嘱补录\","),
                "a-pre-ok-" + tag());
        assertThat(ok.getResponse().getStatus()).isEqualTo(201);
        assertThat(objectMapper.readTree(ok.getResponse().getContentAsString())
                .path("data").path("isVerbal").asBoolean()).isTrue();

        // 非抢救场景自报口头医嘱拒绝
        long elective = seedEncounter("IN_HOSPITAL", "ELECTIVE", false, null);
        assertThat(createOrder(resident, elective,
                orderBody("LONG", "XY-ASP102", "阿司匹林肠溶片",
                        "\"isVerbal\":true,\"emergencyReason\":\"自报口头\","),
                "a-verbal-" + tag()).getResponse().getStatus()).isEqualTo(409);
    }

    @Test
    @DisplayName("D-03 高危/皮试服务端派生不采信客户端；皮试待检/阳性拦截核对，录入阴性后放行")
    void catalogDerivationAndSkinTestGate() throws Exception {
        long encounterId = seedEncounter("IN_HOSPITAL", "ELECTIVE", false, null);
        String resident = token("2001", RoleCode.RESIDENT);
        String nurse = token("2011", RoleCode.NURSE);

        // 肝素客户端报 highRisk=false -> 服务端目录派生 true（不能降级）；
        // 阿司匹林报 highRisk=true -> 额外谨慎保留（只能加严）
        MvcResult heparin = createOrder(resident, encounterId, """
                {"orderType":"LONG","source":"MANUAL","startTime":"2026-12-26T02:00:00Z",
                 "items":[{"itemType":"DRUG","itemCode":"XY-HEP105","itemName":"低分子肝素钙注射液","quantity":1,
                           "unitPrice":32,"frequencyCode":"QD","durationDays":2,"highRisk":false,"skinTestRequired":true},
                          {"itemType":"DRUG","itemCode":"XY-ASP102","itemName":"阿司匹林肠溶片","quantity":1,
                           "unitPrice":1,"frequencyCode":"QD","durationDays":2,"highRisk":true}]}
                """, "a-cat-" + tag());
        assertThat(heparin.getResponse().getStatus()).isEqualTo(201);
        var items = objectMapper.readTree(heparin.getResponse().getContentAsString()).path("data").path("items");
        assertThat(items.get(0).path("highRisk").asBoolean()).isTrue();
        assertThat(items.get(0).path("skinTestRequired").asBoolean()).isTrue();
        assertThat(items.get(1).path("highRisk").asBoolean()).isTrue();

        // 头孢客户端报 skinTestRequired=false -> 派生需皮试 PENDING
        MvcResult cef = createOrder(resident, encounterId, """
                {"orderType":"LONG","source":"MANUAL","startTime":"2026-12-26T02:00:00Z",
                 "items":[{"itemType":"DRUG","itemCode":"XY-CRO118","itemName":"注射用头孢曲松钠","quantity":1,
                           "unitPrice":25,"frequencyCode":"BID","durationDays":2,"skinTestRequired":false}]}
                """, "a-skin-" + tag());
        assertThat(cef.getResponse().getStatus()).isEqualTo(201);
        var cefData = objectMapper.readTree(cef.getResponse().getContentAsString()).path("data");
        String orderId = cefData.path("orderId").asText();
        String itemId = cefData.path("items").get(0).path("itemId").asText();
        assertThat(cefData.path("items").get(0).path("skinTestRequired").asBoolean()).isTrue();
        assertThat(cefData.path("items").get(0).path("skinTestResult").asText()).isEqualTo("PENDING");

        mockMvc.perform(post("/api/inpatient/v1/orders/" + orderId + "/submit")
                        .header("Authorization", resident).header("Idempotency-Key", "a-skin-sub-" + tag())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"version\":0}"))
                .andExpect(status().isOk());
        // 待检拦截核对
        mockMvc.perform(post("/api/inpatient/v1/orders/" + orderId + "/verify")
                        .header("Authorization", nurse).header("Idempotency-Key", "a-skin-ver1-" + tag())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"version\":1}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message", containsString("皮试待检")));
        // 录入阳性仍拦截
        mockMvc.perform(post("/api/inpatient/v1/orders/" + orderId + "/items/" + itemId + "/skin-test")
                        .header("Authorization", nurse).header("Idempotency-Key", "a-skin-pos-" + tag())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"result\":\"POSITIVE\"}"))
                .andExpect(status().isOk());
        mockMvc.perform(post("/api/inpatient/v1/orders/" + orderId + "/verify")
                        .header("Authorization", nurse).header("Idempotency-Key", "a-skin-ver2-" + tag())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"version\":1}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message", containsString("皮试阳性")));
        // 录入阴性后放行，且录入审计落库
        mockMvc.perform(post("/api/inpatient/v1/orders/" + orderId + "/items/" + itemId + "/skin-test")
                        .header("Authorization", nurse).header("Idempotency-Key", "a-skin-neg-" + tag())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"result\":\"NEGATIVE\"}"))
                .andExpect(status().isOk());
        assertThat(jdbcTemplate.queryForObject(
                "SELECT skin_test_recorded_by FROM order_item WHERE id = ?", Long.class, Long.parseLong(itemId)))
                .isNotNull();
        mockMvc.perform(post("/api/inpatient/v1/orders/" + orderId + "/verify")
                        .header("Authorization", nurse).header("Idempotency-Key", "a-skin-ver3-" + tag())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"version\":1}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("ACTIVE")));
    }

    @Test
    @DisplayName("D-04 手动分床/转床/接收预留复用隔离硬约束")
    void isolationHardConstraintOnManualPaths() throws Exception {
        String headNurse = token("2010", RoleCode.HEAD_NURSE);
        long encounterId = seedEncounter("PRE_ADMISSION", "ELECTIVE", true, "CONTACT");
        long wardId = jdbcTemplate.queryForObject(
                "SELECT ward_id FROM inpatient_encounter WHERE id = ?", Long.class, encounterId);
        long contactBed = jdbcTemplate.queryForObject(
                "SELECT bed_id FROM inpatient_encounter WHERE id = ?", Long.class, encounterId);
        long roomTypeId = jdbcTemplate.queryForObject(
                "SELECT room_type_id FROM room WHERE ward_id = ?", Long.class, wardId);
        // 同病区普通病房床
        long plainRoom = nextId();
        jdbcTemplate.update("INSERT INTO room (id,ward_id,room_no,room_type_id,gender_restriction,isolation_level,status) VALUES (?,?,?,?,?,?,?)",
                plainRoom, wardId, "902", roomTypeId, "MIXED", "NONE", "ACTIVE");
        long plainBed = nextId();
        jdbcTemplate.update("INSERT INTO bed (id,ward_id,room_id,bed_no,status) VALUES (?,?,?,?,?)",
                plainBed, wardId, plainRoom, "902-01", "AVAILABLE");
        jdbcTemplate.update("UPDATE inpatient_encounter SET bed_id = NULL, room_id = NULL WHERE id = ?", encounterId);

        // 手动分普通床 -> 隔离拦截
        mockMvc.perform(post("/api/inpatient/v1/encounters/" + encounterId + "/bed-assignments")
                        .header("Authorization", headNurse).header("Idempotency-Key", "a-iso-plain-" + tag())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"bedId\":\"" + plainBed + "\",\"assignmentType\":\"ADMISSION\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message", containsString("隔离")));
        // 分隔离床 -> 成功预留
        mockMvc.perform(post("/api/inpatient/v1/encounters/" + encounterId + "/bed-assignments")
                        .header("Authorization", headNurse).header("Idempotency-Key", "a-iso-ok-" + tag())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"bedId\":\"" + contactBed + "\",\"assignmentType\":\"ADMISSION\"}"))
                .andExpect(status().isCreated());
        // 转床到普通床 -> 隔离拦截
        mockMvc.perform(post("/api/inpatient/v1/encounters/" + encounterId + "/bed-assignments")
                        .header("Authorization", headNurse).header("Idempotency-Key", "a-iso-xfer-" + tag())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"bedId\":\"" + plainBed + "\",\"assignmentType\":\"TRANSFER\",\"reason\":\"转床\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message", containsString("隔离")));

        // 接收预留路径同样拦截
        long pre2 = seedEncounter("PRE_ADMISSION", "ELECTIVE", true, "CONTACT");
        long app2 = jdbcTemplate.queryForObject(
                "SELECT application_id FROM inpatient_encounter WHERE id = ?", Long.class, pre2);
        long ward2 = jdbcTemplate.queryForObject(
                "SELECT ward_id FROM inpatient_encounter WHERE id = ?", Long.class, pre2);
        long roomType2 = jdbcTemplate.queryForObject(
                "SELECT room_type_id FROM room WHERE ward_id = ?", Long.class, ward2);
        long plainRoom2 = nextId();
        jdbcTemplate.update("INSERT INTO room (id,ward_id,room_no,room_type_id,gender_restriction,isolation_level,status) VALUES (?,?,?,?,?,?,?)",
                plainRoom2, ward2, "903", roomType2, "MIXED", "NONE", "ACTIVE");
        long plainBed2 = nextId();
        jdbcTemplate.update("INSERT INTO bed (id,ward_id,room_id,bed_no,status) VALUES (?,?,?,?,?)",
                plainBed2, ward2, plainRoom2, "903-01", "AVAILABLE");
        jdbcTemplate.update("UPDATE inpatient_encounter SET bed_id = NULL, room_id = NULL WHERE id = ?", pre2);
        AuthenticatedActor actor = new AuthenticatedActor(
                "2010", "head_nurse", Set.of(RoleCode.HEAD_NURSE), Set.of("W01"), "1001", "JWT");
        SecurityContextHolder.getContext().setAuthentication(new ActorAuthenticationToken(actor));
        try {
            assertThatThrownBy(() -> bedAllocationService.reserveForApplication(
                    pre2, plainBed2, null, app2, "接收预留"))
                    .isInstanceOf(DomainExceptions.StateConflictException.class)
                    .hasMessageContaining("隔离");
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    @Test
    @DisplayName("D-05 PENDING_SIGN 锁定编辑，仅作者撤回后可改；无关医生不能保存")
    void pendingSignLockedUntilAuthorWithdraws() throws Exception {
        long encounterId = seedEncounter("IN_HOSPITAL", "ELECTIVE", false, null);
        long recordId = nextId();
        long versionId = nextId();
        jdbcTemplate.update("INSERT INTO emr_record (id,record_no,encounter_id,patient_id,record_type,title,record_date,"
                        + "template_id,template_version,author_doctor_id,department_id,status,current_version_id,emr_category,review_stage) "
                        + "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                recordId, "EMR" + tag(), encounterId,
                jdbcTemplate.queryForObject("SELECT patient_id FROM inpatient_encounter WHERE id = ?",
                        Long.class, encounterId),
                "DAILY_COURSE", "日常病程", java.sql.Date.valueOf("2026-12-26"),
                1, "1", 3001, 1001, "PENDING_SIGN", versionId, "INPATIENT", "ATTENDING_REVIEW");
        jdbcTemplate.update("INSERT INTO emr_record_version (id,record_id,version_no,content_json,plain_text,content_hash,source,version_status) "
                        + "VALUES (?,?,?,?,?,?,?,?)",
                versionId, recordId, 1, "{}", "正文", "0".repeat(64), "MANUAL_EDIT", "DRAFT");
        String author = token("2001", RoleCode.RESIDENT);
        String other = token("2002", RoleCode.RESIDENT);
        String saveBody = """
                {"baseVersionNo":1,"sections":[{"code":"COURSE","title":"病程","content":"修改后正文"}]}
                """;
        // 作者待签状态直接保存 -> 锁定 409
        mockMvc.perform(put("/api/inpatient/v1/emr-records/" + recordId + "/draft")
                        .header("Authorization", author).header("Idempotency-Key", "a-emr-save1-" + tag())
                        .contentType(MediaType.APPLICATION_JSON).content(saveBody))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message", containsString("锁定")));
        // 他人撤回 -> 403
        mockMvc.perform(post("/api/inpatient/v1/emr-records/" + recordId + "/withdraw-review")
                        .header("Authorization", other).header("Idempotency-Key", "a-emr-wd-other-" + tag())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"version\":0}"))
                .andExpect(status().isForbidden());
        // 作者撤回 -> 草稿，随后可保存
        mockMvc.perform(post("/api/inpatient/v1/emr-records/" + recordId + "/withdraw-review")
                        .header("Authorization", author).header("Idempotency-Key", "a-emr-wd-" + tag())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"version\":0}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("DRAFT")));
        // 无关医生保存草稿 -> 403
        mockMvc.perform(put("/api/inpatient/v1/emr-records/" + recordId + "/draft")
                        .header("Authorization", other).header("Idempotency-Key", "a-emr-save-other-" + tag())
                        .contentType(MediaType.APPLICATION_JSON).content(saveBody))
                .andExpect(status().isForbidden());
        mockMvc.perform(put("/api/inpatient/v1/emr-records/" + recordId + "/draft")
                        .header("Authorization", author).header("Idempotency-Key", "a-emr-save2-" + tag())
                        .contentType(MediaType.APPLICATION_JSON).content(saveBody))
                .andExpect(status().isOk());
    }

    @Test
    @DisplayName("D-06/D-15 过敏条目事实优先：状态 NONE_KNOWN 但有确诊条目，住院提交与门诊开方均拦截")
    void allergyFactFirstBlocksOrderAndPrescription() throws Exception {
        // 本地过敏档案：状态误标 NONE_KNOWN，但有确诊阿莫西林条目
        jdbcTemplate.update("INSERT INTO allergy_profile (patient_id,allergy_status,version) VALUES (?,?,0) "
                + "ON DUPLICATE KEY UPDATE allergy_status = VALUES(allergy_status)", 10001, "NONE_KNOWN");
        jdbcTemplate.update("INSERT INTO patient_allergy (id,patient_id,allergy_type,allergen_name,reaction,severity,source_type,status,recorded_by) "
                        + "VALUES (?,?,?,?,?,?,?,?,?)",
                nextId(), 10001, "DRUG", "阿莫西林", "皮疹", "SEVERE", "STAFF_RECORDED", "CONFIRMED", 2001);

        long encounterId = seedEncounter("IN_HOSPITAL", "ELECTIVE", false, null, 10001);
        String resident = token("2001", RoleCode.RESIDENT);
        MvcResult created = createOrder(resident, encounterId,
                orderBody("LONG", "XY-AMO111", "阿莫西林胶囊", ""), "a-alg-ord-" + tag());
        assertThat(created.getResponse().getStatus()).isEqualTo(201);
        String orderId = objectMapper.readTree(created.getResponse().getContentAsString())
                .path("data").path("orderId").asText();
        mockMvc.perform(post("/api/inpatient/v1/orders/" + orderId + "/submit")
                        .header("Authorization", resident).header("Idempotency-Key", "a-alg-sub-" + tag())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"version\":0}"))
                .andExpect(status().isConflict());

        // 门诊处方（挂号 60001 / 患者 10001 / 阿莫西林 drugId=5）同样拦截
        String doctor = token("2001", RoleCode.DOCTOR);
        mockMvc.perform(post("/api/inpatient/v1/outpatient-visits/60001/prescriptions")
                        .header("Authorization", doctor).header("Idempotency-Key", "a-alg-rx-" + tag())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"diagnosis":"急性支气管炎",
                                 "items":[{"drugId":"5","drugUsage":"每次1粒，每日3次","drugNumber":1}]}
                                """))
                .andExpect(status().isConflict());
    }

    @Test
    @DisplayName("D-07 SBAR 未知过敏状态码按未知待核实呈现，不透英文码")
    void handoverUnknownAllergyCodeNotLeaked() throws Exception {
        jdbcTemplate.update("INSERT INTO allergy_profile (patient_id,allergy_status,version) VALUES (?,?,0) "
                + "ON DUPLICATE KEY UPDATE allergy_status = VALUES(allergy_status)", 10001, "WEIRD_CODE");
        long encounterId = seedEncounter("IN_HOSPITAL", "ELECTIVE", false, null, 10001);
        long wardId = jdbcTemplate.queryForObject(
                "SELECT ward_id FROM inpatient_encounter WHERE id = ?", Long.class, encounterId);
        String wardCode = jdbcTemplate.queryForObject(
                "SELECT ward_code FROM ward WHERE id = ?", String.class, wardId);
        String headNurse = "Bearer " + jwtTokenService.issueToken(
                new AuthenticatedActor("2010", "head_nurse", Set.of(RoleCode.HEAD_NURSE),
                        Set.of(wardCode), "1001", "JWT"), Duration.ofMinutes(30));
        MvcResult result = mockMvc.perform(get("/api/inpatient/v1/wards/" + wardId + "/handover-report")
                        .header("Authorization", headNurse)
                        .param("shiftCode", "DAY").param("date", "2026-12-26"))
                .andExpect(status().isOk())
                .andReturn();
        String body = result.getResponse().getContentAsString();
        assertThat(body).contains("过敏史未知").doesNotContain("WEIRD_CODE");
    }
}
