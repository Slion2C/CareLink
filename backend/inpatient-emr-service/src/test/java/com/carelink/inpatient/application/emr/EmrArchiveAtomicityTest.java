package com.carelink.inpatient.application.emr;

import com.carelink.inpatient.application.emr.EmrArchiveModels.ArchiveEmrRequest;
import com.carelink.inpatient.application.emr.EmrArchiveModels.ArchiveResult;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.idempotency.IdempotencyGuard;
import com.carelink.inpatient.application.port.FilePort;
import com.carelink.inpatient.application.port.OutpatientPort;
import com.carelink.inpatient.application.port.StaffPort;
import com.carelink.inpatient.infrastructure.persistence.mapper.AiToolCallMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrArchiveMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrEvidenceMapper;
import com.carelink.inpatient.application.port.EmrRecordRepository;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrRecordVersionMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrSignatureMapper;
import com.carelink.inpatient.application.port.InpatientEncounterRepository;
import com.carelink.inpatient.application.port.WardRepository;
import com.carelink.inpatient.infrastructure.security.ActorAuthenticationToken;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.JwtTokenService;
import com.carelink.inpatient.infrastructure.security.RoleCode;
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
import org.springframework.transaction.PlatformTransactionManager;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.time.Clock;
import java.time.Duration;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 归档激活写到一半失败时回滚，待上传行和确认令牌保持可重试。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class EmrArchiveAtomicityTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private JwtTokenService jwtTokenService;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private EmrArchiveService archives;
    @Autowired private EmrRecordRepository emrRecordRepository;
    @Autowired private EmrRecordVersionMapper versionMapper;
    @Autowired private EmrSignatureMapper signatureMapper;
    @Autowired private EmrArchiveMapper archiveMapper;
    @Autowired private EmrEvidenceMapper evidenceMapper;
    @Autowired private AiToolCallMapper toolCallMapper;
    @Autowired private InpatientEncounterRepository encounterRepository;
    @Autowired private WardRepository wardRepository;
    @Autowired private FilePort filePort;
    @Autowired private StaffPort staffPort;
    @Autowired private OutpatientPort outpatientPort;
    @Autowired private IdempotencyGuard idempotencyGuard;
    @Autowired private EmrExportStore exportStore;
    @Autowired private SqlSession sqlSession;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private Clock clock;

    @AfterEach
    void cleanup() {
        SecurityContextHolder.clearContext();
        jdbcTemplate.queryForList(
                "SELECT id FROM inpatient_application WHERE admission_reason LIKE 'GROK-ARC-%'",
                Long.class
        ).forEach(this::deleteApplication);
        jdbcTemplate.update("DELETE FROM emr_template WHERE code LIKE 'GROK_ARC_%'");
    }

    @Test
    @DisplayName("未确认归档记 BLOCKED；激活写失败保留 PENDING_UPLOAD，重试复用原归档号")
    void blockedTokenAndActivateRollbackKeepPendingArchive() throws Exception {
        String resident = token("2001", RoleCode.RESIDENT);
        String attending = token("2003", RoleCode.ATTENDING);
        String headNurse = token("2010", RoleCode.HEAD_NURSE);
        String admin = token("9001", RoleCode.ADMIN);
        long nonce = System.nanoTime();
        Signed signed = signRecord(admin, resident, attending, headNurse, nonce);

        runAs("2003", RoleCode.ATTENDING, () -> {
            var proposal = archives.propose(signed.encounterId, signed.recordId, signed.versionId, "JSON");
            assertThatThrownBy(() -> archives.archive(
                    signed.recordId,
                    "grok-arc-block-" + nonce,
                    new ArchiveEmrRequest(signed.versionId, "NON_EXISTENT_TOKEN", "JSON")
            )).isInstanceOf(DomainExceptions.ConfirmationRequiredException.class);

            Integer blocked = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM ai_tool_call WHERE encounter_id = ? AND tool_name = 'archive_emr_record' AND status = 'BLOCKED'",
                    Integer.class, Long.parseLong(signed.encounterId));
            assertThat(blocked).isGreaterThanOrEqualTo(1);
            assertThat(count(
                    "SELECT COUNT(*) FROM emr_archive WHERE record_id = ?",
                    Long.parseLong(signed.recordId)
            )).isZero();

            EmrArchiveService failing = service(throwingUpdate(emrRecordRepository));
            assertThatThrownBy(() -> failing.archive(
                    signed.recordId,
                    "grok-arc-rollback-" + nonce,
                    new ArchiveEmrRequest(signed.versionId, proposal.confirmationId(), "JSON")
            )).isInstanceOf(IllegalStateException.class).hasMessage("模拟归档激活写入失败");

            Long pendingId = jdbcTemplate.queryForObject(
                    "SELECT id FROM emr_archive WHERE record_id = ? AND status = 'PENDING_UPLOAD'",
                    Long.class, Long.parseLong(signed.recordId));
            assertThat(pendingId).isNotNull();
            assertThat(text("SELECT status FROM emr_record WHERE id = ?", Long.parseLong(signed.recordId))).isEqualTo("SIGNED");
            assertThat(text(
                    "SELECT status FROM ai_tool_call WHERE confirmation_id = ?",
                    com.carelink.inpatient.application.common.ConfirmTokenHasher.hash(proposal.confirmationId())
            )).isEqualTo("PENDING_CONFIRM");

            ArchiveResult archived = archives.archive(
                    signed.recordId,
                    "grok-arc-ok-" + nonce,
                    new ArchiveEmrRequest(signed.versionId, proposal.confirmationId(), "JSON")
            );
            assertThat(archived.archiveId()).isEqualTo(Long.toString(pendingId));
            assertThat(archived.fileId()).matches("\\d+");
            assertThat(archived.status()).isEqualTo("ARCHIVED");
            assertThat(text("SELECT status FROM emr_archive WHERE id = ?", pendingId)).isEqualTo("ACTIVE");
            assertThat(text("SELECT status FROM emr_record WHERE id = ?", Long.parseLong(signed.recordId))).isEqualTo("ARCHIVED");
        });
    }

    private EmrArchiveService service(EmrRecordRepository records) {
        return new EmrArchiveService(
                records,
                versionMapper,
                signatureMapper,
                archiveMapper,
                evidenceMapper,
                toolCallMapper,
                encounterRepository,
                wardRepository,
                filePort,
                staffPort,
                outpatientPort,
                idempotencyGuard,
                exportStore,
                objectMapper,
                sqlSession,
                transactionManager,
                clock
        );
    }

    private static EmrRecordRepository throwingUpdate(EmrRecordRepository delegate) {
        return (EmrRecordRepository) Proxy.newProxyInstance(
                EmrRecordRepository.class.getClassLoader(),
                new Class<?>[]{EmrRecordRepository.class},
                (proxy, method, args) -> {
                    if ("updateById".equals(method.getName())) {
                        throw new IllegalStateException("模拟归档激活写入失败");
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

    private Signed signRecord(String admin, String resident, String attending, String headNurse, long nonce) throws Exception {
        MvcResult tplRes = mockMvc.perform(post("/api/inpatient/v1/config/emr-templates")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "grok-arc-tpl-" + nonce)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "code": "GROK_ARC_%d",
                                  "recordType": "ADMISSION",
                                  "name": "归档原子性模板",
                                  "templateVersion": "1.0",
                                  "sectionSchema": {"sections": [{"code": "chiefComplaint", "title": "主诉", "required": true}]},
                                  "defaultContent": {"sections": [{"code": "chiefComplaint", "title": "主诉", "content": "", "fields": {}}]},
                                  "status": "ACTIVE"
                                }
                                """.formatted(nonce % 100000)))
                .andExpect(status().isCreated())
                .andReturn();
        String templateId = text(tplRes, "templateId");

        MvcResult appRes = mockMvc.perform(post("/api/inpatient/v1/admission-applications")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "grok-arc-app-" + nonce)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "patientId": "10001",
                                  "sourceType": "INTERNAL",
                                  "targetDepartmentId": "1001",
                                  "applicantDepartmentId": "1001",
                                  "admissionReason": "GROK-ARC-%d"
                                }
                                """.formatted(nonce)))
                .andExpect(status().isCreated())
                .andReturn();
        String applicationId = text(appRes, "applicationId");

        mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + applicationId + "/submit")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "grok-arc-sub-" + nonce)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\": 0}"))
                .andExpect(status().isOk());

        MvcResult accRes = mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + applicationId + "/accept")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "grok-arc-acc-" + nonce)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isOk())
                .andReturn();
        String encounterId = text(accRes, "encounterId");

        MvcResult recRes = mockMvc.perform(post("/api/inpatient/v1/encounters/" + encounterId + "/emr-records")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "grok-arc-rec-" + nonce)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "templateId": "%s",
                                  "recordType": "ADMISSION",
                                  "title": "归档原子性入院记录",
                                  "recordDate": "2026-12-20"
                                }
                                """.formatted(templateId)))
                .andExpect(status().isCreated())
                .andReturn();
        String recordId = text(recRes, "recordId");

        MvcResult saveRes = mockMvc.perform(put("/api/inpatient/v1/emr-records/" + recordId + "/draft")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "grok-arc-draft-" + nonce)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "baseVersionNo": 1,
                                  "changeReason": "填写主诉",
                                  "sections": [{"code": "chiefComplaint", "title": "主诉", "content": "胸闷1天", "fields": {}}]
                                }
                                """))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode saved = objectMapper.readTree(saveRes.getResponse().getContentAsString()).path("data");
        String versionId = saved.path("currentVersionId").asText();
        long version = saved.path("version").asLong();

        mockMvc.perform(post("/api/inpatient/v1/emr-records/" + recordId + "/submit-review")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "grok-arc-rev-" + nonce)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\": " + version + "}"))
                .andExpect(status().isOk());

        mockMvc.perform(post("/api/inpatient/v1/emr-records/" + recordId + "/sign")
                        .header("Authorization", attending)
                        .header("Idempotency-Key", "grok-arc-sign-" + nonce)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "versionId": "%s",
                                  "attestation": "确认签名",
                                  "reviewed": true
                                }
                                """.formatted(versionId)))
                .andExpect(status().isOk());
        return new Signed(encounterId, recordId, versionId);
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

    private int count(String sql, Object... args) {
        Integer value = jdbcTemplate.queryForObject(sql, Integer.class, args);
        return value == null ? 0 : value;
    }

    private String text(String sql, Object... args) {
        return jdbcTemplate.queryForObject(sql, String.class, args);
    }

    private void deleteApplication(long applicationId) {
        jdbcTemplate.queryForList(
                "SELECT id FROM inpatient_encounter WHERE application_id = ?", Long.class, applicationId
        ).forEach(encounterId -> {
            jdbcTemplate.update("DELETE FROM ai_tool_call WHERE encounter_id = ?", encounterId);
            jdbcTemplate.update(
                    "DELETE FROM emr_archive WHERE record_id IN (SELECT id FROM emr_record WHERE encounter_id = ?)",
                    encounterId);
            jdbcTemplate.update(
                    "DELETE FROM emr_signature WHERE record_id IN (SELECT id FROM emr_record WHERE encounter_id = ?)",
                    encounterId);
            jdbcTemplate.update(
                    "DELETE FROM emr_evidence WHERE version_id IN (SELECT id FROM emr_record_version WHERE record_id IN (SELECT id FROM emr_record WHERE encounter_id = ?))",
                    encounterId);
            jdbcTemplate.update(
                    "DELETE FROM emr_record_version WHERE record_id IN (SELECT id FROM emr_record WHERE encounter_id = ?)",
                    encounterId);
            jdbcTemplate.update("DELETE FROM emr_record WHERE encounter_id = ?", encounterId);
            jdbcTemplate.update("DELETE FROM inpatient_encounter WHERE id = ?", encounterId);
        });
        jdbcTemplate.update("DELETE FROM inpatient_application WHERE id = ?", applicationId);
    }

    private record Signed(String encounterId, String recordId, String versionId) {
    }
}
