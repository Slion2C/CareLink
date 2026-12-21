package com.carelink.inpatient.contract;

import com.carelink.inpatient.application.ai.RagKnowledgeService;
import com.carelink.inpatient.application.ai.RagRanking;
import com.carelink.inpatient.domain.exception.ErrorCode;
import com.carelink.inpatient.infrastructure.integration.port.FilePort;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.JwtTokenService;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.notNullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * AGY T6B 批次 1（Issue #15，模块 I 高级配置 I-16~I-26 + 全端点覆盖核验）
 * 红灯契约测试（严禁编码实现方删改断言）。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class AdvancedConfigAndReleaseContractTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private JwtTokenService jwtTokenService;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private FilePort filePort;
    @Autowired private RagKnowledgeService ragKnowledgeService;
    @Autowired @Qualifier("requestMappingHandlerMapping") private RequestMappingHandlerMapping handlerMapping;

    private final List<Long> wardIds = new ArrayList<>();
    private final List<Long> roomTypeIds = new ArrayList<>();
    private final List<Long> ragDocIds = new ArrayList<>();
    private final List<Long> ragSkillIds = new ArrayList<>();

    @AfterEach
    void cleanup() {
        for (Long wardId : wardIds) {
            jdbcTemplate.update("DELETE FROM nurse_zone_room WHERE zone_id IN (SELECT id FROM nurse_zone WHERE ward_id = ?)", wardId);
            jdbcTemplate.update("DELETE FROM nurse_zone WHERE ward_id = ?", wardId);
            jdbcTemplate.update("DELETE FROM ward_floor_layout WHERE ward_id = ?", wardId);
            jdbcTemplate.update("DELETE FROM bed WHERE ward_id = ?", wardId);
            jdbcTemplate.update("DELETE FROM room WHERE ward_id = ?", wardId);
            jdbcTemplate.update("DELETE FROM ward WHERE id = ?", wardId);
        }
        for (Long rtId : roomTypeIds) {
            jdbcTemplate.update("DELETE FROM room_type WHERE id = ?", rtId);
        }
        for (Long docId : ragDocIds) {
            jdbcTemplate.update("DELETE FROM rag_knowledge_doc WHERE id = ?", docId);
        }
        for (Long skillId : ragSkillIds) {
            jdbcTemplate.update("DELETE FROM rag_skill WHERE id = ?", skillId);
        }
        wardIds.clear();
        roomTypeIds.clear();
        ragDocIds.clear();
        ragSkillIds.clear();
    }

    private String tokenFor(String userId, RoleCode role, Set<String> wards) {
        return "Bearer " + jwtTokenService.issueToken(
                new AuthenticatedActor(userId, role.name().toLowerCase(), Set.of(role), wards, "1001", "JWT"),
                Duration.ofMinutes(30)
        );
    }

    private record WardWithRooms(String wardId, String wardCode, String room1Id, String room2Id) {
    }

    private WardWithRooms createWardWithTwoRooms(String tag) throws Exception {
        String admin = tokenFor("9001", RoleCode.ADMIN, Set.of());
        MvcResult rtRes = mockMvc.perform(post("/api/inpatient/v1/config/room-types")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-t6b-rt-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"typeCode":"RT_%s","typeName":"双人间","bedCount":2,"dailyFee":120.00,"status":"ACTIVE","sortNo":1}
                                """.formatted(tag)))
                .andExpect(status().isCreated())
                .andReturn();
        String rtId = objectMapper.readTree(rtRes.getResponse().getContentAsString()).path("data").path("roomTypeId").asText();
        roomTypeIds.add(Long.parseLong(rtId));

        String wardCode = "W_T6B_" + tag;
        MvcResult wardRes = mockMvc.perform(post("/api/inpatient/v1/config/wards")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-t6b-w-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"wardCode":"%s","wardName":"T6B配置病区-%s","departmentId":"1001","location":"3F","genderPolicy":"MIXED","isolationSupported":true,"status":"ACTIVE"}
                                """.formatted(wardCode, tag)))
                .andExpect(status().isCreated())
                .andReturn();
        String wardId = objectMapper.readTree(wardRes.getResponse().getContentAsString()).path("data").path("wardId").asText();
        wardIds.add(Long.parseLong(wardId));

        mockMvc.perform(put("/api/inpatient/v1/config/wards/" + wardId + "/layout")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-t6b-lay-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "rooms": [
                                    {
                                      "roomNo": "301",
                                      "roomTypeId": "%s",
                                      "floorNo": "3F",
                                      "genderRestriction": "MIXED",
                                      "isolationLevel": "NONE",
                                      "beds": [{"bedCode":"301-01","bedType":"STANDARD","status":"AVAILABLE"}]
                                    },
                                    {
                                      "roomNo": "302",
                                      "roomTypeId": "%s",
                                      "floorNo": "3F",
                                      "genderRestriction": "MIXED",
                                      "isolationLevel": "NONE",
                                      "beds": [{"bedCode":"302-01","bedType":"STANDARD","status":"AVAILABLE"}]
                                    }
                                  ]
                                }
                                """.formatted(rtId, rtId)))
                .andExpect(status().isOk());

        List<Long> roomIds = jdbcTemplate.queryForList(
                "SELECT id FROM room WHERE ward_id = ? ORDER BY room_no ASC", Long.class, Long.parseLong(wardId));
        assertThat(roomIds).hasSize(2);
        return new WardWithRooms(wardId, wardCode, Long.toString(roomIds.get(0)), Long.toString(roomIds.get(1)));
    }

    @Test
    @DisplayName("I-16~I-17：病区 CAD 楼层布局版本递增、激活切换、权限与幂等校验")
    void shouldManageWardFloorLayoutsWithVersioningAndRbac() throws Exception {
        String tag = "FL" + UUID.randomUUID().toString().replace("-", "").substring(0, 6);
        WardWithRooms fx = createWardWithTwoRooms(tag);
        String admin = tokenFor("9001", RoleCode.ADMIN, Set.of());
        String headNurse = tokenFor("2010", RoleCode.HEAD_NURSE, Set.of(fx.wardCode()));
        String otherHeadNurse = tokenFor("2099", RoleCode.HEAD_NURSE, Set.of("W_OTHER"));
        String resident = tokenFor("2001", RoleCode.RESIDENT, Set.of(fx.wardCode()));

        String v1Body = """
                {
                  "layout": {"scale": 1.0, "rooms": [{"roomNo": "301", "x": 10, "y": 20, "capacity": 2}]},
                  "active": true
                }
                """;

        // 跨病区护士长与医生不可写入 CAD 布局
        mockMvc.perform(put("/api/inpatient/v1/config/wards/" + fx.wardId() + "/floor-layouts/3F")
                        .header("Authorization", otherHeadNurse)
                        .header("Idempotency-Key", "idem-fl-deny1-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(v1Body))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));

        mockMvc.perform(put("/api/inpatient/v1/config/wards/" + fx.wardId() + "/floor-layouts/3F")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-fl-deny2-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(v1Body))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));

        // 本病区护士长保存首版
        MvcResult firstRes = mockMvc.perform(put("/api/inpatient/v1/config/wards/" + fx.wardId() + "/floor-layouts/3F")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-fl-v1-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(v1Body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.wardId", is(fx.wardId())))
                .andExpect(jsonPath("$.data.floorCode", is("3F")))
                .andExpect(jsonPath("$.data.layoutVersion", is(1)))
                .andExpect(jsonPath("$.data.active", is(true)))
                .andExpect(jsonPath("$.data.layout.scale", is(1.0)))
                .andReturn();
        String v1LayoutId = objectMapper.readTree(firstRes.getResponse().getContentAsString()).path("data").path("layoutId").asText();

        // 同键重放返原结果，同键异体返 409/50008
        mockMvc.perform(put("/api/inpatient/v1/config/wards/" + fx.wardId() + "/floor-layouts/3F")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-fl-v1-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(v1Body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.layoutId", is(v1LayoutId)))
                .andExpect(jsonPath("$.data.layoutVersion", is(1)));

        mockMvc.perform(put("/api/inpatient/v1/config/wards/" + fx.wardId() + "/floor-layouts/3F")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-fl-v1-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"layout":{"scale":2.0},"active":true}
                                """))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.IDEMPOTENCY_CONFLICT.getCode())));

        // 管理员保存第二版并激活：版本递增为 2，旧版自动置 active=false
        mockMvc.perform(put("/api/inpatient/v1/config/wards/" + fx.wardId() + "/floor-layouts/3F")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-fl-v2-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "layout": {"scale": 1.5, "rooms": [{"roomNo": "301", "x": 12, "y": 24, "capacity": 2}, {"roomNo": "302", "x": 40, "y": 24, "capacity": 2}]},
                                  "active": true
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.layoutVersion", is(2)))
                .andExpect(jsonPath("$.data.active", is(true)));

        // I-16 查询：本病区医生可读，v2 为 active=true、v1 为 active=false
        MvcResult listRes = mockMvc.perform(get("/api/inpatient/v1/config/wards/" + fx.wardId() + "/floor-layouts")
                        .param("floorCode", "3F")
                        .header("Authorization", resident))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()", is(2)))
                .andReturn();
        JsonNode list = objectMapper.readTree(listRes.getResponse().getContentAsString()).path("data");
        assertThat(list.get(0).path("layoutVersion").asInt()).isEqualTo(2);
        assertThat(list.get(0).path("active").asBoolean()).isTrue();
        assertThat(list.get(1).path("layoutVersion").asInt()).isEqualTo(1);
        assertThat(list.get(1).path("active").asBoolean()).isFalse();
    }

    @Test
    @DisplayName("I-18~I-20：责任护士分区须拦截门诊护士与跨病区病房，支持创建与更新所辖病房")
    void shouldManageNurseZonesAndBlockOutpatientNurses() throws Exception {
        String tag = "NZ" + UUID.randomUUID().toString().replace("-", "").substring(0, 6);
        WardWithRooms fx1 = createWardWithTwoRooms(tag + "1");
        WardWithRooms fx2 = createWardWithTwoRooms(tag + "2");
        String headNurse1 = tokenFor("2010", RoleCode.HEAD_NURSE, Set.of(fx1.wardCode()));
        String headNurse2 = tokenFor("2099", RoleCode.HEAD_NURSE, Set.of(fx2.wardCode()));

        // 门诊护士 4013（OUTPATIENT）严禁参与住院责任分区
        mockMvc.perform(post("/api/inpatient/v1/config/wards/" + fx1.wardId() + "/nurse-zones")
                        .header("Authorization", headNurse1)
                        .header("Idempotency-Key", "idem-nz-out-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "zoneCode": "A",
                                  "zoneName": "A区",
                                  "primaryNurseId": "4013",
                                  "allowSoloHighRisk": true,
                                  "status": "ACTIVE",
                                  "roomIds": ["%s"]
                                }
                                """.formatted(fx1.room1Id())))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())));

        // 跨病区病房不得绑入当前病区分区
        mockMvc.perform(post("/api/inpatient/v1/config/wards/" + fx1.wardId() + "/nurse-zones")
                        .header("Authorization", headNurse1)
                        .header("Idempotency-Key", "idem-nz-cross-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "zoneCode": "A",
                                  "zoneName": "A区",
                                  "primaryNurseId": "4011",
                                  "allowSoloHighRisk": false,
                                  "status": "ACTIVE",
                                  "roomIds": ["%s"]
                                }
                                """.formatted(fx2.room1Id())))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code", is(ErrorCode.INVALID_PARAMETER.getCode())));

        // 合法创建（INPATIENT 护士 4011 + 本病区 301 病房）
        MvcResult createRes = mockMvc.perform(post("/api/inpatient/v1/config/wards/" + fx1.wardId() + "/nurse-zones")
                        .header("Authorization", headNurse1)
                        .header("Idempotency-Key", "idem-nz-ok-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "zoneCode": "A",
                                  "zoneName": "A区",
                                  "primaryNurseId": "4011",
                                  "allowSoloHighRisk": true,
                                  "status": "ACTIVE",
                                  "roomIds": ["%s"]
                                }
                                """.formatted(fx1.room1Id())))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.zoneCode", is("A")))
                .andExpect(jsonPath("$.data.primaryNurseId", is("4011")))
                .andExpect(jsonPath("$.data.primaryNurseName", notNullValue()))
                .andExpect(jsonPath("$.data.allowSoloHighRisk", is(true)))
                .andExpect(jsonPath("$.data.rooms.length()", is(1)))
                .andExpect(jsonPath("$.data.rooms[0].roomNo", is("301")))
                .andReturn();
        String zoneId = objectMapper.readTree(createRes.getResponse().getContentAsString()).path("data").path("zoneId").asText();

        // 同病区重复 zoneCode 返回 409/50005
        mockMvc.perform(post("/api/inpatient/v1/config/wards/" + fx1.wardId() + "/nurse-zones")
                        .header("Authorization", headNurse1)
                        .header("Idempotency-Key", "idem-nz-dup-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "zoneCode": "A",
                                  "zoneName": "重复A区",
                                  "primaryNurseId": "4012",
                                  "allowSoloHighRisk": false,
                                  "status": "ACTIVE",
                                  "roomIds": ["%s"]
                                }
                                """.formatted(fx1.room2Id())))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())));

        // 跨病区护士长不得更新他病区分区
        mockMvc.perform(put("/api/inpatient/v1/config/nurse-zones/" + zoneId)
                        .header("Authorization", headNurse2)
                        .header("Idempotency-Key", "idem-nz-upd-deny-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "zoneCode": "A",
                                  "zoneName": "越权修改",
                                  "primaryNurseId": "4012",
                                  "allowSoloHighRisk": false,
                                  "status": "ACTIVE",
                                  "roomIds": ["%s"]
                                }
                                """.formatted(fx1.room1Id())))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));

        // I-20 更新为 BOTH 护士 4012 并扩充 301/302 两间病房
        mockMvc.perform(put("/api/inpatient/v1/config/nurse-zones/" + zoneId)
                        .header("Authorization", headNurse1)
                        .header("Idempotency-Key", "idem-nz-upd-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "zoneCode": "A",
                                  "zoneName": "A区（全量）",
                                  "primaryNurseId": "4012",
                                  "allowSoloHighRisk": false,
                                  "status": "ACTIVE",
                                  "roomIds": ["%s", "%s"]
                                }
                                """.formatted(fx1.room1Id(), fx1.room2Id())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.primaryNurseId", is("4012")))
                .andExpect(jsonPath("$.data.allowSoloHighRisk", is(false)))
                .andExpect(jsonPath("$.data.rooms.length()", is(2)));

        // I-18 查询核验
        mockMvc.perform(get("/api/inpatient/v1/config/wards/" + fx1.wardId() + "/nurse-zones")
                        .header("Authorization", headNurse1))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()", is(1)))
                .andExpect(jsonPath("$.data[0].rooms.length()", is(2)));
    }

    @Test
    @DisplayName("I-21~I-26：RAG 知识文档受控 fileId（禁露 storageUri）、Skill 路由策略与检索闭环")
    void shouldManageRagDocsAndSkillsAndFeedRetriever() throws Exception {
        String tag = "RG" + UUID.randomUUID().toString().replace("-", "").substring(0, 6);
        String admin = tokenFor("9001", RoleCode.ADMIN, Set.of());
        String resident = tokenFor("2001", RoleCode.RESIDENT, Set.of("W_CARD_01"));
        String docCode = "GUIDE-" + tag;
        String skillCode = "SKILL-" + tag;
        String uniqueToken = "急性冠脉综合征抗栓规范" + tag;

        // 先通过 COM-12 受控文件端口上传知识文档，获取合法 fileId
        FilePort.FileMeta uploaded = filePort.uploadFile(
                new FilePort.FileUpload(docCode + ".pdf", "application/pdf",
                        "PDF-CONTENT".getBytes(StandardCharsets.UTF_8), FilePort.BIZ_RAG_DOCUMENT, docCode),
                "idem-file-rag-" + tag
        );

        String docBody = """
                {
                  "docCode": "%s",
                  "docTitle": "%s",
                  "sourceType": "GUIDELINE",
                  "version": "2026.1",
                  "abstractText": "针对%s的双联抗血小板与心电监护规范建议",
                  "departmentScope": "心内科",
                  "icdCodes": ["I20.0", "I21.9"],
                  "riskTags": ["抗栓", "出血风险"],
                  "authorityScore": 0.950,
                  "ownerDept": "药学部",
                  "fileId": "%s",
                  "chromaCollection": "cardiology_guidelines",
                  "status": "ACTIVE"
                }
                """.formatted(docCode, uniqueToken, uniqueToken, uploaded.fileId());

        // 非 ADMIN 不可写 RAG 文档
        mockMvc.perform(post("/api/inpatient/v1/config/rag-docs")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-rag-deny-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(docBody))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));

        // 伪造未登记 fileId 返回 404/50004
        mockMvc.perform(post("/api/inpatient/v1/config/rag-docs")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-rag-badfile-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(docBody.replace(uploaded.fileId(), "999999999")))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code", is(ErrorCode.NOT_FOUND.getCode())));

        // I-22 创建成功，返回 fileId 且绝不含 storageUri
        MvcResult docRes = mockMvc.perform(post("/api/inpatient/v1/config/rag-docs")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-rag-create-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(docBody))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.docCode", is(docCode)))
                .andExpect(jsonPath("$.data.fileId", is(uploaded.fileId())))
                .andExpect(jsonPath("$.data.status", is("ACTIVE")))
                .andReturn();
        String docJson = docRes.getResponse().getContentAsString();
        assertThat(docJson).doesNotContain("storageUri");
        String docId = objectMapper.readTree(docJson).path("data").path("docId").asText();
        ragDocIds.add(Long.parseLong(docId));

        // I-23 更新文档摘要与状态保持 ACTIVE
        mockMvc.perform(put("/api/inpatient/v1/config/rag-docs/" + docId)
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-rag-upd-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(docBody.replace("双联抗血小板", "强化双联抗血小板")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.fileId", is(uploaded.fileId())));

        // I-21 临床只读查询
        mockMvc.perform(get("/api/inpatient/v1/config/rag-docs")
                        .param("sourceType", "GUIDELINE")
                        .param("status", "ACTIVE")
                        .header("Authorization", resident))
                .andExpect(status().isOk());

        // I-25 创建 RAG Skill（使用对象形态 ragScope 兼容 06 规范）
        String skillBody = """
                {
                  "skillCode": "%s",
                  "skillName": "冠脉抗栓技能",
                  "abstractText": "命中%s时路由指南库",
                  "triggerKeywords": ["%s", "抗栓"],
                  "ragScope": {"sourceTypes": ["GUIDELINE"]},
                  "topK": 3,
                  "minScore": 0.100,
                  "status": "ACTIVE"
                }
                """.formatted(skillCode, uniqueToken, uniqueToken);

        MvcResult skillRes = mockMvc.perform(post("/api/inpatient/v1/config/rag-skills")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-skill-create-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(skillBody))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.skillCode", is(skillCode)))
                .andExpect(jsonPath("$.data.topK", is(3)))
                .andReturn();
        String skillId = objectMapper.readTree(skillRes.getResponse().getContentAsString()).path("data").path("skillId").asText();
        ragSkillIds.add(Long.parseLong(skillId));

        // 检索闭环验证：新配置的 RAG 文档与 Skill 可被 RagKnowledgeService 命中
        RagRanking.Retrieval retrieval = ragKnowledgeService.retrieve(uniqueToken + " 抗栓", null, null);
        assertThat(retrieval.guidelines()).anyMatch(hit -> docCode.equals(hit.docCode()));

        // I-26 停用 Skill + I-24 只读查询
        mockMvc.perform(put("/api/inpatient/v1/config/rag-skills/" + skillId)
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-skill-disable-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(skillBody.replace("\"ACTIVE\"", "\"DISABLED\"")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("DISABLED")));

        mockMvc.perform(get("/api/inpatient/v1/config/rag-skills")
                        .header("Authorization", resident))
                .andExpect(status().isOk());
    }

    @Test
    @DisplayName("收官端点覆盖审计：全服务注册业务路由覆盖 A~M、J、K、L 及 I-16~I-26 且总数 >= 120")
    void shouldRegisterAllInpatientEndpointsIncludingI16ToI26() {
        Set<String> routes = new HashSet<>();
        for (RequestMappingInfo info : handlerMapping.getHandlerMethods().keySet()) {
            Set<String> patterns = info.getPatternValues();
            for (String pattern : patterns) {
                if (pattern.startsWith("/api/inpatient/v1")
                        || pattern.startsWith("/open/inpatient/v1")
                        || pattern.startsWith("/internal/inpatient/v1")) {
                    if (info.getMethodsCondition().getMethods().isEmpty()) {
                        routes.add("ANY " + pattern);
                    } else {
                        info.getMethodsCondition().getMethods()
                                .forEach(method -> routes.add(method.name() + " " + pattern));
                    }
                }
            }
        }
        assertThat(routes.size()).isGreaterThanOrEqualTo(120);
        assertThat(routes).contains(
                "GET /api/inpatient/v1/config/wards/{wardId}/floor-layouts",
                "PUT /api/inpatient/v1/config/wards/{wardId}/floor-layouts/{floorCode}",
                "GET /api/inpatient/v1/config/wards/{wardId}/nurse-zones",
                "POST /api/inpatient/v1/config/wards/{wardId}/nurse-zones",
                "PUT /api/inpatient/v1/config/nurse-zones/{zoneId}",
                "GET /api/inpatient/v1/config/rag-docs",
                "POST /api/inpatient/v1/config/rag-docs",
                "PUT /api/inpatient/v1/config/rag-docs/{docId}",
                "GET /api/inpatient/v1/config/rag-skills",
                "POST /api/inpatient/v1/config/rag-skills",
                "PUT /api/inpatient/v1/config/rag-skills/{skillId}",
                "GET /open/inpatient/v1/inpatients/{inpatientNo}/summary",
                "GET /api/inpatient/v1/wards/{wardId}/critical-values",
                "POST /api/inpatient/v1/critical-values/{alertId}/ack",
                "GET /api/inpatient/v1/wards/{wardId}/handover-report",
                "GET /api/inpatient/v1/outpatient-visits/{registrationId}/consultation",
                "PUT /api/inpatient/v1/outpatient-visits/{registrationId}/consultation",
                "GET /api/inpatient/v1/encounters/{encounterId}/consultation",
                "PUT /api/inpatient/v1/encounters/{encounterId}/consultation"
        );
    }
}
