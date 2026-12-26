package com.carelink.inpatient.contract;

import com.carelink.inpatient.domain.exception.ErrorCode;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.JwtTokenService;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * AGY T1B 基础配置字典（I-01~I-12）契约红灯测试（严禁 Grok 删改断言）：
 * 验证 ADMIN 写权限隔离、Idempotency-Key 幂等与冲突、唯一码冲突 50005、JSON 列无二次转义、临床路径嵌套子项持久化。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Transactional
class ConfigDictionaryContractTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private JwtTokenService jwtTokenService;
    @Autowired private ObjectMapper objectMapper;

    private String tokenFor(String userId, RoleCode role) {
        return "Bearer " + jwtTokenService.issueToken(
                new AuthenticatedActor(userId, role.name().toLowerCase(), Set.of(role), Set.of("W01"), "D01", "JWT"),
                Duration.ofMinutes(30)
        );
    }

    @Test
    @DisplayName("I-07~I-09 房型配置：ADMIN 可读写且幂等生效，非 ADMIN 写返 403/50003，临床角色可读")
    void roomTypeCrudAuthAndIdempotencyContract() throws Exception {
        String admin = tokenFor("U-ADMIN", RoleCode.ADMIN);
        String resident = tokenFor("U-RES", RoleCode.RESIDENT);
        String body = """
                {
                  "typeCode": "VIP_SUITE_T1B",
                  "typeName": "特需单人间",
                  "bedCount": 1,
                  "dailyFee": 360.00,
                  "description": "独立卫浴",
                  "status": "ACTIVE",
                  "sortNo": 1
                }
                """;

        // 非 ADMIN 写接口拒绝（403 / 50003）
        mockMvc.perform(post("/api/inpatient/v1/config/room-types")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-rt-forbid-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));

        // 缺少 Idempotency-Key 拒绝（400 / 50001）
        mockMvc.perform(post("/api/inpatient/v1/config/room-types")
                        .header("Authorization", admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code", is(ErrorCode.INVALID_PARAMETER.getCode())));

        // 正常创建返回 HTTP 201 + 业务 code=200 + 字符串型 roomTypeId
        MvcResult created = mockMvc.perform(post("/api/inpatient/v1/config/room-types")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-rt-create-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.code", is(200)))
                .andExpect(jsonPath("$.data.typeCode", is("VIP_SUITE_T1B")))
                .andReturn();
        String roomTypeId = objectMapper.readTree(created.getResponse().getContentAsString())
                .path("data").path("roomTypeId").asText();
        assertThat(roomTypeId).isNotBlank();

        // 同键同体重放返回同一 roomTypeId
        mockMvc.perform(post("/api/inpatient/v1/config/room-types")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-rt-create-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.roomTypeId", is(roomTypeId)));

        // 同键异体返回 HTTP 409 / 50008
        mockMvc.perform(post("/api/inpatient/v1/config/room-types")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-rt-create-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body.replace("360.00", "400.00")))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.IDEMPOTENCY_CONFLICT.getCode())));

        // 更新返回 200
        mockMvc.perform(put("/api/inpatient/v1/config/room-types/" + roomTypeId)
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-rt-update-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body.replace("特需单人间", "特需套间")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.typeName", is("特需套间")));

        // 临床角色可读 I-07
        mockMvc.perform(get("/api/inpatient/v1/config/room-types")
                        .header("Authorization", resident))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code", is(200)))
                .andExpect(jsonPath("$.data.length()", greaterThanOrEqualTo(1)));
    }

    @Test
    @DisplayName("I-10~I-12 护理级别配置：正常创建、更新与列表读取")
    void careLevelCrudContract() throws Exception {
        String admin = tokenFor("U-ADMIN", RoleCode.ADMIN);
        String body = """
                {
                  "levelCode": "SPECIAL_T1B",
                  "levelName": "特级护理",
                  "levelOrder": 1,
                  "dailyFee": 180.00,
                  "description": "24小时专人监护",
                  "status": "ACTIVE",
                  "sortNo": 1
                }
                """;
        MvcResult created = mockMvc.perform(post("/api/inpatient/v1/config/care-levels")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-cl-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.code", is(200)))
                .andExpect(jsonPath("$.data.levelCode", is("SPECIAL_T1B")))
                .andReturn();
        String careLevelId = objectMapper.readTree(created.getResponse().getContentAsString())
                .path("data").path("careLevelId").asText();

        mockMvc.perform(put("/api/inpatient/v1/config/care-levels/" + careLevelId)
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-cl-upd-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body.replace("180.00", "200.00")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.dailyFee", is(200.0)));

        mockMvc.perform(get("/api/inpatient/v1/config/care-levels")
                        .header("Authorization", tokenFor("U-NURSE", RoleCode.NURSE)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()", greaterThanOrEqualTo(1)));
    }

    @Test
    @DisplayName("I-01~I-03 病历模板：校验 v1.3 recordType 枚举且 sectionSchema 保持 JSON 对象不被转义")
    void emrTemplateCrudAndJsonRoundTripContract() throws Exception {
        String admin = tokenFor("U-ADMIN", RoleCode.ADMIN);
        String body = """
                {
                  "code": "TPL_ADM_T1B",
                  "recordType": "ADMISSION",
                  "name": "标准入院记录模板",
                  "templateVersion": "1.0",
                  "sectionSchema": {
                    "sections": [{"code": "chiefComplaint", "required": true}]
                  },
                  "defaultContent": {"chiefComplaint": ""},
                  "status": "ACTIVE",
                  "effectiveFrom": "2026-12-20"
                }
                """;
        MvcResult created = mockMvc.perform(post("/api/inpatient/v1/config/emr-templates")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-tpl-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.code", is(200)))
                .andExpect(jsonPath("$.data.sectionSchema.sections[0].code", is("chiefComplaint")))
                .andReturn();
        String templateId = objectMapper.readTree(created.getResponse().getContentAsString())
                .path("data").path("templateId").asText();

        // 重复 code + templateVersion 必须转 409 / 50005（非 500）
        mockMvc.perform(post("/api/inpatient/v1/config/emr-templates")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-tpl-dup-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())));

        // 更新并按 recordType/status 查询
        mockMvc.perform(put("/api/inpatient/v1/config/emr-templates/" + templateId)
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-tpl-upd-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body.replace("标准入院记录模板", "心内科入院记录模板")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.name", is("心内科入院记录模板")));

        mockMvc.perform(get("/api/inpatient/v1/config/emr-templates")
                        .param("recordType", "ADMISSION")
                        .param("status", "ACTIVE")
                        .header("Authorization", tokenFor("U-DOC", RoleCode.ATTENDING)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].sectionSchema.sections[0].required", is(true)));
    }

    @Test
    @DisplayName("I-04~I-06 临床路径：主表与嵌套 PathwayItem 事务同步写入、按 sortNo 返回并支持更新替换")
    void clinicalPathwayWithNestedItemsContract() throws Exception {
        String admin = tokenFor("U-ADMIN", RoleCode.ADMIN);
        String createBody = """
                {
                  "code": "CP_CAP_T1B",
                  "name": "社区获得性肺炎路径",
                  "departmentId": "1001",
                  "diagnosisCode": "J18.9",
                  "diagnosisName": "社区获得性肺炎",
                  "pathwayVersion": "1.0",
                  "status": "ACTIVE",
                  "effectiveFrom": "2026-12-20",
                  "items": [
                    {
                      "category": "EXAM",
                      "title": "胸部CT复查",
                      "offsetHours": 24,
                      "dueOffsetHours": 48,
                      "required": false,
                      "sortNo": 2
                    },
                    {
                      "category": "LAB",
                      "title": "血常规与CRP",
                      "offsetHours": 0,
                      "dueOffsetHours": 6,
                      "required": true,
                      "sortNo": 1
                    }
                  ]
                }
                """;
        MvcResult created = mockMvc.perform(post("/api/inpatient/v1/config/clinical-pathways")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-cp-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createBody))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.items", hasSize(2)))
                .andExpect(jsonPath("$.data.items[0].title", is("血常规与CRP")))
                .andExpect(jsonPath("$.data.items[1].title", is("胸部CT复查")))
                .andReturn();
        JsonNode createdNode = objectMapper.readTree(created.getResponse().getContentAsString()).path("data");
        String pathwayId = createdNode.path("pathwayId").asText();

        String updateBody = """
                {
                  "code": "CP_CAP_T1B",
                  "name": "社区获得性肺炎路径(修订)",
                  "departmentId": "1001",
                  "diagnosisCode": "J18.9",
                  "diagnosisName": "社区获得性肺炎",
                  "pathwayVersion": "1.0",
                  "status": "ACTIVE",
                  "items": [
                    {
                      "category": "NURSING",
                      "title": "氧饱和度监测",
                      "offsetHours": 0,
                      "dueOffsetHours": 2,
                      "required": true,
                      "sortNo": 1
                    }
                  ]
                }
                """;
        mockMvc.perform(put("/api/inpatient/v1/config/clinical-pathways/" + pathwayId)
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-cp-upd-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(updateBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items", hasSize(1)))
                .andExpect(jsonPath("$.data.items[0].title", is("氧饱和度监测")));

        MvcResult listed = mockMvc.perform(get("/api/inpatient/v1/config/clinical-pathways")
                        .param("diagnosisCode", "J18.9")
                        .header("Authorization", tokenFor("U-DOC", RoleCode.RESIDENT)))
                .andExpect(status().isOk())
                .andReturn();
        // 同诊断的种子路径 CP_CAP（2 项）按 code 排序在 CP_CAP_T1B 之前，
        // 不能用 data[0] 指代本测试更新后的路径，须按 code 定位。
        JsonNode updated = null;
        for (JsonNode pathway : objectMapper.readTree(listed.getResponse().getContentAsString()).path("data")) {
            if ("CP_CAP_T1B".equals(pathway.path("code").asText())) {
                updated = pathway;
                break;
            }
        }
        assertThat(updated).isNotNull();
        assertThat(updated.path("items").size()).isEqualTo(1);
        assertThat(updated.path("items").get(0).path("title").asText()).isEqualTo("氧饱和度监测");
    }
}
