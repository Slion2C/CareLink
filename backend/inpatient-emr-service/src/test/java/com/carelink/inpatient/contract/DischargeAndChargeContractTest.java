package com.carelink.inpatient.contract;

import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.domain.exception.ErrorCode;
import com.carelink.inpatient.infrastructure.integration.port.BillingPort;
import com.carelink.inpatient.infrastructure.integration.stub.StubBillingPort;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.JwtTokenService;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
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

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * AGY T5A（Issue #12，模块 H：H-01~H-10）出院流程、费用锁批、PAY-C01~03 公共模拟缴费/退费、
 * 首轮联调第 5/6 步与财务安全红线契约红灯测试（严禁 Grok 删改断言）。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class DischargeAndChargeContractTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private JwtTokenService jwtTokenService;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JdbcTemplate jdbcTemplate;
    @SpyBean private StubBillingPort billingPort;

    private final List<Long> encounterIds = new ArrayList<>();
    private final List<Long> applicationIds = new ArrayList<>();
    private final List<Long> templateIds = new ArrayList<>();
    private final List<Long> wardIds = new ArrayList<>();
    private final List<Long> roomTypeIds = new ArrayList<>();
    private final List<Long> careLevelIds = new ArrayList<>();

    @AfterEach
    void cleanup() {
        Mockito.reset(billingPort);
        for (Long encId : encounterIds) {
            jdbcTemplate.update("DELETE FROM inpatient_discharge WHERE encounter_id = ?", encId);
            jdbcTemplate.update("DELETE FROM inpatient_charge_item WHERE encounter_id = ?", encId);
            jdbcTemplate.update("DELETE FROM execution_task WHERE encounter_id = ?", encId);
            jdbcTemplate.update("DELETE FROM order_execution_plan WHERE order_id IN (SELECT id FROM inpatient_order WHERE encounter_id = ?)", encId);
            jdbcTemplate.update("DELETE FROM order_item WHERE order_id IN (SELECT id FROM inpatient_order WHERE encounter_id = ?)", encId);
            jdbcTemplate.update("DELETE FROM inpatient_order WHERE encounter_id = ?", encId);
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

    private record AdmittedContext(String encounterId, String wardCode, String bedId, String careLevelId) {
    }

    private AdmittedContext createAdmittedEncounter(String tag) throws Exception {
        String wardCode = "WH" + tag;
        String admin = tokenFor("9001", RoleCode.ADMIN, Set.of(wardCode));
        String resident = tokenFor("2001", RoleCode.RESIDENT, Set.of(wardCode));
        String headNurse = tokenFor("2010", RoleCode.HEAD_NURSE, Set.of(wardCode));

        MvcResult rtRes = mockMvc.perform(post("/api/inpatient/v1/config/room-types")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-t5a-rt-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"typeCode":"RT_%s","typeName":"标准双人间","bedCount":2,"dailyFee":120.00,"status":"ACTIVE","sortNo":1}
                                """.formatted(tag)))
                .andExpect(status().isCreated())
                .andReturn();
        String roomTypeId = objectMapper.readTree(rtRes.getResponse().getContentAsString()).path("data").path("roomTypeId").asText();
        roomTypeIds.add(Long.parseLong(roomTypeId));

        MvcResult clRes = mockMvc.perform(post("/api/inpatient/v1/config/care-levels")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-t5a-cl-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"levelCode":"CL_%s","levelName":"一级护理","levelOrder":1,"dailyFee":80.00,"status":"ACTIVE","sortNo":1}
                                """.formatted(tag)))
                .andExpect(status().isCreated())
                .andReturn();
        String careLevelId = objectMapper.readTree(clRes.getResponse().getContentAsString()).path("data").path("careLevelId").asText();
        careLevelIds.add(Long.parseLong(careLevelId));

        MvcResult wardRes = mockMvc.perform(post("/api/inpatient/v1/config/wards")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-t5a-ward-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"wardCode":"%s","wardName":"结算测试病区%s","departmentId":"1001","genderPolicy":"MIXED","isolationSupported":false,"status":"ACTIVE"}
                                """.formatted(wardCode, tag)))
                .andExpect(status().isCreated())
                .andReturn();
        String wardId = objectMapper.readTree(wardRes.getResponse().getContentAsString()).path("data").path("wardId").asText();
        wardIds.add(Long.parseLong(wardId));

        mockMvc.perform(put("/api/inpatient/v1/config/wards/" + wardId + "/layout")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-t5a-layout-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "rooms": [{
                                    "roomNo": "H101",
                                    "roomTypeId": "%s",
                                    "floorNo": "1F",
                                    "genderRestriction": "MIXED",
                                    "isolationLevel": "NONE",
                                    "beds": [{"bedCode": "H101-01", "bedType": "STANDARD", "status": "AVAILABLE"}]
                                  }]
                                }
                                """.formatted(roomTypeId)))
                .andExpect(status().isOk());

        MvcResult bedsRes = mockMvc.perform(get("/api/inpatient/v1/wards/" + wardId + "/beds")
                        .header("Authorization", headNurse))
                .andExpect(status().isOk())
                .andReturn();
        String bedId = objectMapper.readTree(bedsRes.getResponse().getContentAsString()).path("data").get(0).path("bedId").asText();

        MvcResult appRes = mockMvc.perform(post("/api/inpatient/v1/admission-applications")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-t5a-app-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "patientId": "10001",
                                  "sourceType": "INTERNAL",
                                  "targetDepartmentId": "1001",
                                  "applicantDepartmentId": "1001",
                                  "preliminaryDiagnosisCode": "I20.0",
                                  "preliminaryDiagnosisName": "不稳定型心绞痛机密诊断",
                                  "admissionReason": "模块H结算与出院契约测试"
                                }
                                """))
                .andExpect(status().isCreated())
                .andReturn();
        String appId = objectMapper.readTree(appRes.getResponse().getContentAsString()).path("data").path("applicationId").asText();
        applicationIds.add(Long.parseLong(appId));

        mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/submit")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-t5a-sub-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\": 0}"))
                .andExpect(status().isOk());

        MvcResult accRes = mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/accept")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-t5a-acc-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"wardId\":\"" + wardId + "\"}"))
                .andExpect(status().isOk())
                .andReturn();
        String encounterId = objectMapper.readTree(accRes.getResponse().getContentAsString()).path("data").path("encounterId").asText();
        encounterIds.add(Long.parseLong(encounterId));

        mockMvc.perform(post("/api/inpatient/v1/encounters/" + encounterId + "/bed-assignments")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-t5a-bed-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"bedId\":\"" + bedId + "\",\"mode\":\"OCCUPY\"}"))
                .andExpect(status().isCreated());

        MvcResult encDetail = mockMvc.perform(get("/api/inpatient/v1/encounters/" + encounterId)
                        .header("Authorization", headNurse))
                .andExpect(status().isOk())
                .andReturn();
        int encVersion = objectMapper.readTree(encDetail.getResponse().getContentAsString()).path("data").path("version").asInt();

        mockMvc.perform(post("/api/inpatient/v1/encounters/" + encounterId + "/admit")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-t5a-admit-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"attendingDoctorId":"3003","residentDoctorId":"3001","careLevelId":"%s","version":%d}
                                """.formatted(careLevelId, encVersion)))
                .andExpect(status().isOk());

        return new AdmittedContext(encounterId, wardCode, bedId, careLevelId);
    }

    private void createAndSignDischargeSummary(AdmittedContext ctx, String tag) throws Exception {
        String admin = tokenFor("9001", RoleCode.ADMIN, Set.of(ctx.wardCode()));
        String attending = tokenFor("2003", RoleCode.ATTENDING, Set.of(ctx.wardCode()));

        MvcResult tplRes = mockMvc.perform(post("/api/inpatient/v1/config/emr-templates")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-t5a-tpl-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "code": "TPL_DIS_%s",
                                  "recordType": "DISCHARGE",
                                  "name": "标准出院小结",
                                  "templateVersion": "1.0",
                                  "sectionSchema": {
                                    "sections": [
                                      {"code": "dischargeSummary", "title": "出院情况与医嘱", "required": true}
                                    ]
                                  },
                                  "defaultContent": {
                                    "sections": [
                                      {"code": "dischargeSummary", "title": "出院情况与医嘱", "content": "症状好转准予出院", "fields": {}}
                                    ]
                                  },
                                  "status": "ACTIVE"
                                }
                                """.formatted(tag)))
                .andExpect(status().isCreated())
                .andReturn();
        String templateId = objectMapper.readTree(tplRes.getResponse().getContentAsString()).path("data").path("templateId").asText();
        templateIds.add(Long.parseLong(templateId));

        MvcResult recRes = mockMvc.perform(post("/api/inpatient/v1/encounters/" + ctx.encounterId() + "/emr-records")
                        .header("Authorization", attending)
                        .header("Idempotency-Key", "idem-t5a-emr-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"templateId":"%s","recordType":"DISCHARGE","title":"出院小结","recordDate":"2026-12-21","recordSeq":1}
                                """.formatted(templateId)))
                .andExpect(status().isCreated())
                .andReturn();
        JsonNode rec = objectMapper.readTree(recRes.getResponse().getContentAsString()).path("data");
        String recordId = rec.path("recordId").asText();
        String versionId = rec.path("currentVersionId").asText();

        mockMvc.perform(post("/api/inpatient/v1/emr-records/" + recordId + "/sign")
                        .header("Authorization", attending)
                        .header("Idempotency-Key", "idem-t5a-sign-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"versionId":"%s","attestation":"本人已核对出院小结内容","reviewed":true}
                                """.formatted(versionId)))
                .andExpect(status().isOk());
    }

    @Test
    @DisplayName("H-05/06/09/10：幂等生成日费、调整数量金额与作废红冲（严禁物理删除）")
    void shouldGenerateVoidAndAdjustChargesIdempotentlyWithoutPhysicalDelete() throws Exception {
        String tag = "C1" + UUID.randomUUID().toString().replace("-", "").substring(0, 6);
        AdmittedContext ctx = createAdmittedEncounter(tag);
        // 模拟患者自 2026-12-20 起占床，覆盖 [2026-12-20, 2026-12-21] 两个自然日
        jdbcTemplate.update(
                "UPDATE bed_assignment SET started_at = TIMESTAMP '2026-12-20 00:00:00' WHERE encounter_id = ?",
                Long.parseLong(ctx.encounterId()));
        String resident = tokenFor("2001", RoleCode.RESIDENT, Set.of(ctx.wardCode()));

        // H-06 生成 2 天床位+护理费（共 4 条 = 2 * 120 + 2 * 80 = 400.00）
        MvcResult gen1 = mockMvc.perform(post("/api/inpatient/v1/encounters/" + ctx.encounterId() + "/charges/generate")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-gen-1-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"fromDate\":\"2026-12-20\",\"toDate\":\"2026-12-21\",\"forceRecalculate\":false}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code", is(200)))
                .andExpect(jsonPath("$.data.encounterId", is(ctx.encounterId())))
                .andExpect(jsonPath("$.data.generatedCount", is(4)))
                .andExpect(jsonPath("$.data.generatedAt", notNullValue()))
                .andExpect(jsonPath("$.data.items.length()", is(4)))
                .andReturn();
        assertThat(new BigDecimal(objectMapper.readTree(gen1.getResponse().getContentAsString())
                .path("data").path("totalAmount").asText())).isEqualByComparingTo("400.00");

        // 换新 Idempotency-Key 重复 H-06（forceRecalculate=false）不得重复记账
        mockMvc.perform(post("/api/inpatient/v1/encounters/" + ctx.encounterId() + "/charges/generate")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-gen-2-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"fromDate\":\"2026-12-20\",\"toDate\":\"2026-12-21\",\"forceRecalculate\":false}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.generatedCount", is(0)));

        // H-05 分页查得 4 条 UNBILLED（校验冻结字段 chargeKey/sourceId/selfPayFlag/reimbursableFlag）
        MvcResult listRes = mockMvc.perform(get("/api/inpatient/v1/encounters/" + ctx.encounterId() + "/charges")
                        .param("status", "UNBILLED")
                        .header("Authorization", resident))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.total", is(4)))
                .andExpect(jsonPath("$.data.items[0].chargeKey", notNullValue()))
                .andExpect(jsonPath("$.data.items[0].sourceId", notNullValue()))
                .andExpect(jsonPath("$.data.items[0].selfPayFlag", is(false)))
                .andExpect(jsonPath("$.data.items[0].reimbursableFlag", is(true)))
                .andReturn();
        JsonNode items = objectMapper.readTree(listRes.getResponse().getContentAsString()).path("data").path("items");
        String firstChargeId = items.get(0).path("chargeId").asText();
        int firstVersion = items.get(0).path("version").asInt();
        String secondChargeId = items.get(1).path("chargeId").asText();
        int secondVersion = items.get(1).path("version").asInt();

        // H-10 金额与单价*数量不一致返回 400/50001
        mockMvc.perform(post("/api/inpatient/v1/charges/" + firstChargeId + "/adjust")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-adj-bad-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"quantity":1.500,"unitPrice":100.00,"amount":999.00,"reason":"金额不符测试","version":%d}
                                """.formatted(firstVersion)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code", is(ErrorCode.INVALID_PARAMETER.getCode())));

        // H-10 合法调整（支持 3 位小数数量与 2 位小数金额）
        mockMvc.perform(post("/api/inpatient/v1/charges/" + firstChargeId + "/adjust")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-adj-ok-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"quantity":1.500,"unitPrice":100.00,"amount":150.00,"reason":"按实际占用调整","version":%d}
                                """.formatted(firstVersion)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.amount", is(150.0)));

        // H-09 作废未提交费用：严禁物理 DELETE，仅置 VOID 并留痕
        mockMvc.perform(post("/api/inpatient/v1/charges/" + secondChargeId + "/void")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-void-1-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"重复计费作废\",\"version\":" + secondVersion + "}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("VOID")))
                .andExpect(jsonPath("$.data.voidReason", is("重复计费作废")));

        Long dbCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM inpatient_charge_item WHERE encounter_id = ?", Long.class, Long.parseLong(ctx.encounterId()));
        assertThat(dbCount).isEqualTo(4L);

        // 已作废项不可二次作废
        mockMvc.perform(post("/api/inpatient/v1/charges/" + secondChargeId + "/void")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-void-2-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"重复作废\",\"version\":" + (secondVersion + 1) + "}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())));
    }

    private static String hospitalToday() {
        return LocalDate.now(ZoneId.of("Asia/Shanghai")).toString();
    }

    @Test
    @DisplayName("首轮联调第 5 步：H-01→H-07(PAY-C01)→H-08(PAY-C02只读)→H-03 服务端复核与床位释放")
    void shouldCompleteFullScenario5DischargeWithServerSidePayCheckAndBedRelease() throws Exception {
        String tag = "S5" + UUID.randomUUID().toString().replace("-", "").substring(0, 6);
        String today = hospitalToday();
        AdmittedContext ctx = createAdmittedEncounter(tag);
        String resident = tokenFor("2001", RoleCode.RESIDENT, Set.of(ctx.wardCode()));
        String headNurse = tokenFor("2010", RoleCode.HEAD_NURSE, Set.of(ctx.wardCode()));

        mockMvc.perform(post("/api/inpatient/v1/encounters/" + ctx.encounterId() + "/charges/generate")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-s5-gen-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"fromDate\":\"" + today + "\",\"toDate\":\"" + today + "\",\"forceRecalculate\":false}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.generatedCount", is(2)));

        // H-01 发起出院（201，校验冻结字段 dischargeType/debtWarning）
        MvcResult initRes = mockMvc.perform(post("/api/inpatient/v1/encounters/" + ctx.encounterId() + "/discharge")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-s5-init-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"plannedDischargeDate\":\"" + today + "\",\"reason\":\"病情好转\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.code", is(200)))
                .andExpect(jsonPath("$.data.dischargeId", notNullValue()))
                .andExpect(jsonPath("$.data.dischargeType", is("IMPROVED")))
                .andExpect(jsonPath("$.data.debtWarning", is(false)))
                .andExpect(jsonPath("$.data.settlementStatus", is("UNSETTLED")))
                .andReturn();
        String dischargeId = objectMapper.readTree(initRes.getResponse().getContentAsString()).path("data").path("dischargeId").asText();

        // H-02 查询出院流程
        mockMvc.perform(get("/api/inpatient/v1/discharges/" + dischargeId)
                        .header("Authorization", headNurse))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.dischargeId", is(dischargeId)));

        // 严禁传医生登录账号代付
        mockMvc.perform(post("/api/inpatient/v1/encounters/" + ctx.encounterId() + "/charges/submit")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-s5-docpayer-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"payerUserId\":\"2001\"}"))
                .andExpect(status().is4xxClientError());

        // 查得 2 条 UNBILLED，仅传 1 条未覆盖全集应拒绝
        MvcResult chargesRes = mockMvc.perform(get("/api/inpatient/v1/encounters/" + ctx.encounterId() + "/charges")
                        .param("status", "UNBILLED")
                        .header("Authorization", resident))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode unbilled = objectMapper.readTree(chargesRes.getResponse().getContentAsString()).path("data").path("items");
        String onlyOneId = unbilled.get(0).path("chargeId").asText();

        mockMvc.perform(post("/api/inpatient/v1/encounters/" + ctx.encounterId() + "/charges/submit")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-s5-partial-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"chargeIds\":[\"" + onlyOneId + "\"],\"payerUserId\":\"88001\"}"))
                .andExpect(status().is4xxClientError());

        // 正常 H-07 锁批并调 PAY-C01
        MvcResult submitRes = mockMvc.perform(post("/api/inpatient/v1/encounters/" + ctx.encounterId() + "/charges/submit")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-s5-sub-1-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"payerUserId\":\"88001\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.encounterId", is(ctx.encounterId())))
                .andExpect(jsonPath("$.data.status", is("SUBMITTED")))
                .andExpect(jsonPath("$.data.submittedCount", is(2)))
                .andExpect(jsonPath("$.data.submittedAt", notNullValue()))
                .andExpect(jsonPath("$.data.payOrderNo", notNullValue()))
                .andReturn();
        JsonNode submitData = objectMapper.readTree(submitRes.getResponse().getContentAsString()).path("data");
        String batchNo = submitData.path("batchNo").asText();
        String payOrderNo = submitData.path("payOrderNo").asText();
        assertThat(submitData.path("bizOrderNo").asText()).isEqualTo(batchNo);

        // 校验 PAY-C01 映射：title 禁含诊断、sourceId == chargeId、itemType 为 BED_FEE/CARE_FEE
        ArgumentCaptor<BillingPort.PaymentCreateRequest> payCaptor = ArgumentCaptor.forClass(BillingPort.PaymentCreateRequest.class);
        verify(billingPort).createPayOrder(payCaptor.capture(), anyString());
        BillingPort.PaymentCreateRequest payReq = payCaptor.getValue();
        assertThat(payReq.bizType()).isEqualTo(BillingPort.BIZ_TYPE_INPATIENT_SETTLEMENT);
        assertThat(payReq.bizOrderNo()).isEqualTo(batchNo);
        assertThat(payReq.userId()).isEqualTo("88001");
        assertThat(payReq.title()).doesNotContain("机密诊断").doesNotContain("心绞痛");
        assertThat(payReq.items()).extracting(BillingPort.PaymentItem::itemType)
                .containsExactlyInAnyOrder("BED_FEE", "CARE_FEE");

        // 同批次重复提交（换新 Idempotency-Key 模拟响应丢失）返回同一 batchNo 与 payOrderNo
        mockMvc.perform(post("/api/inpatient/v1/encounters/" + ctx.encounterId() + "/charges/submit")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-s5-sub-replay-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"payerUserId\":\"88001\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.batchNo", is(batchNo)))
                .andExpect(jsonPath("$.data.payOrderNo", is(payOrderNo)));

        // 同批次更换付款人返 409/50008
        mockMvc.perform(post("/api/inpatient/v1/encounters/" + ctx.encounterId() + "/charges/submit")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-s5-sub-diffpayer-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"payerUserId\":\"88002\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.IDEMPOTENCY_CONFLICT.getCode())));

        // 已提交费用不可作废/调整
        mockMvc.perform(post("/api/inpatient/v1/charges/" + onlyOneId + "/void")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-s5-void-sub-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"试图作废已提交项\",\"version\":1}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())));

        // H-08 只读查询（未付，校验 inpatientNo/lastSyncedAt 且不含 prepaidAmount）
        MvcResult accPending = mockMvc.perform(get("/api/inpatient/v1/encounters/" + ctx.encounterId() + "/account")
                        .header("Authorization", headNurse))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.inpatientNo", notNullValue()))
                .andExpect(jsonPath("$.data.lastSyncedAt", notNullValue()))
                .andExpect(jsonPath("$.data.payOrderNo", is(payOrderNo)))
                .andExpect(jsonPath("$.data.payStatus", is("PENDING_PAYMENT")))
                .andExpect(jsonPath("$.data.settlementStatus", is("SETTLING")))
                .andReturn();
        assertThat(objectMapper.readTree(accPending.getResponse().getContentAsString())
                .path("data").has("prepaidAmount")).isFalse();

        // 未付款 H-03 拒绝出院
        mockMvc.perform(post("/api/inpatient/v1/discharges/" + dischargeId + "/complete")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-s5-comp-unpaid-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"settlementNo\":\"" + batchNo + "\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())));

        // 模拟患者在 OP-06 付款
        billingPort.markPaid(payOrderNo);

        // H-08 只读不写库：payStatus=PAID，但本地 settlementStatus 仍为 SETTLING
        mockMvc.perform(get("/api/inpatient/v1/encounters/" + ctx.encounterId() + "/account")
                        .header("Authorization", headNurse))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.payStatus", is("PAID")))
                .andExpect(jsonPath("$.data.settlementStatus", is("SETTLING")));

        // 未签出院小结 H-03 拒绝出院
        mockMvc.perform(post("/api/inpatient/v1/discharges/" + dischargeId + "/complete")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-s5-comp-nosum-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"settlementNo\":\"" + batchNo + "\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())));

        // 签完出院小结
        createAndSignDischargeSummary(ctx, tag);

        // 模拟 PAY-C02 返回患者错配 -> H-03 拒出院
        doReturn(new BillingPort.PayOrderStatusView(
                payOrderNo, BillingPort.BIZ_TYPE_INPATIENT_SETTLEMENT, batchNo, "99999",
                new BigDecimal("200.00"), new BigDecimal("200.00"), BigDecimal.ZERO,
                "PAID", OffsetDateTime.now(ZoneOffset.UTC), "TX-WRONG", null
        )).when(billingPort).queryPayOrder(payOrderNo);
        mockMvc.perform(post("/api/inpatient/v1/discharges/" + dischargeId + "/complete")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-s5-comp-wrongpt-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"settlementNo\":\"" + batchNo + "\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())));

        // 模拟 PAY-C02 返回实付金额不足 -> H-03 拒出院
        doReturn(new BillingPort.PayOrderStatusView(
                payOrderNo, BillingPort.BIZ_TYPE_INPATIENT_SETTLEMENT, batchNo, "10001",
                new BigDecimal("200.00"), new BigDecimal("199.00"), BigDecimal.ZERO,
                "PAID", OffsetDateTime.now(ZoneOffset.UTC), "TX-SHORT", null
        )).when(billingPort).queryPayOrder(payOrderNo);
        mockMvc.perform(post("/api/inpatient/v1/discharges/" + dischargeId + "/complete")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-s5-comp-short-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"settlementNo\":\"" + batchNo + "\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())));

        // 恢复正常 PAY-C02 并完成出院
        Mockito.reset(billingPort);
        mockMvc.perform(post("/api/inpatient/v1/discharges/" + dischargeId + "/complete")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-s5-comp-ok-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"settlementNo\":\"" + batchNo + "\",\"note\":\"核对无误准予离院\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("COMPLETED")))
                .andExpect(jsonPath("$.data.settlementStatus", is("SETTLED")))
                .andExpect(jsonPath("$.data.dischargeSummaryRecordId", notNullValue()));

        // 验证数据库最终态：费用 SETTLED、住院 DISCHARGED、床位 CLEANING 且 current_encounter_id 为空、有效占床已 RELEASED
        Long unsettledCharges = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM inpatient_charge_item WHERE encounter_id = ? AND status <> 'SETTLED'",
                Long.class, Long.parseLong(ctx.encounterId()));
        assertThat(unsettledCharges).isZero();
        String encStatus = jdbcTemplate.queryForObject(
                "SELECT status FROM inpatient_encounter WHERE id = ?", String.class, Long.parseLong(ctx.encounterId()));
        assertThat(encStatus).isEqualTo("DISCHARGED");
        String bedStatus = jdbcTemplate.queryForObject(
                "SELECT status FROM bed WHERE id = ?", String.class, Long.parseLong(ctx.bedId()));
        assertThat(bedStatus).isEqualTo("CLEANING");
        Long bedEnc = jdbcTemplate.queryForObject(
                "SELECT current_encounter_id FROM bed WHERE id = ?", Long.class, Long.parseLong(ctx.bedId()));
        assertThat(bedEnc).isNull();
        Long activeAssignments = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM bed_assignment WHERE encounter_id = ? AND status IN ('ACTIVE', 'RESERVED')",
                Long.class, Long.parseLong(ctx.encounterId()));
        assertThat(activeAssignments).isZero();
        Long releasedAssignments = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM bed_assignment WHERE encounter_id = ? AND status = 'RELEASED'",
                Long.class, Long.parseLong(ctx.encounterId()));
        assertThat(releasedAssignments).isEqualTo(1L);
    }

    @Test
    @DisplayName("零费用出院：H-07 标记无需付款（严禁调用 PAY-C01 伪造流水）并可正常完成出院")
    void shouldHandleZeroFeeDischargeWithoutForgingPaymentOrder() throws Exception {
        String tag = "Z0" + UUID.randomUUID().toString().replace("-", "").substring(0, 6);
        AdmittedContext ctx = createAdmittedEncounter(tag);
        String resident = tokenFor("2001", RoleCode.RESIDENT, Set.of(ctx.wardCode()));
        String headNurse = tokenFor("2010", RoleCode.HEAD_NURSE, Set.of(ctx.wardCode()));

        MvcResult initRes = mockMvc.perform(post("/api/inpatient/v1/encounters/" + ctx.encounterId() + "/discharge")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-z0-init-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"plannedDischargeDate\":\"2026-12-21\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        String dischargeId = objectMapper.readTree(initRes.getResponse().getContentAsString()).path("data").path("dischargeId").asText();

        mockMvc.perform(post("/api/inpatient/v1/encounters/" + ctx.encounterId() + "/charges/submit")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-z0-sub-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"payerUserId\":\"88001\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("SUBMITTED")))
                .andExpect(jsonPath("$.data.totalAmount", is(0)))
                .andExpect(jsonPath("$.data.payOrderNo", nullValue()));

        verify(billingPort, never()).createPayOrder(any(), anyString());

        createAndSignDischargeSummary(ctx, tag);

        mockMvc.perform(post("/api/inpatient/v1/discharges/" + dischargeId + "/complete")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-z0-comp-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("COMPLETED")))
                .andExpect(jsonPath("$.data.settlementStatus", is("SETTLED")));
    }

    @Test
    @DisplayName("首轮联调第 6 步：未付已建单拒撤；已付未出院先置 REFUND_PENDING 阻断 H-03 再调 PAY-C03 全额退并保留追溯")
    void shouldRejectCancelWhenUnpaidAndRefundFullWhenPaidInScenario6() throws Exception {
        String tag = "S6" + UUID.randomUUID().toString().replace("-", "").substring(0, 6);
        String today = hospitalToday();
        AdmittedContext ctx = createAdmittedEncounter(tag);
        String resident = tokenFor("2001", RoleCode.RESIDENT, Set.of(ctx.wardCode()));
        String headNurse = tokenFor("2010", RoleCode.HEAD_NURSE, Set.of(ctx.wardCode()));

        mockMvc.perform(post("/api/inpatient/v1/encounters/" + ctx.encounterId() + "/charges/generate")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-s6-gen-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"fromDate\":\"" + today + "\",\"toDate\":\"" + today + "\"}"))
                .andExpect(status().isOk());

        MvcResult initRes = mockMvc.perform(post("/api/inpatient/v1/encounters/" + ctx.encounterId() + "/discharge")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-s6-init-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"plannedDischargeDate\":\"" + today + "\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        String dischargeId = objectMapper.readTree(initRes.getResponse().getContentAsString()).path("data").path("dischargeId").asText();

        MvcResult subRes = mockMvc.perform(post("/api/inpatient/v1/encounters/" + ctx.encounterId() + "/charges/submit")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-s6-sub-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"payerUserId\":\"88001\"}"))
                .andExpect(status().isOk())
                .andReturn();
        String batchNo = objectMapper.readTree(subRes.getResponse().getContentAsString()).path("data").path("batchNo").asText();
        String payOrderNo = objectMapper.readTree(subRes.getResponse().getContentAsString()).path("data").path("payOrderNo").asText();

        MvcResult disNow = mockMvc.perform(get("/api/inpatient/v1/discharges/" + dischargeId)
                        .header("Authorization", resident))
                .andExpect(status().isOk())
                .andReturn();
        int disVer = objectMapper.readTree(disNow.getResponse().getContentAsString()).path("data").path("version").asInt();

        // 未付但已建单：拒绝撤销
        mockMvc.perform(post("/api/inpatient/v1/discharges/" + dischargeId + "/cancel")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-s6-cancel-unpaid-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"未付款想取消\",\"version\":" + disVer + "}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())));

        // 模拟付款并签出院小结
        billingPort.markPaid(payOrderNo);
        createAndSignDischargeSummary(ctx, tag);

        // 模拟 PAY-C03 首次超时失败：费用必须落盘 REFUND_PENDING 并阻断并发 H-03
        doThrow(new DomainExceptions.ExternalServiceException("退款接口超时"))
                .when(billingPort).refundPayOrder(any(), anyString());

        mockMvc.perform(post("/api/inpatient/v1/discharges/" + dischargeId + "/cancel")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-s6-cancel-fail-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"病情变化暂缓出院\",\"version\":" + disVer + "}"))
                .andExpect(status().isFailedDependency())
                .andExpect(jsonPath("$.code", is(ErrorCode.EXTERNAL_DEPENDENCY_UNAVAILABLE.getCode())));

        Long refundPendingCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM inpatient_charge_item WHERE encounter_id = ? AND status = 'REFUND_PENDING'",
                Long.class, Long.parseLong(ctx.encounterId()));
        assertThat(refundPendingCount).isEqualTo(2L);

        // REFUND_PENDING 必须阻断 H-03 完成出院
        mockMvc.perform(post("/api/inpatient/v1/discharges/" + dischargeId + "/complete")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-s6-comp-blocked-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"settlementNo\":\"" + batchNo + "\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())));

        // 恢复 PAY-C03，重新查询最新 version 后重试 H-04 成功整单全额退费
        Mockito.reset(billingPort);
        MvcResult disAfterFail = mockMvc.perform(get("/api/inpatient/v1/discharges/" + dischargeId)
                        .header("Authorization", resident))
                .andExpect(status().isOk())
                .andReturn();
        int retryVer = objectMapper.readTree(disAfterFail.getResponse().getContentAsString()).path("data").path("version").asInt();

        mockMvc.perform(post("/api/inpatient/v1/discharges/" + dischargeId + "/cancel")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-s6-cancel-ok-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"病情变化暂缓出院\",\"version\":" + retryVer + "}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("CANCELLED")))
                .andExpect(jsonPath("$.data.settlementStatus", is("UNSETTLED")))
                .andExpect(jsonPath("$.data.settlementNo", is(batchNo)))
                .andExpect(jsonPath("$.data.payOrderNo", is(payOrderNo)));

        // 验证原费用全部置 VOID 且保留批次与支付单号可追溯（未物理删除），住院仍为 IN_HOSPITAL
        Long voidWithTrace = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM inpatient_charge_item WHERE encounter_id = ? AND status = 'VOID' AND settlement_no = ? AND pay_order_no = ?",
                Long.class, Long.parseLong(ctx.encounterId()), batchNo, payOrderNo);
        assertThat(voidWithTrace).isEqualTo(2L);
        assertThat(billingPort.queryPayOrder(payOrderNo).status()).isEqualTo("REFUNDED");
    }

    @Test
    @DisplayName("H-03 临床安全门禁：存在未停活动医嘱时拒绝完成出院")
    void shouldBlockDischargeCompletionWhenActiveOrderExists() throws Exception {
        String tag = "AO" + UUID.randomUUID().toString().replace("-", "").substring(0, 6);
        AdmittedContext ctx = createAdmittedEncounter(tag);
        String resident = tokenFor("2001", RoleCode.RESIDENT, Set.of(ctx.wardCode()));
        String nurse = tokenFor("2011", RoleCode.NURSE, Set.of(ctx.wardCode()));
        String headNurse = tokenFor("2010", RoleCode.HEAD_NURSE, Set.of(ctx.wardCode()));

        // 开立一条医嘱并提交、护士校对为 ACTIVE
        MvcResult ordRes = mockMvc.perform(post("/api/inpatient/v1/encounters/" + ctx.encounterId() + "/orders")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-ao-ord-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "orderType": "LONG",
                                  "startTime": "2026-12-21T01:00:00Z",
                                  "source": "MANUAL",
                                  "dryRun": false,
                                  "items": [{
                                    "itemType": "NURSING",
                                    "itemCode": "NUR-01",
                                    "itemName": "心电监护",
                                    "quantity": 1.000,
                                    "unit": "次",
                                    "frequencyCode": "QD",
                                    "durationDays": 1,
                                    "unitPrice": 0.00,
                                    "highRisk": false,
                                    "skinTestRequired": false
                                  }]
                                }
                                """))
                .andExpect(status().isCreated())
                .andReturn();
        String orderId = objectMapper.readTree(ordRes.getResponse().getContentAsString()).path("data").path("orderId").asText();

        mockMvc.perform(post("/api/inpatient/v1/orders/" + orderId + "/submit")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-ao-sub-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":0}"))
                .andExpect(status().isOk());

        mockMvc.perform(post("/api/inpatient/v1/orders/" + orderId + "/verify")
                        .header("Authorization", nurse)
                        .header("Idempotency-Key", "idem-ao-ver-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":1}"))
                .andExpect(status().isOk());

        MvcResult initRes = mockMvc.perform(post("/api/inpatient/v1/encounters/" + ctx.encounterId() + "/discharge")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-ao-init-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"plannedDischargeDate\":\"2026-12-21\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        String dischargeId = objectMapper.readTree(initRes.getResponse().getContentAsString()).path("data").path("dischargeId").asText();

        mockMvc.perform(post("/api/inpatient/v1/encounters/" + ctx.encounterId() + "/charges/submit")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-ao-chg-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"payerUserId\":\"88001\"}"))
                .andExpect(status().isOk());

        createAndSignDischargeSummary(ctx, tag);

        mockMvc.perform(post("/api/inpatient/v1/discharges/" + dischargeId + "/complete")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-ao-comp-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())));
    }

    @Test
    @DisplayName("7 角色越权与病区隔离：ADMIN/QC/NURSE 禁发起或完成出院，跨病区拒绝访问")
    void shouldEnforceRoleAndWardBoundariesForDischargeAndCharges() throws Exception {
        String tag = "RB" + UUID.randomUUID().toString().replace("-", "").substring(0, 6);
        AdmittedContext ctx = createAdmittedEncounter(tag);
        String admin = tokenFor("9001", RoleCode.ADMIN, Set.of(ctx.wardCode()));
        String qc = tokenFor("5001", RoleCode.QC_OFFICER, Set.of(ctx.wardCode()));
        String nurse = tokenFor("2011", RoleCode.NURSE, Set.of(ctx.wardCode()));
        String otherWardResident = tokenFor("2002", RoleCode.RESIDENT, Set.of("W_OTHER"));

        for (String forbidden : List.of(admin, qc, nurse)) {
            mockMvc.perform(post("/api/inpatient/v1/encounters/" + ctx.encounterId() + "/discharge")
                            .header("Authorization", forbidden)
                            .header("Idempotency-Key", "idem-rb-init-" + UUID.randomUUID().toString().substring(0, 8))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"plannedDischargeDate\":\"2026-12-21\"}"))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));
        }

        mockMvc.perform(get("/api/inpatient/v1/encounters/" + ctx.encounterId() + "/charges")
                        .header("Authorization", otherWardResident))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));

        mockMvc.perform(get("/api/inpatient/v1/encounters/" + ctx.encounterId() + "/account")
                        .header("Authorization", otherWardResident))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));
    }
}
