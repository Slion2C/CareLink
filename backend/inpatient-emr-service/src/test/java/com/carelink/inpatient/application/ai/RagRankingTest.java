package com.carelink.inpatient.application.ai;

import com.carelink.inpatient.application.ai.RagRanking.Doc;
import com.carelink.inpatient.application.ai.RagRanking.HistoryHit;
import com.carelink.inpatient.application.ai.RagRanking.Retrieval;
import com.carelink.inpatient.application.ai.RagRanking.Skill;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class RagRankingTest {

    @Test
    void lowScoreGuidelineDegradesAndHistoryTop5Remains() {
        Doc heartFailure = new Doc(
                "DOC-RAG-1",
                "急性心力衰竭诊疗规范",
                "急性左心衰利尿剂与血管扩张剂管理",
                "GUIDELINE",
                "2026.1",
                0.95d,
                List.of("心衰", "BNP", "呋塞米", "I50.1")
        );
        Skill skill = new Skill("SKILL", List.of("指南", "规范", "罕见"), List.of("GUIDELINE", "DRUG_KB", "QC_RULE"), 0.9d, 5);
        List<HistoryHit> history = List.of(
                new HistoryHit("EMR_RECORD", "h1", "既往胸痛", 0.01d),
                new HistoryHit("EMR_RECORD", "h2", "既往气促", 0.01d),
                new HistoryHit("EMR_RECORD", "h3", "既往晕厥", 0.01d),
                new HistoryHit("EMR_RECORD", "h4", "既往水肿", 0.01d),
                new HistoryHit("EMR_RECORD", "h5", "既往心悸", 0.01d)
        );
        Retrieval retrieval = RagRanking.rank("请依据罕见皮肤病光动力规范起草病历", List.of(heartFailure), List.of(skill), history);
        assertThat(retrieval.degraded()).isTrue();
        assertThat(retrieval.guidelines()).isEmpty();
        assertThat(retrieval.history()).hasSize(5);
        assertThat(retrieval.guidelines()).noneMatch(hit -> hit.docCode().startsWith("DOC-RAG-"));
    }

    @Test
    void timeoutDropsGuidelinesButKeepsHistory() {
        List<HistoryHit> history = List.of(new HistoryHit("EMR_RECORD", "h1", "既往史", 0.2d));
        Retrieval retrieval = RagRanking.timeout(history);
        assertThat(retrieval.degraded()).isTrue();
        assertThat(retrieval.degradeReason()).contains("超时");
        assertThat(retrieval.guidelines()).isEmpty();
        assertThat(retrieval.history()).containsExactlyElementsOf(history);
    }
}
