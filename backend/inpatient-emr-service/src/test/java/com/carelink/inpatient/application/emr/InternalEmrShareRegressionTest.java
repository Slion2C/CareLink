package com.carelink.inpatient.application.emr;

import com.carelink.inpatient.domain.exception.ErrorCode;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrArchiveEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrRecordEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrRecordVersionEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrArchiveMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrRecordMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrRecordVersionMapper;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.JwtTokenService;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Wave 7C-1 SH-EMR-02/03 回归：问诊/门诊病历合并回退、归档只露最新 ACTIVE、
 * SUPERSEDED/RETURNED_QC 不泄草稿、limit 与 ID 校验。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class InternalEmrShareRegressionTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private JwtTokenService jwtTokenService;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private EmrRecordMapper emrRecordMapper;
    @Autowired private EmrRecordVersionMapper emrRecordVersionMapper;
    @Autowired private EmrArchiveMapper emrArchiveMapper;

    private final List<Long> recordIds = new ArrayList<>();

    @AfterEach
    void cleanup() {
        for (Long recordId : recordIds) {
            jdbcTemplate.update("DELETE FROM emr_archive WHERE record_id = ?", recordId);
            jdbcTemplate.update("DELETE FROM emr_record_version WHERE record_id = ?", recordId);
            jdbcTemplate.update("DELETE FROM emr_record WHERE id = ?", recordId);
        }
        recordIds.clear();
    }

    private String token(String userId, RoleCode role, Set<String> scopes) {
        Set<String> wards = role == RoleCode.PATIENT || role == RoleCode.ADMIN || role == RoleCode.QC_OFFICER
                ? Set.of()
                : Set.of("W01");
        String deptId = role == RoleCode.PATIENT ? null : "1001";
        return "Bearer " + jwtTokenService.issueToken(
                new AuthenticatedActor(userId, role.name().toLowerCase(), Set.of(role), wards, deptId, "JWT", scopes),
                Duration.ofMinutes(30)
        );
    }

    private String tag() {
        return UUID.randomUUID().toString().substring(0, 6);
    }

    @Test
    @DisplayName("SH-EMR-02：仅门诊病历时从 content_json sections 回退，过滤 VOID，无隐私字段，ID 非法 400")
    void shEmr02FallsBackToOutpatientRecordSections() throws Exception {
        String internalReader = token("2001", RoleCode.ATTENDING, Set.of("shen.emr:read"));
        String patientWithScope = token("880702", RoleCode.PATIENT, Set.of("shen.emr:read"));
        long registrationId = 60005L;
        long patientId = 880702L;
        String tag = tag();
        String sections = """
                {"sections":[
                  {"code":"chiefComplaint","title":"主诉","content":"咳嗽2天","fields":{}},
                  {"code":"history","title":"现病史","content":"夜间加重","fields":{}},
                  {"code":"physicalExam","title":"体格检查","content":"咽部充血","fields":{}},
                  {"code":"initialDiagnosis","title":"初步诊断","content":"急性支气管炎","fields":{}}
                ]}
                """;
        EmrRecordEntity record = insertRecord(
                "EMR-7C1-02-" + tag, patientId, "OUTPATIENT", registrationId,
                "OUTPATIENT_NOTE", "门诊初诊记录", LocalDate.of(2026, 12, 18),
                "SIGNED", null, sections, null, "SIGNED"
        );
        // 更新版本较晚的 VOID 记录必须被过滤
        insertRecord(
                "EMR-7C1-02V-" + tag, patientId, "OUTPATIENT", registrationId,
                "OUTPATIENT_NOTE", "已作废记录", LocalDate.of(2026, 12, 19),
                "VOID", null, "{\"sections\":[{\"code\":\"chiefComplaint\",\"title\":\"主诉\",\"content\":\"作废内容\",\"fields\":{}}]}",
                "作废内容", "SIGNED"
        );
        assertThat(record.getRegistrationId()).isEqualTo(registrationId);

        MvcResult res = mockMvc.perform(get("/internal/shen/v1/outpatient-visits/" + registrationId + "/emr-summary")
                        .header("Authorization", internalReader)
                        .param("purpose", "EXAM_DIAGNOSIS"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.registrationId", org.hamcrest.Matchers.is("60005")))
                .andExpect(jsonPath("$.data.patientId", org.hamcrest.Matchers.is("880702")))
                .andExpect(jsonPath("$.data.doctorId", org.hamcrest.Matchers.is("3001")))
                .andExpect(jsonPath("$.data.chiefComplaint", org.hamcrest.Matchers.is("咳嗽2天")))
                .andExpect(jsonPath("$.data.presentIllness", org.hamcrest.Matchers.is("夜间加重")))
                .andExpect(jsonPath("$.data.physicalExam", org.hamcrest.Matchers.is("咽部充血")))
                .andExpect(jsonPath("$.data.initialDiagnosis", org.hamcrest.Matchers.is("急性支气管炎")))
                .andExpect(jsonPath("$.data.recordStatus", org.hamcrest.Matchers.is("SIGNED")))
                .andReturn();
        JsonNode data = objectMapper.readTree(res.getResponse().getContentAsString()).path("data");
        assertThat(data.has("patientName")).isFalse();
        assertThat(data.has("idCard")).isFalse();
        assertThat(data.has("phone")).isFalse();
        assertThat(data.has("address")).isFalse();

        // 非数字挂号编号 -> 400；纯 PATIENT 即使带 scope -> 403
        mockMvc.perform(get("/internal/shen/v1/outpatient-visits/abc/emr-summary")
                        .header("Authorization", internalReader)
                        .param("purpose", "EXAM_DIAGNOSIS"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code", org.hamcrest.Matchers.is(ErrorCode.INVALID_PARAMETER.getCode())));
        mockMvc.perform(get("/internal/shen/v1/outpatient-visits/" + registrationId + "/emr-summary")
                        .header("Authorization", patientWithScope)
                        .param("purpose", "EXAM_DIAGNOSIS"))
                .andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("SH-EMR-03：只取最新 ACTIVE 归档版本；仅 SUPERSEDED+RETURNED_QC 仅提示不泄草稿；limit 与非法 ID 400")
    void shEmr03ArchiveDisclosureAndLimits() throws Exception {
        String internalReader = token("2001", RoleCode.ATTENDING, Set.of("inpatient.emr:read"));
        long patientId = 880703L;
        String tag = tag();

        // A：存在 ACTIVE 归档，当前指针指向未复签草稿，但只应披露 ACTIVE 归档版本
        EmrRecordEntity activeRecord = insertRecord(
                "EMR-7C1-03A-" + tag, patientId, "INPATIENT", null,
                "DISCHARGE_SUMMARY", "出院小结ACTIVE", LocalDate.of(2026, 12, 20),
                "ARCHIVED", null, "{\"sections\":[]}", null, "SIGNED"
        );
        EmrRecordVersionEntity draftA = insertVersion(
                activeRecord.getId(), 2, "{\"sections\":[{\"code\":\"summary\",\"title\":\"摘要\",\"content\":\"未复签草稿A-严禁外泄\",\"fields\":{}}]}",
                "未复签草稿A-严禁外泄", "DRAFT");
        EmrRecordVersionEntity activeA = insertVersion(
                activeRecord.getId(), 3, "{\"sections\":[{\"code\":\"summary\",\"title\":\"摘要\",\"content\":\"最新ACTIVE归档版本内容\",\"fields\":{}}]}",
                "最新ACTIVE归档版本内容", "SIGNED");
        jdbcTemplate.update("UPDATE emr_record SET current_version_id = ? WHERE id = ?",
                draftA.getId(), activeRecord.getId());
        insertArchive(activeRecord.getId(), activeA.getId(), "AR-OLD-" + tag, "SUPERSEDED", 0);
        insertArchive(activeRecord.getId(), activeA.getId(), "AR-ACT-" + tag, "ACTIVE", 0);

        // B：无 ACTIVE，仅 SUPERSEDED 且 RETURNED_QC，不泄露未复签草稿
        EmrRecordEntity supersededRecord = insertRecord(
                "EMR-7C1-03B-" + tag, patientId, "INPATIENT", null,
                "DISCHARGE_SUMMARY", "出院小结SUPERSEDED", LocalDate.of(2026, 12, 19),
                "ARCHIVED", "RETURNED_QC", "{\"sections\":[]}", null, "SIGNED"
        );
        EmrRecordVersionEntity draftB = insertVersion(
                supersededRecord.getId(), 2, "{\"sections\":[{\"code\":\"summary\",\"title\":\"摘要\",\"content\":\"未复签修订草稿B-严禁外泄\",\"fields\":{}}]}",
                "未复签修订草稿B-严禁外泄", "DRAFT");
        EmrRecordVersionEntity oldB = insertVersion(
                supersededRecord.getId(), 3, "{\"sections\":[{\"code\":\"summary\",\"title\":\"摘要\",\"content\":\"旧SUPERSEDED内容\",\"fields\":{}}]}",
                "旧SUPERSEDED内容", "SIGNED");
        jdbcTemplate.update("UPDATE emr_record SET current_version_id = ? WHERE id = ?",
                draftB.getId(), supersededRecord.getId());
        insertArchive(supersededRecord.getId(), oldB.getId(), "AR-SUP-" + tag, "SUPERSEDED", 0);

        // C：已签名无归档门诊病历
        EmrRecordEntity signedRecord = insertRecord(
                "EMR-7C1-03C-" + tag, patientId, "OUTPATIENT", 60001L,
                "OUTPATIENT_NOTE", "门诊初诊记录", LocalDate.of(2026, 12, 18),
                "SIGNED", null,
                "{\"sections\":[{\"code\":\"summary\",\"title\":\"摘要\",\"content\":\"门诊签名内容\",\"fields\":{}}]}",
                "门诊签名内容", "SIGNED"
        );
        // D/E：草稿与作废必须被排除
        insertRecord("EMR-7C1-03D-" + tag, patientId, "OUTPATIENT", 60001L,
                "OUTPATIENT_NOTE", "草稿记录", LocalDate.of(2026, 12, 21),
                "DRAFT", null, "{\"sections\":[]}", "草稿记录内容", "DRAFT");
        insertRecord("EMR-7C1-03E-" + tag, patientId, "OUTPATIENT", 60001L,
                "OUTPATIENT_NOTE", "作废记录", LocalDate.of(2026, 12, 22),
                "VOID", null, "{\"sections\":[]}", "作废记录内容", "SIGNED");

        MvcResult res = mockMvc.perform(get("/internal/shen/v1/patients/" + patientId + "/emr-history")
                        .header("Authorization", internalReader)
                        .param("purpose", "EXAM_DIAGNOSIS")
                        .param("registrationId", "60001")
                        .param("limit", "5"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode items = objectMapper.readTree(res.getResponse().getContentAsString()).path("data");
        assertThat(items.isArray()).isTrue();
        assertThat(items).hasSize(3);
        assertThat(items.get(0).path("recordId").asText()).isEqualTo(String.valueOf(activeRecord.getId()));
        assertThat(items.get(0).path("summary").asText()).contains("最新ACTIVE归档版本内容");
        assertThat(items.get(0).path("summary").asText()).doesNotContain("未复签草稿A");
        assertThat(items.get(0).path("qcRevisionNotice").asBoolean()).isFalse();

        assertThat(items.get(1).path("recordId").asText()).isEqualTo(String.valueOf(supersededRecord.getId()));
        assertThat(items.get(1).path("qcRevisionNotice").asBoolean()).isTrue();
        assertThat(items.get(1).path("summary").asText()).doesNotContain("未复签修订草稿B");
        assertThat(items.get(1).path("summary").asText()).doesNotContain("旧SUPERSEDED内容");

        assertThat(items.get(2).path("recordId").asText()).isEqualTo(String.valueOf(signedRecord.getId()));
        assertThat(items.get(2).path("summary").asText()).contains("门诊签名内容");
        assertThat(items.get(2).path("qcRevisionNotice").asBoolean()).isFalse();
        for (JsonNode item : items) {
            assertThat(item.has("patientName")).isFalse();
            assertThat(item.has("idCard")).isFalse();
            assertThat(item.has("phone")).isFalse();
            assertThat(item.has("storageUri")).isFalse();
        }

        // limit 截断与边界 400
        MvcResult limited = mockMvc.perform(get("/internal/shen/v1/patients/" + patientId + "/emr-history")
                        .header("Authorization", internalReader)
                        .param("purpose", "EXAM_DIAGNOSIS")
                        .param("registrationId", "60001")
                        .param("limit", "2"))
                .andExpect(status().isOk())
                .andReturn();
        assertThat(objectMapper.readTree(limited.getResponse().getContentAsString()).path("data")).hasSize(2);
        for (String badLimit : List.of("0", "21", "abc")) {
            mockMvc.perform(get("/internal/shen/v1/patients/" + patientId + "/emr-history")
                            .header("Authorization", internalReader)
                            .param("purpose", "EXAM_DIAGNOSIS")
                            .param("registrationId", "60001")
                            .param("limit", badLimit))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code", org.hamcrest.Matchers.is(ErrorCode.INVALID_PARAMETER.getCode())));
        }
        // 缺失 registrationId、非数字 patientId -> 400
        mockMvc.perform(get("/internal/shen/v1/patients/" + patientId + "/emr-history")
                        .header("Authorization", internalReader)
                        .param("purpose", "EXAM_DIAGNOSIS"))
                .andExpect(status().isBadRequest());
        mockMvc.perform(get("/internal/shen/v1/patients/abc/emr-history")
                        .header("Authorization", internalReader)
                        .param("purpose", "EXAM_DIAGNOSIS")
                        .param("registrationId", "60001"))
                .andExpect(status().isBadRequest());
    }

    private EmrRecordEntity insertRecord(
            String recordNo,
            long patientId,
            String category,
            Long registrationId,
            String recordType,
            String title,
            LocalDate recordDate,
            String status,
            String reviewStage,
            String contentJson,
            String plainText,
            String versionStatus
    ) {
        EmrRecordEntity record = new EmrRecordEntity();
        record.setRecordNo(recordNo);
        record.setPatientId(patientId);
        record.setEmrCategory(category);
        record.setRegistrationId(registrationId);
        record.setRecordType(recordType);
        record.setTitle(title);
        record.setRecordDate(recordDate);
        record.setRecordSeq(1);
        record.setTemplateId(1L);
        record.setTemplateVersion("v1");
        record.setAuthorDoctorId(3001L);
        record.setDepartmentId(1001L);
        record.setStatus(status);
        record.setReviewStage(reviewStage);
        record.setCreationSource("MANUAL");
        record.setVersion(0);
        if ("SIGNED".equals(status) || "ARCHIVED".equals(status)) {
            record.setSignedAt(LocalDateTime.now());
            record.setSignedBy(3001L);
        }
        if ("ARCHIVED".equals(status)) {
            record.setArchivedAt(LocalDateTime.now());
        }
        emrRecordMapper.insert(record);
        recordIds.add(record.getId());
        EmrRecordVersionEntity version = insertVersion(
                record.getId(), 1, contentJson, plainText, versionStatus);
        jdbcTemplate.update("UPDATE emr_record SET current_version_id = ? WHERE id = ?",
                version.getId(), record.getId());
        record.setCurrentVersionId(version.getId());
        return record;
    }

    private EmrRecordVersionEntity insertVersion(
            Long recordId,
            int versionNo,
            String contentJson,
            String plainText,
            String versionStatus
    ) {
        EmrRecordVersionEntity version = new EmrRecordVersionEntity();
        version.setRecordId(recordId);
        version.setVersionNo(versionNo);
        version.setContentJson(contentJson);
        version.setPlainText(plainText);
        version.setContentHash("hash-" + recordId + "-" + versionNo);
        version.setSource("MANUAL");
        version.setVersionStatus(versionStatus);
        version.setCreatedBy(2001L);
        emrRecordVersionMapper.insert(version);
        return version;
    }

    private void insertArchive(Long recordId, Long versionId, String archiveNo, String status, int qcNotice) {
        EmrArchiveEntity archive = new EmrArchiveEntity();
        archive.setArchiveNo(archiveNo);
        archive.setRecordId(recordId);
        archive.setVersionId(versionId);
        archive.setArchiveType("PDF");
        archive.setContentHash("arch-hash-" + archiveNo);
        archive.setStorageUri("s3://private-bucket/should-never-leak/" + archiveNo + ".pdf");
        archive.setFileId(9001L);
        archive.setArchiveScope("SINGLE_RECORD");
        archive.setStatus(status);
        archive.setArchivedBy(3001L);
        archive.setArchivedAt(LocalDateTime.now());
        archive.setQcRevisionNotice(qcNotice);
        archive.setVersion(0);
        emrArchiveMapper.insert(archive);
    }
}
