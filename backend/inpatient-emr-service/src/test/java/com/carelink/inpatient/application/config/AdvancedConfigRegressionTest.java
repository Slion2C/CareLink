package com.carelink.inpatient.application.config;

import com.carelink.inpatient.application.ai.RagKnowledgeService;
import com.carelink.inpatient.application.ai.RagRanking;
import com.carelink.inpatient.domain.exception.ErrorCode;
import com.carelink.inpatient.application.port.FilePort;
import com.carelink.inpatient.application.port.StaffPort;
import com.carelink.inpatient.infrastructure.integration.stub.StubFilePort;
import com.carelink.inpatient.infrastructure.integration.stub.StubStaffPort;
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
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.is;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * T6B 模块 I 高级配置回归：边界校验、幂等、并发锁序、历史版本、外部端口 424/50010、模块 E 联动。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class AdvancedConfigRegressionTest {

    private static final AtomicLong SEQ = new AtomicLong(830_000_000L);

    @Autowired private MockMvc mockMvc;
    @Autowired private JwtTokenService jwtTokenService;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private RagKnowledgeService ragKnowledgeService;
    @SpyBean private StubStaffPort staffPort;
    @SpyBean private StubFilePort filePort;

    private final List<Long> wardIds = new ArrayList<>();
    private final List<Long> docIds = new ArrayList<>();
    private final List<Long> skillIds = new ArrayList<>();
    private final List<Long> evidenceIds = new ArrayList<>();

    @AfterEach
    void cleanup() {
        Mockito.reset(staffPort, filePort);
        for (Long wardId : wardIds) {
            jdbcTemplate.update("DELETE FROM nurse_zone_room WHERE zone_id IN (SELECT id FROM nurse_zone WHERE ward_id = ?)", wardId);
            jdbcTemplate.update("DELETE FROM nurse_zone WHERE ward_id = ?", wardId);
            jdbcTemplate.update("DELETE FROM ward_floor_layout WHERE ward_id = ?", wardId);
            jdbcTemplate.update("DELETE FROM room WHERE ward_id = ?", wardId);
            jdbcTemplate.update("DELETE FROM ward WHERE id = ?", wardId);
        }
        for (Long docId : docIds) {
            jdbcTemplate.update("DELETE FROM rag_knowledge_doc WHERE id = ?", docId);
        }
        for (Long skillId : skillIds) {
            jdbcTemplate.update("DELETE FROM rag_skill WHERE id = ?", skillId);
        }
        for (Long evidenceId : evidenceIds) {
            jdbcTemplate.update("DELETE FROM emr_evidence WHERE id = ?", evidenceId);
        }
        wardIds.clear();
        docIds.clear();
        skillIds.clear();
        evidenceIds.clear();
    }

    @Test
    @DisplayName("楼层布局按病区授权和楼层筛选，越区写入不产生新版本")
    void floorLayoutHistoryIsWardScopedAndFiltered() throws Exception {
        String tag = tag();
        String ward = "WFL" + tag;
        long id = insertWard(ward);
        String url = "/api/inpatient/v1/config/wards/" + id + "/floor-layouts";
        String owner = tokenFor("2010", RoleCode.HEAD_NURSE, Set.of(ward));
        String other = tokenFor("2012", RoleCode.HEAD_NURSE, Set.of("OTHER"));
        String body = "{\"layout\":{\"scale\":1},\"active\":true}";
        for (String floor : List.of("1F", "2F")) {
            perform(put(url + "/" + floor), owner, "layout-" + tag + floor, body).andExpect(status().isOk());
        }
        mockMvc.perform(get(url).header("Authorization", other)).andExpect(status().isForbidden());
        perform(put(url + "/1F"), other, "layout-other-" + tag, body).andExpect(status().isForbidden());
        mockMvc.perform(get(url).param("floorCode", "1F").header("Authorization", owner))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()", is(1)))
                .andExpect(jsonPath("$.data[0].floorCode", is("1F")))
                .andExpect(jsonPath("$.data[0].layoutVersion", is(1)));
    }

    @Test
    @DisplayName("I-16/I-17：边界校验、历史版本保留、激活切换与并发写入版本串行递增")
    void floorLayoutValidatesBoundaryKeepsHistoryAndSerializesConcurrentWrites() throws Exception {
        String tag = tag();
        long wardId = insertWard("WFA" + tag);
        String wardCode = jdbcTemplate.queryForObject("SELECT ward_code FROM ward WHERE id = ?", String.class, wardId);
        String headNurse = tokenFor("2010", RoleCode.HEAD_NURSE, Set.of(wardCode));
        String admin = tokenFor("9001", RoleCode.ADMIN, Set.of());
        String url = "/api/inpatient/v1/config/wards/" + wardId + "/floor-layouts/";

        mockMvc.perform(put(url + "12345678901234567")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-fl-long-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"layout\":{\"scale\":1},\"active\":true}"))
                .andExpect(status().isBadRequest());
        mockMvc.perform(put(url + "3F")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-fl-null-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"layout\":null,\"active\":true}"))
                .andExpect(status().isBadRequest());
        mockMvc.perform(put(url + "3F")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-fl-arr-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"layout\":[1,2],\"active\":true}"))
                .andExpect(status().isBadRequest());
        mockMvc.perform(put(url + "3F")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-fl-empty-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"layout\":{},\"active\":true}"))
                .andExpect(status().isBadRequest());
        mockMvc.perform(put(url + "3F")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-fl-noactive-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"layout\":{\"scale\":1}}"))
                .andExpect(status().isBadRequest());
        mockMvc.perform(put(url + "3F")
                        .header("Authorization", headNurse)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"layout\":{\"scale\":1},\"active\":true}"))
                .andExpect(status().isBadRequest());

        perform(put(url + "3F"), headNurse, "idem-fl-v1-" + tag, "{\"layout\":{\"scale\":1},\"active\":true}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.layoutVersion", is(1)));
        perform(put(url + "3F"), headNurse, "idem-fl-v2-" + tag, "{\"layout\":{\"scale\":2},\"active\":true}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.layoutVersion", is(2)));
        perform(put(url + "3F"), headNurse, "idem-fl-v3-" + tag, "{\"layout\":{\"scale\":3},\"active\":false}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.layoutVersion", is(3)))
                .andExpect(jsonPath("$.data.active", is(false)));

        List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT layout_version, is_active FROM ward_floor_layout WHERE ward_id = ? AND floor_code = '3F' ORDER BY layout_version",
                wardId);
        assertThat(rows).hasSize(3);
        assertThat(((Number) rows.get(0).get("is_active")).intValue()).isZero();
        assertThat(((Number) rows.get(1).get("is_active")).intValue()).isEqualTo(1);
        assertThat(((Number) rows.get(2).get("is_active")).intValue()).isZero();

        // 并发两个不同幂等键写入 4F：病区行锁串行化版本号，均成功且仅一条 active
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<MvcResult> left = pool.submit(() -> performWhenStart(start, put(url + "4F"), admin,
                    "idem-fl-conc-a-" + tag, "{\"layout\":{\"scale\":1},\"active\":true}"));
            Future<MvcResult> right = pool.submit(() -> performWhenStart(start, put(url + "4F"), admin,
                    "idem-fl-conc-b-" + tag, "{\"layout\":{\"scale\":2},\"active\":true}"));
            start.countDown();
            MvcResult first = left.get(30, TimeUnit.SECONDS);
            MvcResult second = right.get(30, TimeUnit.SECONDS);
            assertThat(first.getResponse().getStatus()).isEqualTo(200);
            assertThat(second.getResponse().getStatus()).isEqualTo(200);
            int versionA = objectMapper.readTree(first.getResponse().getContentAsString()).path("data").path("layoutVersion").asInt();
            int versionB = objectMapper.readTree(second.getResponse().getContentAsString()).path("data").path("layoutVersion").asInt();
            assertThat(Set.of(versionA, versionB)).containsExactlyInAnyOrder(1, 2);
        } finally {
            pool.shutdownNow();
        }
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM ward_floor_layout WHERE ward_id = ? AND floor_code = '4F' AND is_active = 1",
                Integer.class, wardId)).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM ward_floor_layout WHERE ward_id = ? AND floor_code = '4F'",
                Integer.class, wardId)).isEqualTo(2);
    }

    @Test
    @DisplayName("I-18~I-20：分区参数边界、护士目录异常映射、幂等与模块 E 高危独立主核联动")
    void nurseZoneValidatesBoundaryNursePortErrorsIdempotencyAndSoloFlagLinkage() throws Exception {
        String tag = tag();
        long ward1 = insertWard("WNA" + tag);
        long ward2 = insertWard("WNB" + tag);
        String wardCode1 = jdbcTemplate.queryForObject("SELECT ward_code FROM ward WHERE id = ?", String.class, ward1);
        long room1 = insertRoom(ward1, "N301");
        long room2 = insertRoom(ward1, "N302");
        long otherWardRoom = insertRoom(ward2, "M301");
        String headNurse = tokenFor("2010", RoleCode.HEAD_NURSE, Set.of(wardCode1));
        String url = "/api/inpatient/v1/config/wards/" + ward1 + "/nurse-zones";

        Map<String, Object> base = zoneBody("A", "A区", "4011", true, "ACTIVE", List.of(Long.toString(room1)));
        mockMvc.perform(post(url).header("Authorization", headNurse).contentType(MediaType.APPLICATION_JSON)
                        .content(json(base)))
                .andExpect(status().isBadRequest());
        Map<String, Object> noRooms = zoneBody("A", "A区", "4011", true, "ACTIVE", null);
        perform(post(url), headNurse, "idem-nz-nullrooms-" + tag, json(noRooms)).andExpect(status().isBadRequest());
        Map<String, Object> badRoom = zoneBody("A", "A区", "4011", true, "ACTIVE", List.of("abc"));
        perform(post(url), headNurse, "idem-nz-badroom-" + tag, json(badRoom)).andExpect(status().isBadRequest());
        Map<String, Object> zeroRoom = zoneBody("A", "A区", "4011", true, "ACTIVE", List.of("0"));
        perform(post(url), headNurse, "idem-nz-zeroroom-" + tag, json(zeroRoom)).andExpect(status().isBadRequest());
        Map<String, Object> crossRoom = zoneBody("A", "A区", "4011", true, "ACTIVE", List.of(Long.toString(otherWardRoom)));
        perform(post(url), headNurse, "idem-nz-crossroom-" + tag, json(crossRoom)).andExpect(status().isBadRequest());
        Map<String, Object> longCode = zoneBody("12345678901234567", "A区", "4011", true, "ACTIVE", List.of(Long.toString(room1)));
        perform(post(url), headNurse, "idem-nz-longcode-" + tag, json(longCode)).andExpect(status().isBadRequest());
        Map<String, Object> badStatus = zoneBody("A", "A区", "4011", true, "BAD", List.of(Long.toString(room1)));
        perform(post(url), headNurse, "idem-nz-badstatus-" + tag, json(badStatus)).andExpect(status().isBadRequest());

        Map<String, Object> missingNurse = zoneBody("A", "A区", "999999", true, "ACTIVE", List.of(Long.toString(room1)));
        perform(post(url), headNurse, "idem-nz-missingnurse-" + tag, json(missingNurse))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code", is(ErrorCode.NOT_FOUND.getCode())));

        Mockito.doThrow(new RuntimeException("医护目录超时")).when(staffPort).getNurse("4011");
        perform(post(url), headNurse, "idem-nz-nurse424-" + tag, json(base))
                .andExpect(status().isFailedDependency())
                .andExpect(jsonPath("$.code", is(ErrorCode.EXTERNAL_DEPENDENCY_UNAVAILABLE.getCode())));
        Mockito.reset(staffPort);
        Mockito.doReturn(new StaffPort.NurseBrief("4011", "2011", "EMP-4011", "护士", "1001", "心内科",
                        "INPATIENT", "NURSE", "INACTIVE"))
                .when(staffPort).getNurse("4011");
        perform(post(url), headNurse, "idem-nz-inactive-" + tag, json(base))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())));
        Mockito.reset(staffPort);

        String createKey = "idem-nz-create-" + tag;
        MvcResult created = perform(post(url), headNurse, createKey, json(base))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.zoneCode", is("A")))
                .andExpect(jsonPath("$.data.primaryNurseId", is("4011")))
                .andExpect(jsonPath("$.data.allowSoloHighRisk", is(true)))
                .andReturn();
        String zoneId = objectMapper.readTree(created.getResponse().getContentAsString()).path("data").path("zoneId").asText();
        MvcResult replay = perform(post(url), headNurse, createKey, json(base))
                .andExpect(status().isCreated())
                .andReturn();
        assertThat(objectMapper.readTree(replay.getResponse().getContentAsString()).path("data").path("zoneId").asText())
                .isEqualTo(zoneId);
        Map<String, Object> changed = zoneBody("A", "A区改名", "4011", true, "ACTIVE", List.of(Long.toString(room1)));
        perform(post(url), headNurse, createKey, json(changed))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.IDEMPOTENCY_CONFLICT.getCode())));
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM nurse_zone WHERE ward_id = ?", Integer.class, ward1)).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM nurse_zone_room WHERE zone_id = ?", Integer.class, Long.parseLong(zoneId))).isEqualTo(1);

        // 模块 E soloAllowed 查询口径：ACTIVE + allow_solo_high_risk=1
        assertThat(jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM nurse_zone
                 WHERE ward_id = ? AND primary_nurse_id = 4011 AND status = 'ACTIVE' AND allow_solo_high_risk = 1
                """, Integer.class, ward1)).isEqualTo(1);

        Map<String, Object> updated = zoneBody("A", "A区（全量）", "4012", false, "INACTIVE",
                List.of(Long.toString(room1), Long.toString(room2), Long.toString(room2)));
        perform(put("/api/inpatient/v1/config/nurse-zones/" + zoneId), headNurse, "idem-nz-upd-" + tag, json(updated))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.primaryNurseId", is("4012")))
                .andExpect(jsonPath("$.data.allowSoloHighRisk", is(false)))
                .andExpect(jsonPath("$.data.status", is("INACTIVE")))
                .andExpect(jsonPath("$.data.rooms.length()", is(2)));
        assertThat(jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM nurse_zone
                 WHERE ward_id = ? AND primary_nurse_id = 4011 AND status = 'ACTIVE' AND allow_solo_high_risk = 1
                """, Integer.class, ward1)).isZero();
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM nurse_zone_room WHERE zone_id = ?", Integer.class, Long.parseLong(zoneId))).isEqualTo(2);
    }

    @Test
    @DisplayName("I-21~I-23：文档字段边界、受控文件归属与异常映射、唯一冲突与历史证据版本不变")
    void ragDocValidatesFieldsFileOwnershipAndPreservesEvidenceVersion() throws Exception {
        String tag = tag();
        String admin = tokenFor("9001", RoleCode.ADMIN, Set.of());
        String resident = tokenFor("2001", RoleCode.RESIDENT, Set.of("W01"));
        String docCode = "DOC-" + tag;
        FilePort.FileMeta owned = filePort.uploadFile(new FilePort.FileUpload(docCode + ".pdf", "application/pdf",
                "PDF".getBytes(StandardCharsets.UTF_8), FilePort.BIZ_RAG_DOCUMENT, docCode), "idem-file-" + tag);
        FilePort.FileMeta other = filePort.uploadFile(new FilePort.FileUpload("other.pdf", "application/pdf",
                "PDF".getBytes(StandardCharsets.UTF_8), FilePort.BIZ_RAG_DOCUMENT, "OTHER-" + tag), "idem-file-other-" + tag);

        Map<String, Object> base = docBody(docCode, "2026.1", owned.fileId(), "GUIDELINE", "ACTIVE", new BigDecimal("0.950"));
        Map<String, Object> emrHistory = new LinkedHashMap<>(base);
        emrHistory.put("sourceType", "EMR_HISTORY");
        perform(post("/api/inpatient/v1/config/rag-docs"), admin, "idem-doc-badtype-" + tag, json(emrHistory))
                .andExpect(status().isBadRequest());
        Map<String, Object> noScore = new LinkedHashMap<>(base);
        noScore.put("authorityScore", null);
        perform(post("/api/inpatient/v1/config/rag-docs"), admin, "idem-doc-noscore-" + tag, json(noScore))
                .andExpect(status().isBadRequest());
        for (String score : List.of("-0.100", "1.001", "0.1234")) {
            Map<String, Object> bad = new LinkedHashMap<>(base);
            bad.put("authorityScore", new BigDecimal(score));
            perform(post("/api/inpatient/v1/config/rag-docs"), admin, "idem-doc-score-" + score + tag, json(bad))
                    .andExpect(status().isBadRequest());
        }
        Map<String, Object> noOwner = new LinkedHashMap<>(base);
        noOwner.put("ownerDept", " ");
        perform(post("/api/inpatient/v1/config/rag-docs"), admin, "idem-doc-noowner-" + tag, json(noOwner))
                .andExpect(status().isBadRequest());
        Map<String, Object> badStatus = new LinkedHashMap<>(base);
        badStatus.put("status", "UNKNOWN");
        perform(post("/api/inpatient/v1/config/rag-docs"), admin, "idem-doc-badstatus-" + tag, json(badStatus))
                .andExpect(status().isBadRequest());
        Map<String, Object> badFile = new LinkedHashMap<>(base);
        badFile.put("fileId", "not-a-number");
        perform(post("/api/inpatient/v1/config/rag-docs"), admin, "idem-doc-badfile-" + tag, json(badFile))
                .andExpect(status().isBadRequest());
        Map<String, Object> missingFile = new LinkedHashMap<>(base);
        missingFile.put("fileId", "999999999");
        perform(post("/api/inpatient/v1/config/rag-docs"), admin, "idem-doc-missingfile-" + tag, json(missingFile))
                .andExpect(status().isNotFound());
        Map<String, Object> wrongOwner = new LinkedHashMap<>(base);
        wrongOwner.put("fileId", other.fileId());
        perform(post("/api/inpatient/v1/config/rag-docs"), admin, "idem-doc-wrongfile-" + tag, json(wrongOwner))
                .andExpect(status().isForbidden());

        Mockito.doThrow(new RuntimeException("文件服务超时"))
                .when(filePort).getFileMeta(owned.fileId(), FilePort.BIZ_RAG_DOCUMENT, docCode);
        perform(post("/api/inpatient/v1/config/rag-docs"), admin, "idem-doc-file424-" + tag, json(base))
                .andExpect(status().isFailedDependency())
                .andExpect(jsonPath("$.code", is(ErrorCode.EXTERNAL_DEPENDENCY_UNAVAILABLE.getCode())));
        Mockito.reset(filePort);

        MvcResult created = perform(post("/api/inpatient/v1/config/rag-docs"), admin, "idem-doc-create-" + tag, json(base))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.fileId", is(owned.fileId())))
                .andReturn();
        String createdJson = created.getResponse().getContentAsString();
        assertThat(createdJson).doesNotContain("storageUri");
        String docId = objectMapper.readTree(createdJson).path("data").path("docId").asText();
        docIds.add(Long.parseLong(docId));
        assertThat(jdbcTemplate.queryForObject(
                "SELECT storage_uri FROM rag_knowledge_doc WHERE id = ?", String.class, Long.parseLong(docId))).isNull();
        perform(post("/api/inpatient/v1/config/rag-docs"), admin, "idem-doc-dup-" + tag, json(base))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())));
        Map<String, Object> base3 = docBody(docCode, "2026.3", owned.fileId(), "GUIDELINE", "ACTIVE", new BigDecimal("0.950"));
        MvcResult secondDoc = perform(post("/api/inpatient/v1/config/rag-docs"), admin, "idem-doc-create2-" + tag, json(base3))
                .andExpect(status().isCreated()).andReturn();
        docIds.add(Long.parseLong(objectMapper.readTree(secondDoc.getResponse().getContentAsString())
                .path("data").path("docId").asText()));
        perform(put("/api/inpatient/v1/config/rag-docs/" + docId), admin, "idem-doc-upd-dup-" + tag, json(base3))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())));
        mockMvc.perform(get("/api/inpatient/v1/config/rag-docs").param("sourceType", "GUIDELINE")
                        .header("Authorization", resident))
                .andExpect(status().isOk());

        long evidenceId = SEQ.incrementAndGet();
        jdbcTemplate.update("""
                INSERT INTO emr_evidence (id, version_id, section_code, source_type, rag_doc_version, support_status, review_status, created_at)
                VALUES (?, 1, 'HPI', 'AI_INFERENCE', ?, 'DIRECTLY_SUPPORTED', 'PENDING', CURRENT_TIMESTAMP)
                """, evidenceId, "2026.1");
        evidenceIds.add(evidenceId);
        Map<String, Object> updated = docBody(docCode, "2026.2", owned.fileId(), "GUIDELINE", "DEPRECATED", new BigDecimal("0.900"));
        updated.put("abstractText", "更新后的摘要，不得修改历史证据版本引用");
        perform(put("/api/inpatient/v1/config/rag-docs/" + docId), admin, "idem-doc-upd-" + tag, json(updated))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.version", is("2026.2")))
                .andExpect(jsonPath("$.data.status", is("DEPRECATED")));
        assertThat(jdbcTemplate.queryForObject(
                "SELECT rag_doc_version FROM emr_evidence WHERE id = ?", String.class, evidenceId)).isEqualTo("2026.1");
    }

    @Test
    @DisplayName("I-24~I-26：Skill 边界校验、幂等、唯一冲突与对象 ragScope 驱动 RAG 检索路由")
    void ragSkillValidationAndObjectScopeDrivesRetrieval() throws Exception {
        String tag = tag();
        String admin = tokenFor("9001", RoleCode.ADMIN, Set.of());
        String resident = tokenFor("2001", RoleCode.RESIDENT, Set.of("W01"));
        String term = "急性冠脉抗栓规范" + tag;

        String drugDocCode = "DRUG-" + tag;
        String guideDocCode = "GUIDE-" + tag;
        Map<String, Object> drugDoc = docBody(drugDocCode, "1.0", null, "DRUG_KB", "ACTIVE", new BigDecimal("0.950"));
        drugDoc.put("docTitle", "药品知识" + term);
        drugDoc.put("abstractText", "针对" + term + "的用药规范");
        MvcResult drugRes = perform(post("/api/inpatient/v1/config/rag-docs"), admin, "idem-skill-drugdoc-" + tag, json(drugDoc))
                .andExpect(status().isCreated()).andReturn();
        docIds.add(Long.parseLong(objectMapper.readTree(drugRes.getResponse().getContentAsString())
                .path("data").path("docId").asText()));
        Map<String, Object> guideDoc = docBody(guideDocCode, "1.0", null, "GUIDELINE", "ACTIVE", new BigDecimal("0.950"));
        guideDoc.put("docTitle", "指南" + term);
        guideDoc.put("abstractText", "针对" + term + "的指南规范");
        MvcResult guideRes = perform(post("/api/inpatient/v1/config/rag-docs"), admin, "idem-skill-guidedoc-" + tag, json(guideDoc))
                .andExpect(status().isCreated()).andReturn();
        docIds.add(Long.parseLong(objectMapper.readTree(guideRes.getResponse().getContentAsString())
                .path("data").path("docId").asText()));

        Map<String, Object> base = skillBody("SKILL-" + tag, term, "ACTIVE");
        Map<String, Object> noKeywords = new LinkedHashMap<>(base);
        noKeywords.put("triggerKeywords", List.of(" ", ""));
        perform(post("/api/inpatient/v1/config/rag-skills"), admin, "idem-skill-nokw-" + tag, json(noKeywords))
                .andExpect(status().isBadRequest());
        Map<String, Object> emptyScope = new LinkedHashMap<>(base);
        emptyScope.put("ragScope", List.of());
        perform(post("/api/inpatient/v1/config/rag-skills"), admin, "idem-skill-emptyscope-" + tag, json(emptyScope))
                .andExpect(status().isBadRequest());
        Map<String, Object> scalarScope = new LinkedHashMap<>(base);
        scalarScope.put("ragScope", "GUIDELINE");
        perform(post("/api/inpatient/v1/config/rag-skills"), admin, "idem-skill-scalarscope-" + tag, json(scalarScope))
                .andExpect(status().isBadRequest());
        Map<String, Object> badTopK = new LinkedHashMap<>(base);
        badTopK.put("topK", 51);
        perform(post("/api/inpatient/v1/config/rag-skills"), admin, "idem-skill-topk-" + tag, json(badTopK))
                .andExpect(status().isBadRequest());
        for (String score : List.of("-0.100", "1.001", "0.1234")) {
            Map<String, Object> bad = new LinkedHashMap<>(base);
            bad.put("minScore", new BigDecimal(score));
            perform(post("/api/inpatient/v1/config/rag-skills"), admin, "idem-skill-score-" + score + tag, json(bad))
                    .andExpect(status().isBadRequest());
        }

        Map<String, Object> createBody = skillBody("SKILL-" + tag, term, "ACTIVE");
        createBody.remove("topK");
        createBody.put("ragScope", Map.of("scopes", List.of("DRUG_KB")));
        String skillKey = "idem-skill-create-" + tag;
        MvcResult created = perform(post("/api/inpatient/v1/config/rag-skills"), admin, skillKey, json(createBody))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.topK", is(5)))
                .andReturn();
        String skillId = objectMapper.readTree(created.getResponse().getContentAsString()).path("data").path("skillId").asText();
        skillIds.add(Long.parseLong(skillId));
        MvcResult replay = perform(post("/api/inpatient/v1/config/rag-skills"), admin, skillKey, json(createBody))
                .andExpect(status().isCreated())
                .andReturn();
        assertThat(objectMapper.readTree(replay.getResponse().getContentAsString()).path("data").path("skillId").asText())
                .isEqualTo(skillId);
        Map<String, Object> changed = new LinkedHashMap<>(createBody);
        changed.put("skillName", "改名Skill");
        perform(post("/api/inpatient/v1/config/rag-skills"), admin, skillKey, json(changed))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.IDEMPOTENCY_CONFLICT.getCode())));
        perform(post("/api/inpatient/v1/config/rag-skills"), admin, "idem-skill-dup-" + tag, json(createBody))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())));

        RagRanking.Retrieval retrieval = ragKnowledgeService.retrieve(term + " 抗栓", null, null);
        assertThat(retrieval.guidelines()).anyMatch(hit -> drugDocCode.equals(hit.docCode()));
        assertThat(retrieval.guidelines()).noneMatch(hit -> guideDocCode.equals(hit.docCode()));

        String otherSkillCode = "SKILL2-" + tag;
        Map<String, Object> secondSkill = skillBody(otherSkillCode, term, "ACTIVE");
        MvcResult secondSkillRes = perform(post("/api/inpatient/v1/config/rag-skills"), admin,
                "idem-skill-create2-" + tag, json(secondSkill)).andExpect(status().isCreated()).andReturn();
        skillIds.add(Long.parseLong(objectMapper.readTree(secondSkillRes.getResponse().getContentAsString())
                .path("data").path("skillId").asText()));
        Map<String, Object> conflictSkill = new LinkedHashMap<>(createBody);
        conflictSkill.put("skillCode", otherSkillCode);
        perform(put("/api/inpatient/v1/config/rag-skills/" + skillId), admin,
                "idem-skill-upd-dup-" + tag, json(conflictSkill))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())));

        Map<String, Object> disabled = new LinkedHashMap<>(createBody);
        disabled.put("status", "DISABLED");
        disabled.put("topK", 3);
        perform(put("/api/inpatient/v1/config/rag-skills/" + skillId), admin, "idem-skill-upd-" + tag, json(disabled))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("DISABLED")))
                .andExpect(jsonPath("$.data.topK", is(3)));
        mockMvc.perform(get("/api/inpatient/v1/config/rag-skills").header("Authorization", resident))
                .andExpect(status().isOk());
    }

    private MvcResult performWhenStart(
            CountDownLatch start,
            MockHttpServletRequestBuilder builder,
            String token,
            String key,
            String body
    ) throws Exception {
        assertThat(start.await(20, TimeUnit.SECONDS)).isTrue();
        return mockMvc.perform(builder
                        .header("Authorization", token)
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andReturn();
    }

    private org.springframework.test.web.servlet.ResultActions perform(
            MockHttpServletRequestBuilder builder,
            String token,
            String key,
            String body
    ) throws Exception {
        return mockMvc.perform(builder
                .header("Authorization", token)
                .header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body));
    }

    private String tokenFor(String userId, RoleCode role, Set<String> wards) {
        return "Bearer " + jwtTokenService.issueToken(
                new AuthenticatedActor(userId, role.name().toLowerCase(), Set.of(role), wards, "1001", "JWT"),
                Duration.ofMinutes(30)
        );
    }

    private long insertWard(String wardCode) {
        long id = SEQ.incrementAndGet();
        jdbcTemplate.update("""
                INSERT INTO ward (id, ward_code, ward_name, department_id, gender_policy, isolation_supported, status, sort_no, created_at, updated_at, version)
                VALUES (?, ?, ?, 1001, 'MIXED', 0, 'ACTIVE', 0, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, 0)
                """, id, wardCode, "高级配置测试病区" + wardCode);
        wardIds.add(id);
        return id;
    }

    private long insertRoom(long wardId, String roomNo) {
        long id = SEQ.incrementAndGet();
        jdbcTemplate.update("""
                INSERT INTO room (id, ward_id, room_no, room_type_id, floor_no, gender_restriction, isolation_level, status, created_at, updated_at, version)
                VALUES (?, ?, ?, 1, '3F', 'MIXED', 'NONE', 'ACTIVE', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, 0)
                """, id, wardId, roomNo);
        return id;
    }

    private Map<String, Object> zoneBody(
            String zoneCode,
            String zoneName,
            String primaryNurseId,
            boolean allowSolo,
            String status,
            List<String> roomIds
    ) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("zoneCode", zoneCode);
        body.put("zoneName", zoneName);
        body.put("primaryNurseId", primaryNurseId);
        body.put("allowSoloHighRisk", allowSolo);
        body.put("status", status);
        body.put("roomIds", roomIds);
        return body;
    }

    private Map<String, Object> docBody(
            String docCode,
            String version,
            String fileId,
            String sourceType,
            String status,
            BigDecimal authorityScore
    ) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("docCode", docCode);
        body.put("docTitle", "知识文档 " + docCode);
        body.put("sourceType", sourceType);
        body.put("version", version);
        body.put("abstractText", "摘要 " + docCode);
        body.put("departmentScope", "心内科");
        body.put("icdCodes", List.of("I20.0"));
        body.put("riskTags", List.of("抗栓"));
        body.put("authorityScore", authorityScore);
        body.put("ownerDept", "药学部");
        body.put("fileId", fileId);
        body.put("chromaCollection", "test_collection");
        body.put("status", status);
        return body;
    }

    private Map<String, Object> skillBody(String skillCode, String keyword, String status) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("skillCode", skillCode);
        body.put("skillName", "抗栓路由技能");
        body.put("abstractText", "命中" + keyword + "时路由知识库");
        body.put("triggerKeywords", List.of(keyword, "抗栓"));
        body.put("ragScope", Map.of("sourceTypes", List.of("GUIDELINE")));
        body.put("topK", 5);
        body.put("minScore", new BigDecimal("0.100"));
        body.put("status", status);
        return body;
    }

    private String json(Object value) throws Exception {
        return objectMapper.writeValueAsString(value);
    }

    private static String tag() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 8);
    }
}
