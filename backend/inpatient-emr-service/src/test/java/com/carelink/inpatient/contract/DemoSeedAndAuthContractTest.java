package com.carelink.inpatient.contract;

import com.carelink.inpatient.infrastructure.config.DemoSeedRunner;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * AGY T1B 演示种子幂等性与默认关闭演示登录契约红灯测试（严禁 Grok 删改断言）：
 * 1. DemoSeedRunner 重复执行幂等、零重复行；
 * 2. demo-auth-enabled 默认关闭时，演示签发端点不可用（禁止生产默认放开）。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Transactional
class DemoSeedAndAuthContractTest {

    @Autowired private DemoSeedRunner demoSeedRunner;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private MockMvc mockMvc;

    @Test
    @DisplayName("DemoSeedRunner 重复执行两次应幂等，写入基础房型/护理级别/病区/模板/路径且不产生重复记录")
    void demoSeedRunnerMustBeIdempotent() {
        demoSeedRunner.seed();
        int roomTypes1 = count("room_type");
        int careLevels1 = count("care_level");
        int wards1 = count("ward");
        int templates1 = count("emr_template");
        int pathways1 = count("clinical_pathway");

        assertThat(roomTypes1).isGreaterThanOrEqualTo(3);
        assertThat(careLevels1).isGreaterThanOrEqualTo(4);
        assertThat(wards1).isGreaterThanOrEqualTo(2);
        assertThat(templates1).isGreaterThanOrEqualTo(3);
        assertThat(pathways1).isGreaterThanOrEqualTo(2);

        // 第二次重复执行，数量必须完全不变
        demoSeedRunner.seed();
        assertThat(count("room_type")).isEqualTo(roomTypes1);
        assertThat(count("care_level")).isEqualTo(careLevels1);
        assertThat(count("ward")).isEqualTo(wards1);
        assertThat(count("emr_template")).isEqualTo(templates1);
        assertThat(count("clinical_pathway")).isEqualTo(pathways1);
    }

    @Test
    @DisplayName("demo-auth-enabled 默认关闭时，演示登录端点必须不可用（不得默认暴露）")
    void demoAuthEndpointMustBeDisabledByDefault() throws Exception {
        int status = mockMvc.perform(post("/api/inpatient/v1/demo-auth/token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"role\":\"ADMIN\"}"))
                .andReturn().getResponse().getStatus();
        assertThat(status).isIn(401, 403, 404);
    }

    private int count(String table) {
        Integer n = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
        return n == null ? 0 : n;
    }
}
