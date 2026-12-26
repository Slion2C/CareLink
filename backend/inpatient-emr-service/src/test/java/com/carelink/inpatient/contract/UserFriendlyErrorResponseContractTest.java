package com.carelink.inpatient.contract;

import com.carelink.inpatient.domain.exception.ErrorCode;
import com.carelink.inpatient.infrastructure.integration.joint.JointErrorMapper;
import com.carelink.inpatient.interfaces.rest.ApiResponse;
import com.carelink.inpatient.interfaces.rest.GlobalExceptionHandler;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.core.MethodParameter;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.BeanPropertyBindingResult;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.MethodArgumentNotValidException;

import java.lang.reflect.Method;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 主控契约测试：验证面向前端用户的后端报错文案友好化（无裸英文校验词、无裸 HTTP/code= 后缀），
 * 同时严格保留 50001~50012 整数业务码与 legacyCode 契约。
 */
class UserFriendlyErrorResponseContractTest {

    @SuppressWarnings("unused")
    private void dummyEndpoint(String payload) {
    }

    @Test
    @DisplayName("ErrorCode 12 个整数码不变且默认提示不含英文技术词 Token/Schema")
    void shouldKeepErrorCodesAndUseFriendlyChineseDefaults() {
        assertThat(ErrorCode.values()).hasSize(12);
        assertThat(ErrorCode.INVALID_PARAMETER.getCode()).isEqualTo(50001);
        assertThat(ErrorCode.UNAUTHORIZED.getCode()).isEqualTo(50002);
        assertThat(ErrorCode.INTERNAL_ERROR.getCode()).isEqualTo(50012);
        for (ErrorCode ec : ErrorCode.values()) {
            assertThat(ec.getDefaultMessage()).isNotBlank();
            assertThat(ec.getDefaultMessage()).doesNotContain("Token", "Schema");
        }
    }

    @Test
    @DisplayName("GlobalExceptionHandler 校验失败将英文字段名与 must not be blank/invalid 转为中文提示")
    void shouldFormatValidationErrorsInFriendlyChinese() throws Exception {
        GlobalExceptionHandler handler = new GlobalExceptionHandler();
        BeanPropertyBindingResult binding = new BeanPropertyBindingResult(new Object(), "req");
        binding.addError(new FieldError("req", "reason", "must not be blank"));
        binding.addError(new FieldError("req", "overrideReason", null));

        Method method = getClass().getDeclaredMethod("dummyEndpoint", String.class);
        MethodParameter param = new MethodParameter(method, 0);
        MethodArgumentNotValidException ex = new MethodArgumentNotValidException(param, binding);

        ResponseEntity<ApiResponse<Void>> response = handler.handleMethodArgNotValid(ex);
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().code()).isEqualTo(ErrorCode.INVALID_PARAMETER.getCode());
        String msg = response.getBody().message();
        assertThat(msg).contains("原因");
        assertThat(msg).contains("放行说明");
        assertThat(msg).doesNotContain("must not be blank", "invalid", "overrideReason", "reason:");
    }

    @Test
    @DisplayName("JointErrorMapper 上游无 message 时的兜底文案不暴露裸 HTTP 5xx 或 code=45001")
    void shouldUseFriendlyChineseFallbackInJointErrorMapper() {
        RuntimeException httpEx = JointErrorMapper.fromHttpStatus(502, null);
        assertThat(httpEx.getMessage()).doesNotContain("HTTP 502");
        assertThat(httpEx.getMessage()).contains("外部服务");

        RuntimeException codeEx = JointErrorMapper.fromBusinessCode(45001, "");
        assertThat(codeEx.getMessage()).doesNotContain("code=45001");
        assertThat(codeEx.getMessage()).contains("外部服务");
    }
}
