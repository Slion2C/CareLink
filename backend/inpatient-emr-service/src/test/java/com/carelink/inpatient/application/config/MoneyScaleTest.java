package com.carelink.inpatient.application.config;

import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MoneyScaleTest {

    @Test
    void moneyKeepsTwoDecimalPlaces() {
        assertThat(ConfigChecks.money(new BigDecimal("0.00"), "费用")).isEqualByComparingTo("0.00");
        assertThat(ConfigChecks.money(new BigDecimal("1.005"), "费用")).isEqualByComparingTo("1.01");
        assertThat(ConfigChecks.money(new BigDecimal("10.554"), "费用")).isEqualByComparingTo("10.55");
        assertThat(ConfigChecks.moneyView(new BigDecimal("200.0"))).isEqualByComparingTo("200.00");
        assertThatThrownBy(() -> ConfigChecks.money(new BigDecimal("-0.01"), "费用"))
                .isInstanceOf(DomainExceptions.ValidationException.class);
    }

    @Test
    void jacksonWritesBigDecimalAsJsonNumberMatchingDoubleComparison() throws Exception {
        BigDecimal fee = ConfigChecks.money(new BigDecimal("200.00"), "费用");
        String json = new ObjectMapper().writeValueAsString(Map.of("dailyFee", fee));
        assertThat(json).contains("\"dailyFee\":");
        assertThat(json).doesNotContain("\"dailyFee\":\"");
        Object value = JsonPath.read(json, "$.dailyFee");
        assertThat(value).isEqualTo(200.0);
    }
}
