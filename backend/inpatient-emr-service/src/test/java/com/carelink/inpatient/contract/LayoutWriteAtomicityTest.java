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
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 布局写入不依赖测试外层事务：冲突必须在落库前或随写事务一起回滚。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class LayoutWriteAtomicityTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private JwtTokenService jwtTokenService;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JdbcTemplate jdbcTemplate;

    @AfterEach
    void cleanup() {
        deleteWard("W-ATOMIC-T1B2");
        deleteWard("W-SAME-T1B2");
        jdbcTemplate.update("DELETE FROM room_type WHERE type_code IN ('RT-ATOMIC-T1B2', 'RT-SAME-T1B2')");
    }

    @Test
    @DisplayName("移出仍有占用床的病房时，同一次请求里对另一间房的改动不会留下")
    void occupiedRoomRemovalRollsBackSiblingEdits() throws Exception {
        String admin = token();
        String roomTypeId = createRoomType(admin, "RT-ATOMIC-T1B2", "idem-atomic-rt");
        String wardId = createWard(admin, "W-ATOMIC-T1B2", "idem-atomic-ward");
        saveLayout(admin, wardId, "idem-atomic-lay-1", layout(roomTypeId, """
                {"roomNo":"101","floorNo":"1F","beds":[{"bedCode":"A1","bedType":"STANDARD","status":"AVAILABLE"}]},
                {"roomNo":"102","floorNo":"2F","beds":[{"bedCode":"B1","bedType":"STANDARD","status":"AVAILABLE"}]}
                """)).andExpect(status().isOk());

        long ward = Long.parseLong(wardId);
        Long occupiedRoom = jdbcTemplate.queryForObject(
                "SELECT id FROM room WHERE ward_id = ? AND room_no = '102'", Long.class, ward);
        jdbcTemplate.update(
                "UPDATE bed SET status = 'OCCUPIED', current_encounter_id = 88021 WHERE room_id = ? AND bed_no = 'B1'",
                occupiedRoom);

        saveLayout(admin, wardId, "idem-atomic-conflict", layout(roomTypeId, """
                {"roomNo":"101","floorNo":"9F","beds":[
                  {"bedCode":"A1","bedType":"STANDARD","status":"AVAILABLE"},
                  {"bedCode":"A2","bedType":"TEMPORARY","status":"AVAILABLE"}
                ]}
                """))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())));

        assertThat(jdbcTemplate.queryForObject(
                "SELECT floor_no FROM room WHERE ward_id = ? AND room_no = '101'", String.class, ward)).isEqualTo("1F");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM bed WHERE ward_id = ? AND bed_no = 'A2'", Long.class, ward)).isZero();
        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM room WHERE id = ?", String.class, occupiedRoom)).isEqualTo("ACTIVE");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM bed WHERE room_id = ? AND bed_no = 'B1'", String.class, occupiedRoom)).isEqualTo("OCCUPIED");
    }

    @Test
    @DisplayName("不同病房可以共用床位号，占用床只保护自己所在的那一间")
    void sameBedCodeAcrossRoomsStaysProtected() throws Exception {
        String admin = token();
        String roomTypeId = createRoomType(admin, "RT-SAME-T1B2", "idem-same-rt");
        String wardId = createWard(admin, "W-SAME-T1B2", "idem-same-ward");
        saveLayout(admin, wardId, "idem-same-lay-1", layout(roomTypeId, """
                {"roomNo":"501","floorNo":"5F","beds":[{"bedCode":"A1","bedType":"STANDARD","status":"AVAILABLE"}]},
                {"roomNo":"502","floorNo":"5F","beds":[{"bedCode":"A1","bedType":"ICU","status":"AVAILABLE"}]}
                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.rooms", hasSize(2)));

        long ward = Long.parseLong(wardId);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM bed WHERE ward_id = ? AND bed_no = 'A1'", Long.class, ward)).isEqualTo(2L);

        Long room502 = jdbcTemplate.queryForObject(
                "SELECT id FROM room WHERE ward_id = ? AND room_no = '502'", Long.class, ward);
        jdbcTemplate.update(
                "UPDATE bed SET status = 'OCCUPIED', current_encounter_id = 88022 WHERE room_id = ? AND bed_no = 'A1'",
                room502);

        saveLayout(admin, wardId, "idem-same-conflict", layout(roomTypeId, """
                {"roomNo":"501","floorNo":"5F","beds":[{"bedCode":"A1","bedType":"STANDARD","status":"AVAILABLE"}]},
                {"roomNo":"502","floorNo":"5F","beds":[{"bedCode":"A1","bedType":"ICU","status":"DISABLED"}]}
                """))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())));
        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM bed WHERE room_id = ? AND bed_no = 'A1'", String.class, room502)).isEqualTo("OCCUPIED");

        saveLayout(admin, wardId, "idem-same-keep", layout(roomTypeId, """
                {"roomNo":"501","floorNo":"6F","beds":[{"bedCode":"A1","bedType":"STANDARD","status":"AVAILABLE"}]},
                {"roomNo":"502","floorNo":"5F","beds":[{"bedCode":"A1","bedType":"ICU","status":"AVAILABLE"}]}
                """))
                .andExpect(status().isOk());
        assertThat(jdbcTemplate.queryForObject(
                "SELECT floor_no FROM room WHERE ward_id = ? AND room_no = '501'", String.class, ward)).isEqualTo("6F");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM bed WHERE room_id = ? AND bed_no = 'A1'", String.class, room502)).isEqualTo("OCCUPIED");
        Long room501 = jdbcTemplate.queryForObject(
                "SELECT id FROM room WHERE ward_id = ? AND room_no = '501'", Long.class, ward);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM bed WHERE room_id = ? AND bed_no = 'A1'", String.class, room501)).isEqualTo("AVAILABLE");
    }

    private org.springframework.test.web.servlet.ResultActions saveLayout(String admin, String wardId, String key, String body) throws Exception {
        return mockMvc.perform(put("/api/inpatient/v1/config/wards/" + wardId + "/layout")
                .header("Authorization", admin)
                .header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body));
    }

    private String layout(String roomTypeId, String roomsJson) {
        String rooms = roomsJson.replace("\"floorNo\"", "\"roomTypeId\":\"" + roomTypeId + "\",\"genderRestriction\":\"MIXED\",\"isolationLevel\":\"NONE\",\"floorNo\"");
        return "{\"rooms\":[" + rooms + "]}";
    }

    private String createRoomType(String admin, String code, String key) throws Exception {
        MvcResult created = mockMvc.perform(post("/api/inpatient/v1/config/room-types")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"typeCode":"%s","typeName":"原子双人间","bedCount":2,"dailyFee":10.00,"status":"ACTIVE"}
                                """.formatted(code)))
                .andExpect(status().isCreated())
                .andReturn();
        return objectMapper.readTree(created.getResponse().getContentAsString()).path("data").path("roomTypeId").asText();
    }

    private String createWard(String admin, String code, String key) throws Exception {
        MvcResult created = mockMvc.perform(post("/api/inpatient/v1/config/wards")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"wardCode":"%s","wardName":"原子病区","departmentId":"1001","genderPolicy":"MIXED","isolationSupported":false,"status":"ACTIVE"}
                                """.formatted(code)))
                .andExpect(status().isCreated())
                .andReturn();
        return objectMapper.readTree(created.getResponse().getContentAsString()).path("data").path("wardId").asText();
    }

    private String token() {
        return "Bearer " + jwtTokenService.issueToken(
                new AuthenticatedActor("U-ADMIN", "admin", Set.of(RoleCode.ADMIN), Set.of("W01"), "1001", "JWT"),
                Duration.ofMinutes(30));
    }

    private void deleteWard(String wardCode) {
        for (Long wardId : jdbcTemplate.queryForList("SELECT id FROM ward WHERE ward_code = ?", Long.class, wardCode)) {
            jdbcTemplate.update("DELETE FROM bed WHERE ward_id = ?", wardId);
            jdbcTemplate.update("DELETE FROM room WHERE ward_id = ?", wardId);
            jdbcTemplate.update("DELETE FROM ward WHERE id = ?", wardId);
        }
    }
}
