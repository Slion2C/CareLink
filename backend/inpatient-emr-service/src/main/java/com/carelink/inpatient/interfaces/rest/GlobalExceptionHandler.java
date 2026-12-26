package com.carelink.inpatient.interfaces.rest;

import com.carelink.inpatient.domain.exception.ErrorCode;
import com.carelink.inpatient.domain.exception.InpatientException;
import com.carelink.inpatient.infrastructure.security.TraceContext;
import jakarta.validation.ConstraintViolationException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.TypeMismatchException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.validation.BindException;
import org.springframework.validation.FieldError;
import org.springframework.web.HttpMediaTypeNotAcceptableException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingPathVariableException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.multipart.MultipartException;
import org.springframework.web.servlet.NoHandlerFoundException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import java.util.Locale;
import java.util.Map;
import java.util.stream.Collectors;

@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    private static final Map<String, String> FIELD_LABELS = Map.ofEntries(
            Map.entry("reason", "原因"),
            Map.entry("overrideReason", "放行说明"),
            Map.entry("attestation", "签名确认声明"),
            Map.entry("consentDocRef", "告知书签字凭证"),
            Map.entry("patientId", "患者"),
            Map.entry("encounterId", "住院记录"),
            Map.entry("registrationId", "挂号单"),
            Map.entry("wardId", "病区"),
            Map.entry("bedId", "床位"),
            Map.entry("version", "数据版本"),
            Map.entry("versionId", "数据版本"),
            Map.entry("payerUserId", "付款人账号"),
            Map.entry("fromDate", "开始日期"),
            Map.entry("toDate", "结束日期"),
            Map.entry("quantity", "数量"),
            Map.entry("unitPrice", "单价"),
            Map.entry("amount", "金额"),
            Map.entry("allergenName", "过敏原名称"),
            Map.entry("drugId", "药品"),
            Map.entry("medicalTechnologyId", "检查项目"),
            Map.entry("title", "标题"),
            Map.entry("content", "内容"),
            Map.entry("followUpOwner", "随访责任人"),
            Map.entry("followUpPhone", "随访联系电话"),
            Map.entry("dischargeType", "出院类型"),
            Map.entry("plannedDischargeDate", "计划出院日期"),
            Map.entry("note", "备注"),
            Map.entry("recordId", "病历"),
            Map.entry("orderId", "医嘱"),
            Map.entry("itemId", "明细"),
            Map.entry("targetWardId", "目标病区"),
            Map.entry("preferredBedId", "目标床位"),
            Map.entry("triageNote", "接收备注"),
            Map.entry("recordType", "病历类型"),
            Map.entry("payload", "请求内容")
    );

    @ExceptionHandler(InpatientException.class)
    public ResponseEntity<ApiResponse<Void>> handleInpatientException(InpatientException ex) {
        ErrorCode ec = ex.getErrorCode();
        String traceId = TraceContext.currentTraceId();
        log.warn("Business exception traceId={} code={} legacyCode={} msg={}",
                traceId, ec.getCode(), ec.getLegacyCode(), ex.getMessage());
        return ResponseEntity.status(ec.getHttpStatus())
                .body(ApiResponse.error(ec, ex.getMessage(), traceId));
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ApiResponse<Void>> handleMethodArgNotValid(MethodArgumentNotValidException ex) {
        String detail = ex.getBindingResult().getFieldErrors().stream()
                .map(this::formatFieldError)
                .collect(Collectors.joining("; "));
        String traceId = TraceContext.currentTraceId();
        return ResponseEntity.status(ErrorCode.INVALID_PARAMETER.getHttpStatus())
                .body(ApiResponse.error(ErrorCode.INVALID_PARAMETER, detail, traceId));
    }

    @ExceptionHandler({
            ConstraintViolationException.class,
            MissingServletRequestParameterException.class,
            MissingPathVariableException.class,
            MissingRequestHeaderException.class,
            MethodArgumentTypeMismatchException.class,
            TypeMismatchException.class,
            BindException.class,
            MultipartException.class,
            HttpMessageNotReadableException.class,
            IllegalArgumentException.class
    })
    public ResponseEntity<ApiResponse<Void>> handleBadRequest(Exception ex) {
        String traceId = TraceContext.currentTraceId();
        log.warn("Bad request traceId={} legacyCode={} type={}",
                traceId, ErrorCode.INVALID_PARAMETER.getLegacyCode(), ex.getClass().getSimpleName());
        return ResponseEntity.status(ErrorCode.INVALID_PARAMETER.getHttpStatus())
                .body(ApiResponse.error(ErrorCode.INVALID_PARAMETER, ErrorCode.INVALID_PARAMETER.getDefaultMessage(), traceId));
    }

    /**
     * 路径存在但方法不支持（如对费用接口发 DELETE，已记账费用严禁物理删除）：
     * 返回 405 并带 Allow 头，而不是落入兜底 500。
     */
    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<ApiResponse<Void>> handleMethodNotSupported(HttpRequestMethodNotSupportedException ex) {
        String traceId = TraceContext.currentTraceId();
        log.warn("Method not supported traceId={} method={}", traceId, ex.getMethod());
        ResponseEntity.BodyBuilder builder = ResponseEntity.status(HttpStatus.METHOD_NOT_ALLOWED);
        if (ex.getSupportedHttpMethods() != null && !ex.getSupportedHttpMethods().isEmpty()) {
            builder.allow(ex.getSupportedHttpMethods().toArray(new org.springframework.http.HttpMethod[0]));
        }
        String methodHint = ex.getMethod() == null || ex.getMethod().isBlank()
                ? ""
                : "（请求方式：" + ex.getMethod() + "）";
        return builder.body(ApiResponse.error(ErrorCode.INVALID_PARAMETER,
                "当前请求方式不受支持，请刷新页面后重试" + methodHint, traceId));
    }

    /** 无此路径/静态资源：404，不要落入兜底 500。 */
    @ExceptionHandler({NoResourceFoundException.class, NoHandlerFoundException.class})
    public ResponseEntity<ApiResponse<Void>> handleNoResource(Exception ex) {
        String traceId = TraceContext.currentTraceId();
        log.warn("No resource traceId={} type={}", traceId, ex.getClass().getSimpleName());
        return ResponseEntity.status(HttpStatus.NOT_FOUND)
                .body(ApiResponse.error(ErrorCode.NOT_FOUND, null, traceId));
    }

    /** Content-Type 不支持：415，Accept 头列出支持的媒体类型（如可得）。 */
    @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
    public ResponseEntity<ApiResponse<Void>> handleMediaTypeNotSupported(HttpMediaTypeNotSupportedException ex) {
        String traceId = TraceContext.currentTraceId();
        log.warn("Media type not supported traceId={} contentType={}", traceId, ex.getContentType());
        ResponseEntity.BodyBuilder builder = ResponseEntity.status(HttpStatus.UNSUPPORTED_MEDIA_TYPE);
        if (ex.getSupportedMediaTypes() != null && !ex.getSupportedMediaTypes().isEmpty()) {
            builder.header(HttpHeaders.ACCEPT,
                    MediaType.toString(ex.getSupportedMediaTypes()));
        }
        return builder.body(ApiResponse.error(ErrorCode.INVALID_PARAMETER,
                "请求数据格式不受支持，请刷新页面后重试", traceId));
    }

    /** Accept 无法满足：406。 */
    @ExceptionHandler(HttpMediaTypeNotAcceptableException.class)
    public ResponseEntity<ApiResponse<Void>> handleMediaTypeNotAcceptable(HttpMediaTypeNotAcceptableException ex) {
        String traceId = TraceContext.currentTraceId();
        log.warn("Media type not acceptable traceId={}", traceId);
        return ResponseEntity.status(HttpStatus.NOT_ACCEPTABLE)
                .body(ApiResponse.error(ErrorCode.INVALID_PARAMETER, "当前请求无法返回所需数据格式", traceId));
    }

    @ExceptionHandler(AccessDeniedException.class)
    public ResponseEntity<ApiResponse<Void>> handleAccessDenied(AccessDeniedException ex) {
        String traceId = TraceContext.currentTraceId();
        return ResponseEntity.status(ErrorCode.FORBIDDEN.getHttpStatus())
                .body(ApiResponse.error(ErrorCode.FORBIDDEN, null, traceId));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiResponse<Void>> handleUnexpected(Exception ex) {
        String traceId = TraceContext.currentTraceId();
        log.error("Unhandled error traceId={} legacyCode={}",
                traceId, ErrorCode.INTERNAL_ERROR.getLegacyCode(), ex);
        return ResponseEntity.status(ErrorCode.INTERNAL_ERROR.getHttpStatus())
                .body(ApiResponse.error(ErrorCode.INTERNAL_ERROR, null, traceId));
    }

    private String formatFieldError(FieldError fe) {
        String label = fieldLabel(fe.getField());
        String message = friendlyValidationMessage(fe.getDefaultMessage());
        if (label == null || label.isBlank()) {
            return message;
        }
        return message.startsWith(label) ? message : label + message;
    }

    private String fieldLabel(String field) {
        if (field == null || field.isBlank()) {
            return null;
        }
        String key = field.trim();
        int dot = key.lastIndexOf('.');
        if (dot >= 0 && dot < key.length() - 1) {
            key = key.substring(dot + 1);
        }
        int bracket = key.indexOf('[');
        if (bracket > 0) {
            key = key.substring(0, bracket);
        }
        String mapped = FIELD_LABELS.get(key);
        if (mapped != null) {
            return mapped;
        }
        return key.matches("[A-Za-z][A-Za-z0-9_]*") ? null : key;
    }

    private String friendlyValidationMessage(String raw) {
        if (raw == null || raw.isBlank()) {
            return "格式不正确";
        }
        String msg = raw.trim();
        String lower = msg.toLowerCase(Locale.ROOT);
        if (lower.contains("must not be blank") || lower.contains("must not be null")
                || lower.contains("must not be empty")) {
            return "不能为空";
        }
        if (lower.contains("must be greater than or equal to 0") || lower.contains("must be positive or zero")) {
            return "不能小于 0";
        }
        if (lower.contains("must be greater than 0") || lower.contains("must be positive")) {
            return "必须大于 0";
        }
        if (lower.contains("must be less than or equal to 0")) {
            return "不能大于 0";
        }
        if (lower.contains("must be less than 0")) {
            return "必须小于 0";
        }
        if (lower.contains("invalid") || lower.equals("null")) {
            return "格式不正确";
        }
        if (lower.matches(".*[a-z]{2,}.*") && !msg.matches(".*[\\u4e00-\\u9fa5].*")) {
            return "格式不正确";
        }
        return msg;
    }
}
