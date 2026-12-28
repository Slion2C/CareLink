package com.carelink.inpatient.application.emr;

import com.carelink.inpatient.application.emr.EmrModels.ConflictResolveRequest;
import com.carelink.inpatient.application.emr.EmrModels.ReasonRequest;
import com.carelink.inpatient.application.emr.EmrModels.SignEmrRequest;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.config.EmrProperties;
import com.carelink.inpatient.infrastructure.idempotency.IdempotencyGuard;
import com.carelink.inpatient.application.port.OutpatientPort;
import com.carelink.inpatient.application.port.PatientPort;
import com.carelink.inpatient.application.port.StaffPort;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrConflictEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.ConsultationRecordMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrArchiveMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrConflictMapper;
import com.carelink.inpatient.application.port.EmrRecordRepository;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrRecordVersionMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrSignatureMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrTemplateMapper;
import com.carelink.inpatient.application.port.InpatientEncounterRepository;
import com.carelink.inpatient.infrastructure.security.ActorAuthenticationToken;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.JwtTokenService;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.carelink.inpatient.infrastructure.security.SecurityProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.ibatis.session.SqlSession;
import org.junit.jupiter.api.AfterEach;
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
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.PlatformTransactionManager;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.is;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 签名、质控退回和冲突采纳写到一半失败时整笔回滚，随后真实接口仍可成功。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class EmrWriteAtomicityTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private JwtTokenService jwtTokenService;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private EmrRecordRepository emrRecordRepository;
    @Autowired private EmrRecordVersionMapper versionMapper;
    @Autowired private EmrSignatureMapper signatureMapper;
    @Autowired private EmrConflictMapper conflictMapper;
    @Autowired private EmrArchiveMapper archiveMapper;
    @Autowired private EmrTemplateMapper templateMapper;
    @Autowired private InpatientEncounterRepository encounterRepository;
    @Autowired private ConsultationRecordMapper consultationMapper;
    @Autowired private StaffPort staffPort;
    @Autowired private PatientPort patientPort;
    @Autowired private OutpatientPort outpatientPort;
    @Autowired private IdempotencyGuard idempotencyGuard;
    @Autowired private SqlSession sqlSession;
    @Autowired private Clock clock;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private EmrProperties emrProperties;
    @Autowired private SecurityProperties securityProperties;

    @AfterEach
    void cleanup() {
        SecurityContextHolder.clearContext();
        jdbcTemplate.queryForList(
                "SELECT id FROM inpatient_application WHERE admission_reason LIKE 'T4A-AT-%'",
                Long.class
        ).forEach(this::deleteApplicationTree);
        jdbcTemplate.update("DELETE FROM emr_template WHERE code LIKE 'T4A_AT_%'");
    }

    @Test
    @DisplayName("F-10 签名写到病历更新时失败不留孤儿签名，随后真实签名成功")
    void signRollsBackOrphanSignatureThenRealSignWorks() throws Exception {
        String resident = token("2001", RoleCode.RESIDENT);
        String attending = token("2003", RoleCode.ATTENDING);
        String headNurse = token("2010", RoleCode.HEAD_NURSE);
        String admin = token("9001", RoleCode.ADMIN);
        Prepared prepared = prepareSignedDraft(admin, resident, headNurse, attending, "S10", "10001", false);
        EmrCommandService local = service(throwingUpdate(emrRecordRepository, "模拟签名写入失败"));
        runAs("2003", RoleCode.ATTENDING, () -> assertThatThrownBy(() -> local.sign(
                prepared.recordId,
                "idem-t4a-s10-fail",
                new SignEmrRequest(prepared.versionId, "本人已核对病历事实并确认签字。", true, null)
        )).isInstanceOf(IllegalStateException.class).hasMessage("模拟签名写入失败"));

        assertThat(count("SELECT COUNT(*) FROM emr_signature WHERE record_id = ?", prepared.recordKey)).isZero();
        assertThat(textColumn("SELECT status FROM emr_record WHERE id = ?", prepared.recordKey)).isEqualTo("PENDING_SIGN");

        mockMvc.perform(post("/api/inpatient/v1/emr-records/" + prepared.recordId + "/sign")
                        .header("Authorization", attending)
                        .header("Idempotency-Key", "idem-t4a-s10-ok")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"versionId":"%s","attestation":"本人已核对病历事实并确认签字。","reviewed":true}
                                """.formatted(prepared.versionId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("SIGNED")));
        assertThat(count("SELECT COUNT(*) FROM emr_signature WHERE record_id = ?", prepared.recordKey)).isEqualTo(1L);
    }

    @Test
    @DisplayName("F-15 质控退回写到病历更新时失败不留半成品 SUPERSEDED，随后真实退回成功")
    void qcReturnRollsBackSupersededArchiveThenRealReturnWorks() throws Exception {
        String resident = token("2001", RoleCode.RESIDENT);
        String attending = token("2003", RoleCode.ATTENDING);
        String headNurse = token("2010", RoleCode.HEAD_NURSE);
        String admin = token("9001", RoleCode.ADMIN);
        String qc = token("8001", RoleCode.QC_OFFICER);
        Prepared prepared = prepareSignedDraft(admin, resident, headNurse, attending, "S15", "10001", true);
        mockMvc.perform(post("/api/inpatient/v1/emr-records/" + prepared.recordId + "/sign")
                        .header("Authorization", attending)
                        .header("Idempotency-Key", "idem-t4a-s15-sign")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"versionId":"%s","attestation":"本人已核对病历事实并确认签字。","reviewed":true}
                                """.formatted(prepared.versionId)))
                .andExpect(status().isOk());
        String hash = jdbcTemplate.queryForObject(
                "SELECT content_hash FROM emr_record_version WHERE id = ?", String.class, Long.parseLong(prepared.versionId));
        jdbcTemplate.update(
                "INSERT INTO emr_archive (id, archive_no, record_id, version_id, archive_type, content_hash, status, archived_by, archived_at, qc_revision_notice) "
                        + "VALUES (?, ?, ?, ?, 'PDF', ?, 'ACTIVE', 3003, CURRENT_TIMESTAMP, 0)",
                998101L, "ARC-T4A-S15", prepared.recordKey, Long.parseLong(prepared.versionId), hash
        );
        int recordVersion = jdbcTemplate.queryForObject(
                "SELECT version FROM emr_record WHERE id = ?", Integer.class, prepared.recordKey);

        EmrCommandService local = service(throwingUpdate(emrRecordRepository, "模拟质控退回写入失败"));
        runAs("8001", RoleCode.QC_OFFICER, () -> assertThatThrownBy(() -> local.qcReturn(
                prepared.recordId,
                "idem-t4a-s15-fail",
                new ReasonRequest("体格检查记录不完整", (long) recordVersion, null)
        )).isInstanceOf(IllegalStateException.class).hasMessage("模拟质控退回写入失败"));

        Map<String, Object> before = jdbcTemplate.queryForMap(
                "SELECT status, qc_revision_notice FROM emr_archive WHERE id = ?", 998101L);
        assertThat(before.get("status")).isEqualTo("ACTIVE");
        assertThat(flag(before.get("qc_revision_notice"))).isZero();

        mockMvc.perform(post("/api/inpatient/v1/emr-records/" + prepared.recordId + "/qc-return")
                        .header("Authorization", qc)
                        .header("Idempotency-Key", "idem-t4a-s15-ok")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\": \"体格检查记录不完整\", \"version\": " + recordVersion + "}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.reviewStage", is("RETURNED_QC")))
                .andExpect(jsonPath("$.data.qcRevisionNotice", is(true)));
        Map<String, Object> after = jdbcTemplate.queryForMap(
                "SELECT status, qc_revision_notice FROM emr_archive WHERE id = ?", 998101L);
        assertThat(after.get("status")).isEqualTo("SUPERSEDED");
        assertThat(flag(after.get("qc_revision_notice"))).isEqualTo(1);
    }

    @Test
    @DisplayName("F-17 采纳替换写到病历更新时失败不把冲突标成已解决，随后真实解决成功")
    void resolveRollsBackResolvedConflictThenRealResolveWorks() throws Exception {
        String resident = token("2001", RoleCode.RESIDENT);
        String attending = token("2003", RoleCode.ATTENDING);
        String headNurse = token("2010", RoleCode.HEAD_NURSE);
        String admin = token("9001", RoleCode.ADMIN);
        Prepared prepared = prepareSignedDraft(admin, resident, headNurse, attending, "S17", "10005", false);
        mockMvc.perform(put("/api/inpatient/v1/emr-records/" + prepared.recordId + "/draft")
                        .header("Authorization", attending)
                        .header("Idempotency-Key", "idem-t4a-s17-denial")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"baseVersionNo":2,"changeReason":"录入过敏史","sections":[
                                  {"code":"chiefComplaint","title":"主诉","content":"发热咳嗽2天","fields":{}},
                                  {"code":"allergyHistory","title":"过敏史","content":"患者否认药物过敏史。","fields":{}}
                                ]}
                                """))
                .andExpect(status().isOk());
        mockMvc.perform(post("/api/inpatient/v1/emr-records/" + prepared.recordId + "/validate")
                        .header("Authorization", attending)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.valid", is(false)));
        MvcResult conflicts = mockMvc.perform(get("/api/inpatient/v1/emr-records/" + prepared.recordId + "/conflicts")
                        .header("Authorization", attending))
                .andExpect(status().isOk())
                .andReturn();
        String conflictId = objectMapper.readTree(conflicts.getResponse().getContentAsString())
                .path("data").get(0).path("conflictId").asText();
        long versionsBefore = count("SELECT COUNT(*) FROM emr_record_version WHERE record_id = ?", prepared.recordKey);
        int recordVersion = jdbcTemplate.queryForObject(
                "SELECT version FROM emr_record WHERE id = ?", Integer.class, prepared.recordKey);

        EmrCommandService local = service(throwingUpdate(emrRecordRepository, "模拟冲突解决写入失败"));
        runAs("2003", RoleCode.ATTENDING, () -> assertThatThrownBy(() -> local.resolve(
                conflictId,
                "idem-t4a-s17-fail",
                new ConflictResolveRequest(true, "核实青霉素过敏", (long) recordVersion)
        )).isInstanceOf(IllegalStateException.class).hasMessage("模拟冲突解决写入失败"));

        assertThat(flag(jdbcTemplate.queryForObject(
                "SELECT resolved FROM emr_conflict WHERE id = ?", Object.class, Long.parseLong(conflictId)))).isZero();
        assertThat(count("SELECT COUNT(*) FROM emr_record_version WHERE record_id = ?", prepared.recordKey))
                .isEqualTo(versionsBefore);

        mockMvc.perform(post("/api/inpatient/v1/emr-conflicts/" + conflictId + "/resolve")
                        .header("Authorization", attending)
                        .header("Idempotency-Key", "idem-t4a-s17-ok")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"applySuggestedFix\": true, \"note\": \"核实青霉素过敏\", \"version\": " + recordVersion + "}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.resolved", is(true)));
        mockMvc.perform(post("/api/inpatient/v1/emr-records/" + prepared.recordId + "/validate")
                        .header("Authorization", attending)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.valid", is(true)));
    }

    @Test
    @DisplayName("F-10 写事务内再次校验发现未解决冲突时不写入签名")
    void signRechecksConflictInsideTransaction() throws Exception {
        String resident = token("2001", RoleCode.RESIDENT);
        String attending = token("2003", RoleCode.ATTENDING);
        String headNurse = token("2010", RoleCode.HEAD_NURSE);
        String admin = token("9001", RoleCode.ADMIN);
        Prepared prepared = prepareSignedDraft(admin, resident, headNurse, attending, "SR", "10001", true);
        EmrConflictEntity planted = new EmrConflictEntity();
        planted.setSectionCode("chiefComplaint");
        planted.setResolved(0);
        AtomicInteger selects = new AtomicInteger();
        EmrCommandService local = service(emrRecordRepository, conflictListAfterFirst(conflictMapper, selects, List.of(planted)));
        runAs("2003", RoleCode.ATTENDING, () -> assertThatThrownBy(() -> local.sign(
                prepared.recordId,
                "idem-t4a-sr-fail",
                new SignEmrRequest(prepared.versionId, "本人已核对病历事实并确认签字。", true, null)
        )).isInstanceOf(DomainExceptions.StateConflictException.class));

        assertThat(selects.get()).isGreaterThanOrEqualTo(2);
        assertThat(count("SELECT COUNT(*) FROM emr_signature WHERE record_id = ?", prepared.recordKey)).isZero();
        assertThat(textColumn("SELECT status FROM emr_record WHERE id = ?", prepared.recordKey)).isEqualTo("PENDING_SIGN");

        mockMvc.perform(post("/api/inpatient/v1/emr-records/" + prepared.recordId + "/sign")
                        .header("Authorization", attending)
                        .header("Idempotency-Key", "idem-t4a-sr-ok")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"versionId":"%s","attestation":"本人已核对病历事实并确认签字。","reviewed":true}
                                """.formatted(prepared.versionId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("SIGNED")));
        assertThat(count("SELECT COUNT(*) FROM emr_signature WHERE record_id = ?", prepared.recordKey)).isEqualTo(1);
    }

    @Test
    @DisplayName("F-10 未确认审阅不得签名，补充确认后可正常签署")
    void missingReviewConfirmationLeavesRecordPending() throws Exception {
        Prepared p = pendingReview("REV");
        sign(p, p.versionId, false, "idem-t4a-unreviewed")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code", is(50001)));
        assertUnsigned(p);
        sign(p, p.versionId, true, "idem-t4a-reviewed")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("SIGNED")));
    }

    @Test
    @DisplayName("F-10 提交审签后不能签署旧草稿，当前待签版本保持不变")
    void staleDraftCannotBeSigned() throws Exception {
        Prepared p = pendingReview("OLD");
        Long oldVersion = jdbcTemplate.queryForObject(
                "SELECT id FROM emr_record_version WHERE record_id = ? AND version_no = 1",
                Long.class, p.recordKey);
        assertThat(oldVersion.toString()).isNotEqualTo(p.versionId);
        sign(p, oldVersion.toString(), true, "idem-t4a-stale-draft")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(50007)));
        assertUnsigned(p);
    }

    @Test
    @DisplayName("F-10 签名请求重试返回原签名，换键重复签名被拒绝")
    void retryReturnsOriginalSignatureOnly() throws Exception {
        Prepared p = pendingReview("REP");
        String key = "idem-t4a-sign-replay";
        String signatureId = text(sign(p, p.versionId, true, key)
                .andExpect(status().isOk()).andReturn(), "signatureId");
        sign(p, p.versionId, true, key)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.signatureId", is(signatureId)));
        sign(p, p.versionId, true, key + "-new")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(50005)));
        assertThat(jdbcTemplate.queryForList("SELECT id FROM emr_signature WHERE record_id = ?",
                Long.class, p.recordKey)).containsExactly(Long.parseLong(signatureId));
    }

    @Test
    @DisplayName("F-15 过期质控退回不影响签名，正确版本退回后原签名和已签版本同步失效")
    void qcReturnRevokesSignatureOnlyForCurrentRecordVersion() throws Exception {
        Prepared p = pendingReview("QC");
        long before = recordVersion(p);
        sign(p, p.versionId, true, "idem-t4a-qc-sign").andExpect(status().isOk());
        long signed = recordVersion(p);
        assertThat(signed).isGreaterThan(before);
        qcReturn(p, before, "idem-t4a-qc-stale")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(50007)));
        assertThat(recordVersion(p)).isEqualTo(signed);
        assertSignedVersion(p, "SIGNED", "VALID");

        qcReturn(p, signed, "idem-t4a-qc-current")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.reviewStage", is("RETURNED_QC")));
        assertSignedVersion(p, "SUPERSEDED", "REVOKED");
    }

    private Prepared pendingReview(String tag) throws Exception {
        return prepareSignedDraft(token("9001", RoleCode.ADMIN), token("2001", RoleCode.RESIDENT),
                token("2010", RoleCode.HEAD_NURSE), token("2003", RoleCode.ATTENDING), tag, "10001", true);
    }

    private ResultActions sign(Prepared p, String versionId, boolean reviewed, String key) throws Exception {
        return mockMvc.perform(post("/api/inpatient/v1/emr-records/{id}/sign", p.recordId)
                .header("Authorization", token("2003", RoleCode.ATTENDING))
                .header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(Map.of("versionId", versionId,
                        "attestation", "本人已核对病历事实并确认签字。", "reviewed", reviewed))));
    }

    private ResultActions qcReturn(Prepared p, long version, String key) throws Exception {
        return mockMvc.perform(post("/api/inpatient/v1/emr-records/{id}/qc-return", p.recordId)
                .header("Authorization", token("8001", RoleCode.QC_OFFICER))
                .header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(Map.of("reason", "请补充检查记录", "version", version))));
    }

    private long recordVersion(Prepared p) {
        return jdbcTemplate.queryForObject("SELECT version FROM emr_record WHERE id = ?", Long.class, p.recordKey);
    }

    private void assertUnsigned(Prepared p) {
        assertThat(count("SELECT COUNT(*) FROM emr_signature WHERE record_id = ?", p.recordKey)).isZero();
        assertThat(jdbcTemplate.queryForMap("SELECT status, current_version_id FROM emr_record WHERE id = ?", p.recordKey))
                .containsEntry("status", "PENDING_SIGN").containsEntry("current_version_id", Long.parseLong(p.versionId));
    }

    private void assertSignedVersion(Prepared p, String versionStatus, String signatureStatus) {
        assertThat(jdbcTemplate.queryForMap("""
                SELECT v.version_status, s.status FROM emr_record_version v
                JOIN emr_signature s ON s.version_id = v.id AND s.record_id = v.record_id
                WHERE v.record_id = ? AND v.id = ?
                """, p.recordKey, Long.parseLong(p.versionId)))
                .containsEntry("version_status", versionStatus).containsEntry("status", signatureStatus);
    }

    private Prepared prepareSignedDraft(
            String admin,
            String resident,
            String headNurse,
            String attending,
            String tag,
            String patientId,
            boolean submit
    ) throws Exception {
        String templateId = template(admin, "T4A_AT_" + tag, "idem-t4a-" + tag.toLowerCase() + "-tpl");
        MvcResult app = mockMvc.perform(post("/api/inpatient/v1/admission-applications")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-t4a-" + tag.toLowerCase() + "-app")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "patientId": "%s",
                                  "sourceType": "INTERNAL",
                                  "targetDepartmentId": "1001",
                                  "applicantDepartmentId": "1001",
                                  "admissionReason": "T4A-AT-%s"
                                }
                                """.formatted(patientId, tag)))
                .andExpect(status().isCreated())
                .andReturn();
        String appId = text(app, "applicationId");
        mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/submit")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-t4a-" + tag.toLowerCase() + "-sub")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\": 0}"))
                .andExpect(status().isOk());
        MvcResult accepted = mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/accept")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-t4a-" + tag.toLowerCase() + "-acc")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isOk())
                .andReturn();
        String encounterId = text(accepted, "encounterId");
        MvcResult created = mockMvc.perform(post("/api/inpatient/v1/encounters/" + encounterId + "/emr-records")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-t4a-" + tag.toLowerCase() + "-f02")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"templateId":"%s","recordType":"ADMISSION","title":"入院记录","recordDate":"2026-11-01"}
                                """.formatted(templateId)))
                .andExpect(status().isCreated())
                .andReturn();
        String recordId = text(created, "recordId");
        MvcResult saved = mockMvc.perform(put("/api/inpatient/v1/emr-records/" + recordId + "/draft")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-t4a-" + tag.toLowerCase() + "-f04")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"baseVersionNo":1,"changeReason":"补全主诉","sections":[
                                  {"code":"chiefComplaint","title":"主诉","content":"反复胸痛3天","fields":{}}
                                ]}
                                """))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode data = objectMapper.readTree(saved.getResponse().getContentAsString()).path("data");
        if (submit) {
            mockMvc.perform(post("/api/inpatient/v1/emr-records/" + recordId + "/submit-review")
                            .header("Authorization", resident)
                            .header("Idempotency-Key", "idem-t4a-" + tag.toLowerCase() + "-f14")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"version\": " + data.path("version").asLong() + "}"))
                    .andExpect(status().isOk());
        } else if ("S10".equals(tag)) {
            mockMvc.perform(post("/api/inpatient/v1/emr-records/" + recordId + "/submit-review")
                            .header("Authorization", resident)
                            .header("Idempotency-Key", "idem-t4a-s10-f14")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"version\": " + data.path("version").asLong() + "}"))
                    .andExpect(status().isOk());
        }
        return new Prepared(recordId, Long.parseLong(recordId), data.path("currentVersionId").asText());
    }

    private String template(String admin, String code, String key) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/inpatient/v1/config/emr-templates")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "code": "%s",
                                  "recordType": "ADMISSION",
                                  "name": "T4A原子模板",
                                  "templateVersion": "1.0",
                                  "sectionSchema": {"sections": [
                                    {"code": "chiefComplaint", "title": "主诉", "required": true},
                                    {"code": "allergyHistory", "title": "过敏史", "required": false}
                                  ]},
                                  "status": "ACTIVE"
                                }
                                """.formatted(code)))
                .andExpect(status().isCreated())
                .andReturn();
        return text(result, "templateId");
    }

    private EmrCommandService service(EmrRecordRepository records) {
        return new EmrCommandService(
                records,
                versionMapper,
                signatureMapper,
                conflictMapper,
                archiveMapper,
                templateMapper,
                encounterRepository,
                staffPort,
                patientPort,
                outpatientPort,
                idempotencyGuard,
                objectMapper,
                sqlSession,
                clock,
                transactionManager,
                emrProperties,
                securityProperties,
                consultationMapper
        );
    }

    private EmrCommandService service(EmrRecordRepository records, EmrConflictMapper conflicts) {
        return new EmrCommandService(
                records,
                versionMapper,
                signatureMapper,
                conflicts,
                archiveMapper,
                templateMapper,
                encounterRepository,
                staffPort,
                patientPort,
                outpatientPort,
                idempotencyGuard,
                objectMapper,
                sqlSession,
                clock,
                transactionManager,
                emrProperties,
                securityProperties,
                consultationMapper
        );
    }

    private static EmrConflictMapper conflictListAfterFirst(
            EmrConflictMapper delegate,
            AtomicInteger selects,
            List<EmrConflictEntity> injected
    ) {
        return (EmrConflictMapper) Proxy.newProxyInstance(
                EmrConflictMapper.class.getClassLoader(),
                new Class<?>[]{EmrConflictMapper.class},
                (proxy, method, args) -> {
                    if ("selectList".equals(method.getName()) && selects.incrementAndGet() >= 2) {
                        return injected;
                    }
                    try {
                        return args == null ? method.invoke(delegate) : method.invoke(delegate, args);
                    } catch (InvocationTargetException ex) {
                        Throwable cause = ex.getCause();
                        if (cause instanceof RuntimeException runtime) {
                            throw runtime;
                        }
                        if (cause instanceof Error error) {
                            throw error;
                        }
                        throw new IllegalStateException(cause);
                    }
                }
        );
    }

    private static EmrRecordRepository throwingUpdate(EmrRecordRepository delegate, String message) {
        return (EmrRecordRepository) Proxy.newProxyInstance(
                EmrRecordRepository.class.getClassLoader(),
                new Class<?>[]{EmrRecordRepository.class},
                (proxy, method, args) -> {
                    if ("updateById".equals(method.getName())) {
                        throw new IllegalStateException(message);
                    }
                    try {
                        return args == null ? method.invoke(delegate) : method.invoke(delegate, args);
                    } catch (InvocationTargetException ex) {
                        Throwable cause = ex.getCause();
                        if (cause instanceof RuntimeException runtime) {
                            throw runtime;
                        }
                        if (cause instanceof Error error) {
                            throw error;
                        }
                        throw new IllegalStateException(cause);
                    }
                }
        );
    }

    private void deleteApplicationTree(long applicationId) {
        jdbcTemplate.queryForList(
                "SELECT id FROM inpatient_encounter WHERE application_id = ?", Long.class, applicationId
        ).forEach(encounterId -> {
            jdbcTemplate.queryForList(
                    "SELECT id FROM emr_record WHERE encounter_id = ?", Long.class, encounterId
            ).forEach(this::deleteRecord);
            jdbcTemplate.update("DELETE FROM doctor_assignment WHERE encounter_id = ?", encounterId);
            jdbcTemplate.update("DELETE FROM bed_assignment WHERE encounter_id = ?", encounterId);
            jdbcTemplate.update("DELETE FROM inpatient_encounter WHERE id = ?", encounterId);
        });
        jdbcTemplate.update("DELETE FROM inpatient_application WHERE id = ?", applicationId);
    }

    private void deleteRecord(long recordId) {
        jdbcTemplate.update("DELETE FROM emr_signature WHERE record_id = ?", recordId);
        jdbcTemplate.update("DELETE FROM emr_conflict WHERE record_id = ?", recordId);
        jdbcTemplate.update("DELETE FROM emr_archive WHERE record_id = ?", recordId);
        jdbcTemplate.queryForList(
                "SELECT id FROM emr_record_version WHERE record_id = ?", Long.class, recordId
        ).forEach(versionId -> jdbcTemplate.update("DELETE FROM emr_evidence WHERE version_id = ?", versionId));
        jdbcTemplate.update("DELETE FROM emr_record_version WHERE record_id = ?", recordId);
        jdbcTemplate.update("DELETE FROM emr_record WHERE id = ?", recordId);
    }

    private void runAs(String userId, RoleCode role, Runnable action) {
        AuthenticatedActor actor = new AuthenticatedActor(
                userId, role.name().toLowerCase(), Set.of(role), Set.of("W01"), "1001", "JWT");
        SecurityContextHolder.getContext().setAuthentication(new ActorAuthenticationToken(actor));
        try {
            action.run();
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    private String token(String userId, RoleCode role) {
        return "Bearer " + jwtTokenService.issueToken(
                new AuthenticatedActor(userId, role.name().toLowerCase(), Set.of(role), Set.of("W01"), "1001", "JWT"),
                Duration.ofMinutes(30)
        );
    }

    private String text(MvcResult result, String field) throws Exception {
        return objectMapper.readTree(result.getResponse().getContentAsString()).path("data").path(field).asText();
    }

    private Long count(String sql, long id) {
        return jdbcTemplate.queryForObject(sql, Long.class, id);
    }

    private String textColumn(String sql, long id) {
        return jdbcTemplate.queryForObject(sql, String.class, id);
    }

    private static int flag(Object value) {
        if (value instanceof Boolean bool) {
            return bool ? 1 : 0;
        }
        return ((Number) value).intValue();
    }

    private record Prepared(String recordId, long recordKey, String versionId) {
    }
}
