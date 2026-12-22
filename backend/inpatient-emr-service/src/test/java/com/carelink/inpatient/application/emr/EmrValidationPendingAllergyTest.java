package com.carelink.inpatient.application.emr;

import com.carelink.inpatient.infrastructure.integration.port.PatientPort;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrRecordEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrRecordVersionEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrTemplateEntity;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class EmrValidationPendingAllergyTest {

    private final ObjectMapper mapper = new ObjectMapper();
    private final Clock clock = Clock.fixed(Instant.parse("2026-12-21T00:00:00Z"), ZoneOffset.UTC);

    @Test
    @DisplayName("CONFIRMED + PENDING 混合档案：EMR 冲突事实与建议仅使用 CONFIRMED，PENDING 不得写成过敏事实")
    void mixedConfirmedAndPendingUsesOnlyConfirmedAsFact() {
        PatientPort patientPort = mock(PatientPort.class);
        when(patientPort.getAllergies(any(), any())).thenReturn(new PatientPort.AllergyProfile(
                "HAS_ALLERGY",
                List.of(
                        new PatientPort.AllergyItem("1", "DRUG", "青霉素", "皮疹", "SEVERE", "STAFF_RECORDED", "CONFIRMED"),
                        new PatientPort.AllergyItem("2", "FOOD", "海鲜", "荨麻疹", "MODERATE", "SELF_REPORTED", "PENDING")
                )
        ));
        EmrValidation.Outcome outcome = new EmrValidation(patientPort, mapper, clock)
                .evaluate(record(), version(), new EmrTemplateEntity(), List.of());

        assertThat(outcome.issues()).anyMatch(issue -> "ALLERGY_CONFLICT".equals(issue.code()) && issue.blocking());
        assertThat(outcome.drafts()).hasSize(1);
        EmrValidation.Draft draft = outcome.drafts().get(0);
        assertThat(draft.actualFact()).contains("青霉素").doesNotContain("海鲜");
        assertThat(draft.suggestedFix()).contains("对青霉素").doesNotContain("海鲜");
    }

    @Test
    @DisplayName("仅有 PENDING 待核项时不得作为已确认过敏事实触发阻断冲突")
    void pendingOnlyDoesNotTriggerConfirmedConflict() {
        PatientPort patientPort = mock(PatientPort.class);
        when(patientPort.getAllergies(any(), any())).thenReturn(new PatientPort.AllergyProfile(
                "HAS_ALLERGY",
                List.of(new PatientPort.AllergyItem(
                        "2", "FOOD", "海鲜", "荨麻疹", "MODERATE", "SELF_REPORTED", "PENDING"))
        ));
        EmrValidation.Outcome outcome = new EmrValidation(patientPort, mapper, clock)
                .evaluate(record(), version(), new EmrTemplateEntity(), List.of());

        assertThat(outcome.issues()).anyMatch(issue -> "ALLERGY_PENDING_ONLY".equals(issue.code()) && !issue.blocking());
        assertThat(outcome.issues()).noneMatch(issue -> "ALLERGY_CONFLICT".equals(issue.code()));
        assertThat(outcome.blockingCount()).isZero();
        assertThat(outcome.drafts()).isEmpty();
    }

    private static EmrRecordEntity record() {
        EmrRecordEntity record = new EmrRecordEntity();
        record.setId(1L);
        record.setPatientId(10001L);
        record.setEncounterId(5001L);
        record.setEmrCategory("INPATIENT");
        return record;
    }

    private static EmrRecordVersionEntity version() {
        EmrRecordVersionEntity version = new EmrRecordVersionEntity();
        version.setId(11L);
        version.setContentJson("{\"sections\":[{\"code\":\"allergyHistory\",\"title\":\"过敏史\","
                + "\"content\":\"患者否认药物过敏史。\",\"fields\":{}}]}");
        return version;
    }
}
