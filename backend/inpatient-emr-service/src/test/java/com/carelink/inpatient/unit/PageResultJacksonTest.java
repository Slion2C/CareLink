package com.carelink.inpatient.unit;

import com.carelink.inpatient.infrastructure.config.JacksonConfig;
import com.carelink.inpatient.application.common.PageResult;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class PageResultJacksonTest {

    @Test
    void totalStaysJsonNumberWhileLongIdStaysJsonString() throws Exception {
        Jackson2ObjectMapperBuilder builder = new Jackson2ObjectMapperBuilder();
        new JacksonConfig().jacksonCustomizer().customize(builder);
        ObjectMapper mapper = builder.build();

        PageResult<IdRow> page = PageResult.of(List.of(new IdRow(1_900_000_000_000_000_001L)), 1, 20, 123L);
        String json = mapper.writeValueAsString(page);

        assertThat(json).contains("\"total\":123");
        assertThat(json).doesNotContain("\"total\":\"123\"");
        assertThat(json).contains("\"encounterId\":\"1900000000000000001\"");
    }

    public record IdRow(Long encounterId) {
    }
}
