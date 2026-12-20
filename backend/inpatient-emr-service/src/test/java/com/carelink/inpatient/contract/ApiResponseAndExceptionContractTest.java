package com.carelink.inpatient.contract;

import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.domain.exception.ErrorCode;
import com.carelink.inpatient.infrastructure.security.TraceContext;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * AGY 契约验收测试（严禁 Grok 删改断言）：
 * 验证 v1.3 统一响应整数 code=200、Long ID 字符串化、X-Request-Id 透传、ISO 8601 时间戳以及 50001~50012 异常映射。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(ApiResponseAndExceptionContractTest.ProbeController.class)
class ApiResponseAndExceptionContractTest {

    @Autowired
    private MockMvc mockMvc;

    @RestController
    @RequestMapping("/api/inpatient/v1/health/probe")
    static class ProbeController {
        @GetMapping("/state-conflict")
        public void stateConflict() {
            throw new DomainExceptions.StateConflictException("当前状态不允许提交");
        }

        @GetMapping("/bed-conflict")
        public void bedConflict() {
            throw DomainExceptions.ConcurrencyConflictException.bedConflict("床位已被占用");
        }

        @GetMapping("/idempotency-conflict")
        public void idempotencyConflict() {
            throw new DomainExceptions.IdempotencyConflictException("幂等键复用但请求体不同");
        }

        @GetMapping("/confirmation-required")
        public void confirmationRequired() {
            throw new DomainExceptions.ConfirmationRequiredException("缺少医生确认令牌");
        }
    }

    @Test
    @DisplayName("健康检查应返回整数 code=200、字符串型 Long ID、透传 traceId 与 ISO 8601 时间戳")
    void healthShouldFollowJointResponseContract() throws Exception {
        mockMvc.perform(get("/api/inpatient/v1/health")
                        .header(TraceContext.HEADER_REQUEST_ID, "tr-contract-001"))
                .andExpect(status().isOk())
                .andExpect(header().string(TraceContext.HEADER_REQUEST_ID, "tr-contract-001"))
                .andExpect(jsonPath("$.code", is(200)))
                .andExpect(jsonPath("$.traceId", is("tr-contract-001")))
                .andExpect(jsonPath("$.data.service", is("inpatient-emr-service")))
                .andExpect(jsonPath("$.data.contractVersion", is("v1.3")))
                .andExpect(jsonPath("$.data.sampleSnowflakeId", is("1900000000000000001")))
                .andExpect(jsonPath("$.timestamp", matchesPattern("^\\d{4}-\\d{2}-\\d{2}T.*(Z|[+-]\\d{2}:\\d{2})$")));
    }

    @Test
    @DisplayName("未认证访问受保护接口应返回 HTTP 401 与整数业务码 50002")
    void unauthenticatedAccessShouldReturn50002() throws Exception {
        mockMvc.perform(get("/api/inpatient/v1/admission-applications")
                        .header(TraceContext.HEADER_REQUEST_ID, "tr-unauth-001"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code", is(ErrorCode.UNAUTHORIZED.getCode())))
                .andExpect(jsonPath("$.data", nullValue()))
                .andExpect(jsonPath("$.traceId", is("tr-unauth-001")));
    }

    @Test
    @DisplayName("联合错误码枚举必须完整覆盖 50001~50012 且一一对应原 IP-* 码")
    void errorCodeEnumShouldCover50001To50012() {
        org.assertj.core.api.Assertions.assertThat(ErrorCode.values())
                .extracting(ErrorCode::getCode)
                .containsExactly(50001, 50002, 50003, 50004, 50005, 50006, 50007, 50008, 50009, 50010, 50011, 50012);
    }
}
