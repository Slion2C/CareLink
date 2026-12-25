package com.carelink.inpatient.unit;

import com.carelink.inpatient.domain.exception.ErrorCode;
import com.carelink.inpatient.interfaces.rest.ApiResponse;
import com.carelink.inpatient.interfaces.rest.GlobalExceptionHandler;
import org.junit.jupiter.api.Test;
import org.springframework.core.MethodParameter;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.HttpMediaTypeNotAcceptableException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MissingPathVariableException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 框架级异常映射：DELETE 费用等方法不支持返回 405（带 Allow）而非兜底 500，
 * 无路径 404、Content-Type 不支持 415、参数类型错误 400，统一 ApiResponse 信封。
 */
class GlobalExceptionHandlerTest {

    private final GlobalExceptionHandler handler = new GlobalExceptionHandler();

    @SuppressWarnings("unused")
    private void dummy(Long id) {
    }

    private MethodParameter parameter() throws Exception {
        return new MethodParameter(getClass().getDeclaredMethod("dummy", Long.class), 0);
    }

    private static void assertEnvelope(ResponseEntity<ApiResponse<Void>> response, int code) {
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().code()).isEqualTo(code);
        assertThat(response.getBody().message()).isNotBlank();
        assertThat(response.getBody().data()).isNull();
        assertThat(response.getBody().traceId()).isNotBlank();
        assertThat(response.getBody().timestamp()).isNotNull();
    }

    @Test
    void deleteOnChargeReturns405WithAllowHeader() {
        ResponseEntity<ApiResponse<Void>> response = handler.handleMethodNotSupported(
                new HttpRequestMethodNotSupportedException("DELETE", List.of("GET", "POST")));
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.METHOD_NOT_ALLOWED);
        assertThat(response.getHeaders().getAllow()).contains(HttpMethod.GET, HttpMethod.POST);
        assertEnvelope(response, ErrorCode.INVALID_PARAMETER.getCode());
        assertThat(response.getBody().message()).contains("DELETE");
    }

    @Test
    void unknownPathReturns404() {
        ResponseEntity<ApiResponse<Void>> response = handler.handleNoResource(
                new NoResourceFoundException(HttpMethod.GET, "no-such-path"));
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertEnvelope(response, ErrorCode.NOT_FOUND.getCode());
    }

    @Test
    void unsupportedContentTypeReturns415WithAcceptHeader() {
        ResponseEntity<ApiResponse<Void>> response = handler.handleMediaTypeNotSupported(
                new HttpMediaTypeNotSupportedException(MediaType.TEXT_PLAIN,
                        List.of(MediaType.APPLICATION_JSON)));
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNSUPPORTED_MEDIA_TYPE);
        assertThat(response.getHeaders().getFirst(HttpHeaders.ACCEPT))
                .contains(MediaType.APPLICATION_JSON_VALUE);
        assertEnvelope(response, ErrorCode.INVALID_PARAMETER.getCode());
    }

    @Test
    void notAcceptableReturns406() {
        ResponseEntity<ApiResponse<Void>> response = handler.handleMediaTypeNotAcceptable(
                new HttpMediaTypeNotAcceptableException(List.of(MediaType.APPLICATION_JSON)));
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NOT_ACCEPTABLE);
        assertEnvelope(response, ErrorCode.INVALID_PARAMETER.getCode());
    }

    @Test
    void missingPathVariableAndTypeMismatchReturn400() throws Exception {
        ResponseEntity<ApiResponse<Void>> missing = handler.handleBadRequest(
                new MissingPathVariableException("id", parameter()));
        assertThat(missing.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertEnvelope(missing, ErrorCode.INVALID_PARAMETER.getCode());

        ResponseEntity<ApiResponse<Void>> mismatch = handler.handleBadRequest(
                new MethodArgumentTypeMismatchException("abc", Long.class, "id", parameter(),
                        new NumberFormatException("abc")));
        assertThat(mismatch.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertEnvelope(mismatch, ErrorCode.INVALID_PARAMETER.getCode());
    }
}
