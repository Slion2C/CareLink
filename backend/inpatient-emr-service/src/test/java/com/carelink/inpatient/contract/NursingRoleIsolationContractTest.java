package com.carelink.inpatient.contract;

import com.carelink.inpatient.domain.exception.ErrorCode;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.JwtTokenService;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.carelink.inpatient.infrastructure.security.WorkstationMode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Duration;
import java.util.Set;

import static org.hamcrest.Matchers.is;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * AGY 护理任务与工作量角色隔离契约测试：
 * 护理任务/工作量仅允许 NURSE / HEAD_NURSE / QC_OFFICER（质控只读），
 * 医生线与其他非护理角色访问读/写接口均必须 403/50003。
 * 严禁编码实现方删改断言。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class NursingRoleIsolationContractTest {

    private static final String UNKNOWN_WARD_ID = "999999";

    @Autowired private MockMvc mockMvc;
    @Autowired private JwtTokenService jwtTokenService;

    private String tokenFor(String userId, RoleCode role) {
        Set<String> wards = role == RoleCode.PATIENT || role == RoleCode.ADMIN || role == RoleCode.QC_OFFICER
                ? Set.of()
                : Set.of("W01");
        String departmentId = role == RoleCode.PATIENT ? null : "1001";
        return "Bearer " + jwtTokenService.issueToken(
                new AuthenticatedActor(
                        userId,
                        "test_" + role.name().toLowerCase(),
                        Set.of(role),
                        wards,
                        departmentId,
                        "JWT",
                        Set.of(),
                        WorkstationMode.INPATIENT),
                Duration.ofMinutes(30));
    }

    @Test
    @DisplayName("医生线/管理员/患者访问护理任务与工作量读接口必须 403/50003")
    void nonNursingRolesCannotReadNursingTasksOrWorkload() throws Exception {
        RoleCode[] forbiddenRoles = {
                RoleCode.RESIDENT, RoleCode.ATTENDING, RoleCode.CHIEF,
                RoleCode.DOCTOR, RoleCode.EXAM_DOCTOR, RoleCode.PHARMACIST,
                RoleCode.ADMIN, RoleCode.PATIENT
        };
        for (RoleCode role : forbiddenRoles) {
            String token = tokenFor(role == RoleCode.PATIENT ? "10001" : "2001", role);

            mockMvc.perform(get("/api/inpatient/v1/wards/" + UNKNOWN_WARD_ID + "/nursing-tasks")
                            .header("Authorization", token))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));

            mockMvc.perform(get("/api/inpatient/v1/wards/" + UNKNOWN_WARD_ID + "/workload")
                            .header("Authorization", token))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));
        }
    }

    @Test
    @DisplayName("医生线不能执行护理派工/开始/完成/跳过写接口，均 403/50003")
    void doctorRolesCannotWriteNursingTaskActions() throws Exception {
        String resident = tokenFor("2001", RoleCode.RESIDENT);
        String attending = tokenFor("2002", RoleCode.ATTENDING);
        String chief = tokenFor("2003", RoleCode.CHIEF);
        for (String token : new String[]{resident, attending, chief}) {
            mockMvc.perform(post("/api/inpatient/v1/nursing-tasks/1/assign")
                            .header("Authorization", token)
                            .header("Idempotency-Key", "idem-role-assign")
                            .contentType("application/json")
                            .content("{\"nurseId\":\"4011\",\"shiftCode\":\"DAY\",\"version\":0}"))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));
            mockMvc.perform(post("/api/inpatient/v1/nursing-tasks/1/start")
                            .header("Authorization", token)
                            .header("Idempotency-Key", "idem-role-start"))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));
            mockMvc.perform(post("/api/inpatient/v1/nursing-tasks/1/complete")
                            .header("Authorization", token)
                            .header("Idempotency-Key", "idem-role-complete")
                            .contentType("application/json")
                            .content("{\"version\":0,\"outcome\":\"COMPLETED\"}"))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));
            mockMvc.perform(post("/api/inpatient/v1/nursing-tasks/1/skip")
                            .header("Authorization", token)
                            .header("Idempotency-Key", "idem-role-skip")
                            .contentType("application/json")
                            .content("{\"version\":0,\"skipReason\":\"test\"}"))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));
        }
    }

    @Test
    @DisplayName("NURSE/HEAD_NURSE/QC_OFFICER 通过角色门禁进入读接口（不存在的病区返回 404 而非 403）")
    void nursingLineAndQcPassRoleGateForReadEndpoints() throws Exception {
        String nurse = tokenFor("2011", RoleCode.NURSE);
        String headNurse = tokenFor("2010", RoleCode.HEAD_NURSE);
        String qc = tokenFor("9007", RoleCode.QC_OFFICER);

        for (String token : new String[]{nurse, headNurse, qc}) {
            mockMvc.perform(get("/api/inpatient/v1/wards/" + UNKNOWN_WARD_ID + "/nursing-tasks")
                            .header("Authorization", token))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.code", is(ErrorCode.NOT_FOUND.getCode())));
            mockMvc.perform(get("/api/inpatient/v1/wards/" + UNKNOWN_WARD_ID + "/workload")
                            .header("Authorization", token))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.code", is(ErrorCode.NOT_FOUND.getCode())));
        }
    }
}
