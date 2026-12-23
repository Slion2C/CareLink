package com.carelink.inpatient.contract;

import com.carelink.inpatient.domain.exception.ErrorCode;
import com.carelink.inpatient.infrastructure.integration.joint.JointLiExamAdapter;
import com.carelink.inpatient.infrastructure.integration.joint.LiInternalFeignClient;
import com.carelink.inpatient.infrastructure.integration.joint.RemoteEnvelope;
import com.carelink.inpatient.infrastructure.integration.port.LiExamPort;
import com.carelink.inpatient.infrastructure.integration.stub.StubLiExamPort;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.JwtTokenService;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.carelink.inpatient.infrastructure.security.WorkstationMode;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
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

import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * AGY LI-CAT-01 / LI-CAT-02 检查项目可开状态（orderable / unavailableReason）全栈适配契约测试。
 * 依据李组《04_检查项目可开状态接口修改说明.md》与 li_cat_orderable_adaptation_plan.md。
 * 严禁编码实现方删改断言。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ExamOrderableCatalogContractTest {

    private static final String CATALOG_URL = "/api/inpatient/v1/exam-orders/catalog";
    private static final String MARKER_PREFIX = "ORD-CAT-";

    @Autowired private MockMvc mockMvc;
    @Autowired private JwtTokenService jwtTokenService;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private LiExamPort liExamPort;

    @BeforeEach
    void resetStub() {
        stub().reset();
    }

    @AfterEach
    void cleanup() {
        jdbcTemplate.update(
                "DELETE FROM exam_check_in WHERE exam_order_id IN "
                        + "(SELECT id FROM exam_order WHERE clinical_diagnosis LIKE ?)",
                MARKER_PREFIX + "%");
        jdbcTemplate.update(
                "DELETE FROM exam_request WHERE exam_order_id IN "
                        + "(SELECT id FROM exam_order WHERE clinical_diagnosis LIKE ?)",
                MARKER_PREFIX + "%");
        jdbcTemplate.update("DELETE FROM exam_order WHERE clinical_diagnosis LIKE ?", MARKER_PREFIX + "%");
        stub().reset();
        stub().clearDemoTechnologies();
    }

    private StubLiExamPort stub() {
        assertThat(liExamPort).isInstanceOf(StubLiExamPort.class);
        return (StubLiExamPort) liExamPort;
    }

    private String outpatientDoctorToken() {
        return tokenFor("2001", RoleCode.ATTENDING, Set.of(), WorkstationMode.OUTPATIENT);
    }

    private String inpatientDoctorToken() {
        return tokenFor("2001", RoleCode.ATTENDING, Set.of("W01"), WorkstationMode.INPATIENT);
    }

    private String patientToken() {
        return "Bearer " + jwtTokenService.issueToken(
                new AuthenticatedActor(
                        "10001", "patient_demo", Set.of(RoleCode.PATIENT), Set.of(),
                        null, "JWT", Set.of(), null),
                Duration.ofMinutes(30));
    }

    private String tokenFor(String userId, RoleCode role, Set<String> wards, WorkstationMode workstation) {
        return "Bearer " + jwtTokenService.issueToken(
                new AuthenticatedActor(
                        userId,
                        "test_" + role.name().toLowerCase(),
                        Set.of(role),
                        wards,
                        "1001",
                        "JWT",
                        Set.of(),
                        workstation),
                Duration.ofMinutes(30));
    }

    private String marker(String suffix) {
        return MARKER_PREFIX + suffix + "-" + UUID.randomUUID().toString().substring(0, 6);
    }

    private String createBody(String marker, String... techIds) throws Exception {
        List<Map<String, Object>> items = new ArrayList<>();
        for (String techId : techIds) {
            items.add(Map.of(
                    "medicalTechnologyId", techId,
                    "examType", "21".equals(techId) ? "INSPECTION" : "CHECK",
                    "requestInfo", "目录可开校验",
                    "quantity", 1));
        }
        return objectMapper.writeValueAsString(Map.of(
                "clinicalDiagnosis", marker,
                "items", items));
    }

    private long countOrdersByMarker(String marker) {
        Long count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM exam_order WHERE clinical_diagnosis = ?", Long.class, marker);
        return count == null ? 0L : count;
    }

    private Map<String, JsonNode> itemsById(JsonNode catalogData) {
        Map<String, JsonNode> result = new HashMap<>();
        for (JsonNode item : catalogData.path("items")) {
            result.put(item.path("medicalTechnologyId").asText(), item);
        }
        return result;
    }

    private JsonNode fetchCatalog(String query, String token) throws Exception {
        MvcResult result = mockMvc.perform(get(CATALOG_URL + query).header("Authorization", token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code", is(200)))
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString()).path("data");
    }

    @Test
    @DisplayName("目录透传 LI-CAT-01：返回 orderable/unavailableReason，启用项目含不可开项且停用项标记 DISABLED")
    void catalogReturnsOrderableStateForEnabledAndDisabledItems() throws Exception {
        String token = outpatientDoctorToken();

        JsonNode enabled = fetchCatalog("?techType=CHECK&enabled=true", token);
        assertThat(enabled.path("page").asInt()).isEqualTo(1);
        assertThat(enabled.path("size").asInt()).isEqualTo(50);
        assertThat(enabled.path("total").asLong()).isEqualTo(2);
        Map<String, JsonNode> enabledById = itemsById(enabled);
        assertThat(enabledById).containsOnlyKeys("35", "36");
        assertThat(enabledById.get("35").path("techName").asText()).isEqualTo("胸部CT");
        assertThat(enabledById.get("35").path("orderable").asBoolean()).isTrue();
        assertThat(enabledById.get("35").path("unavailableReason").isNull()).isTrue();
        assertThat(enabledById.get("36").path("orderable").asBoolean()).isTrue();
        assertThat(enabledById.get("36").path("unavailableReason").isNull()).isTrue();

        JsonNode disabled = fetchCatalog("?enabled=false", token);
        Map<String, JsonNode> disabledById = itemsById(disabled);
        assertThat(disabledById).containsKey("99");
        assertThat(disabledById.get("99").path("enabled").asBoolean()).isFalse();
        assertThat(disabledById.get("99").path("orderable").asBoolean()).isFalse();
        assertThat(disabledById.get("99").path("unavailableReason").asText()).isEqualTo("DISABLED");

        // 参数校验：合法枚举与分页边界；非法 techType / size 返回 400/50001
        mockMvc.perform(get(CATALOG_URL).param("techType", "BAD").header("Authorization", token))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code", is(ErrorCode.INVALID_PARAMETER.getCode())));
        mockMvc.perform(get(CATALOG_URL).param("size", "101").header("Authorization", token))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code", is(ErrorCode.INVALID_PARAMETER.getCode())));

        // 可开项目 SH-EXAM-01 正常建单
        String okMarker = marker("open");
        mockMvc.perform(post("/api/inpatient/v1/outpatient-visits/60001/exam-orders")
                        .header("Authorization", token)
                        .header("Idempotency-Key", "idem-" + okMarker)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createBody(okMarker, "35")))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.code", is(200)))
                .andExpect(jsonPath("$.data.totalAmount", is(260.00)))
                .andExpect(jsonPath("$.data.items[0].medicalTechnologyId", is("35")));
        assertThat(countOrdersByMarker(okMarker)).isEqualTo(1L);
    }

    @Test
    @DisplayName("orderable=false 仍保留在启用目录中，但 SH-EXAM-01 必须返回 409/50005 且整单零落库")
    void createRejectsOrderableFalseItemsWith409AndLeavesNoOrderPersisted() throws Exception {
        String token = outpatientDoctorToken();
        stub().setOrderableOverride("35", false, "ALL_EQUIPMENT_MAINTENANCE");

        JsonNode catalog = fetchCatalog("?enabled=true", token);
        Map<String, JsonNode> byId = itemsById(catalog);
        assertThat(byId).containsKey("35");
        assertThat(byId.get("35").path("orderable").asBoolean()).isFalse();
        assertThat(byId.get("35").path("unavailableReason").asText())
                .isEqualTo("ALL_EQUIPMENT_MAINTENANCE");

        String maintenanceMarker = marker("maint");
        mockMvc.perform(post("/api/inpatient/v1/outpatient-visits/60001/exam-orders")
                        .header("Authorization", token)
                        .header("Idempotency-Key", "idem-" + maintenanceMarker)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createBody(maintenanceMarker, "35")))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())))
                .andExpect(jsonPath("$.message", containsString("仪器全部在维修")));
        assertThat(countOrdersByMarker(maintenanceMarker)).isZero();

        // 多项目整单原子拒绝：21 可开 + 35 不可开 → 整单拒绝且零落库
        String atomicMarker = marker("atomic");
        mockMvc.perform(post("/api/inpatient/v1/outpatient-visits/60001/exam-orders")
                        .header("Authorization", token)
                        .header("Idempotency-Key", "idem-" + atomicMarker)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createBody(atomicMarker, "21", "35")))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())));
        assertThat(countOrdersByMarker(atomicMarker)).isZero();

        // NO_EQUIPMENT 原因
        stub().setOrderableOverride("36", false, "NO_EQUIPMENT");
        JsonNode catalogNoEquip = fetchCatalog("?enabled=true", token);
        Map<String, JsonNode> noEquipById = itemsById(catalogNoEquip);
        assertThat(noEquipById.get("36").path("orderable").asBoolean()).isFalse();
        assertThat(noEquipById.get("36").path("unavailableReason").asText()).isEqualTo("NO_EQUIPMENT");

        String noEquipMarker = marker("noequip");
        mockMvc.perform(post("/api/inpatient/v1/outpatient-visits/60001/exam-orders")
                        .header("Authorization", token)
                        .header("Idempotency-Key", "idem-" + noEquipMarker)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createBody(noEquipMarker, "36")))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())))
                .andExpect(jsonPath("$.message", containsString("暂无可用关联仪器")));
        assertThat(countOrdersByMarker(noEquipMarker)).isZero();
    }

    @Test
    @DisplayName("enabled=false 保持 400/50001；列表快照可开但提交前仪器进入维修时经 LI-CAT-02 实时核验返回 409/50005")
    void disabledKeeps400AndCreateReverifiesViaLiCat02() throws Exception {
        String token = outpatientDoctorToken();

        String disabledMarker = marker("disabled");
        mockMvc.perform(post("/api/inpatient/v1/outpatient-visits/60001/exam-orders")
                        .header("Authorization", token)
                        .header("Idempotency-Key", "idem-" + disabledMarker)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createBody(disabledMarker, "99")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code", is(ErrorCode.INVALID_PARAMETER.getCode())))
                .andExpect(jsonPath("$.message", containsString("检查项目已停用")));
        assertThat(countOrdersByMarker(disabledMarker)).isZero();

        // 场景 4：先看到 35 可开
        JsonNode before = fetchCatalog("?enabled=true", token);
        assertThat(itemsById(before).get("35").path("orderable").asBoolean()).isTrue();

        // 列表查询后、提交前仪器全部进入维修
        stub().setOrderableOverride("35", false, "ALL_EQUIPMENT_MAINTENANCE");
        assertThat(stub().getMedicalTechnology("35").isOrderable()).isFalse();
        assertThat(stub().getMedicalTechnology("35").effectiveUnavailableReason())
                .isEqualTo("ALL_EQUIPMENT_MAINTENANCE");

        String staleMarker = marker("stale");
        mockMvc.perform(post("/api/inpatient/v1/outpatient-visits/60001/exam-orders")
                        .header("Authorization", token)
                        .header("Idempotency-Key", "idem-" + staleMarker)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createBody(staleMarker, "35")))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())))
                .andExpect(jsonPath("$.message", containsString("仪器全部在维修")));
        assertThat(countOrdersByMarker(staleMarker)).isZero();
    }

    @Test
    @DisplayName("工作站隔离：门诊工作站放行目录，住院工作站与患者角色 403/50003 拦截")
    void catalogRespectsWorkstationIsolationAndDoctorRole() throws Exception {
        mockMvc.perform(get(CATALOG_URL + "?enabled=true").header("Authorization", outpatientDoctorToken()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code", is(200)))
                .andExpect(jsonPath("$.data.items").isArray());

        mockMvc.perform(get(CATALOG_URL + "?enabled=true").header("Authorization", inpatientDoctorToken()))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));

        mockMvc.perform(get(CATALOG_URL + "?enabled=true").header("Authorization", patientToken()))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));
    }

    @Test
    @DisplayName("MEDICAL_TECH 规范化判定：旧 7 参兼容、禁用优先、orderable=null 时按 unavailableReason 回退、原因码大写归一")
    void medicalTechItemNormalizationRules() {
        LiExamPort.MedicalTechItem legacyOpen = new LiExamPort.MedicalTechItem(
                "L1", "旧可开", "CHECK", new BigDecimal("10.00"), "CT", "1001", true);
        assertThat(legacyOpen.isOrderable()).isTrue();
        assertThat(legacyOpen.effectiveUnavailableReason()).isNull();

        LiExamPort.MedicalTechItem legacyDisabled = new LiExamPort.MedicalTechItem(
                "L2", "旧停用", "CHECK", new BigDecimal("10.00"), "CT", "1001", false);
        assertThat(legacyDisabled.isOrderable()).isFalse();
        assertThat(legacyDisabled.effectiveUnavailableReason()).isEqualTo("DISABLED");

        LiExamPort.MedicalTechItem disabledWins = new LiExamPort.MedicalTechItem(
                "L3", "停用优先", "CHECK", new BigDecimal("10.00"), "CT", "1001", false, true, null);
        assertThat(disabledWins.isOrderable()).isFalse();
        assertThat(disabledWins.effectiveUnavailableReason()).isEqualTo("DISABLED");

        LiExamPort.MedicalTechItem maintenance = new LiExamPort.MedicalTechItem(
                "L4", "维修", "CHECK", new BigDecimal("580.00"), "MRI", "1001", true, false,
                "all_equipment_maintenance");
        assertThat(maintenance.isOrderable()).isFalse();
        assertThat(maintenance.effectiveUnavailableReason()).isEqualTo("ALL_EQUIPMENT_MAINTENANCE");

        LiExamPort.MedicalTechItem reasonOnly = new LiExamPort.MedicalTechItem(
                "L5", "旧原因", "CHECK", new BigDecimal("10.00"), "CT", "1001", true, null, "NO_EQUIPMENT");
        assertThat(reasonOnly.isOrderable()).isFalse();
        assertThat(reasonOnly.effectiveUnavailableReason()).isEqualTo("NO_EQUIPMENT");

        LiExamPort.MedicalTechItem openNormalized = new LiExamPort.MedicalTechItem(
                "L6", "可开", "CHECK", new BigDecimal("10.00"), "CT", "1001", true, true, "NO_EQUIPMENT");
        assertThat(openNormalized.isOrderable()).isTrue();
        assertThat(openNormalized.effectiveUnavailableReason()).isNull();

        LiExamPort.MedicalTechItem unknownReason = new LiExamPort.MedicalTechItem(
                "L7", "未知原因", "CHECK", new BigDecimal("10.00"), "CT", "1001", true, false, " ");
        assertThat(unknownReason.isOrderable()).isFalse();
        assertThat(unknownReason.effectiveUnavailableReason()).isEqualTo("UNAVAILABLE");
    }

    @Test
    @DisplayName("JointLiExamAdapter 与李组 JSON 反序列化：列表/单条均保留并规范化 orderable 与 unavailableReason，旧响应兼容")
    void jointAdapterAndJsonDeserializationPreserveOrderableFields() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        LiExamPort.MedicalTechItem parsed = mapper.readValue("""
                {
                  "medicalTechnologyId": "35",
                  "techName": "胸部CT",
                  "techType": "CHECK",
                  "techPrice": 260.00,
                  "requiredEquipType": "CT",
                  "departmentId": "1001",
                  "enabled": true,
                  "orderable": false,
                  "unavailableReason": "ALL_EQUIPMENT_MAINTENANCE"
                }
                """, LiExamPort.MedicalTechItem.class);
        assertThat(parsed.enabled()).isTrue();
        assertThat(parsed.orderable()).isFalse();
        assertThat(parsed.unavailableReason()).isEqualTo("ALL_EQUIPMENT_MAINTENANCE");
        assertThat(parsed.isOrderable()).isFalse();

        LiExamPort.MedicalTechItem legacyJson = mapper.readValue("""
                {
                  "medicalTechnologyId": "21",
                  "techName": "血常规",
                  "techType": "INSPECTION",
                  "techPrice": 25.00,
                  "requiredEquipType": "LAB",
                  "departmentId": "1001",
                  "enabled": true
                }
                """, LiExamPort.MedicalTechItem.class);
        assertThat(legacyJson.orderable()).isNull();
        assertThat(legacyJson.unavailableReason()).isNull();
        assertThat(legacyJson.isOrderable()).isTrue();

        LiInternalFeignClient li = mock(LiInternalFeignClient.class);
        JointLiExamAdapter adapter = new JointLiExamAdapter(li);
        LiExamPort.MedicalTechItem dirtyMaintenance = new LiExamPort.MedicalTechItem(
                "35", "胸部CT", "CHECK", new BigDecimal("260.00"), "CT", "1001", true, false,
                "all_equipment_maintenance");
        LiExamPort.MedicalTechItem dirtyDisabled = new LiExamPort.MedicalTechItem(
                "99", "停用项目", "CHECK", new BigDecimal("10.00"), "CT", "1001", false, true, null);
        LiExamPort.MedicalTechItem dirtyOpen = new LiExamPort.MedicalTechItem(
                "36", "心电图", "CHECK", new BigDecimal("45.00"), "ECG", "1001", true, true, "NO_EQUIPMENT");
        LiExamPort.PortPage<LiExamPort.MedicalTechItem> page = new LiExamPort.PortPage<>(
                List.of(dirtyMaintenance, dirtyDisabled, dirtyOpen), 1, 20, 3);

        doReturn(new RemoteEnvelope<>(200, "ok", page, "trace", "2026-12-22T00:00:00Z"))
                .when(li).listMedicalTechnologies(null, null, null, 1, 20);
        doReturn(new RemoteEnvelope<>(200, "ok", dirtyMaintenance, "trace", "2026-12-22T00:00:00Z"))
                .when(li).getMedicalTechnology("35");

        LiExamPort.PortPage<LiExamPort.MedicalTechItem> listed =
                adapter.listMedicalTechnologies(null, null, null, 1, 20);
        assertThat(listed.items()).hasSize(3);
        LiExamPort.MedicalTechItem listedMaintenance = listed.items().get(0);
        assertThat(listedMaintenance.orderable()).isFalse();
        assertThat(listedMaintenance.unavailableReason()).isEqualTo("ALL_EQUIPMENT_MAINTENANCE");
        assertThat(listedMaintenance.isOrderable()).isFalse();

        LiExamPort.MedicalTechItem listedDisabled = listed.items().get(1);
        assertThat(listedDisabled.orderable()).isFalse();
        assertThat(listedDisabled.unavailableReason()).isEqualTo("DISABLED");
        assertThat(listedDisabled.isOrderable()).isFalse();

        LiExamPort.MedicalTechItem listedOpen = listed.items().get(2);
        assertThat(listedOpen.orderable()).isTrue();
        assertThat(listedOpen.unavailableReason()).isNull();
        assertThat(listedOpen.isOrderable()).isTrue();

        LiExamPort.MedicalTechItem detail = adapter.getMedicalTechnology("35");
        assertThat(detail.orderable()).isFalse();
        assertThat(detail.unavailableReason()).isEqualTo("ALL_EQUIPMENT_MAINTENANCE");
        assertThat(detail.isOrderable()).isFalse();
    }
}
