package com.carelink.inpatient.contract;

import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.domain.exception.ErrorCode;
import com.carelink.inpatient.infrastructure.integration.port.AiPort;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.JwtTokenService;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * AGY T6A（Issue #14，模块 J 对外只读共享 J-01~J-06 + 模块 L 危急值闭环与 SBAR 交接班 L-01~L-03）
 * 红灯契约测试（严禁编码实现方删改断言）。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class OpenShareAndClinicalSafetyContractTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private JwtTokenService jwtTokenService;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JdbcTemplate jdbcTemplate;
    @SpyBean private AiPort aiPort;

    private final List<Long> encounterIds = new ArrayList<>();
    private final List<Long> applicationIds = new ArrayList<>();
    private final List<Long> templateIds = new ArrayList<>();
    private final List<Long> wardIds = new ArrayList<>();
    private final List<Long> roomTypeIds = new ArrayList<>();
    private final List<Long> careLevelIds = new ArrayList<>();

    @AfterEach
    void cleanup() {
        Mockito.reset(aiPort);
        for (Long encId : encounterIds) {
            jdbcTemplate.update("DELETE FROM critical_value_alert WHERE encounter_id = ?", encId);
            jdbcTemplate.update("DELETE FROM inpatient_charge_item WHERE encounter_id = ?", encId);
            jdbcTemplate.update("DELETE FROM execution_task WHERE encounter_id = ?", encId);
            jdbcTemplate.update("DELETE FROM order_execution_plan WHERE order_id IN (SELECT id FROM inpatient_order WHERE encounter_id = ?)", encId);
            jdbcTemplate.update("DELETE FROM order_item WHERE order_id IN (SELECT id FROM inpatient_order WHERE encounter_id = ?)", encId);
            jdbcTemplate.update("DELETE FROM inpatient_order WHERE encounter_id = ?", encId);
            jdbcTemplate.update("DELETE FROM ai_tool_call WHERE encounter_id = ?", encId);
            jdbcTemplate.update("DELETE FROM emr_archive WHERE record_id IN (SELECT id FROM emr_record WHERE encounter_id = ?)", encId);
            jdbcTemplate.update("DELETE FROM emr_signature WHERE record_id IN (SELECT id FROM emr_record WHERE encounter_id = ?)", encId);
            jdbcTemplate.update("DELETE FROM emr_evidence WHERE version_id IN (SELECT id FROM emr_record_version WHERE record_id IN (SELECT id FROM emr_record WHERE encounter_id = ?))", encId);
            jdbcTemplate.update("DELETE FROM emr_record_version WHERE record_id IN (SELECT id FROM emr_record WHERE encounter_id = ?)", encId);
            jdbcTemplate.update("DELETE FROM emr_record WHERE encounter_id = ?", encId);
            jdbcTemplate.update("DELETE FROM bed_assignment WHERE encounter_id = ?", encId);
            jdbcTemplate.update("DELETE FROM doctor_assignment WHERE encounter_id = ?", encId);
            jdbcTemplate.update("DELETE FROM inpatient_encounter WHERE id = ?", encId);
        }
        for (Long appId : applicationIds) {
            jdbcTemplate.update("DELETE FROM inpatient_application WHERE id = ?", appId);
        }
        for (Long wardId : wardIds) {
            jdbcTemplate.update("DELETE FROM nurse_workload_daily WHERE ward_id = ?", wardId);
            jdbcTemplate.update("DELETE FROM bed WHERE ward_id = ?", wardId);
            jdbcTemplate.update("DELETE FROM room WHERE ward_id = ?", wardId);
            jdbcTemplate.update("DELETE FROM ward WHERE id = ?", wardId);
        }
        for (Long rtId : roomTypeIds) {
            jdbcTemplate.update("DELETE FROM room_type WHERE id = ?", rtId);
        }
        for (Long clId : careLevelIds) {
            jdbcTemplate.update("DELETE FROM care_level WHERE id = ?", clId);
        }
        for (Long tplId : templateIds) {
            jdbcTemplate.update("DELETE FROM emr_template WHERE id = ?", tplId);
        }
        encounterIds.clear();
        applicationIds.clear();
        wardIds.clear();
        roomTypeIds.clear();
        careLevelIds.clear();
        templateIds.clear();
    }

    private String tokenFor(String userId, RoleCode role, Set<String> wards) {
        return "Bearer " + jwtTokenService.issueToken(
                new AuthenticatedActor(userId, role.name().toLowerCase(), Set.of(role), wards, "1001", "JWT"),
                Duration.ofMinutes(30)
        );
    }

    private String openToken(String userId, RoleCode role, Set<String> wards, Set<String> scopes) {
        return "Bearer " + jwtTokenService.issueToken(
                new AuthenticatedActor(userId, role.name().toLowerCase(), Set.of(role), wards, "1001", "JWT", scopes),
                Duration.ofMinutes(30)
        );
    }

    private record WardEncounterFixture(
            String wardId,
            String wardCode,
            String roomTypeId,
            String occupiedBedId,
            String availableBedId,
            String encounterId,
            String inpatientNo
    ) {
    }

    private WardEncounterFixture createFixture(String tag) throws Exception {
        String wardCode = "WJ" + tag;
        String admin = tokenFor("9001", RoleCode.ADMIN, Set.of(wardCode));
        String resident = tokenFor("2001", RoleCode.RESIDENT, Set.of(wardCode));
        String headNurse = tokenFor("2010", RoleCode.HEAD_NURSE, Set.of(wardCode));

        MvcResult rtRes = mockMvc.perform(post("/api/inpatient/v1/config/room-types")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-t6a-rt-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"typeCode":"RT_J_%s","typeName":"隔离双人间","bedCount":2,"dailyFee":150.00,"status":"ACTIVE","sortNo":1}
                                """.formatted(tag)))
                .andExpect(status().isCreated())
                .andReturn();
        String roomTypeId = objectMapper.readTree(rtRes.getResponse().getContentAsString()).path("data").path("roomTypeId").asText();
        roomTypeIds.add(Long.parseLong(roomTypeId));

        MvcResult clRes = mockMvc.perform(post("/api/inpatient/v1/config/care-levels")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-t6a-cl-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"levelCode":"CL_J_%s","levelName":"一级护理","levelOrder":1,"dailyFee":80.00,"status":"ACTIVE","sortNo":1}
                                """.formatted(tag)))
                .andExpect(status().isCreated())
                .andReturn();
        String careLevelId = objectMapper.readTree(clRes.getResponse().getContentAsString()).path("data").path("careLevelId").asText();
        careLevelIds.add(Long.parseLong(careLevelId));

        MvcResult wardRes = mockMvc.perform(post("/api/inpatient/v1/config/wards")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-t6a-ward-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"wardCode":"%s","wardName":"共享安全测试病区%s","departmentId":"1001","genderPolicy":"MIXED","isolationSupported":true,"status":"ACTIVE"}
                                """.formatted(wardCode, tag)))
                .andExpect(status().isCreated())
                .andReturn();
        String wardId = objectMapper.readTree(wardRes.getResponse().getContentAsString()).path("data").path("wardId").asText();
        wardIds.add(Long.parseLong(wardId));

        mockMvc.perform(put("/api/inpatient/v1/config/wards/" + wardId + "/layout")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-t6a-layout-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "rooms": [{
                                    "roomNo": "J201",
                                    "roomTypeId": "%s",
                                    "floorNo": "2F",
                                    "genderRestriction": "MIXED",
                                    "isolationLevel": "CONTACT",
                                    "beds": [
                                      {"bedCode": "J201-01", "bedType": "STANDARD", "status": "AVAILABLE"},
                                      {"bedCode": "J201-02", "bedType": "STANDARD", "status": "AVAILABLE"}
                                    ]
                                  }]
                                }
                                """.formatted(roomTypeId)))
                .andExpect(status().isOk());

        MvcResult bedsRes = mockMvc.perform(get("/api/inpatient/v1/wards/" + wardId + "/beds")
                        .header("Authorization", headNurse))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode beds = objectMapper.readTree(bedsRes.getResponse().getContentAsString()).path("data");
        String occupiedBedId = beds.get(0).path("bedId").asText();
        String availableBedId = beds.get(1).path("bedId").asText();

        MvcResult appRes = mockMvc.perform(post("/api/inpatient/v1/admission-applications")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-t6a-app-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "patientId": "10001",
                                  "sourceType": "INTERNAL",
                                  "targetDepartmentId": "1001",
                                  "applicantDepartmentId": "1001",
                                  "preliminaryDiagnosisCode": "I20.0",
                                  "preliminaryDiagnosisName": "不稳定型心绞痛",
                                  "admissionReason": "T6A 共享与危急值契约测试"
                                }
                                """))
                .andExpect(status().isCreated())
                .andReturn();
        String appId = objectMapper.readTree(appRes.getResponse().getContentAsString()).path("data").path("applicationId").asText();
        applicationIds.add(Long.parseLong(appId));

        mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/submit")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-t6a-sub-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\": 0}"))
                .andExpect(status().isOk());

        MvcResult accRes = mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/accept")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-t6a-acc-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"wardId\":\"" + wardId + "\"}"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode accData = objectMapper.readTree(accRes.getResponse().getContentAsString()).path("data");
        String encounterId = accData.path("encounterId").asText();
        String inpatientNo = accData.path("inpatientNo").asText();
        encounterIds.add(Long.parseLong(encounterId));

        mockMvc.perform(post("/api/inpatient/v1/encounters/" + encounterId + "/bed-assignments")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-t6a-bed-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"bedId\":\"" + occupiedBedId + "\",\"mode\":\"OCCUPY\"}"))
                .andExpect(status().isCreated());

        MvcResult encDetail = mockMvc.perform(get("/api/inpatient/v1/encounters/" + encounterId)
                        .header("Authorization", headNurse))
                .andExpect(status().isOk())
                .andReturn();
        int encVersion = objectMapper.readTree(encDetail.getResponse().getContentAsString()).path("data").path("version").asInt();

        mockMvc.perform(post("/api/inpatient/v1/encounters/" + encounterId + "/admit")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-t6a-admit-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"attendingDoctorId":"3003","residentDoctorId":"3001","careLevelId":"%s","version":%d}
                                """.formatted(careLevelId, encVersion)))
                .andExpect(status().isOk());

        return new WardEncounterFixture(wardId, wardCode, roomTypeId, occupiedBedId, availableBedId, encounterId, inpatientNo);
    }

    @Test
    @DisplayName("J-01~J-06：严格校验服务 scope 与病区范围，J-03 仅返空床且严禁包含患者姓名")
    void shouldEnforceOpenScopesWardScopeAndNoPatientNameOnBedAvailability() throws Exception {
        String tag = "J1" + UUID.randomUUID().toString().replace("-", "").substring(0, 6);
        WardEncounterFixture fx = createFixture(tag);

        // 即使 ADMIN 缺少对应 scope，访问 /open/inpatient/v1 也必须返 403/50003
        String adminWithoutScope = tokenFor("9001", RoleCode.ADMIN, Set.of(fx.wardCode()));
        mockMvc.perform(get("/open/inpatient/v1/inpatients/" + fx.inpatientNo() + "/summary")
                        .header("Authorization", adminWithoutScope))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));

        mockMvc.perform(get("/open/inpatient/v1/wards/" + fx.wardId() + "/bed-availability")
                        .header("Authorization", adminWithoutScope))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));

        // 持错 scope（仅 inpatient:read 访问床位接口）返 403/50003
        String summaryOnly = openToken("9001", RoleCode.RESIDENT, Set.of(fx.wardCode()), Set.of("inpatient:read"));
        mockMvc.perform(get("/open/inpatient/v1/wards/" + fx.wardId() + "/bed-availability")
                        .header("Authorization", summaryOnly))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));

        // 跨病区即便携带正确 scope 仍返 403/50003
        String otherWardBedScope = openToken("2002", RoleCode.RESIDENT, Set.of("W_OTHER"), Set.of("inpatient.bed:read"));
        mockMvc.perform(get("/open/inpatient/v1/wards/" + fx.wardId() + "/bed-availability")
                        .header("Authorization", otherWardBedScope))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));

        // J-02 读取住院状态
        mockMvc.perform(get("/open/inpatient/v1/inpatients/" + fx.inpatientNo() + "/status")
                        .header("Authorization", summaryOnly))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.encounterId", is(fx.encounterId())))
                .andExpect(jsonPath("$.data.status", is("IN_HOSPITAL")));

        // J-03 读取空床：只返回 1 张 AVAILABLE 空床，绝不含患者姓名且 currentEncounterId 为空
        String bedScope = openToken("2001", RoleCode.RESIDENT, Set.of(fx.wardCode()), Set.of("inpatient.bed:read"));
        MvcResult bedRes = mockMvc.perform(get("/open/inpatient/v1/wards/" + fx.wardId() + "/bed-availability")
                        .param("roomTypeId", fx.roomTypeId())
                        .param("isolationRequired", "true")
                        .header("Authorization", bedScope))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()", is(1)))
                .andExpect(jsonPath("$.data[0].bedId", is(fx.availableBedId())))
                .andExpect(jsonPath("$.data[0].status", is("AVAILABLE")))
                .andExpect(jsonPath("$.data[0].currentEncounterId", nullValue()))
                .andReturn();
        String bedJson = bedRes.getResponse().getContentAsString();
        assertThat(bedJson).doesNotContain("patientName").doesNotContain("张心内");

        // J-04 读取有效医嘱：只返回 ACTIVE，不返回 DRAFT
        String resident = tokenFor("2001", RoleCode.RESIDENT, Set.of(fx.wardCode()));
        String nurse = tokenFor("2011", RoleCode.NURSE, Set.of(fx.wardCode()));
        // 创建一条草稿医嘱（不提交）
        mockMvc.perform(post("/api/inpatient/v1/encounters/" + fx.encounterId() + "/orders")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-j4-draft-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "orderType": "STAT",
                                  "startTime": "2026-12-21T01:00:00Z",
                                  "source": "MANUAL",
                                  "dryRun": false,
                                  "items": [{"itemType":"NURSING","itemCode":"N-D","itemName":"草稿监测","quantity":1.000,"unit":"次","frequencyCode":"ONCE","durationDays":1,"unitPrice":0.00,"highRisk":false,"skinTestRequired":false}]
                                }
                                """))
                .andExpect(status().isCreated());
        // 创建一条有效医嘱（提交+校对）
        MvcResult ordRes = mockMvc.perform(post("/api/inpatient/v1/encounters/" + fx.encounterId() + "/orders")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-j4-act-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "orderType": "LONG",
                                  "startTime": "2026-12-21T01:00:00Z",
                                  "source": "MANUAL",
                                  "dryRun": false,
                                  "items": [{"itemType":"NURSING","itemCode":"N-A","itemName":"心电监护","quantity":1.000,"unit":"次","frequencyCode":"QD","durationDays":1,"unitPrice":0.00,"highRisk":false,"skinTestRequired":false}]
                                }
                                """))
                .andExpect(status().isCreated())
                .andReturn();
        String activeOrderId = objectMapper.readTree(ordRes.getResponse().getContentAsString()).path("data").path("orderId").asText();
        mockMvc.perform(post("/api/inpatient/v1/orders/" + activeOrderId + "/submit")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-j4-sub-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":0}"))
                .andExpect(status().isOk());
        mockMvc.perform(post("/api/inpatient/v1/orders/" + activeOrderId + "/verify")
                        .header("Authorization", nurse)
                        .header("Idempotency-Key", "idem-j4-ver-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":1}"))
                .andExpect(status().isOk());

        String orderScope = openToken("2001", RoleCode.RESIDENT, Set.of(fx.wardCode()), Set.of("inpatient.order:read"));
        mockMvc.perform(get("/open/inpatient/v1/encounters/" + fx.encounterId() + "/active-orders")
                        .header("Authorization", orderScope))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()", is(1)))
                .andExpect(jsonPath("$.data[0].orderId", is(activeOrderId)))
                .andExpect(jsonPath("$.data[0].status", is("ACTIVE")));

        // J-06 读取工作量（只读）
        String workloadScope = openToken("2010", RoleCode.HEAD_NURSE, Set.of(fx.wardCode()), Set.of("inpatient.workload:read"));
        mockMvc.perform(get("/open/inpatient/v1/wards/" + fx.wardId() + "/workload")
                        .param("date", "2026-12-21")
                        .header("Authorization", workloadScope))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code", is(200)));
    }

    @Test
    @DisplayName("J-01 & J-05：未归档草稿不外露；归档质控退回（SUPERSEDED）后仅露有效版本且 qcRevisionNotice=true")
    void shouldExposeOnlyActiveArchiveAndQcRevisionNoticeOnOpenEmrAndSummary() throws Exception {
        String tag = "J5" + UUID.randomUUID().toString().replace("-", "").substring(0, 6);
        WardEncounterFixture fx = createFixture(tag);
        String admin = tokenFor("9001", RoleCode.ADMIN, Set.of(fx.wardCode()));
        String attending = tokenFor("2003", RoleCode.ATTENDING, Set.of(fx.wardCode()));
        String qc = tokenFor("5001", RoleCode.QC_OFFICER, Set.of(fx.wardCode()));
        String emrScope = openToken("2003", RoleCode.ATTENDING, Set.of(fx.wardCode()), Set.of("inpatient.emr:read", "inpatient:read"));

        MvcResult tplRes = mockMvc.perform(post("/api/inpatient/v1/config/emr-templates")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-j5-tpl-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "code": "TPL_J5_%s",
                                  "recordType": "ADMISSION",
                                  "name": "共享测试入院记录",
                                  "templateVersion": "1.0",
                                  "sectionSchema": {"sections":[{"code":"chiefComplaint","title":"主诉","required":true}]},
                                  "defaultContent": {"sections":[{"code":"chiefComplaint","title":"主诉","content":"胸痛1天","fields":{}}]},
                                  "status": "ACTIVE"
                                }
                                """.formatted(tag)))
                .andExpect(status().isCreated())
                .andReturn();
        String templateId = objectMapper.readTree(tplRes.getResponse().getContentAsString()).path("data").path("templateId").asText();
        templateIds.add(Long.parseLong(templateId));

        // 新建未归档草稿：J-05 不得暴露未归档草稿
        MvcResult recRes = mockMvc.perform(post("/api/inpatient/v1/encounters/" + fx.encounterId() + "/emr-records")
                        .header("Authorization", attending)
                        .header("Idempotency-Key", "idem-j5-rec-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"templateId":"%s","recordType":"ADMISSION","title":"入院记录","recordDate":"2026-12-21","recordSeq":1}
                                """.formatted(templateId)))
                .andExpect(status().isCreated())
                .andReturn();
        JsonNode recData = objectMapper.readTree(recRes.getResponse().getContentAsString()).path("data");
        String recordId = recData.path("recordId").asText();
        String versionId = recData.path("currentVersionId").asText();

        mockMvc.perform(get("/open/inpatient/v1/encounters/" + fx.encounterId() + "/emr-records")
                        .header("Authorization", emrScope))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()", is(0)));

        // 签名并完成两段式归档
        mockMvc.perform(post("/api/inpatient/v1/emr-records/" + recordId + "/sign")
                        .header("Authorization", attending)
                        .header("Idempotency-Key", "idem-j5-sign-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"versionId":"%s","attestation":"已审签","reviewed":true}
                                """.formatted(versionId)))
                .andExpect(status().isOk());

        MvcResult propRes = mockMvc.perform(post("/internal/inpatient/v1/ai/tools/propose_emr_archive:execute")
                        .header("Authorization", attending)
                        .header("Idempotency-Key", "idem-j5-prop-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"encounterId":"%s","args":{"recordId":"%s","versionId":"%s","archiveType":"PDF"}}
                                """.formatted(fx.encounterId(), recordId, versionId)))
                .andExpect(status().isOk())
                .andReturn();
        String confirmationId = objectMapper.readTree(propRes.getResponse().getContentAsString()).path("data").path("confirmationId").asText();

        mockMvc.perform(post("/api/inpatient/v1/emr-records/" + recordId + "/archive")
                        .header("Authorization", attending)
                        .header("Idempotency-Key", "idem-j5-arch-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"versionId":"%s","confirmationId":"%s","archiveType":"PDF"}
                                """.formatted(versionId, confirmationId)))
                .andExpect(status().isOk());

        // 归档后 J-05 可见，且 qcRevisionNotice=false，currentVersionId=归档版本
        mockMvc.perform(get("/open/inpatient/v1/encounters/" + fx.encounterId() + "/emr-records")
                        .header("Authorization", emrScope))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()", is(1)))
                .andExpect(jsonPath("$.data[0].currentVersionId", is(versionId)))
                .andExpect(jsonPath("$.data[0].qcRevisionNotice", is(false)));

        // 质控退回：旧归档置 SUPERSEDED，医生保存新修订草稿后，J-05/J-01 绝不暴露修订草稿 versionId，且 qcRevisionNotice=true
        MvcResult recNow = mockMvc.perform(get("/api/inpatient/v1/emr-records/" + recordId)
                        .header("Authorization", attending))
                .andExpect(status().isOk())
                .andReturn();
        int recVer = objectMapper.readTree(recNow.getResponse().getContentAsString()).path("data").path("version").asInt();

        mockMvc.perform(post("/api/inpatient/v1/emr-records/" + recordId + "/qc-return")
                        .header("Authorization", qc)
                        .header("Idempotency-Key", "idem-j5-qc-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"主诉时间描述不完整\",\"version\":" + recVer + "}"))
                .andExpect(status().isOk());

        mockMvc.perform(get("/open/inpatient/v1/encounters/" + fx.encounterId() + "/emr-records")
                        .header("Authorization", emrScope))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()", is(1)))
                .andExpect(jsonPath("$.data[0].currentVersionId", nullValue()))
                .andExpect(jsonPath("$.data[0].qcRevisionNotice", is(true)));

        mockMvc.perform(get("/open/inpatient/v1/inpatients/" + fx.inpatientNo() + "/summary")
                        .header("Authorization", emrScope))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.emrRecords.length()", is(1)))
                .andExpect(jsonPath("$.data.emrRecords[0].qcRevisionNotice", is(true)));
    }

    @Test
    @DisplayName("L-01/L-02/L-03：危急值队列、医生签收自动回写日常病程草稿、权限与乐观锁，以及 SBAR 交接班 AI 降级")
    void shouldHandleCriticalValueAckEmrDraftWritebackAndSbarHandoverDegradation() throws Exception {
        String tag = "L1" + UUID.randomUUID().toString().replace("-", "").substring(0, 6);
        WardEncounterFixture fx = createFixture(tag);
        String resident = tokenFor("2001", RoleCode.RESIDENT, Set.of(fx.wardCode()));
        String nurse = tokenFor("2011", RoleCode.NURSE, Set.of(fx.wardCode()));
        String admin = tokenFor("9001", RoleCode.ADMIN, Set.of(fx.wardCode()));

        long alertId = Math.abs(UUID.randomUUID().getMostSignificantBits()) % 1_000_000_000L + 700_000L;
        LocalDateTime reportedAt = LocalDateTime.now(ZoneOffset.UTC).minusMinutes(45);
        LocalDateTime deadlineAt = LocalDateTime.now(ZoneOffset.UTC).minusMinutes(15);
        jdbcTemplate.update("""
                INSERT INTO critical_value_alert
                (id, alert_no, encounter_id, inpatient_no, bed_no, source_type, item_name, value_text, ref_range,
                 reported_at, deadline_at, status, escalated, created_at, updated_at, version)
                VALUES (?, ?, ?, ?, ?, 'LIS', '血清钾', '6.8 mmol/L', '3.5-5.5 mmol/L', ?, ?, 'UNACKED', 0, ?, ?, 0)
                """,
                alertId, "CV" + tag, Long.parseLong(fx.encounterId()), fx.inpatientNo(), "J201-01",
                reportedAt, deadlineAt, reportedAt, reportedAt);

        // L-01：护士与医生可按病区查看危急值，ADMIN 返回 403
        mockMvc.perform(get("/api/inpatient/v1/wards/" + fx.wardId() + "/critical-values")
                        .param("status", "UNACKED")
                        .header("Authorization", nurse))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()", is(1)))
                .andExpect(jsonPath("$.data[0].alertId", is(Long.toString(alertId))))
                .andExpect(jsonPath("$.data[0].itemName", is("血清钾")));

        mockMvc.perform(get("/api/inpatient/v1/wards/" + fx.wardId() + "/critical-values")
                        .header("Authorization", admin))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));

        // L-02：非医生不可签收处置危急值
        mockMvc.perform(post("/api/inpatient/v1/critical-values/" + alertId + "/ack")
                        .header("Authorization", nurse)
                        .header("Idempotency-Key", "idem-l2-nurse-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"actionNote\":\"尝试护士签收\",\"version\":0}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));

        // L-02：版本号不符返 409/50007
        mockMvc.perform(post("/api/inpatient/v1/critical-values/" + alertId + "/ack")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-l2-ver-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"actionNote\":\"已静脉补钙降钾\",\"version\":99}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.VERSION_CONFLICT.getCode())));

        // L-02：医生签收成功，置 ACKED 并自动回写一条 DAILY_COURSE DRAFT 病程草稿
        MvcResult ackRes = mockMvc.perform(post("/api/inpatient/v1/critical-values/" + alertId + "/ack")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-l2-ok-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"actionNote\":\"已予葡萄糖酸钙静脉推注并复查电解质\",\"version\":0}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("ACKED")))
                .andExpect(jsonPath("$.data.actionNote", is("已予葡萄糖酸钙静脉推注并复查电解质")))
                .andExpect(jsonPath("$.data.linkedEmrRecordId", notNullValue()))
                .andReturn();
        String linkedEmrId = objectMapper.readTree(ackRes.getResponse().getContentAsString()).path("data").path("linkedEmrRecordId").asText();

        String emrStatus = jdbcTemplate.queryForObject(
                "SELECT status FROM emr_record WHERE id = ?", String.class, Long.parseLong(linkedEmrId));
        String emrType = jdbcTemplate.queryForObject(
                "SELECT record_type FROM emr_record WHERE id = ?", String.class, Long.parseLong(linkedEmrId));
        assertThat(emrStatus).isEqualTo("DRAFT");
        assertThat(emrType).isEqualTo("DAILY_COURSE");

        // 同键重放返原结果，换键重复签收返 409/50005
        mockMvc.perform(post("/api/inpatient/v1/critical-values/" + alertId + "/ack")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-l2-ok-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"actionNote\":\"已予葡萄糖酸钙静脉推注并复查电解质\",\"version\":0}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.linkedEmrRecordId", is(linkedEmrId)));

        mockMvc.perform(post("/api/inpatient/v1/critical-values/" + alertId + "/ack")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-l2-dup-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"actionNote\":\"重复签收\",\"version\":1}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())));

        // L-03：AI-002 抛异常时 SBAR 交接班必须平滑降级返回 200 完整报告
        doThrow(new DomainExceptions.ExternalServiceException("公共 AI 暂不可用"))
                .when(aiPort).structured(any());

        mockMvc.perform(get("/api/inpatient/v1/wards/" + fx.wardId() + "/handover-report")
                        .param("shiftCode", "DAY")
                        .param("date", "2026-12-21")
                        .header("Authorization", nurse))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.wardId", is(fx.wardId())))
                .andExpect(jsonPath("$.data.shiftCode", is("DAY")))
                .andExpect(jsonPath("$.data.patientCount", greaterThanOrEqualTo(1)))
                .andExpect(jsonPath("$.data.criticalCount", greaterThanOrEqualTo(1)))
                .andExpect(jsonPath("$.data.items[0].encounterId", is(fx.encounterId())))
                // SBAR 必须带真实床位与患者姓名（旧代码床位映射键用错，恒为「床位待定」且无姓名）
                .andExpect(jsonPath("$.data.items[0].bedCode", is("J201-01")))
                .andExpect(jsonPath("$.data.items[0].patientName", is("张心内")))
                .andExpect(jsonPath("$.data.items[0].situation",
                        org.hamcrest.Matchers.containsString("张心内")))
                .andExpect(jsonPath("$.data.items[0].situation",
                        org.hamcrest.Matchers.containsString("J201-01床")))
                .andExpect(jsonPath("$.data.items[0].recommendation", notNullValue()));
    }
}
