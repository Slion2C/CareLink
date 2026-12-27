package com.carelink.inpatient.contract;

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
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.HashSet;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.is;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * AGY 护理演示 Mock 数据契约测试：
 * demo seed 启动/重置时为 W01 今日生成可观测的护理任务与工作量：
 * 普通 NURSE（90005→护士 4011）能看到本人多条不同状态/高危/已跳过任务及本人工作量；
 * HEAD_NURSE（90006）能看到 4011、4012 与待分派任务；重复 reset 幂等且恢复被改动的演示任务状态。
 * 严禁编码实现方删改断言。
 */
@SpringBootTest(properties = {
        "carelink.security.demo-auth-enabled=true",
        "carelink.seed.enabled=true",
        "carelink.integration.mode=local-stub"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Transactional
class DemoNursingSeedContractTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JdbcTemplate jdbcTemplate;

    private String login(String role) throws Exception {
        MvcResult res = mockMvc.perform(post("/api/inpatient/v1/demo-auth/token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"role\":\"" + role + "\"}"))
                .andExpect(status().isOk())
                .andReturn();
        return "Bearer " + objectMapper.readTree(res.getResponse().getContentAsString())
                .path("data").path("token").asText();
    }

    private JsonNode getJson(String url, String token) throws Exception {
        MvcResult res = mockMvc.perform(get(url).header("Authorization", token))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(res.getResponse().getContentAsString()).path("data");
    }

    @Test
    @DisplayName("演示 Mock 护理任务与工作量可被普通护士/护士长观测，且重置幂等并恢复状态")
    void demoNursingSeedProvidesObservableTasksAndWorkload() throws Exception {
        mockMvc.perform(post("/api/inpatient/v1/demo-auth/mock/reset")
                        .header("Authorization", login("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code", is(200)));

        String nurseToken = login("NURSE");
        String headNurseToken = login("HEAD_NURSE");
        Long wardId = jdbcTemplate.queryForObject(
                "SELECT id FROM ward WHERE ward_code = 'W01'", Long.class);
        String today = LocalDate.now(ZoneId.of("Asia/Shanghai")).toString();

        // 普通护士仅看到自己的演示任务，覆盖已完成/执行中/已分派/跳过/高危
        JsonNode nurseItems = getJson(
                "/api/inpatient/v1/wards/" + wardId + "/nursing-tasks?date=" + today,
                nurseToken).path("items");
        assertThat(nurseItems.size()).isGreaterThanOrEqualTo(5);
        Set<String> statuses = new HashSet<>();
        Set<String> titles = new HashSet<>();
        boolean hasHighRisk = false;
        for (JsonNode item : nurseItems) {
            assertThat(item.path("assignedNurseId").asText()).isEqualTo("4011");
            assertThat(item.path("assignedNurseName").asText()).isNotBlank();
            // plannedAt 为 UTC ISO 串：按上海业务日期判定今日（深夜任务 UTC 日期为前一日）
            assertThat(OffsetDateTime.parse(item.path("plannedAt").asText())
                    .atZoneSameInstant(ZoneId.of("Asia/Shanghai")).toLocalDate().toString())
                    .isEqualTo(today);
            statuses.add(item.path("status").asText());
            titles.add(item.path("title").asText());
            if (item.path("highRisk").asBoolean(false)) {
                hasHighRisk = true;
            }
        }
        assertThat(statuses).contains("COMPLETED", "IN_PROGRESS", "ASSIGNED", "SKIPPED");
        assertThat(hasHighRisk).isTrue();
        assertThat(titles).anyMatch(title -> title.contains("生命体征"));
        assertThat(titles).anyMatch(title -> title.contains("静脉滴注"));
        assertThat(titles).anyMatch(title -> title.contains("健康宣教"));

        // 普通护士工作量仅本人一行（白班），指标非零
        JsonNode nurseWorkload = getJson(
                "/api/inpatient/v1/wards/" + wardId + "/workload?date=" + today,
                nurseToken);
        assertThat(nurseWorkload.size()).isGreaterThan(0);
        JsonNode ownDay = null;
        for (JsonNode row : nurseWorkload) {
            assertThat(row.path("nurseId").asText()).isEqualTo("4011");
            if ("DAY".equals(row.path("shiftCode").asText())) {
                ownDay = row;
            }
        }
        assertThat(ownDay).isNotNull();
        assertThat(ownDay.path("taskTotal").asInt()).isGreaterThanOrEqualTo(5);
        assertThat(ownDay.path("taskCompleted").asInt()).isGreaterThanOrEqualTo(1);
        assertThat(ownDay.path("taskSkipped").asInt()).isGreaterThanOrEqualTo(1);
        assertThat(ownDay.path("taskPending").asInt()).isGreaterThanOrEqualTo(3);
        assertThat(ownDay.path("workloadPoints").asDouble()).isGreaterThan(0);

        // 护士长可见多护士 + 待分派任务与全病区工作量
        JsonNode headItems = getJson(
                "/api/inpatient/v1/wards/" + wardId + "/nursing-tasks?date=" + today,
                headNurseToken).path("items");
        assertThat(headItems.size()).isGreaterThan(nurseItems.size());
        boolean hasOtherNurse = false;
        boolean hasUnassignedPending = false;
        for (JsonNode item : headItems) {
            String assigned = item.path("assignedNurseId").isNull() || item.path("assignedNurseId").isMissingNode()
                    ? null
                    : item.path("assignedNurseId").asText();
            if ("4012".equals(assigned)) {
                hasOtherNurse = true;
            }
            if (assigned == null && "PENDING".equals(item.path("status").asText())) {
                hasUnassignedPending = true;
            }
        }
        assertThat(hasOtherNurse).isTrue();
        assertThat(hasUnassignedPending).isTrue();

        JsonNode headWorkload = getJson(
                "/api/inpatient/v1/wards/" + wardId + "/workload?date=" + today,
                headNurseToken);
        Set<String> workloadNurseIds = new HashSet<>();
        for (JsonNode row : headWorkload) {
            workloadNurseIds.add(row.path("nurseId").asText());
        }
        assertThat(workloadNurseIds).contains("4011", "4012");

        // 重复重置幂等：任务不重复生成；被改动状态会被恢复为演示初始态（IN_PROGRESS）
        int beforeResetCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM execution_task WHERE ward_id = ? AND plan_id IN (9910001,9910002,9910003,9910004,9910005,9910006,9910007,9910008,9910009)",
                Integer.class, wardId);
        assertThat(beforeResetCount).isEqualTo(9);

        jdbcTemplate.update(
                "UPDATE execution_task SET status = 'COMPLETED' WHERE ward_id = ? AND plan_id = 9910002",
                wardId);
        mockMvc.perform(post("/api/inpatient/v1/demo-auth/mock/reset")
                        .header("Authorization", login("ADMIN")))
                .andExpect(status().isOk());

        int afterResetCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM execution_task WHERE ward_id = ? AND plan_id IN (9910001,9910002,9910003,9910004,9910005,9910006,9910007,9910008,9910009)",
                Integer.class, wardId);
        assertThat(afterResetCount).isEqualTo(9);

        JsonNode restoredItems = getJson(
                "/api/inpatient/v1/wards/" + wardId + "/nursing-tasks?date=" + today,
                nurseToken).path("items");
        String restoredStatus = null;
        for (JsonNode item : restoredItems) {
            if ("9910002".equals(item.path("planId").asText())) {
                restoredStatus = item.path("status").asText();
            }
        }
        assertThat(restoredStatus).isEqualTo("IN_PROGRESS");
    }
}
