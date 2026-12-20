package com.carelink.inpatient.contract;

import com.carelink.inpatient.domain.exception.ErrorCode;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.JwtTokenService;
import com.carelink.inpatient.infrastructure.security.RoleCode;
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

import java.time.Duration;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * AGY T1B 病区（I-13/I-14/C-01）与批量床位布局（I-15）契约红灯测试（严禁 Grok 删改断言）：
 * 验证 StaffPort 科室校验、C-01 病区列表读取、I-15 Upsert + 占用床位保护（409/50005）与未用床位逻辑停用（不物理删除）。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Transactional
class WardAndLayoutContractTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private JwtTokenService jwtTokenService;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JdbcTemplate jdbcTemplate;

    private String tokenFor(String userId, RoleCode role) {
        return "Bearer " + jwtTokenService.issueToken(
                new AuthenticatedActor(userId, role.name().toLowerCase(), Set.of(role), Set.of("W01"), "D01", "JWT"),
                Duration.ofMinutes(30)
        );
    }

    @Test
    @DisplayName("I-13/I-14/C-01：创建病区校验科室存在（未知科室返 404/50004），临床角色可通过 C-01 列表查询")
    void wardCreateUpdateAndC01ListContract() throws Exception {
        String admin = tokenFor("U-ADMIN", RoleCode.ADMIN);

        // 不存在的科室必须经 StaffPort 拦截返回 404 / 50004
        String badDeptBody = """
                {
                  "wardCode": "W-BAD-DEPT",
                  "wardName": "无效科室病区",
                  "departmentId": "999999",
                  "location": "1号楼",
                  "genderPolicy": "MIXED",
                  "isolationSupported": false,
                  "status": "ACTIVE"
                }
                """;
        mockMvc.perform(post("/api/inpatient/v1/config/wards")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-ward-bad-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(badDeptBody))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code", is(ErrorCode.NOT_FOUND.getCode())));

        // 有效科室（StubStaffPort 预置 D01 或数字科室ID）创建成功
        String validBody = """
                {
                  "wardCode": "W-CARD-T1B",
                  "wardName": "心内科一病区",
                  "departmentId": "1001",
                  "location": "住院部5楼东",
                  "genderPolicy": "MIXED",
                  "isolationSupported": true,
                  "status": "ACTIVE"
                }
                """;
        MvcResult created = mockMvc.perform(post("/api/inpatient/v1/config/wards")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-ward-ok-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(validBody))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.code", is(200)))
                .andExpect(jsonPath("$.data.wardCode", is("W-CARD-T1B")))
                .andReturn();
        String wardId = objectMapper.readTree(created.getResponse().getContentAsString())
                .path("data").path("wardId").asText();

        // 更新病区 I-14
        mockMvc.perform(put("/api/inpatient/v1/config/wards/" + wardId)
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-ward-upd-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(validBody.replace("心内科一病区", "心内科重症病区")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.wardName", is("心内科重症病区")));

        // 临床角色通过 C-01 GET /api/inpatient/v1/wards 查询病区列表
        mockMvc.perform(get("/api/inpatient/v1/wards")
                        .param("status", "ACTIVE")
                        .header("Authorization", tokenFor("U-NURSE", RoleCode.NURSE)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code", is(200)))
                .andExpect(jsonPath("$.data.length()", greaterThanOrEqualTo(1)));
    }

    @Test
    @DisplayName("I-15 批量布局：Upsert 保留 bedCode 映射，占用床位禁止改停用或移除（409/50005），空闲旧床逻辑置 DISABLED")
    void wardLayoutUpsertAndOccupiedBedProtectionContract() throws Exception {
        String admin = tokenFor("U-ADMIN", RoleCode.ADMIN);

        // 1. 先建房型与病区
        MvcResult rtRes = mockMvc.perform(post("/api/inpatient/v1/config/room-types")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-lay-rt-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "typeCode": "DOUBLE_LAY_T1B",
                                  "typeName": "标准双人间",
                                  "bedCount": 2,
                                  "dailyFee": 120.00,
                                  "status": "ACTIVE"
                                }
                                """))
                .andExpect(status().isCreated())
                .andReturn();
        String roomTypeId = objectMapper.readTree(rtRes.getResponse().getContentAsString())
                .path("data").path("roomTypeId").asText();

        MvcResult wardRes = mockMvc.perform(post("/api/inpatient/v1/config/wards")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-lay-w-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "wardCode": "W-LAY-T1B",
                                  "wardName": "布局测试病区",
                                  "departmentId": "1001",
                                  "genderPolicy": "MIXED",
                                  "isolationSupported": false,
                                  "status": "ACTIVE"
                                }
                                """))
                .andExpect(status().isCreated())
                .andReturn();
        String wardId = objectMapper.readTree(wardRes.getResponse().getContentAsString())
                .path("data").path("wardId").asText();

        // 2. 首次保存布局：501 房含 501-01、501-02 两床
        String layout1 = """
                {
                  "rooms": [
                    {
                      "roomNo": "501",
                      "roomTypeId": "%s",
                      "floorNo": "5F",
                      "genderRestriction": "MIXED",
                      "isolationLevel": "NONE",
                      "beds": [
                        {"bedCode": "501-01", "bedType": "STANDARD", "status": "AVAILABLE"},
                        {"bedCode": "501-02", "bedType": "STANDARD", "status": "AVAILABLE"}
                      ]
                    }
                  ]
                }
                """.formatted(roomTypeId);

        mockMvc.perform(put("/api/inpatient/v1/config/wards/" + wardId + "/layout")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-lay-put-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(layout1))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code", is(200)))
                .andExpect(jsonPath("$.data.rooms", hasSize(1)))
                .andExpect(jsonPath("$.data.rooms[0].beds[0].bedCode", is("501-01")));

        // 3. 模拟 501-01 已被住院患者占用（OCCUPIED）
        int updated = jdbcTemplate.update(
                "UPDATE bed SET status = 'OCCUPIED', current_encounter_id = 88001 WHERE ward_id = ? AND bed_no = '501-01'",
                Long.parseLong(wardId)
        );
        assertThat(updated).isEqualTo(1);

        // 4. 试图将已占用的 501-01 改为 DISABLED 或从布局中移除，必须硬拦截返回 409 / 50005
        String conflictLayout = """
                {
                  "rooms": [
                    {
                      "roomNo": "501",
                      "roomTypeId": "%s",
                      "floorNo": "5F",
                      "genderRestriction": "MIXED",
                      "isolationLevel": "NONE",
                      "beds": [
                        {"bedCode": "501-01", "bedType": "STANDARD", "status": "DISABLED"}
                      ]
                    }
                  ]
                }
                """.formatted(roomTypeId);
        mockMvc.perform(put("/api/inpatient/v1/config/wards/" + wardId + "/layout")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-lay-conflict-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(conflictLayout))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())));

        // 5. 保留已占用的 501-01（AVAILABLE 请求或忽略占用床变更不影响），移出空闲的 501-02 -> 501-02 必须逻辑置 DISABLED 而非物理删除
        String shrinkLayout = """
                {
                  "rooms": [
                    {
                      "roomNo": "501",
                      "roomTypeId": "%s",
                      "floorNo": "5F",
                      "genderRestriction": "MIXED",
                      "isolationLevel": "NONE",
                      "beds": [
                        {"bedCode": "501-01", "bedType": "STANDARD", "status": "AVAILABLE"}
                      ]
                    }
                  ]
                }
                """.formatted(roomTypeId);
        mockMvc.perform(put("/api/inpatient/v1/config/wards/" + wardId + "/layout")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-lay-shrink-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(shrinkLayout))
                .andExpect(status().isOk());

        String bed1Status = jdbcTemplate.queryForObject(
                "SELECT status FROM bed WHERE ward_id = ? AND bed_no = '501-01'",
                String.class, Long.parseLong(wardId)
        );
        String bed2Status = jdbcTemplate.queryForObject(
                "SELECT status FROM bed WHERE ward_id = ? AND bed_no = '501-02'",
                String.class, Long.parseLong(wardId)
        );
        assertThat(bed1Status).isEqualTo("OCCUPIED");
        assertThat(bed2Status).isEqualTo("DISABLED");
    }
}
