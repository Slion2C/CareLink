package com.carelink.inpatient.infrastructure.security;

import com.carelink.inpatient.domain.exception.ErrorCode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.MediaType;
import org.springframework.lang.NonNull;
import org.springframework.util.AntPathMatcher;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * 双工作站会话隔离过滤器，紧跟 InpatientAuthenticationFilter 之后执行。
 * workstation == null、未认证或开放/对内接口放行；OUTPATIENT 严格白名单放行门诊路径，INPATIENT 拦截门诊专属路径。
 */
public class WorkstationIsolationFilter extends OncePerRequestFilter {

    private static final String OUTPATIENT_BLOCK_MESSAGE = "当前为门诊医生工作站会话，禁止访问住院业务接口";
    private static final String OUTPATIENT_ROLE_BLOCK_MESSAGE = "仅门诊医生角色可访问门诊医生工作站接口";
    private static final String INPATIENT_BLOCK_MESSAGE = "当前为住院工作站会话，禁止访问门诊业务接口";
    private static final String CONFIG_EMR_TEMPLATES = "/api/inpatient/v1/config/emr-templates";
    private static final String EMR_PATIENTS = "/api/inpatient/v1/emr-patients";
    private static final String PATIENT_EMR_TIMELINE_PATTERN = "/api/inpatient/v1/patients/*/emr-timeline";

    private static final List<String> OUTPATIENT_ALLOWED_PATTERNS = List.of(
            "/api/inpatient/v1/health",
            "/api/inpatient/v1/demo-auth/**",
            "/api/inpatient/v1/outpatient-visits/**",
            "/api/inpatient/v1/admission-applications/*/submit",
            "/api/inpatient/v1/exam-orders/**",
            "/api/inpatient/v1/exam-requests/**",
            "/api/inpatient/v1/prescriptions/**",
            "/api/inpatient/v1/patients/*/allergies",
            "/api/inpatient/v1/patients/*/allergies/**",
            "/api/inpatient/v1/consultations/*/ai/emr-generations",
            "/api/inpatient/v1/ai/emr-generations/**",
            "/api/inpatient/v1/ai/assistant/**",
            "/api/inpatient/v1/emr-records/**",
            "/api/inpatient/v1/emr-conflicts/**",
            "/api/inpatient/v1/emr-exports/**",
            "/internal/inpatient/v1/ai/tools/emr_archive:execute",
            "/internal/inpatient/v1/ai/tools/propose_emr_archive:execute",
            "/internal/inpatient/v1/ai/tools/archive_emr_record:execute",
            "/internal/inpatient/v1/ai/tools/get_emr_history:execute",
            "/api/inpatient/v1/ai/tools/get_emr_history:execute",
            "/api/inpatient/v1/ai/tools/propose_emr_archive:execute"
    );

    private static final List<String> INPATIENT_BLOCKED_PATTERNS = List.of(
            "/api/inpatient/v1/outpatient-visits/**",
            "/api/inpatient/v1/exam-orders/**",
            "/api/inpatient/v1/exam-requests/**",
            "/api/inpatient/v1/prescriptions/**"
    );

    private static final List<String> BYPASS_PATTERNS = List.of(
            "/open/inpatient/v1/**",
            "/internal/shen/v1/**",
            // 登录模式探活/真实登录代理：会话建立前无工作站维度，豁免隔离。
            "/api/inpatient/v1/auth/**"
    );

    private final ObjectMapper objectMapper;
    private final AntPathMatcher matcher = new AntPathMatcher();

    public WorkstationIsolationFilter(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    @Override
    protected void doFilterInternal(
            @NonNull HttpServletRequest request,
            @NonNull HttpServletResponse response,
            @NonNull FilterChain filterChain
    ) throws ServletException, IOException {
        AuthenticatedActor actor = ActorContext.currentActor().orElse(null);
        if (actor == null || actor.workstation() == null) {
            filterChain.doFilter(request, response);
            return;
        }
        String path = requestPath(request);
        if (matchesAny(path, BYPASS_PATTERNS)) {
            filterChain.doFilter(request, response);
            return;
        }
        if (actor.isOutpatientWorkstation()) {
            if (!isOutpatientDoctorRole(actor)) {
                writeForbidden(response, OUTPATIENT_ROLE_BLOCK_MESSAGE);
                return;
            }
            if (!outpatientAllowed(request.getMethod(), path)) {
                writeForbidden(response, OUTPATIENT_BLOCK_MESSAGE);
                return;
            }
        }
        // 入院申请自动带入门诊挂号单：住院会话允许只读按患者查询今日挂号
        boolean registrationLookup = "GET".equalsIgnoreCase(request.getMethod())
                && "/api/inpatient/v1/outpatient-visits/by-patient".equals(path);
        if (actor.isInpatientWorkstation() && !registrationLookup && matchesAny(path, INPATIENT_BLOCKED_PATTERNS)) {
            writeForbidden(response, INPATIENT_BLOCK_MESSAGE);
            return;
        }
        filterChain.doFilter(request, response);
    }

    private static boolean isOutpatientDoctorRole(AuthenticatedActor actor) {
        if (actor.hasRole(RoleCode.ADMIN)) {
            return false;
        }
        return actor.hasRole(RoleCode.DOCTOR)
                || actor.hasRole(RoleCode.RESIDENT)
                || actor.hasRole(RoleCode.ATTENDING)
                || actor.hasRole(RoleCode.CHIEF);
    }

    private boolean outpatientAllowed(String method, String path) {
        // 门诊收住院：只允许创建入院申请，不允许查看住院申请列表
        if ("POST".equalsIgnoreCase(method) && "/api/inpatient/v1/admission-applications".equals(path)) {
            return true;
        }
        if ("GET".equalsIgnoreCase(method)
                && (CONFIG_EMR_TEMPLATES.equals(path)
                || EMR_PATIENTS.equals(path)
                || matcher.match(PATIENT_EMR_TIMELINE_PATTERN, path))) {
            return true;
        }
        return matchesAny(path, OUTPATIENT_ALLOWED_PATTERNS);
    }

    private boolean matchesAny(String path, List<String> patterns) {
        for (String pattern : patterns) {
            if (matcher.match(pattern, path)) {
                return true;
            }
        }
        return false;
    }

    private static String requestPath(HttpServletRequest request) {
        String uri = request.getRequestURI();
        String contextPath = request.getContextPath();
        if (contextPath != null && !contextPath.isEmpty() && uri.startsWith(contextPath)) {
            return uri.substring(contextPath.length());
        }
        return uri;
    }

    private void writeForbidden(HttpServletResponse response, String message) throws IOException {
        SecurityErrorResponseWriter.write(
                response, objectMapper, ErrorCode.FORBIDDEN, message, TraceContext.currentTraceId());
    }
}
