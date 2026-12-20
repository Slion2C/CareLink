package com.carelink.inpatient.contract;

import com.carelink.inpatient.domain.exception.ErrorCode;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.JwtTokenService;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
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
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * AGY T2B 真实多线程并发抢占同一床位契约红灯测试（无外层 @Transactional，严禁 Grok 删改断言）：
 * 验证乐观锁下两个并发 C-05 请求抢占同一床位时，恰好 1 笔 201 成功，另一笔 409 / 50006（BED_CONFLICT）。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class BedConcurrencyContractTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private JwtTokenService jwtTokenService;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JdbcTemplate jdbcTemplate;

    private final List<Long> createdAppIds = new ArrayList<>();
    private final List<Long> createdEncounterIds = new ArrayList<>();
    private Long createdWardId;
    private Long createdRoomTypeId;

    private String tokenFor(String userId, RoleCode role) {
        return "Bearer " + jwtTokenService.issueToken(
                new AuthenticatedActor(userId, role.name().toLowerCase(), Set.of(role), Set.of("W01"), "1001", "JWT"),
                Duration.ofMinutes(30)
        );
    }

    @AfterEach
    void cleanup() {
        for (Long encId : createdEncounterIds) {
            jdbcTemplate.update("DELETE FROM bed_assignment WHERE encounter_id = ?", encId);
            jdbcTemplate.update("DELETE FROM inpatient_encounter WHERE id = ?", encId);
        }
        for (Long appId : createdAppIds) {
            jdbcTemplate.update("DELETE FROM inpatient_application WHERE id = ?", appId);
        }
        if (createdWardId != null) {
            jdbcTemplate.update("DELETE FROM bed WHERE ward_id = ?", createdWardId);
            jdbcTemplate.update("DELETE FROM room WHERE ward_id = ?", createdWardId);
            jdbcTemplate.update("DELETE FROM ward WHERE id = ?", createdWardId);
        }
        if (createdRoomTypeId != null) {
            jdbcTemplate.update("DELETE FROM room_type WHERE id = ?", createdRoomTypeId);
        }
        createdEncounterIds.clear();
        createdAppIds.clear();
        createdWardId = null;
        createdRoomTypeId = null;
    }

    private String createPreAdmission(String doctorToken, String headNurseToken, String patientId, String tag) throws Exception {
        MvcResult createRes = mockMvc.perform(post("/api/inpatient/v1/admission-applications")
                        .header("Authorization", doctorToken)
                        .header("Idempotency-Key", "idem-conc-app-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "patientId": "%s",
                                  "sourceType": "INTERNAL",
                                  "targetDepartmentId": "1001",
                                  "applicantDepartmentId": "1001",
                                  "admissionReason": "并发抢床测试"
                                }
                                """.formatted(patientId)))
                .andExpect(status().isCreated())
                .andReturn();
        String appId = objectMapper.readTree(createRes.getResponse().getContentAsString()).path("data").path("applicationId").asText();
        createdAppIds.add(Long.parseLong(appId));

        mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/submit")
                        .header("Authorization", doctorToken)
                        .header("Idempotency-Key", "idem-conc-sub-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\": 0}"))
                .andExpect(status().isOk());

        MvcResult acceptRes = mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/accept")
                        .header("Authorization", headNurseToken)
                        .header("Idempotency-Key", "idem-conc-acc-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isOk())
                .andReturn();
        String encId = objectMapper.readTree(acceptRes.getResponse().getContentAsString()).path("data").path("encounterId").asText();
        createdEncounterIds.add(Long.parseLong(encId));
        return encId;
    }

    @Test
    @DisplayName("并发抢占同一张空床：恰好 1 笔成功（201），另一笔返回 409 / 50006 BED_CONFLICT")
    void twoConcurrentAssignmentsOnSameBedYieldOneSuccessAndOneBedConflict() throws Exception {
        String admin = tokenFor("9001", RoleCode.ADMIN);
        String doctor = tokenFor("2001", RoleCode.RESIDENT);
        String headNurse = tokenFor("2010", RoleCode.HEAD_NURSE);

        String uniq = String.valueOf(System.nanoTime() % 100000);
        MvcResult rtRes = mockMvc.perform(post("/api/inpatient/v1/config/room-types")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-conc-rt-" + uniq)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "typeCode": "CONC_RT_%s",
                                  "typeName": "并发测试房型",
                                  "bedCount": 1,
                                  "dailyFee": 150.00,
                                  "status": "ACTIVE"
                                }
                                """.formatted(uniq)))
                .andExpect(status().isCreated())
                .andReturn();
        createdRoomTypeId = Long.parseLong(objectMapper.readTree(rtRes.getResponse().getContentAsString()).path("data").path("roomTypeId").asText());

        MvcResult wardRes = mockMvc.perform(post("/api/inpatient/v1/config/wards")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-conc-w-" + uniq)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "wardCode": "W-CONC-%s",
                                  "wardName": "并发测试病区",
                                  "departmentId": "1001",
                                  "genderPolicy": "MIXED",
                                  "isolationSupported": false,
                                  "status": "ACTIVE"
                                }
                                """.formatted(uniq)))
                .andExpect(status().isCreated())
                .andReturn();
        createdWardId = Long.parseLong(objectMapper.readTree(wardRes.getResponse().getContentAsString()).path("data").path("wardId").asText());

        mockMvc.perform(put("/api/inpatient/v1/config/wards/" + createdWardId + "/layout")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-conc-lay-" + uniq)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "rooms": [
                                    {
                                      "roomNo": "701",
                                      "roomTypeId": "%d",
                                      "floorNo": "7F",
                                      "genderRestriction": "MIXED",
                                      "isolationLevel": "NONE",
                                      "beds": [
                                        {"bedCode": "701-01", "bedType": "STANDARD", "status": "AVAILABLE"}
                                      ]
                                    }
                                  ]
                                }
                                """.formatted(createdRoomTypeId)))
                .andExpect(status().isOk());

        Long bedId = jdbcTemplate.queryForObject(
                "SELECT id FROM bed WHERE ward_id = ? AND bed_no = '701-01'", Long.class, createdWardId
        );
        String enc1 = createPreAdmission(doctor, headNurse, "10001", "C1-" + uniq);
        String enc2 = createPreAdmission(doctor, headNurse, "10002", "C2-" + uniq);

        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<MvcResult> f1 = pool.submit(() -> {
                ready.countDown();
                start.await();
                return mockMvc.perform(post("/api/inpatient/v1/encounters/" + enc1 + "/bed-assignments")
                                .header("Authorization", headNurse)
                                .header("Idempotency-Key", "idem-conc-race-1-" + uniq)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"bedId\": \"" + bedId + "\", \"assignmentType\": \"ADMISSION\"}"))
                        .andReturn();
            });
            Future<MvcResult> f2 = pool.submit(() -> {
                ready.countDown();
                start.await();
                return mockMvc.perform(post("/api/inpatient/v1/encounters/" + enc2 + "/bed-assignments")
                                .header("Authorization", headNurse)
                                .header("Idempotency-Key", "idem-conc-race-2-" + uniq)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"bedId\": \"" + bedId + "\", \"assignmentType\": \"ADMISSION\"}"))
                        .andReturn();
            });
            ready.await();
            start.countDown();

            MvcResult r1 = f1.get();
            MvcResult r2 = f2.get();
            List<Integer> statuses = List.of(r1.getResponse().getStatus(), r2.getResponse().getStatus());
            assertThat(statuses).containsExactlyInAnyOrder(201, 409);

            MvcResult conflict = r1.getResponse().getStatus() == 409 ? r1 : r2;
            int conflictCode = objectMapper.readTree(conflict.getResponse().getContentAsString()).path("code").asInt();
            assertThat(conflictCode).isEqualTo(ErrorCode.BED_CONFLICT.getCode());

            Integer activeCount = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM bed_assignment WHERE bed_id = ? AND status IN ('RESERVED', 'ACTIVE')",
                    Integer.class, bedId
            );
            assertThat(activeCount).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
    }
}
