package com.carelink.inpatient.application.emr;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class EmrRedactorTest {

    @Test
    void stripsNamePhoneIdCardAndEmployeeNumber() {
        String raw = "患者张心内，电话13812345678，证件110101199001011234，工号EMP-3001";
        String cleaned = EmrRedactor.redact(raw, List.of("张心内"));
        assertThat(cleaned).doesNotContain("张心内");
        assertThat(cleaned).doesNotContain("13812345678");
        assertThat(cleaned).doesNotContain("110101199001011234");
        assertThat(cleaned).doesNotContain("EMP-3001");
    }
}
