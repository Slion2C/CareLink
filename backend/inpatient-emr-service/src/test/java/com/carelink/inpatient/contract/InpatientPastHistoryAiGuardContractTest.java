package com.carelink.inpatient.contract;

import com.carelink.inpatient.application.ai.AiGenerationService;
import com.carelink.inpatient.infrastructure.persistence.entity.ConsultationRecordEntity;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;

/**
 * AGY 住院问诊既往史 AI 空输入防线契约测试：
 * 住院轨道医生未填既往史时，pastHistory 章节必须保持为空，绝不采纳 AI 补写的
 * 「无既往史/既往体健/无特殊病史」等虚构内容；医生已填写时保持原有行为。
 * 严禁编码实现方删改断言。
 */
class InpatientPastHistoryAiGuardContractTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    private String resolvePastHistory(
            String category,
            String doctorPastHistory,
            String aiPastHistory,
            String allergyStatus
    ) throws Exception {
        AiGenerationService service = mock(AiGenerationService.class, CALLS_REAL_METHODS);
        ConsultationRecordEntity row = new ConsultationRecordEntity();
        row.setEmrCategory(category);
        row.setPastHistory(doctorPastHistory);
        ObjectMapper mapper = this.objectMapper;
        var aiSections = aiPastHistory == null
                ? null
                : mapper.readTree("{\"pastHistory\":\"" + aiPastHistory + "\"}");
        Object result = ReflectionTestUtils.invokeMethod(
                service,
                "consultationSectionContent",
                "pastHistory",
                row,
                List.of(),
                "",
                aiSections,
                allergyStatus
        );
        return result == null ? "" : result.toString();
    }

    @Test
    @DisplayName("住院轨道医生既往史为空：AI 补写的既往史/无既往史文本一律不采纳")
    void inpatientBlankPastHistoryNeverAcceptsAiInventedHistory() throws Exception {
        assertThat(resolvePastHistory("INPATIENT", null, "无既往史", "NONE_KNOWN")).isEmpty();
        assertThat(resolvePastHistory("INPATIENT", "", "既往体健，无特殊病史", "NONE_KNOWN")).isEmpty();
        assertThat(resolvePastHistory("INPATIENT", "  ", "高血压病史5年，规律服药", "NONE_KNOWN")).isEmpty();
        assertThat(resolvePastHistory("INPATIENT", null, "无药物过敏史", "UNKNOWN")).isEmpty();
        assertThat(resolvePastHistory("INPATIENT", "", null, "NONE_KNOWN")).isEmpty();
    }

    @Test
    @DisplayName("住院轨道医生已填写既往史：空 AI 文本回退医生原文，正常 AI 整理保持可用")
    void inpatientDoctorPastHistoryKeepsExistingBehavior() throws Exception {
        assertThat(resolvePastHistory("INPATIENT", "高血压病史5年", null, "NONE_KNOWN"))
                .isEqualTo("高血压病史5年");
        assertThat(resolvePastHistory("INPATIENT", "高血压病史5年", "高血压病史5年，规律服药", "NONE_KNOWN"))
                .isEqualTo("高血压病史5年，规律服药");
    }

    @Test
    @DisplayName("过敏状态 UNKNOWN 时门诊同样拒绝 AI 编造无过敏/无既往史等表述")
    void unknownAllergyStatusRejectsFabricatedReassurance() throws Exception {
        assertThat(resolvePastHistory("OUTPATIENT", null, "无既往史", "UNKNOWN")).isEmpty();
        assertThat(resolvePastHistory("OUTPATIENT", "医生手填：偶发头晕", "平素体健，无特殊病史", "UNKNOWN"))
                .isEqualTo("医生手填：偶发头晕");
    }
}
