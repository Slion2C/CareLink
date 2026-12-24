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
 * 既往史重复拼接回归：AI 整理文本回声问诊既往史时，生成章节不得重复出现同一事实；
 * 问诊原文中 AI 未覆盖的句子保留，顺序以 AI 时间轴为准、补入句在后。
 */
class PastHistoryDedupeContractTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    private String resolvePastHistory(String doctorPastHistory, String aiPastHistory) throws Exception {
        AiGenerationService service = mock(AiGenerationService.class, CALLS_REAL_METHODS);
        ConsultationRecordEntity row = new ConsultationRecordEntity();
        row.setEmrCategory("OUTPATIENT");
        row.setPastHistory(doctorPastHistory);
        var aiSections = aiPastHistory == null
                ? null
                : objectMapper.readTree("{\"pastHistory\":\"" + aiPastHistory + "\"}");
        Object result = ReflectionTestUtils.invokeMethod(
                service, "consultationSectionContent", "pastHistory", row,
                List.of(), "", aiSections, "NONE_KNOWN");
        return result == null ? "" : result.toString();
    }

    @Test
    @DisplayName("AI 回声问诊既往史：同一事实只出现一次")
    void aiEchoOfConsultationPastHistoryIsNotDuplicated() throws Exception {
        String result = resolvePastHistory(
                "高血压病史5年，规律服药；2021年腹腔镜阑尾切除术",
                "高血压病史5年，规律服药；2021年腹腔镜阑尾切除术；无已知药物及食物过敏史");
        assertThat(result).isEqualTo(
                "高血压病史5年，规律服药；2021年腹腔镜阑尾切除术；无已知药物及食物过敏史。");
    }

    @Test
    @DisplayName("AI 文本内部重复句与标点/空白差异：规范化后去重")
    void duplicateSentencesInsideAiTextAreDeduped() throws Exception {
        String result = resolvePastHistory(
                "高血压病史5年",
                "高血压病史 5 年；高血压病史5年。2型糖尿病病史3年；2型糖尿病病史3年");
        assertThat(result).isEqualTo("高血压病史 5 年；2型糖尿病病史3年。");
    }

    @Test
    @DisplayName("问诊原文未被 AI 覆盖的句子补入，AI 已扩展的句子不重复")
    void consultationSentencesNotCoveredByAiAreKept() throws Exception {
        String result = resolvePastHistory(
                "高血压病史5年；2019年胆囊切除术",
                "高血压病史5年，规律服药");
        assertThat(result).isEqualTo("高血压病史5年，规律服药；2019年胆囊切除术。");
    }

    @Test
    @DisplayName("无 AI 文本时问诊原文自身重复句也去重")
    void consultationOnlyDuplicatesAreDeduped() throws Exception {
        assertThat(resolvePastHistory("高血压病史5年；高血压病史5年。", null))
                .isEqualTo("高血压病史5年");
    }
}
