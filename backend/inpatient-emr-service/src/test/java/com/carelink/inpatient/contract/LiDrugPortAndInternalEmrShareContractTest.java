package com.carelink.inpatient.contract;

import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.domain.exception.ErrorCode;
import com.carelink.inpatient.infrastructure.integration.joint.LiInternalFeignClient;
import com.carelink.inpatient.infrastructure.integration.port.LiDrugPort;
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
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.lang.reflect.Method;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.notNullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * AGY Wave 7C-1（李组药品防腐层 LI-DRUG-01~04 + 对李组脱敏病历摘要 SH-EMR-02/03）
 * 红灯契约测试（严禁编码实现方删改断言）。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class LiDrugPortAndInternalEmrShareContractTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private JwtTokenService jwtTokenService;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private LiDrugPort liDrugPort;
    @Autowired private EmrRecordMapper emrRecordMapper;
    @Autowired private EmrRecordVersionMapper emrRecordVersionMapper;
    @Autowired private EmrArchiveMapper emrArchiveMapper;

    private final List<Long> recordIdsToClean = new ArrayList<>();
    private final List<Long> consultationRegIdsToClean = new ArrayList<>();

    @AfterEach
    void cleanup() {
        for (Long recordId : recordIdsToClean) {
            jdbcTemplate.update("DELETE FROM emr_archive WHERE record_id = ?", recordId);
            jdbcTemplate.update("DELETE FROM emr_record_version WHERE record_id = ?", recordId);
            jdbcTemplate.update("DELETE FROM emr_record WHERE id = ?", recordId);
        }
        for (Long regId : consultationRegIdsToClean) {
            jdbcTemplate.update("DELETE FROM consultation_record WHERE registration_id = ?", regId);
        }
        recordIdsToClean.clear();
        consultationRegIdsToClean.clear();
    }

    private String tokenFor(String userId, RoleCode role, Set<String> scopes) {
        Set<String> wards = role == RoleCode.PATIENT || role == RoleCode.ADMIN || role == RoleCode.QC_OFFICER
                ? Set.of()
                : Set.of("W01");
        String deptId = role == RoleCode.PATIENT ? null : "1001";
        return "Bearer " + jwtTokenService.issueToken(
                new AuthenticatedActor(userId, role.name().toLowerCase(), Set.of(role), wards, deptId, "JWT", scopes),
                Duration.ofMinutes(30)
        );
    }

    @Test
    @DisplayName("LI-DRUG-01~04：药品目录/权威定价、库存预检绝不扣库存、相互作用阻断与知识不足 unchecked=true、Feign 声明对齐")
    void liDrugPortAndFeignClientContract() {
        // LI-DRUG-01：查询药品列表与关键词过滤
        List<LiDrugPort.LiDrugItem> allDrugs = liDrugPort.listDrugs(null);
        assertThat(allDrugs).isNotEmpty();
        assertThat(allDrugs).anySatisfy(item -> {
            assertThat(item.drugId()).isEqualTo("5");
            assertThat(item.drugName()).contains("阿莫西林");
            assertThat(item.drugPrice()).isEqualByComparingTo("18.00");
            assertThat(item.enabled()).isTrue();
        });
        List<LiDrugPort.LiDrugItem> filtered = liDrugPort.listDrugs("阿莫西林");
        assertThat(filtered).isNotEmpty();
        assertThat(filtered).allSatisfy(item -> assertThat(item.drugName()).contains("阿莫西林"));

        // LI-DRUG-02：单个药品权威定价 + 未知 404 + 模拟故障 424
        LiDrugPort.LiDrugItem amoxicillin = liDrugPort.getDrug("5");
        assertThat(amoxicillin.drugId()).isEqualTo("5");
        assertThat(amoxicillin.drugPrice()).isEqualByComparingTo("18.00");
        BigDecimal stockBefore = amoxicillin.stockQuantity();
        assertThat(stockBefore).isGreaterThan(BigDecimal.ZERO);

        assertThatThrownBy(() -> liDrugPort.getDrug("40404"))
                .isInstanceOf(DomainExceptions.ResourceNotFoundException.class);
        assertThatThrownBy(() -> liDrugPort.getDrug("999"))
                .isInstanceOf(DomainExceptions.ExternalServiceException.class);

        // LI-DRUG-03：批量库存预检——充足时绝不扣减/锁定库存
        LiDrugPort.StockCheckResult okCheck = liDrugPort.checkStock(List.of(
                new LiDrugPort.StockCheckItem("5", new BigDecimal("2"))
        ));
        assertThat(okCheck.enough()).isTrue();
        assertThat(okCheck.shortageItems()).isEmpty();
        assertThat(liDrugPort.getDrug("5").stockQuantity()).isEqualByComparingTo(stockBefore);

        // LI-DRUG-03：库存不足返回 shortageItems 明确明细
        LiDrugPort.StockCheckResult shortage = liDrugPort.checkStock(List.of(
                new LiDrugPort.StockCheckItem("9", new BigDecimal("5"))
        ));
        assertThat(shortage.enough()).isFalse();
        assertThat(shortage.shortageItems()).hasSize(1);
        assertThat(shortage.shortageItems().get(0).drugId()).isEqualTo("9");
        assertThat(shortage.shortageItems().get(0).drugNumber()).isEqualByComparingTo("5");
        assertThat(shortage.shortageItems().get(0).stockQuantity()).isLessThan(new BigDecimal("5"));

        // LI-DRUG-04：高危相互作用阻断（华法林 7 + 阿司匹林 8）
        LiDrugPort.InteractionCheckResult blocked = liDrugPort.checkInteractions(List.of(
                new LiDrugPort.InteractionCheckItem("7", "华法林钠片"),
                new LiDrugPort.InteractionCheckItem("8", "阿司匹林肠溶片")
        ));
        assertThat(blocked.unchecked()).isFalse();
        assertThat(blocked.blocked()).isTrue();
        assertThat(blocked.warnings()).isNotEmpty();

        // LI-DRUG-04：知识不足必须显式返回 unchecked=true，不得伪装为无相互作用
        LiDrugPort.InteractionCheckResult unknown = liDrugPort.checkInteractions(List.of(
                new LiDrugPort.InteractionCheckItem("5", "阿莫西林胶囊"),
                new LiDrugPort.InteractionCheckItem("88888", "院外未收录新药")
        ));
        assertThat(unknown.unchecked()).isTrue();

        // LI-DRUG-04：已知无冲突组合
        LiDrugPort.InteractionCheckResult safe = liDrugPort.checkInteractions(List.of(
                new LiDrugPort.InteractionCheckItem("5", "阿莫西林胶囊"),
                new LiDrugPort.InteractionCheckItem("6", "布洛芬缓释胶囊")
        ));
        assertThat(safe.unchecked()).isFalse();
        assertThat(safe.blocked()).isFalse();

        // LiInternalFeignClient 必须声明 4 个李组药品方法
        Set<String> feignMethods = Arrays.stream(LiInternalFeignClient.class.getDeclaredMethods())
                .map(Method::getName)
                .collect(java.util.stream.Collectors.toSet());
        assertThat(feignMethods).contains("listDrugs", "getDrug", "checkStock", "checkInteractions");
    }

    @Test
    @DisplayName("SH-EMR-02：对李组输出门诊脱敏病历摘要（含 purpose/scope/PATIENT 门禁与无隐私泄露）")
    void shEmr02OutpatientSummaryAndPrivacyBoundary() throws Exception {
        String doc3001 = tokenFor("2001", RoleCode.ATTENDING, Set.of());
        String internalReader = tokenFor("2001", RoleCode.ATTENDING, Set.of("shen.emr:read"));
        String noScopeActor = tokenFor("2001", RoleCode.ATTENDING, Set.of());
        String patientWithScope = tokenFor("10001", RoleCode.PATIENT, Set.of("shen.emr:read"));
        String tag = UUID.randomUUID().toString().substring(0, 6);

        // 先通过正规 M-02 接口为 60001（patientId=10001, doctorId=3001）写入门诊问诊
        consultationRegIdsToClean.add(60001L);
        jdbcTemplate.update("DELETE FROM consultation_record WHERE registration_id = 60001");
        mockMvc.perform(put("/api/inpatient/v1/outpatient-visits/60001/consultation")
                        .header("Authorization", doc3001)
                        .header("Idempotency-Key", "idem-w7c1-m02-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "chiefComplaint": "发热伴咽痛 2 天",
                                  "presentIllness": "2天前受凉后发热最高38.5℃，伴咽干咽痛，无胸闷气促",
                                  "physicalExam": "T 38.2℃，咽部充血，双肺呼吸音清",
                                  "initialDiagnosis": "急性上呼吸道感染"
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code", is(200)));

        // 正向：带 shen.emr:read 与合法 purpose=PHARMACY_REVIEW 读取脱敏摘要
        MvcResult okRes = mockMvc.perform(get("/internal/shen/v1/outpatient-visits/60001/emr-summary")
                        .header("Authorization", internalReader)
                        .param("purpose", "PHARMACY_REVIEW"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code", is(200)))
                .andExpect(jsonPath("$.data.registrationId", is("60001")))
                .andExpect(jsonPath("$.data.patientId", is("10001")))
                .andExpect(jsonPath("$.data.doctorId", is("3001")))
                .andExpect(jsonPath("$.data.chiefComplaint", is("发热伴咽痛 2 天")))
                .andExpect(jsonPath("$.data.presentIllness", notNullValue()))
                .andExpect(jsonPath("$.data.physicalExam", notNullValue()))
                .andExpect(jsonPath("$.data.initialDiagnosis", is("急性上呼吸道感染")))
                .andExpect(jsonPath("$.data.recordStatus", notNullValue()))
                .andReturn();

        // 脱敏边界：绝不返回姓名/证件号/手机号/住址等隐私字段
        JsonNode dataNode = objectMapper.readTree(okRes.getResponse().getContentAsString()).path("data");
        assertThat(dataNode.has("patientName")).isFalse();
        assertThat(dataNode.has("idCard")).isFalse();
        assertThat(dataNode.has("idNumber")).isFalse();
        assertThat(dataNode.has("phone")).isFalse();
        assertThat(dataNode.has("mobile")).isFalse();
        assertThat(dataNode.has("address")).isFalse();

        // 缺 scope -> 403/50003
        mockMvc.perform(get("/internal/shen/v1/outpatient-visits/60001/emr-summary")
                        .header("Authorization", noScopeActor)
                        .param("purpose", "EXAM_DIAGNOSIS"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));

        // 纯 PATIENT 即使带 scope 也必须拒绝 403/50003
        mockMvc.perform(get("/internal/shen/v1/outpatient-visits/60001/emr-summary")
                        .header("Authorization", patientWithScope)
                        .param("purpose", "EXAM_DIAGNOSIS"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));

        // 缺失或非法 purpose -> 400/50001
        mockMvc.perform(get("/internal/shen/v1/outpatient-visits/60001/emr-summary")
                        .header("Authorization", internalReader))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code", is(ErrorCode.INVALID_PARAMETER.getCode())));
        mockMvc.perform(get("/internal/shen/v1/outpatient-visits/60001/emr-summary")
                        .header("Authorization", internalReader)
                        .param("purpose", "UNKNOWN_PURPOSE"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code", is(ErrorCode.INVALID_PARAMETER.getCode())));

        // 不存在的挂号记录 -> 404/50004
        mockMvc.perform(get("/internal/shen/v1/outpatient-visits/999999/emr-summary")
                        .header("Authorization", internalReader)
                        .param("purpose", "EXAM_DIAGNOSIS"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code", is(ErrorCode.NOT_FOUND.getCode())));
    }

    @Test
    @DisplayName("SH-EMR-03：对李组输出脱敏历史病历摘要（排除 DRAFT/VOID、透出 qcRevisionNotice、严禁隐私与 storageUri）")
    void shEmr03PatientEmrHistoryAndQcRevisionNotice() throws Exception {
        long patientId = 880701L;
        String internalReader = tokenFor("2001", RoleCode.ATTENDING, Set.of("inpatient.emr:read"));
        String noScopeActor = tokenFor("2001", RoleCode.ATTENDING, Set.of());
        String patientWithScope = tokenFor(String.valueOf(patientId), RoleCode.PATIENT, Set.of("shen.emr:read"));
        String tag = UUID.randomUUID().toString().substring(0, 6);

        // 1) 已签名门诊病历（可见）
        EmrRecordEntity signedOutpatient = insertEmrRecord(
                "EMR-7C1-S-" + tag, patientId, "OUTPATIENT", 60001L, "OUTPATIENT_NOTE",
                "门诊初诊记录", LocalDate.of(2026, 12, 18), "SIGNED", "主诉咳嗽3天；初步诊断：急性支气管炎"
        );
        // 2) 已归档病历 + 历史 SUPERSEDED 归档 + 最新 ACTIVE 归档带 qc_revision_notice=1（可见且 qcRevisionNotice=true）
        EmrRecordEntity archivedRecord = insertEmrRecord(
                "EMR-7C1-A-" + tag, patientId, "INPATIENT", null, "DISCHARGE_SUMMARY",
                "出院小结（质控修订版）", LocalDate.of(2026, 12, 20), "ARCHIVED", "出院诊断：社区获得性肺炎（已好转）"
        );
        insertArchive(archivedRecord.getId(), archivedRecord.getCurrentVersionId(), "AR-OLD-" + tag, "SUPERSEDED", 0);
        insertArchive(archivedRecord.getId(), archivedRecord.getCurrentVersionId(), "AR-NEW-" + tag, "ACTIVE", 1);

        // 3) 草稿病历（不可对外可见）
        EmrRecordEntity draftRecord = insertEmrRecord(
                "EMR-7C1-D-" + tag, patientId, "OUTPATIENT", 60002L, "OUTPATIENT_NOTE",
                "未签名草稿病历", LocalDate.of(2026, 12, 21), "DRAFT", "草稿内容不得外露"
        );
        // 4) 作废病历（不可对外可见）
        EmrRecordEntity voidRecord = insertEmrRecord(
                "EMR-7C1-V-" + tag, patientId, "OUTPATIENT", 60003L, "OUTPATIENT_NOTE",
                "已作废病历", LocalDate.of(2026, 12, 19), "VOID", "作废内容不得外露"
        );

        MvcResult res = mockMvc.perform(get("/internal/shen/v1/patients/" + patientId + "/emr-history")
                        .header("Authorization", internalReader)
                        .param("purpose", "EXAM_DIAGNOSIS")
                        .param("registrationId", "60001")
                        .param("limit", "5"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code", is(200)))
                .andReturn();

        JsonNode items = objectMapper.readTree(res.getResponse().getContentAsString()).path("data");
        assertThat(items.isArray()).isTrue();
        assertThat(items).hasSize(2);

        // 按日期倒序：2026-12-20 归档记录在前，2026-12-18 门诊签名记录在后
        JsonNode first = items.get(0);
        assertThat(first.path("recordId").asText()).isEqualTo(String.valueOf(archivedRecord.getId()));
        assertThat(first.path("emrCategory").asText()).isEqualTo("INPATIENT");
        assertThat(first.path("status").asText()).isEqualTo("ARCHIVED");
        assertThat(first.path("qcRevisionNotice").asBoolean()).isTrue();
        assertThat(first.path("summary").asText()).contains("社区获得性肺炎");

        JsonNode second = items.get(1);
        assertThat(second.path("recordId").asText()).isEqualTo(String.valueOf(signedOutpatient.getId()));
        assertThat(second.path("emrCategory").asText()).isEqualTo("OUTPATIENT");
        assertThat(second.path("status").asText()).isEqualTo("SIGNED");
        assertThat(second.path("qcRevisionNotice").asBoolean()).isFalse();

        // 确保 DRAFT/VOID 被彻底过滤，且无任何隐私字段或 storageUri 泄漏
        List<String> returnedIds = List.of(first.path("recordId").asText(), second.path("recordId").asText());
        assertThat(returnedIds).doesNotContain(
                String.valueOf(draftRecord.getId()),
                String.valueOf(voidRecord.getId())
        );
        for (JsonNode node : items) {
            assertThat(node.has("patientName")).isFalse();
            assertThat(node.has("idCard")).isFalse();
            assertThat(node.has("phone")).isFalse();
            assertThat(node.has("storageUri")).isFalse();
        }

        // 缺少 registrationId、非法 purpose、limit 超出上限 20 -> 400/50001
        mockMvc.perform(get("/internal/shen/v1/patients/" + patientId + "/emr-history")
                        .header("Authorization", internalReader)
                        .param("purpose", "EXAM_DIAGNOSIS"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code", is(ErrorCode.INVALID_PARAMETER.getCode())));
        mockMvc.perform(get("/internal/shen/v1/patients/" + patientId + "/emr-history")
                        .header("Authorization", internalReader)
                        .param("purpose", "EXAM_DIAGNOSIS")
                        .param("registrationId", "60001")
                        .param("limit", "25"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code", is(ErrorCode.INVALID_PARAMETER.getCode())));

        // 缺 scope 或纯 PATIENT -> 403/50003
        mockMvc.perform(get("/internal/shen/v1/patients/" + patientId + "/emr-history")
                        .header("Authorization", noScopeActor)
                        .param("purpose", "PHARMACY_REVIEW")
                        .param("registrationId", "60001"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));
        mockMvc.perform(get("/internal/shen/v1/patients/" + patientId + "/emr-history")
                        .header("Authorization", patientWithScope)
                        .param("purpose", "PHARMACY_REVIEW")
                        .param("registrationId", "60001"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));
    }

    private EmrRecordEntity insertEmrRecord(
            String recordNo,
            long patientId,
            String category,
            Long registrationId,
            String recordType,
            String title,
            LocalDate recordDate,
            String status,
            String plainText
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
        recordIdsToClean.add(record.getId());

        EmrRecordVersionEntity version = new EmrRecordVersionEntity();
        version.setRecordId(record.getId());
        version.setVersionNo(1);
        version.setContentJson("{\"sections\":[{\"code\":\"summary\",\"title\":\"摘要\",\"content\":\"" + plainText + "\"}]}");
        version.setPlainText(plainText);
        version.setContentHash("hash-" + record.getId());
        version.setSource("MANUAL");
        version.setVersionStatus("SIGNED".equals(status) || "ARCHIVED".equals(status) ? "SIGNED" : "DRAFT");
        version.setCreatedBy(2001L);
        emrRecordVersionMapper.insert(version);

        record.setCurrentVersionId(version.getId());
        emrRecordMapper.updateById(record);
        return record;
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
