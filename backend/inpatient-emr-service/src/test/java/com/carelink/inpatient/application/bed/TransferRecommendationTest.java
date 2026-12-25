package com.carelink.inpatient.application.bed;

import com.carelink.inpatient.infrastructure.integration.port.AiPort;
import com.carelink.inpatient.infrastructure.integration.stub.StubAiPort;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.JwtTokenService;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Phase 2（issue #21）跨病区调配推荐 + 转床责任医生转交 + 床位费按日分段。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class TransferRecommendationTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private JwtTokenService jwtTokenService;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JdbcTemplate jdbcTemplate;
    @SpyBean private StubAiPort stubAiPort;

    private final List<Long> appIds = new ArrayList<>();
    private final List<Long> encounterIds = new ArrayList<>();
    private final List<Long> wardIds = new ArrayList<>();
    private final List<Long> roomTypeIds = new ArrayList<>();

    @AfterEach
    void cleanup() {
        SecurityContextHolder.clearContext();
        reset(stubAiPort);
        for (Long encounterId : encounterIds) {
            jdbcTemplate.update("DELETE FROM inpatient_charge_item WHERE encounter_id = ?", encounterId);
            jdbcTemplate.update("DELETE FROM bed_assignment WHERE encounter_id = ?", encounterId);
            jdbcTemplate.update("DELETE FROM doctor_assignment WHERE encounter_id = ?", encounterId);
            jdbcTemplate.update("DELETE FROM ai_recommendation WHERE encounter_id = ?", encounterId);
            jdbcTemplate.update("DELETE FROM inpatient_encounter WHERE id = ?", encounterId);
        }
        for (Long appId : appIds) {
            jdbcTemplate.update("DELETE FROM inpatient_application WHERE id = ?", appId);
        }
        for (Long wardId : wardIds) {
            jdbcTemplate.update("DELETE FROM bed WHERE ward_id = ?", wardId);
            jdbcTemplate.update("DELETE FROM room WHERE ward_id = ?", wardId);
            jdbcTemplate.update("DELETE FROM ward WHERE id = ?", wardId);
        }
        for (Long roomTypeId : roomTypeIds) {
            jdbcTemplate.update("DELETE FROM room_type WHERE id = ?", roomTypeId);
        }
        encounterIds.clear();
        appIds.clear();
        wardIds.clear();
        roomTypeIds.clear();
    }

    private record Fixture(
            String tag,
            long currentWardId,
            long sameWardId,
            long crossWardId,
            long currentBedId,
            long sameBedId,
            long crossBedId,
            long encounterId,
            String headNurse
    ) {
    }

    /** 当前病区(1001,120) + 同科室病区(1001,100) + 跨科室病区(1002,80)，患者在院占当前床，责任医生 3003。 */
    private Fixture fixture() throws Exception {
        String tag = tag();
        String admin = token("9001", RoleCode.ADMIN, Set.of("W01"));
        String doctor = token("2001", RoleCode.RESIDENT, Set.of("W01"));
        long currentWard = createWard(admin, tag + "a", "1001", "120.00", "801", List.of("801-01", "801-02"));
        long sameWard = createWard(admin, tag + "b", "1001", "100.00", "802", List.of("802-01"));
        long crossWard = createWard(admin, tag + "c", "1002", "80.00", "803", List.of("803-01"));
        long currentBed = bedId(currentWard, "801-01");
        long sameBed = bedId(sameWard, "802-01");
        long crossBed = bedId(crossWard, "803-01");
        String headNurse = token("2010", RoleCode.HEAD_NURSE,
                Set.of(Long.toString(currentWard), Long.toString(sameWard), Long.toString(crossWard)));
        long encounterId = createEncounter(doctor, headNurse, tag);
        mockMvc.perform(post("/api/inpatient/v1/encounters/" + encounterId + "/bed-assignments")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-p2-assign-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"bedId":"%d","assignmentType":"ADMISSION","reason":"Phase2占床"}
                                """.formatted(currentBed)))
                .andExpect(status().isCreated());
        jdbcTemplate.update(
                "UPDATE inpatient_encounter SET attending_doctor_id = 3003 WHERE id = ?", encounterId);
        jdbcTemplate.update("""
                INSERT INTO doctor_assignment
                    (id, encounter_id, doctor_id, role, status, source, assigned_by, assigned_at,
                     created_at, updated_at, version)
                VALUES (?, ?, 3003, 'ATTENDING', 'ACTIVE', 'MANUAL', 2010, CURRENT_TIMESTAMP,
                        CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, 0)
                """, com.baomidou.mybatisplus.core.toolkit.IdWorker.getId(), encounterId);
        return new Fixture(tag, currentWard, sameWard, crossWard, currentBed, sameBed, crossBed,
                encounterId, headNurse);
    }

    @Test
    @DisplayName("调配推荐：同科室优先、跨病区/跨科室候选、费用差、医生候选、幂等重放、护士角色拒绝")
    void recommendationRanksSameDepartmentFirstWithFeeDeltaAndDoctors() throws Exception {
        Fixture f = fixture();
        MvcResult result = mockMvc.perform(post(
                        "/api/inpatient/v1/encounters/" + f.encounterId() + "/transfer-recommendations")
                        .header("Authorization", f.headNurse())
                        .header("Idempotency-Key", "idem-p2-rec-" + f.tag())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"preferCostEfficient\":true,\"includeAddBed\":true}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.engine").value("RULE"))
                .andExpect(jsonPath("$.data.currentWardId").value(Long.toString(f.currentWardId())))
                .andExpect(jsonPath("$.data.currentDailyFee").value(120.00))
                .andReturn();
        JsonNode data = objectMapper.readTree(result.getResponse().getContentAsString()).path("data");
        String recommendationId = data.path("recommendationId").asText();
        assertThat(recommendationId).isNotBlank();
        JsonNode same = candidate(data, f.sameBedId());
        JsonNode cross = candidate(data, f.crossBedId());
        assertThat(same).isNotNull();
        assertThat(cross).isNotNull();
        assertThat(candidate(data, f.currentBedId())).isNull();
        assertThat(same.path("rank").asInt()).isLessThan(cross.path("rank").asInt());
        assertThat(same.path("sameDepartment").asBoolean()).isTrue();
        assertThat(cross.path("sameDepartment").asBoolean()).isFalse();
        assertThat(cross.path("sameWard").asBoolean()).isFalse();
        assertThat(new BigDecimal(same.path("dailyFeeDelta").asText())).isEqualByComparingTo("-20.00");
        assertThat(new BigDecimal(cross.path("dailyFeeDelta").asText())).isEqualByComparingTo("-40.00");
        assertThat(same.path("doctorCandidates").size()).isPositive();
        assertThat(cross.path("doctorCandidates").size()).isPositive();
        assertThat(cross.path("doctorCandidates").findValuesAsText("doctorId")).contains("3002");
        // 医生候选显示真实姓名而非职称，理由中职称中文化
        assertThat(same.path("doctorCandidates").findValuesAsText("doctorName"))
                .contains("刘国栋").doesNotContain("主任医师");
        assertThat(data.toString()).contains("职称主任医师")
                .doesNotContain("职称CHIEF").doesNotContain("职称ATTENDING").doesNotContain("职称RESIDENT");
        assertThat(data.path("addBedOptions").size()).isPositive();
        JsonNode currentOption = null;
        for (JsonNode option : data.path("addBedOptions")) {
            if (Long.toString(f.currentWardId()).equals(option.path("wardId").asText())) {
                currentOption = option;
                break;
            }
        }
        assertThat(currentOption).isNotNull();
        assertThat(currentOption.path("canAdd").asBoolean()).isTrue();
        assertThat(currentOption.path("requiresChiefApproval").asBoolean()).isFalse();
        // 加床方案日费三字段：未单独定价时拟收=该病房标准床价、差价 0（均非空）。
        for (JsonNode option : data.path("addBedOptions")) {
            assertThat(option.path("estimatedDailyFee").isNumber()).isTrue();
            assertThat(option.path("standardDailyFee").isNumber()).isTrue();
            assertThat(new BigDecimal(option.path("estimatedDailyFee").asText()))
                    .isEqualByComparingTo(new BigDecimal(option.path("standardDailyFee").asText()));
            assertThat(new BigDecimal(option.path("dailyFeeDelta").asText()))
                    .isEqualByComparingTo("0.00");
        }
        // 只读不占床 + 快照落库
        assertThat(bedStatus(f.sameBedId())).isEqualTo("AVAILABLE");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT recommendation_type FROM ai_recommendation WHERE id = ?",
                String.class, Long.parseLong(recommendationId))).isEqualTo("BED_TRANSFER");

        // 幂等重放同 recommendationId
        MvcResult replay = mockMvc.perform(post(
                        "/api/inpatient/v1/encounters/" + f.encounterId() + "/transfer-recommendations")
                        .header("Authorization", f.headNurse())
                        .header("Idempotency-Key", "idem-p2-rec-" + f.tag())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"preferCostEfficient\":true,\"includeAddBed\":true}"))
                .andExpect(status().isOk())
                .andReturn();
        assertThat(objectMapper.readTree(replay.getResponse().getContentAsString())
                .path("data").path("recommendationId").asText()).isEqualTo(recommendationId);

        // 护士角色拒绝
        String nurse = token("2011", RoleCode.NURSE, Set.of(Long.toString(f.currentWardId())));
        mockMvc.perform(post("/api/inpatient/v1/encounters/" + f.encounterId() + "/transfer-recommendations")
                        .header("Authorization", nurse)
                        .header("Idempotency-Key", "idem-p2-rec-nurse-" + f.tag())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("当前/候选日费按实际床位定价：加床取 dailyFee 标记价而非房型标准价")
    void feesUseActualAddedBedPrice() throws Exception {
        Fixture f = fixture();
        // 当前床房型标准价 120、加床定价 90；同科室候选床房型标准价 100、加床定价 55。
        jdbcTemplate.update("UPDATE bed SET is_added_bed = 1, remark = ? WHERE id = ?",
                "（临时床日费¥90.00/日）满床加床", f.currentBedId());
        jdbcTemplate.update("UPDATE bed SET is_added_bed = 1, remark = ? WHERE id = ?",
                "（临时床日费¥55.00/日）满床加床", f.sameBedId());

        MvcResult result = mockMvc.perform(post(
                        "/api/inpatient/v1/encounters/" + f.encounterId() + "/transfer-recommendations")
                        .header("Authorization", f.headNurse())
                        .header("Idempotency-Key", "idem-p2-fee-" + f.tag())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.currentDailyFee").value(90.00))
                .andReturn();
        JsonNode data = objectMapper.readTree(result.getResponse().getContentAsString()).path("data");
        JsonNode same = candidate(data, f.sameBedId());
        assertThat(same).isNotNull();
        assertThat(new BigDecimal(same.path("estimatedDailyFee").asText()))
                .isEqualByComparingTo("55.00");
        assertThat(new BigDecimal(same.path("dailyFeeDelta").asText()))
                .isEqualByComparingTo("-35.00");
    }

    @Test
    @DisplayName("AI 排序成功为 HYBRID 并采纳理由；AI 抛错降级 RULE")
    void aiRerankHybridAndFailureDegrades() throws Exception {
        Fixture f = fixture();
        doAnswer(invocation -> {
            ObjectNode output = objectMapper.createObjectNode();
            var candidates = output.putArray("candidates");
            ObjectNode first = candidates.addObject();
            first.put("bedId", Long.toString(f.crossBedId()));
            first.put("reason", "费用更低且医生负荷低");
            return new AiPort.AiStructuredResponse("req", "stub-model", "1", output);
        }).when(stubAiPort).structured(any());
        MvcResult hybrid = mockMvc.perform(post(
                        "/api/inpatient/v1/encounters/" + f.encounterId() + "/transfer-recommendations")
                        .header("Authorization", f.headNurse())
                        .header("Idempotency-Key", "idem-p2-hybrid-" + f.tag())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.engine").value("HYBRID"))
                .andReturn();
        JsonNode data = objectMapper.readTree(hybrid.getResponse().getContentAsString()).path("data");
        assertThat(data.path("candidates").get(0).path("bedId").asText())
                .isEqualTo(Long.toString(f.crossBedId()));
        assertThat(data.path("candidates").get(0).path("reasons").toString()).contains("AI排序");

        reset(stubAiPort);
        doThrow(new IllegalStateException("ai down")).when(stubAiPort).structured(any());
        mockMvc.perform(post("/api/inpatient/v1/encounters/" + f.encounterId() + "/transfer-recommendations")
                        .header("Authorization", f.headNurse())
                        .header("Idempotency-Key", "idem-p2-degrade-" + f.tag())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.engine").value("RULE"));
    }

    @Test
    @DisplayName("engine 如实标注：AI 同序标 RULE 不展示 AI 理由；无候选标 NONE")
    void engineLabelsSameOrderRuleAndNoCandidatesNone() throws Exception {
        Fixture f = fixture();
        // 先取规则顺序（桩 AI 无候选结果 -> RULE）
        MvcResult rule = mockMvc.perform(post(
                        "/api/inpatient/v1/encounters/" + f.encounterId() + "/transfer-recommendations")
                        .header("Authorization", f.headNurse())
                        .header("Idempotency-Key", "idem-p2-engine-rule-" + f.tag())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.engine").value("RULE"))
                .andReturn();
        JsonNode ruleData = objectMapper.readTree(rule.getResponse().getContentAsString()).path("data");
        List<String> ruleBedIds = new ArrayList<>();
        ruleData.path("candidates").forEach(c -> ruleBedIds.add(c.path("bedId").asText()));
        assertThat(ruleBedIds).isNotEmpty();

        // AI 返回与规则完全相同的顺序（带理由）：无可观察增益，如实标 RULE 且不展示 AI 理由
        doAnswer(invocation -> {
            ObjectNode output = objectMapper.createObjectNode();
            var candidates = output.putArray("candidates");
            for (String bedId : ruleBedIds) {
                ObjectNode item = candidates.addObject();
                item.put("bedId", bedId);
                item.put("reason", "与规则一致的排序理由");
            }
            return new AiPort.AiStructuredResponse("req", "stub-model", "1", output);
        }).when(stubAiPort).structured(any());
        MvcResult same = mockMvc.perform(post(
                        "/api/inpatient/v1/encounters/" + f.encounterId() + "/transfer-recommendations")
                        .header("Authorization", f.headNurse())
                        .header("Idempotency-Key", "idem-p2-engine-same-" + f.tag())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.engine").value("RULE"))
                .andReturn();
        JsonNode sameData = objectMapper.readTree(same.getResponse().getContentAsString()).path("data");
        List<String> sameBedIds = new ArrayList<>();
        sameData.path("candidates").forEach(c -> sameBedIds.add(c.path("bedId").asText()));
        assertThat(sameBedIds).isEqualTo(ruleBedIds);
        assertThat(sameData.path("candidates").toString()).doesNotContain("AI排序");

        // 无候选（隔离类型无匹配房间）：engine 标 NONE，不冒充规则排序
        reset(stubAiPort);
        Long applicationId = jdbcTemplate.queryForObject(
                "SELECT application_id FROM inpatient_encounter WHERE id = ?",
                Long.class, f.encounterId());
        jdbcTemplate.update(
                "UPDATE inpatient_application SET isolation_required = 1, isolation_type = 'NO_MATCH_X' WHERE id = ?",
                applicationId);
        MvcResult none = mockMvc.perform(post(
                        "/api/inpatient/v1/encounters/" + f.encounterId() + "/transfer-recommendations")
                        .header("Authorization", f.headNurse())
                        .header("Idempotency-Key", "idem-p2-engine-none-" + f.tag())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.engine").value("NONE"))
                .andReturn();
        JsonNode noneData = objectMapper.readTree(none.getResponse().getContentAsString()).path("data");
        assertThat(noneData.path("candidates").size()).isZero();
    }

    @Test
    @DisplayName("转床+责任医生转交落库：旧分配 ENDED、新 ACTIVE、encounter attending 更新、原床 CLEANING")
    void transferWithDoctorHandover() throws Exception {
        Fixture f = fixture();
        MvcResult rec = mockMvc.perform(post(
                        "/api/inpatient/v1/encounters/" + f.encounterId() + "/transfer-recommendations")
                        .header("Authorization", f.headNurse())
                        .header("Idempotency-Key", "idem-p2-xfer-rec-" + f.tag())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isOk())
                .andReturn();
        String recommendationId = objectMapper.readTree(rec.getResponse().getContentAsString())
                .path("data").path("recommendationId").asText();
        int version = encounterVersion(f.encounterId());
        mockMvc.perform(post("/api/inpatient/v1/encounters/" + f.encounterId() + "/transfer")
                        .header("Authorization", f.headNurse())
                        .header("Idempotency-Key", "idem-p2-xfer-" + f.tag())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"targetDepartmentId":"1002","targetWardId":"%d","targetBedId":"%d",
                                 "reason":"跨病区调配","version":%d,
                                 "targetAttendingDoctorId":"3002","recommendationId":"%s"}
                                """.formatted(f.crossWardId(), f.crossBedId(), version, recommendationId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.attendingDoctorId").value("3002"))
                .andExpect(jsonPath("$.data.admittingDepartmentId").value("1002"))
                .andExpect(jsonPath("$.data.wardId").value(Long.toString(f.crossWardId())))
                .andExpect(jsonPath("$.data.bedId").value(Long.toString(f.crossBedId())));
        assertThat(bedStatus(f.currentBedId())).isEqualTo("CLEANING");
        assertThat(bedStatus(f.crossBedId())).isEqualTo("OCCUPIED");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM doctor_assignment WHERE encounter_id = ? AND doctor_id = 3003",
                String.class, f.encounterId())).isEqualTo("ENDED");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT status || '/' || source FROM doctor_assignment WHERE encounter_id = ? AND doctor_id = 3002",
                String.class, f.encounterId())).isEqualTo("ACTIVE/AI_SUGGESTED");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT recommendation_id FROM doctor_assignment WHERE encounter_id = ? AND doctor_id = 3002",
                Long.class, f.encounterId())).isEqualTo(Long.parseLong(recommendationId));
        assertThat(jdbcTemplate.queryForObject(
                "SELECT attending_doctor_id FROM inpatient_encounter WHERE id = ?",
                Long.class, f.encounterId())).isEqualTo(3002L);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM ai_recommendation WHERE id = ?",
                String.class, Long.parseLong(recommendationId))).isEqualTo("ACCEPTED");
    }

    @Test
    @DisplayName("跨病区转床只传 targetBedId：encounter wardId/roomId/bedId 与科室以目标床为准同步")
    void crossWardTransferWithOnlyTargetBedIdSyncsWardAndDepartment() throws Exception {
        Fixture f = fixture();
        long crossRoomId = jdbcTemplate.queryForObject(
                "SELECT room_id FROM bed WHERE id = ?", Long.class, f.crossBedId());
        int version = encounterVersion(f.encounterId());
        mockMvc.perform(post("/api/inpatient/v1/encounters/" + f.encounterId() + "/transfer")
                        .header("Authorization", f.headNurse())
                        .header("Idempotency-Key", "idem-p2-xfer-bedonly-" + f.tag())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"targetBedId":"%d","reason":"只传床位跨病区调配","version":%d}
                                """.formatted(f.crossBedId(), version)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.admittingDepartmentId").value("1002"))
                .andExpect(jsonPath("$.data.wardId").value(Long.toString(f.crossWardId())))
                .andExpect(jsonPath("$.data.roomId").value(Long.toString(crossRoomId)))
                .andExpect(jsonPath("$.data.bedId").value(Long.toString(f.crossBedId())));
        assertThat(jdbcTemplate.queryForObject(
                "SELECT ward_id FROM inpatient_encounter WHERE id = ?", Long.class, f.encounterId()))
                .isEqualTo(f.crossWardId());
        assertThat(jdbcTemplate.queryForObject(
                "SELECT admitting_department_id FROM inpatient_encounter WHERE id = ?",
                Long.class, f.encounterId())).isEqualTo(1002L);
        assertThat(bedStatus(f.currentBedId())).isEqualTo("CLEANING");
        assertThat(bedStatus(f.crossBedId())).isEqualTo("OCCUPIED");
    }

    @Test
    @DisplayName("同病区转床只传 targetBedId：wardId 与科室不变，仅床位变更")
    void sameWardTransferKeepsWardAndDepartment() throws Exception {
        Fixture f = fixture();
        long sameWardBedId = bedId(f.currentWardId(), "801-02");
        int version = encounterVersion(f.encounterId());
        mockMvc.perform(post("/api/inpatient/v1/encounters/" + f.encounterId() + "/transfer")
                        .header("Authorization", f.headNurse())
                        .header("Idempotency-Key", "idem-p2-xfer-sameward-" + f.tag())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"targetBedId":"%d","reason":"同病区转床","version":%d}
                                """.formatted(sameWardBedId, version)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.admittingDepartmentId").value("1001"))
                .andExpect(jsonPath("$.data.wardId").value(Long.toString(f.currentWardId())))
                .andExpect(jsonPath("$.data.bedId").value(Long.toString(sameWardBedId)));
        assertThat(jdbcTemplate.queryForObject(
                "SELECT ward_id FROM inpatient_encounter WHERE id = ?", Long.class, f.encounterId()))
                .isEqualTo(f.currentWardId());
        assertThat(jdbcTemplate.queryForObject(
                "SELECT admitting_department_id FROM inpatient_encounter WHERE id = ?",
                Long.class, f.encounterId())).isEqualTo(1001L);
    }

    @Test
    @DisplayName("bed-assignments TRANSFER 跨病区同科室只传 bedId：encounter wardId 同步、科室不变")
    void bedAssignmentTransferSyncsWardAndKeepsDepartment() throws Exception {
        Fixture f = fixture();
        mockMvc.perform(post("/api/inpatient/v1/encounters/" + f.encounterId() + "/bed-assignments")
                        .header("Authorization", f.headNurse())
                        .header("Idempotency-Key", "idem-p2-assign-xfer-" + f.tag())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"bedId":"%d","assignmentType":"TRANSFER","reason":"跨病区同科室转床"}
                                """.formatted(f.sameBedId())))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.wardId").value(Long.toString(f.sameWardId())))
                .andExpect(jsonPath("$.data.bedId").value(Long.toString(f.sameBedId())));
        assertThat(jdbcTemplate.queryForObject(
                "SELECT ward_id FROM inpatient_encounter WHERE id = ?", Long.class, f.encounterId()))
                .isEqualTo(f.sameWardId());
        assertThat(jdbcTemplate.queryForObject(
                "SELECT admitting_department_id FROM inpatient_encounter WHERE id = ?",
                Long.class, f.encounterId())).isEqualTo(1001L);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT bed_id FROM inpatient_encounter WHERE id = ?", Long.class, f.encounterId()))
                .isEqualTo(f.sameBedId());
    }

    @Test
    @DisplayName("目标床已被占时转床冲突；超限加床候选与 addBedOptions 需主任审批")
    void occupiedTargetConflictsAndOverflowNeedsChief() throws Exception {
        Fixture f = fixture();
        jdbcTemplate.update("UPDATE bed SET status = 'OCCUPIED' WHERE id = ?", f.crossBedId());
        int version = encounterVersion(f.encounterId());
        mockMvc.perform(post("/api/inpatient/v1/encounters/" + f.encounterId() + "/transfer")
                        .header("Authorization", f.headNurse())
                        .header("Idempotency-Key", "idem-p2-conflict-" + f.tag())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"targetDepartmentId":"1002","targetBedId":"%d","reason":"抢占冲突","version":%d}
                                """.formatted(f.crossBedId(), version)))
                .andExpect(status().isConflict());
        assertThat(bedStatus(f.currentBedId())).isEqualTo("OCCUPIED");

        // 主任在当前病区加 3 张临时床（上限 2），超限后候选/addBedOptions 标记需主任审批
        String chief = token("2004", RoleCode.CHIEF, Set.of(Long.toString(f.currentWardId())));
        long roomId = jdbcTemplate.queryForObject(
                "SELECT id FROM room WHERE ward_id = ? AND room_no = '801'", Long.class, f.currentWardId());
        List<Long> addedBeds = new ArrayList<>();
        for (int i = 1; i <= 3; i++) {
            MvcResult created = mockMvc.perform(post(
                            "/api/inpatient/v1/wards/" + f.currentWardId() + "/temporary-beds")
                            .header("Authorization", chief)
                            .header("Idempotency-Key", "idem-p2-addbed-" + i + "-" + f.tag())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {"roomId":"%d","bedCode":"801-J%d","reason":"超限加床验证"}
                                    """.formatted(roomId, i)))
                    .andExpect(status().isCreated())
                    .andReturn();
            addedBeds.add(Long.parseLong(objectMapper.readTree(created.getResponse().getContentAsString())
                    .path("data").path("bedId").asText()));
        }
        MvcResult rec = mockMvc.perform(post(
                        "/api/inpatient/v1/encounters/" + f.encounterId() + "/transfer-recommendations")
                        .header("Authorization", f.headNurse())
                        .header("Idempotency-Key", "idem-p2-overflow-" + f.tag())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode data = objectMapper.readTree(rec.getResponse().getContentAsString()).path("data");
        JsonNode added = candidate(data, addedBeds.get(2));
        assertThat(added).isNotNull();
        assertThat(added.path("requiresChiefApproval").asBoolean()).isTrue();
        JsonNode currentOption = null;
        for (JsonNode option : data.path("addBedOptions")) {
            if (Long.toString(f.currentWardId()).equals(option.path("wardId").asText())) {
                currentOption = option;
                break;
            }
        }
        assertThat(currentOption).isNotNull();
        assertThat(currentOption.path("canAdd").asBoolean()).isFalse();
        assertThat(currentOption.path("requiresChiefApproval").asBoolean()).isTrue();
    }

    @Test
    @DisplayName("床位费按日分段：转床前一日计原床、转床日计新床且不重复生成")
    void bedFeeSplitsByDayAcrossTransfer() throws Exception {
        Fixture f = fixture();
        LocalDate today = LocalDate.now(ZoneId.of("Asia/Shanghai"));
        LocalDate yesterday = today.minusDays(1);
        jdbcTemplate.update("""
                UPDATE bed_assignment SET started_at = ?, created_at = ?
                WHERE encounter_id = ? AND status = 'ACTIVE'
                """, yesterday.minusDays(1).atTime(2, 0), yesterday.minusDays(1).atTime(2, 0), f.encounterId());
        int version = encounterVersion(f.encounterId());
        mockMvc.perform(post("/api/inpatient/v1/encounters/" + f.encounterId() + "/transfer")
                        .header("Authorization", f.headNurse())
                        .header("Idempotency-Key", "idem-p2-fee-xfer-" + f.tag())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"targetDepartmentId":"1002","targetBedId":"%d","reason":"费用分段转床","version":%d}
                                """.formatted(f.crossBedId(), version)))
                .andExpect(status().isOk());
        String body = "{\"fromDate\":\"%s\",\"toDate\":\"%s\"}".formatted(yesterday, today);
        mockMvc.perform(post("/api/inpatient/v1/encounters/" + f.encounterId() + "/charges/generate")
                        .header("Authorization", f.headNurse())
                        .header("Idempotency-Key", "idem-p2-fee-gen-" + f.tag())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk());
        assertThat(bedChargeAmount(f.encounterId(), yesterday)).isEqualByComparingTo("120.00");
        assertThat(bedChargeSource(f.encounterId(), yesterday)).isEqualTo(f.currentBedId());
        assertThat(bedChargeAmount(f.encounterId(), today)).isEqualByComparingTo("80.00");
        assertThat(bedChargeSource(f.encounterId(), today)).isEqualTo(f.crossBedId());
        // 重复生成不重复计费（chargeKey 按日）
        mockMvc.perform(post("/api/inpatient/v1/encounters/" + f.encounterId() + "/charges/generate")
                        .header("Authorization", f.headNurse())
                        .header("Idempotency-Key", "idem-p2-fee-gen2-" + f.tag())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk());
        assertThat(jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM inpatient_charge_item
                WHERE encounter_id = ? AND item_code = 'BED'
                """, Integer.class, f.encounterId())).isEqualTo(2);
    }

    private BigDecimal bedChargeAmount(long encounterId, LocalDate day) {
        return jdbcTemplate.queryForObject("""
                SELECT amount FROM inpatient_charge_item
                WHERE encounter_id = ? AND item_code = 'BED' AND charge_date = ?
                """, BigDecimal.class, encounterId, day);
    }

    private Long bedChargeSource(long encounterId, LocalDate day) {
        return jdbcTemplate.queryForObject("""
                SELECT source_id FROM inpatient_charge_item
                WHERE encounter_id = ? AND item_code = 'BED' AND charge_date = ?
                """, Long.class, encounterId, day);
    }

    private JsonNode candidate(JsonNode data, long bedId) {
        for (JsonNode candidate : data.path("candidates")) {
            if (Long.toString(bedId).equals(candidate.path("bedId").asText())) {
                return candidate;
            }
        }
        return null;
    }

    private int encounterVersion(long encounterId) {
        return jdbcTemplate.queryForObject(
                "SELECT version FROM inpatient_encounter WHERE id = ?", Integer.class, encounterId);
    }

    private long createWard(
            String admin, String tag, String departmentId, String dailyFee,
            String roomNo, List<String> bedCodes
    ) throws Exception {
        String roomTypeId = createRoomType(admin, tag, dailyFee);
        MvcResult wardRes = mockMvc.perform(post("/api/inpatient/v1/config/wards")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-p2-ward-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "wardCode": "W-P2-%s",
                                  "wardName": "Phase2病区%s",
                                  "departmentId": "%s",
                                  "genderPolicy": "MIXED",
                                  "isolationSupported": false,
                                  "status": "ACTIVE"
                                }
                                """.formatted(tag, tag, departmentId)))
                .andExpect(status().isCreated())
                .andReturn();
        long wardId = Long.parseLong(objectMapper.readTree(wardRes.getResponse().getContentAsString())
                .path("data").path("wardId").asText());
        wardIds.add(wardId);
        StringBuilder beds = new StringBuilder();
        for (int i = 0; i < bedCodes.size(); i++) {
            if (i > 0) {
                beds.append(',');
            }
            beds.append("""
                    {"bedCode":"%s","bedType":"STANDARD","status":"AVAILABLE"}
                    """.formatted(bedCodes.get(i)));
        }
        mockMvc.perform(put("/api/inpatient/v1/config/wards/" + wardId + "/layout")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-p2-lay-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "rooms": [
                                    {
                                      "roomNo": "%s",
                                      "roomTypeId": "%s",
                                      "floorNo": "8F",
                                      "genderRestriction": "MIXED",
                                      "isolationLevel": "NONE",
                                      "beds": [%s]
                                    }
                                  ]
                                }
                                """.formatted(roomNo, roomTypeId, beds)))
                .andExpect(status().isOk());
        return wardId;
    }

    private String createRoomType(String admin, String tag, String dailyFee) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/inpatient/v1/config/room-types")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-p2-rt-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "typeCode": "P2%s",
                                  "typeName": "Phase2房型",
                                  "bedCount": 2,
                                  "dailyFee": %s,
                                  "status": "ACTIVE"
                                }
                                """.formatted(tag, dailyFee)))
                .andExpect(status().isCreated())
                .andReturn();
        String roomTypeId = objectMapper.readTree(result.getResponse().getContentAsString())
                .path("data").path("roomTypeId").asText();
        roomTypeIds.add(Long.parseLong(roomTypeId));
        return roomTypeId;
    }

    private long createEncounter(String doctor, String nurse, String tag) throws Exception {
        MvcResult created = mockMvc.perform(post("/api/inpatient/v1/admission-applications")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-p2-app-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "patientId": "10001",
                                  "sourceType": "INTERNAL",
                                  "targetDepartmentId": "1001",
                                  "applicantDepartmentId": "1001",
                                  "admissionReason": "Phase2调配入院"
                                }
                                """))
                .andExpect(status().isCreated())
                .andReturn();
        long appId = Long.parseLong(objectMapper.readTree(created.getResponse().getContentAsString())
                .path("data").path("applicationId").asText());
        appIds.add(appId);
        mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/submit")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-p2-sub-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\": 0}"))
                .andExpect(status().isOk());
        MvcResult accepted = mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/accept")
                        .header("Authorization", nurse)
                        .header("Idempotency-Key", "idem-p2-acc-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isOk())
                .andReturn();
        long encounterId = Long.parseLong(objectMapper.readTree(accepted.getResponse().getContentAsString())
                .path("data").path("encounterId").asText());
        encounterIds.add(encounterId);
        jdbcTemplate.update("UPDATE inpatient_encounter SET status = 'IN_HOSPITAL' WHERE id = ?", encounterId);
        return encounterId;
    }

    private long bedId(long wardId, String bedNo) {
        return jdbcTemplate.queryForObject(
                "SELECT id FROM bed WHERE ward_id = ? AND bed_no = ?", Long.class, wardId, bedNo);
    }

    private String bedStatus(long bedId) {
        return jdbcTemplate.queryForObject("SELECT status FROM bed WHERE id = ?", String.class, bedId);
    }

    private static String tag() {
        return Long.toString(System.nanoTime(), 36);
    }

    private String token(String userId, RoleCode role, Set<String> wardIds) {
        return "Bearer " + jwtTokenService.issueToken(
                new AuthenticatedActor(userId, role.name().toLowerCase(), Set.of(role),
                        new HashSet<>(wardIds), "1001", "JWT"),
                Duration.ofMinutes(30));
    }
}
