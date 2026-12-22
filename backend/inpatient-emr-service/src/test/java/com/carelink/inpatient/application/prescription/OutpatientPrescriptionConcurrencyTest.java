package com.carelink.inpatient.application.prescription;

import com.carelink.inpatient.domain.exception.ErrorCode;
import com.carelink.inpatient.infrastructure.integration.port.LiDrugPort;
import com.carelink.inpatient.infrastructure.integration.port.OutpatientPort;
import com.carelink.inpatient.infrastructure.integration.stub.StubLiDrugPort;
import com.carelink.inpatient.infrastructure.integration.stub.StubOutpatientPort;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.JwtTokenService;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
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

import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Wave 7C-2 处方并发回归：同挂号并发双开单胜者、同处方并发签到单胜者、
 * 同处方并发 SH-RX-07 RETURNED 与重开无 500/50012。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class OutpatientPrescriptionConcurrencyTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private JwtTokenService jwtTokenService;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private OutpatientPort outpatientPort;
    @Autowired private LiDrugPort liDrugPort;

    private final List<Long> createdRxIds = new ArrayList<>();

    @BeforeEach
    void resetStubs() {
        if (outpatientPort instanceof StubOutpatientPort stub) {
            stub.resetQueueForDate(LocalDate.now(ZoneId.of("Asia/Shanghai")));
        }
        if (liDrugPort instanceof StubLiDrugPort stub) {
            stub.resetCatalog();
        }
    }

    @AfterEach
    void cleanup() {
        for (Long rxId : createdRxIds) {
            jdbcTemplate.update("DELETE FROM pharmacy_check_in WHERE prescription_id = ?", rxId);
            jdbcTemplate.update("DELETE FROM prescription_item WHERE prescription_id = ?", rxId);
            jdbcTemplate.update("DELETE FROM prescription WHERE id = ?", rxId);
        }
        createdRxIds.clear();
    }

    private String tag() {
        return UUID.randomUUID().toString().substring(0, 6);
    }

    private String token(String userId, RoleCode role) {
        return token(userId, role, Set.of());
    }

    private String token(String userId, RoleCode role, Set<String> scopes) {
        Set<String> wards = role == RoleCode.PATIENT ? Set.of() : Set.of("W01");
        String deptId = role == RoleCode.PATIENT ? null : "1001";
        return "Bearer " + jwtTokenService.issueToken(
                new AuthenticatedActor(userId, role.name().toLowerCase(), Set.of(role), wards, deptId, "JWT", scopes),
                Duration.ofMinutes(30)
        );
    }

    private String createBody(String drugId) {
        return """
                {
                  "diagnosis": "急性支气管炎",
                  "items": [{ "drugId": "%s", "drugUsage": "每次1粒，每日3次", "drugNumber": 1 }]
                }
                """.formatted(drugId);
    }

    private JsonNode createPrescription(String doctorToken, String regId, String key) throws Exception {
        MvcResult res = mockMvc.perform(post("/api/inpatient/v1/outpatient-visits/" + regId + "/prescriptions")
                        .header("Authorization", doctorToken)
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createBody("5")))
                .andExpect(status().isCreated())
                .andReturn();
        JsonNode data = objectMapper.readTree(res.getResponse().getContentAsString()).path("data");
        long rxId = Long.parseLong(data.path("prescriptionId").asText());
        createdRxIds.add(rxId);
        return data;
    }

    @Test
    @DisplayName("同挂号双线程并发开方：仅一个 201，另一个 409/50005，无 500/50012")
    void concurrentCreateSameRegistrationHasSingleWinner() throws Exception {
        String doctor = token("2001", RoleCode.ATTENDING);
        String tag = tag();
        int threads = 2;
        CyclicBarrier barrier = new CyclicBarrier(threads);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        List<Future<MvcResult>> futures = new ArrayList<>();
        try {
            for (int i = 0; i < threads; i++) {
                final int index = i;
                futures.add(pool.submit(() -> {
                    barrier.await();
                    return mockMvc.perform(post("/api/inpatient/v1/outpatient-visits/60001/prescriptions")
                                    .header("Authorization", doctor)
                                    .header("Idempotency-Key", "conc-rx-create-" + tag + "-" + index)
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content(createBody("5")))
                            .andReturn();
                }));
            }
            int created = 0;
            int conflict = 0;
            for (Future<MvcResult> future : futures) {
                MvcResult result = future.get(30, TimeUnit.SECONDS);
                int status = result.getResponse().getStatus();
                if (status == 201) {
                    JsonNode data = objectMapper.readTree(result.getResponse().getContentAsString()).path("data");
                    createdRxIds.add(Long.parseLong(data.path("prescriptionId").asText()));
                    created++;
                } else if (status == 409) {
                    JsonNode root = objectMapper.readTree(result.getResponse().getContentAsString());
                    assertThat(root.path("code").asInt()).isEqualTo(ErrorCode.STATE_CONFLICT.getCode());
                    conflict++;
                } else {
                    throw new AssertionError("并发开方返回非预期状态: " + status + " body="
                            + result.getResponse().getContentAsString());
                }
            }
            assertThat(created).isEqualTo(1);
            assertThat(conflict).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
        Integer activeCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM prescription WHERE registration_id = 60001 AND pharmacy_status = 'CONFIRMED'",
                Integer.class);
        assertThat(activeCount).isEqualTo(1);
    }

    @Test
    @DisplayName("同处方双线程并发签到：仅一个 200，另一个 409/50005，pharmacy_check_in 仅 1 行")
    void concurrentCheckInHasSingleWinner() throws Exception {
        String doctor = token("2001", RoleCode.ATTENDING);
        String patient = token("10001", RoleCode.PATIENT);
        String tag = tag();
        JsonNode rx = createPrescription(doctor, "60001", "conc-rx-chk-create-" + tag);
        String rxNo = rx.path("prescriptionNo").asText();

        int threads = 2;
        CyclicBarrier barrier = new CyclicBarrier(threads);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        List<Future<MvcResult>> futures = new ArrayList<>();
        try {
            for (int i = 0; i < threads; i++) {
                final int index = i;
                futures.add(pool.submit(() -> {
                    barrier.await();
                    return mockMvc.perform(post("/api/inpatient/v1/prescriptions/" + rxNo + "/check-in")
                                    .header("Authorization", patient)
                                    .header("Idempotency-Key", "conc-rx-chk-" + tag + "-" + index))
                            .andReturn();
                }));
            }
            int success = 0;
            int conflict = 0;
            for (Future<MvcResult> future : futures) {
                MvcResult result = future.get(30, TimeUnit.SECONDS);
                int status = result.getResponse().getStatus();
                if (status == 200) {
                    success++;
                } else if (status == 409) {
                    JsonNode root = objectMapper.readTree(result.getResponse().getContentAsString());
                    assertThat(root.path("code").asInt()).isEqualTo(ErrorCode.STATE_CONFLICT.getCode());
                    conflict++;
                } else {
                    throw new AssertionError("并发签到返回非预期状态: " + status + " body="
                            + result.getResponse().getContentAsString());
                }
            }
            assertThat(success).isEqualTo(1);
            assertThat(conflict).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
        Integer checkInCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM pharmacy_check_in WHERE prescription_no = ?", Integer.class, rxNo);
        assertThat(checkInCount).isEqualTo(1);
        String status = jdbcTemplate.queryForObject(
                "SELECT pharmacy_status FROM prescription WHERE prescription_no = ?", String.class, rxNo);
        assertThat(status).isEqualTo("CHECKED_IN");
    }

    @Test
    @DisplayName("同处方并发 SH-RX-07 RETURNED 与重开：无 500/50012，最终状态一致")
    void concurrentReturnedAndReopenNoServerError() throws Exception {
        String doctor = token("2001", RoleCode.ATTENDING);
        String patient = token("10001", RoleCode.PATIENT);
        String liWriter = token("2001", RoleCode.ATTENDING, Set.of("shen.rx:write"));
        String tag = tag();
        JsonNode rx = createPrescription(doctor, "50001", "conc-rx-reopen-create-" + tag);
        String rxId = rx.path("prescriptionId").asText();
        String rxNo = rx.path("prescriptionNo").asText();
        mockMvc.perform(post("/api/inpatient/v1/prescriptions/" + rxNo + "/check-in")
                        .header("Authorization", patient)
                        .header("Idempotency-Key", "conc-rx-reopen-chk-" + tag))
                .andExpect(status().isOk());

        int threads = 2;
        CyclicBarrier barrier = new CyclicBarrier(threads);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        Future<MvcResult> returnedFuture;
        Future<MvcResult> reopenFuture;
        try {
            returnedFuture = pool.submit(() -> {
                barrier.await();
                return mockMvc.perform(post("/internal/shen/v1/prescriptions/" + rxNo + "/pharmacy-status")
                                .header("Authorization", liWriter)
                                .header("Idempotency-Key", "conc-rx-returned-" + tag)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"pharmacyStatus\":\"RETURNED\",\"returnReason\":\"缺药退回\"}"))
                        .andReturn();
            });
            reopenFuture = pool.submit(() -> {
                barrier.await();
                return mockMvc.perform(post("/api/inpatient/v1/outpatient-visits/50001/prescriptions")
                                .header("Authorization", doctor)
                                .header("Idempotency-Key", "conc-rx-reopen-" + tag)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("""
                                        {
                                          "diagnosis": "急性支气管炎（换药重开）",
                                          "previousPrescriptionNo": "%s",
                                          "items": [{ "drugId": "6", "drugUsage": "每日2次", "drugNumber": 1 }]
                                        }
                                        """.formatted(rxNo)))
                        .andReturn();
            });
            MvcResult returnedResult = returnedFuture.get(30, TimeUnit.SECONDS);
            MvcResult reopenResult = reopenFuture.get(30, TimeUnit.SECONDS);
            assertThat(returnedResult.getResponse().getStatus()).isEqualTo(200);
            int reopenStatus = reopenResult.getResponse().getStatus();
            assertThat(reopenStatus).isIn(201, 409);
            if (reopenStatus == 409) {
                JsonNode root = objectMapper.readTree(reopenResult.getResponse().getContentAsString());
                assertThat(root.path("code").asInt()).isEqualTo(ErrorCode.STATE_CONFLICT.getCode());
            } else {
                JsonNode reopened = objectMapper.readTree(reopenResult.getResponse().getContentAsString()).path("data");
                createdRxIds.add(Long.parseLong(reopened.path("prescriptionId").asText()));
            }
        } finally {
            pool.shutdownNow();
        }
        String rx1Status = jdbcTemplate.queryForObject(
                "SELECT pharmacy_status FROM prescription WHERE id = ?", String.class, Long.parseLong(rxId));
        assertThat(rx1Status).isIn("RETURNED", "LEGACY");
        List<Long> allIds = jdbcTemplate.queryForList(
                "SELECT id FROM prescription WHERE registration_id = 50001", Long.class);
        for (Long id : allIds) {
            if (!createdRxIds.contains(id)) {
                createdRxIds.add(id);
            }
        }
    }
}
