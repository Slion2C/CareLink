package com.carelink.inpatient.contract;

import com.carelink.inpatient.infrastructure.config.DemoSeedNumbers;
import com.carelink.inpatient.domain.exception.ErrorCode;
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
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.util.HashSet;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.hamcrest.Matchers.is;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * AGY 电子病历患者盒子与个人跨就诊病历时间轴契约测试：
 * 1. GET /api/inpatient/v1/emr-patients：当前医生在管患者盒子（含患者信息、诊断、床/病区、过敏状态、病历数、最近病历摘要）；
 * 2. GET /api/inpatient/v1/patients/{patientId}/emr-timeline：患者全部病历（门诊 + 住院、过往 + 现在）
 *    按最近优先排序，并返回最新版本 sections 供时间轴直接展示；
 * 3. 医生仅能读取自己有诊疗关系的患者，越权患者返回 403/50003。
 * 严禁编码实现方删改断言。
 */
@SpringBootTest(properties = {
        "carelink.security.demo-auth-enabled=true",
        "carelink.seed.enabled=true",
        "carelink.integration.mode=local-stub"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Transactional
class EmrPatientTimelineContractTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JdbcTemplate jdbcTemplate;

    private String loginDemoResident() throws Exception {
        MvcResult res = mockMvc.perform(post("/api/inpatient/v1/demo-auth/token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"role\":\"RESIDENT\",\"workstation\":\"INPATIENT\"}"))
                .andExpect(status().isOk())
                .andReturn();
        return "Bearer " + objectMapper.readTree(res.getResponse().getContentAsString())
                .path("data").path("token").asText();
    }

    private String loginDemoPatient() throws Exception {
        // 患者角色按既有契约不可登录住院工作站，省略 workstation 以旧版兼容方式签发患者 JWT
        MvcResult res = mockMvc.perform(post("/api/inpatient/v1/demo-auth/token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"role\":\"PATIENT\"}"))
                .andExpect(status().isOk())
                .andReturn();
        return "Bearer " + objectMapper.readTree(res.getResponse().getContentAsString())
                .path("data").path("token").asText();
    }

    private String loginDemoOutpatientDoctor() throws Exception {
        MvcResult res = mockMvc.perform(post("/api/inpatient/v1/demo-auth/token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"role\":\"ATTENDING\",\"workstation\":\"OUTPATIENT\"}"))
                .andExpect(status().isOk())
                .andReturn();
        return "Bearer " + objectMapper.readTree(res.getResponse().getContentAsString())
                .path("data").path("token").asText();
    }

    @Test
    @DisplayName("医生患者盒子包含演示患者、最近病历与过敏状态")
    void myPatientsBoxesIncludeDemoPatientSummary() throws Exception {
        String doctor = loginDemoResident();
        MvcResult res = mockMvc.perform(get("/api/inpatient/v1/emr-patients")
                        .header("Authorization", doctor))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code", is(200)))
                .andExpect(jsonPath("$.data.length()", greaterThanOrEqualTo(1)))
                .andReturn();
        JsonNode boxes = objectMapper.readTree(res.getResponse().getContentAsString()).path("data");
        Long demoEncounterId = jdbcTemplate.queryForObject(
                "SELECT id FROM inpatient_encounter WHERE inpatient_no = '" + DemoSeedNumbers.inpatientNo(1) + "'", Long.class);
        JsonNode patient = null;
        for (JsonNode box : boxes) {
            if ("10001".equals(box.path("patientId").asText())) {
                patient = box;
                break;
            }
        }
        assertThat(patient).isNotNull();
        assertThat(patient.path("patientName").asText()).isNotBlank();
        assertThat(patient.path("inpatientNo").asText()).isEqualTo(DemoSeedNumbers.inpatientNo(1));
        assertThat(patient.path("encounterId").asText()).isEqualTo(Long.toString(demoEncounterId));
        assertThat(patient.path("admissionDiagnosisName").asText()).contains("肺炎");
        assertThat(patient.path("allergyStatus").asText()).isNotBlank();
        assertThat(patient.path("recordCount").asInt()).isGreaterThanOrEqualTo(7);
        assertThat(patient.path("latestRecordTitle").asText()).isEqualTo("日常病程记录（入院第3天）");
        assertThat(patient.path("latestRecordEmrCategory").asText()).isEqualTo("INPATIENT");
        assertThat(patient.path("latestRecordStatus").asText()).isEqualTo("DRAFT");
    }

    @Test
    @DisplayName("患者个人时间轴合并门诊与住院病历、最近优先并携带章节内容")
    void patientTimelineMergesOutpatientAndInpatientRecordsNewestFirst() throws Exception {
        String doctor = loginDemoResident();
        MvcResult res = mockMvc.perform(get("/api/inpatient/v1/patients/10001/emr-timeline")
                        .header("Authorization", doctor))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code", is(200)))
                .andExpect(jsonPath("$.data.patientId", is("10001")))
                .andReturn();
        JsonNode data = objectMapper.readTree(res.getResponse().getContentAsString()).path("data");
        assertThat(data.path("patientName").asText()).isNotBlank();
        JsonNode items = data.path("items");
        assertThat(items.size()).isGreaterThanOrEqualTo(7);

        Set<String> categories = new HashSet<>();
        Set<String> statuses = new HashSet<>();
        String previousDate = null;
        String latestTitle = items.get(0).path("record").path("title").asText();
        for (int i = 0; i < items.size(); i++) {
            JsonNode item = items.get(i);
            JsonNode record = item.path("record");
            String category = record.path("emrCategory").asText();
            String status = record.path("status").asText();
            String recordDate = record.path("recordDate").asText();
            categories.add(category);
            statuses.add(status);
            if (previousDate != null) {
                assertThat(LocalDate.parse(recordDate)).isBeforeOrEqualTo(LocalDate.parse(previousDate));
            }
            previousDate = recordDate;
            assertThat(record.path("patientId").asText()).isEqualTo("10001");
            assertThat(item.path("sections").isArray()).isTrue();
        }
        assertThat(categories).contains("INPATIENT", "OUTPATIENT");
        assertThat(statuses).contains("DRAFT", "SIGNED");
        assertThat(latestTitle).isEqualTo("日常病程记录（入院第3天）");

        // 最新记录（日常病程）带出章节正文
        JsonNode latest = items.get(0);
        assertThat(latest.path("latestVersionNo").asInt()).isGreaterThanOrEqualTo(1);
        JsonNode latestSections = latest.path("sections");
        assertThat(latestSections.size()).isGreaterThanOrEqualTo(4);
        String latestJson = objectMapper.writeValueAsString(latestSections);
        assertThat(latestJson).contains("病情变化").contains("处理计划");

        // 过往门诊病历也在时间轴中且带完整章节
        JsonNode outpatient = null;
        for (JsonNode item : items) {
            if ("门诊复诊病历（胸闷伴血压波动）".equals(item.path("record").path("title").asText())) {
                outpatient = item;
                break;
            }
        }
        assertThat(outpatient).isNotNull();
        assertThat(outpatient.path("record").path("emrCategory").asText()).isEqualTo("OUTPATIENT");
        assertThat(outpatient.path("record").path("status").asText()).isEqualTo("SIGNED");
        assertThat(outpatient.path("sections").size()).isGreaterThanOrEqualTo(5);
        assertThat(objectMapper.writeValueAsString(outpatient.path("sections"))).contains("高血压").contains("胸闷");
    }

    @Test
    @DisplayName("门诊工作站医生可只读访问患者盒子与个人病历时间轴，非 GET 仍被工作站隔离拦截")
    void outpatientWorkstationCanReadPatientBoxesAndTimelineOnlyViaGet() throws Exception {
        String outpatientDoctor = loginDemoOutpatientDoctor();
        mockMvc.perform(get("/api/inpatient/v1/emr-patients")
                        .header("Authorization", outpatientDoctor))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code", is(200)))
                .andExpect(jsonPath("$.data.length()", greaterThanOrEqualTo(1)));
        mockMvc.perform(get("/api/inpatient/v1/patients/10001/emr-timeline")
                        .header("Authorization", outpatientDoctor))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code", is(200)))
                .andExpect(jsonPath("$.data.patientId", is("10001")));
        // 只读白名单仅放行 GET，非 GET 仍应被门诊工作站隔离策略拦截
        mockMvc.perform(post("/api/inpatient/v1/emr-patients")
                        .header("Authorization", outpatientDoctor))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));
    }

    @Test
    @DisplayName("非本人诊疗关系患者与患者角色均被 403/50003 拒绝")
    void timelineRequiresTreatingRelationshipAndStaffRole() throws Exception {
        String doctor = loginDemoResident();
        mockMvc.perform(get("/api/inpatient/v1/patients/10002/emr-timeline")
                        .header("Authorization", doctor))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));

        String patient = loginDemoPatient();
        mockMvc.perform(get("/api/inpatient/v1/emr-patients")
                        .header("Authorization", patient))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));
        mockMvc.perform(get("/api/inpatient/v1/patients/10001/emr-timeline")
                        .header("Authorization", patient))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));
    }
}
