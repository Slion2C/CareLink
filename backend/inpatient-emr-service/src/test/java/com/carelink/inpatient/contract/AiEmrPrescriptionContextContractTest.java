package com.carelink.inpatient.contract;

import com.carelink.inpatient.infrastructure.persistence.entity.ExamOrderEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.ExamRequestEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientOrderEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.OrderItemEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.PrescriptionEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.PrescriptionItemEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.ExamOrderMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.ExamRequestMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientOrderMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.OrderItemMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.PrescriptionItemMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.PrescriptionMapper;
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

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * AI 病历生成双轨处方与用药医嘱上下文契约测试：
 * 1. 门诊问病 AI 病历生成必须汇聚 prescription/prescription_item（排除作废处方），写入上下文快照 manifest、
 *    落库 ORDER 来源证据，并在问病备注为空时兜底填充 treatmentPlan 事实摘要；
 * 2. 住院直接 AI 病历生成必须汇聚有效 inpatient_order/order_item 用药医嘱（排除 CANCELLED/DRAFT），
 *    写入上下文快照 manifest 并落库 ORDER 来源证据。
 */
@SpringBootTest(properties = {
        "carelink.integration.mode=local-stub",
        "carelink.security.demo-auth-enabled=true",
        "carelink.seed.enabled=true",
        "carelink.local-ai.enabled=false"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class AiEmrPrescriptionContextContractTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private PrescriptionMapper prescriptionMapper;
    @Autowired private PrescriptionItemMapper prescriptionItemMapper;
    @Autowired private ExamOrderMapper examOrderMapper;
    @Autowired private ExamRequestMapper examRequestMapper;
    @Autowired private InpatientOrderMapper orderMapper;
    @Autowired private OrderItemMapper orderItemMapper;

    private String login(String role, String workstation) throws Exception {
        MvcResult res = mockMvc.perform(post("/api/inpatient/v1/demo-auth/token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"role\":\"" + role + "\",\"workstation\":\"" + workstation + "\"}"))
                .andExpect(status().isOk())
                .andReturn();
        return "Bearer " + objectMapper.readTree(res.getResponse().getContentAsString())
                .path("data").path("token").asText();
    }

    private JsonNode waitGenerationSucceeded(String token, String generationId) throws Exception {
        for (int i = 0; i < 60; i++) {
            MvcResult poll = mockMvc.perform(get("/api/inpatient/v1/ai/emr-generations/" + generationId)
                            .header("Authorization", token))
                    .andExpect(status().isOk())
                    .andReturn();
            JsonNode data = objectMapper.readTree(poll.getResponse().getContentAsString()).path("data");
            String status = data.path("status").asText();
            if ("SUCCEEDED".equals(status)) {
                return data;
            }
            if ("FAILED".equals(status) || "CANCELLED".equals(status)) {
                throw new AssertionError("AI 生成任务异常结束: " + data.toPrettyString());
            }
            Thread.sleep(100);
        }
        throw new AssertionError("AI 生成任务超时未完成: " + generationId);
    }

    @Test
    @DisplayName("门诊 AI 病历生成自动汇聚有效门诊处方明细、排除作废处方并落库 ORDER 证据")
    void outpatientAiEmrGenerationCollectsActivePrescriptionsAndPersistsOrderEvidence() throws Exception {
        String token = login("ATTENDING", "OUTPATIENT");
        long regId = 60001L;
        long patientId = 10001L;
        String suffix = UUID.randomUUID().toString().substring(0, 8);

        PrescriptionEntity validRx = new PrescriptionEntity();
        validRx.setPrescriptionNo("RX-AI-VALID-" + suffix);
        validRx.setRegistrationId(regId);
        validRx.setPatientId(patientId);
        validRx.setDoctorId(3002L);
        validRx.setDepartmentId(1001L);
        validRx.setDiagnosis("上呼吸道感染");
        validRx.setPharmacyStatus("PENDING_DISPENSE");
        validRx.setPayStatus("PAID");
        validRx.setCreatedAt(LocalDateTime.now());
        validRx.setUpdatedAt(LocalDateTime.now());
        validRx.setVersion(0);
        prescriptionMapper.insert(validRx);

        PrescriptionItemEntity validItem = new PrescriptionItemEntity();
        validItem.setPrescriptionId(validRx.getId());
        validItem.setDrugId(5001L);
        validItem.setDrugName("阿莫西林胶囊0.5g");
        validItem.setDrugUsage("口服 每日三次");
        validItem.setDrugNumber(new BigDecimal("2"));
        validItem.setDrugPrice(new BigDecimal("18.50"));
        validItem.setAmount(new BigDecimal("37.00"));
        prescriptionItemMapper.insert(validItem);

        PrescriptionEntity cancelledRx = new PrescriptionEntity();
        cancelledRx.setPrescriptionNo("RX-AI-CANCEL-" + suffix);
        cancelledRx.setRegistrationId(regId);
        cancelledRx.setPatientId(patientId);
        cancelledRx.setDoctorId(3002L);
        cancelledRx.setDepartmentId(1001L);
        cancelledRx.setDiagnosis("已作废诊断");
        cancelledRx.setPharmacyStatus("CANCELLED");
        cancelledRx.setPayStatus("REFUNDED");
        cancelledRx.setCreatedAt(LocalDateTime.now().minusMinutes(5));
        cancelledRx.setUpdatedAt(LocalDateTime.now());
        cancelledRx.setVersion(0);
        prescriptionMapper.insert(cancelledRx);

        PrescriptionItemEntity cancelledItem = new PrescriptionItemEntity();
        cancelledItem.setPrescriptionId(cancelledRx.getId());
        cancelledItem.setDrugId(5002L);
        cancelledItem.setDrugName("不应出现的作废药品");
        cancelledItem.setDrugUsage("口服");
        cancelledItem.setDrugNumber(new BigDecimal("1"));
        cancelledItem.setDrugPrice(new BigDecimal("10.00"));
        cancelledItem.setAmount(new BigDecimal("10.00"));
        prescriptionItemMapper.insert(cancelledItem);

        ExamOrderEntity validExam = new ExamOrderEntity();
        validExam.setExamOrderNo("EX-AI-VALID-" + suffix);
        validExam.setRegistrationId(regId);
        validExam.setPatientId(patientId);
        validExam.setDoctorId(3002L);
        validExam.setDepartmentId(1001L);
        validExam.setClinicalDiagnosis("急性上呼吸道感染");
        validExam.setPayStatus("PAID");
        validExam.setTotalAmount(new BigDecimal("35.00"));
        validExam.setItemCount(1);
        validExam.setAllDone(1);
        validExam.setAdviceStatus("READY");
        validExam.setCancelState("NONE");
        validExam.setCreatedAt(LocalDateTime.now());
        validExam.setUpdatedAt(LocalDateTime.now());
        validExam.setVersion(0);
        examOrderMapper.insert(validExam);

        ExamRequestEntity validExamReq = new ExamRequestEntity();
        validExamReq.setExamOrderId(validExam.getId());
        validExamReq.setMedicalTechnologyId(7001L);
        validExamReq.setExamType("LAB");
        validExamReq.setRequestInfo("发热咽痛排查感染");
        validExamReq.setItemName("血常规五分类");
        validExamReq.setItemPrice(new BigDecimal("35.00"));
        validExamReq.setQuantity(new BigDecimal("1"));
        validExamReq.setExamState("FINISHED");
        validExamReq.setExamResult("白细胞11.2×10^9/L，中性粒细胞比例78%");
        validExamReq.setCreatedAt(LocalDateTime.now());
        validExamReq.setUpdatedAt(LocalDateTime.now());
        validExamReq.setVersion(0);
        examRequestMapper.insert(validExamReq);

        ExamRequestEntity cancelledExamReq = new ExamRequestEntity();
        cancelledExamReq.setExamOrderId(validExam.getId());
        cancelledExamReq.setMedicalTechnologyId(7002L);
        cancelledExamReq.setExamType("EXAM");
        cancelledExamReq.setRequestInfo("已取消检查项");
        cancelledExamReq.setItemName("不应出现的已取消检查");
        cancelledExamReq.setItemPrice(new BigDecimal("120.00"));
        cancelledExamReq.setQuantity(new BigDecimal("1"));
        cancelledExamReq.setExamState("CANCELLED");
        cancelledExamReq.setCreatedAt(LocalDateTime.now());
        cancelledExamReq.setUpdatedAt(LocalDateTime.now());
        cancelledExamReq.setVersion(0);
        examRequestMapper.insert(cancelledExamReq);

        MvcResult consultRes = mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put("/api/inpatient/v1/outpatient-visits/60001/consultation")
                        .header("Authorization", token)
                        .header("Idempotency-Key", "rx-ctx-consult-" + suffix)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "chiefComplaint": "咽痛伴发热2天",
                                  "presentIllness": "2天前受凉后出现咽痛、低热，体温最高38.1℃",
                                  "pastHistory": "既往高血压病史",
                                  "physicalExam": "体温37.8℃，咽部充血",
                                  "initialDiagnosis": "急性上呼吸道感染"
                                }
                                """))
                .andExpect(status().isOk())
                .andReturn();
        String consultationId = objectMapper.readTree(consultRes.getResponse().getContentAsString())
                .path("data").path("consultationId").asText();

        MvcResult genRes = mockMvc.perform(post("/api/inpatient/v1/consultations/" + consultationId + "/ai/emr-generations")
                        .header("Authorization", token)
                        .header("Idempotency-Key", "rx-ctx-gen-" + suffix)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "templateCode": "TPL_OUTPATIENT_INITIAL",
                                  "recordType": "OUTPATIENT_INITIAL",
                                  "recordDate": "%s",
                                  "instruction": "结合门诊处方起草初诊病历"
                                }
                                """.formatted(LocalDate.now())))
                .andExpect(status().isAccepted())
                .andReturn();
        String generationId = objectMapper.readTree(genRes.getResponse().getContentAsString())
                .path("data").path("generationId").asText();

        JsonNode done = waitGenerationSucceeded(token, generationId);
        long versionId = Long.parseLong(done.path("resultVersionId").asText());

        String manifestJson = jdbcTemplate.queryForObject(
                "SELECT source_manifest_json FROM ai_context_snapshot WHERE generation_id = ?",
                String.class, Long.parseLong(generationId));
        assertThat(manifestJson).contains("阿莫西林胶囊0.5g").contains("口服 每日三次");
        assertThat(manifestJson).contains("血常规五分类").contains("白细胞11.2");
        assertThat(manifestJson).doesNotContain("不应出现的作废药品");
        assertThat(manifestJson).doesNotContain("不应出现的已取消检查");
        assertThat(manifestJson).doesNotContain("张心内");

        List<Map<String, Object>> examEvidences = jdbcTemplate.queryForList(
                "SELECT source_id, section_code, excerpt FROM emr_evidence WHERE version_id = ? AND source_type = 'EXAM_REPORT'",
                versionId);
        assertThat(examEvidences).anySatisfy(row -> {
            assertThat(((Number) row.get("source_id")).longValue()).isEqualTo(validExam.getId());
            assertThat(row.get("section_code")).isEqualTo("auxiliaryExam");
            assertThat(String.valueOf(row.get("excerpt"))).contains("血常规五分类");
        });

        List<Map<String, Object>> orderEvidences = jdbcTemplate.queryForList(
                "SELECT source_id, section_code, excerpt FROM emr_evidence WHERE version_id = ? AND source_type = 'ORDER'",
                versionId);
        assertThat(orderEvidences).isNotEmpty();
        assertThat(orderEvidences).anySatisfy(row -> {
            assertThat(((Number) row.get("source_id")).longValue()).isEqualTo(validRx.getId());
            assertThat(row.get("section_code")).isEqualTo("treatmentPlan");
            assertThat(String.valueOf(row.get("excerpt"))).contains("阿莫西林胶囊0.5g");
        });

        String contentJson = jdbcTemplate.queryForObject(
                "SELECT content_json FROM emr_record_version WHERE id = ?",
                String.class, versionId);
        assertThat(contentJson).contains("auxiliaryExam")
                .contains("辅助检查")
                .contains("血常规五分类")
                .contains("白细胞11.2");
        assertThat(contentJson).contains("treatmentPlan")
                .contains("阿莫西林胶囊0.5g");
    }

    @Test
    @DisplayName("住院直接 AI 病历生成汇聚有效住院用药医嘱、排除已取消医嘱并落库 ORDER 证据")
    void inpatientAiEmrGenerationCollectsActiveMedicationOrdersAndPersistsOrderEvidence() throws Exception {
        String token = login("ATTENDING", "INPATIENT");
        Long encounterId = jdbcTemplate.queryForObject(
                "SELECT id FROM inpatient_encounter WHERE status = 'IN_HOSPITAL' ORDER BY id ASC LIMIT 1",
                Long.class);
        assertThat(encounterId).isNotNull();
        String suffix = UUID.randomUUID().toString().substring(0, 8);

        InpatientOrderEntity activeOrder = new InpatientOrderEntity();
        activeOrder.setOrderNo("ORD-AI-ACT-" + suffix);
        activeOrder.setEncounterId(encounterId);
        activeOrder.setDoctorId(3002L);
        activeOrder.setOrderType("LONG");
        activeOrder.setStatus("ACTIVE");
        activeOrder.setSource("DOCTOR_MANUAL");
        activeOrder.setIsVerbal(0);
        activeOrder.setDebtBypassFlag(0);
        activeOrder.setVersion(0);
        orderMapper.insert(activeOrder);

        OrderItemEntity activeItem = new OrderItemEntity();
        activeItem.setOrderId(activeOrder.getId());
        activeItem.setItemType("DRUG");
        activeItem.setItemCode("DRUG-CEF-" + suffix);
        activeItem.setItemName("头孢曲松钠注射液");
        activeItem.setQuantity(new BigDecimal("1"));
        activeItem.setUnit("支");
        activeItem.setUnitPrice(new BigDecimal("42.00"));
        activeItem.setAmount(new BigDecimal("42.00"));
        activeItem.setDosage("2");
        activeItem.setDosageUnit("g");
        activeItem.setRouteCode("IVGTT");
        activeItem.setFrequencyCode("QD");
        activeItem.setDurationDays(5);
        activeItem.setStatus("ACTIVE");
        activeItem.setHighRisk(0);
        activeItem.setSkinTestRequired(0);
        activeItem.setVersion(0);
        orderItemMapper.insert(activeItem);

        InpatientOrderEntity cancelledOrder = new InpatientOrderEntity();
        cancelledOrder.setOrderNo("ORD-AI-CAN-" + suffix);
        cancelledOrder.setEncounterId(encounterId);
        cancelledOrder.setDoctorId(3002L);
        cancelledOrder.setOrderType("STAT");
        cancelledOrder.setStatus("CANCELLED");
        cancelledOrder.setSource("DOCTOR_MANUAL");
        cancelledOrder.setIsVerbal(0);
        cancelledOrder.setDebtBypassFlag(0);
        cancelledOrder.setVersion(0);
        orderMapper.insert(cancelledOrder);

        OrderItemEntity cancelledItem = new OrderItemEntity();
        cancelledItem.setOrderId(cancelledOrder.getId());
        cancelledItem.setItemType("DRUG");
        cancelledItem.setItemCode("DRUG-CAN-" + suffix);
        cancelledItem.setItemName("不应出现的已取消医嘱药品");
        cancelledItem.setQuantity(new BigDecimal("1"));
        cancelledItem.setUnit("盒");
        cancelledItem.setUnitPrice(new BigDecimal("12.00"));
        cancelledItem.setAmount(new BigDecimal("12.00"));
        cancelledItem.setStatus("CANCELLED");
        cancelledItem.setHighRisk(0);
        cancelledItem.setSkinTestRequired(0);
        cancelledItem.setVersion(0);
        orderItemMapper.insert(cancelledItem);

        MvcResult genRes = mockMvc.perform(post("/api/inpatient/v1/encounters/" + encounterId + "/ai/emr-generations")
                        .header("Authorization", token)
                        .header("Idempotency-Key", "inp-ord-gen-" + suffix)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "templateCode": "TPL_ADMISSION",
                                  "recordType": "ADMISSION",
                                  "recordDate": "%s",
                                  "instruction": "结合当前在院用药医嘱起草入院记录"
                                }
                                """.formatted(LocalDate.now())))
                .andExpect(status().isAccepted())
                .andReturn();
        String generationId = objectMapper.readTree(genRes.getResponse().getContentAsString())
                .path("data").path("generationId").asText();

        JsonNode done = waitGenerationSucceeded(token, generationId);
        long versionId = Long.parseLong(done.path("resultVersionId").asText());

        String manifestJson = jdbcTemplate.queryForObject(
                "SELECT source_manifest_json FROM ai_context_snapshot WHERE generation_id = ?",
                String.class, Long.parseLong(generationId));
        assertThat(manifestJson).contains("头孢曲松钠注射液").contains("IVGTT");
        assertThat(manifestJson).doesNotContain("不应出现的已取消医嘱药品");

        List<Map<String, Object>> orderEvidences = jdbcTemplate.queryForList(
                "SELECT source_id, section_code, excerpt FROM emr_evidence WHERE version_id = ? AND source_type = 'ORDER'",
                versionId);
        assertThat(orderEvidences).anySatisfy(row -> {
            assertThat(((Number) row.get("source_id")).longValue()).isEqualTo(activeOrder.getId());
            assertThat(row.get("section_code")).isEqualTo("treatmentPlan");
            assertThat(String.valueOf(row.get("excerpt"))).contains("头孢曲松钠注射液");
        });
    }
}
