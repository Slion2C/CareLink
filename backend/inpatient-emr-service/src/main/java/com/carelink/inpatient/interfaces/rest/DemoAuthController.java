package com.carelink.inpatient.interfaces.rest;

import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.JwtTokenService;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.carelink.inpatient.infrastructure.security.TraceContext;
import com.carelink.inpatient.infrastructure.security.WorkstationMode;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Duration;
import java.util.List;
import java.util.Set;

/**
 * 本地演示登录。仅当 carelink.security.demo-auth-enabled=true 时装配，生产默认关闭。
 */
@RestController
@RequestMapping("/api/inpatient/v1/demo-auth")
@ConditionalOnProperty(name = "carelink.security.demo-auth-enabled", havingValue = "true")
public class DemoAuthController {

    static final long EXPIRES_IN_SECONDS = 8 * 60 * 60L;

    private final JwtTokenService jwtTokenService;

    public DemoAuthController(JwtTokenService jwtTokenService) {
        this.jwtTokenService = jwtTokenService;
    }

    @PostMapping("/token")
    public ApiResponse<DemoTokenView> issue(@RequestBody DemoTokenCommand command) {
        if (command == null || command.role() == null || command.role().isBlank()) {
            throw new DomainExceptions.ValidationException("演示角色不能为空");
        }
        RoleCode role;
        try {
            role = RoleCode.valueOf(command.role().trim());
        } catch (IllegalArgumentException ex) {
            throw new DomainExceptions.ValidationException("演示角色不在允许的角色范围内");
        }
        WorkstationMode workstation;
        try {
            workstation = WorkstationMode.parseOptional(command.workstation());
        } catch (IllegalArgumentException ex) {
            throw new DomainExceptions.ValidationException("演示工作站类型不在允许范围内");
        }
        if (workstation == WorkstationMode.OUTPATIENT
                && role != RoleCode.RESIDENT && role != RoleCode.ATTENDING && role != RoleCode.CHIEF) {
            throw new DomainExceptions.ValidationException("仅医生角色可登录门诊医生站");
        }
        if (workstation == WorkstationMode.INPATIENT && role == RoleCode.PATIENT) {
            throw new DomainExceptions.ValidationException("患者角色不能登录住院工作站");
        }
        DemoIdentity identity = identity(role);
        Set<String> wardIds = identity.wardIds();
        String departmentId = identity.departmentId();
        if (workstation == WorkstationMode.OUTPATIENT) {
            wardIds = Set.of();
            departmentId = "1001";
        }
        AuthenticatedActor actor = new AuthenticatedActor(
                identity.userId(),
                identity.username(),
                Set.of(role),
                wardIds,
                departmentId,
                JwtTokenService.AUTH_SOURCE_JWT,
                Set.of(),
                workstation
        );
        String token = jwtTokenService.issueToken(actor, Duration.ofSeconds(EXPIRES_IN_SECONDS));
        return ApiResponse.ok(new DemoTokenView(
                token,
                identity.userId(),
                identity.username(),
                List.of(role.name()),
                List.copyOf(wardIds),
                departmentId,
                EXPIRES_IN_SECONDS,
                workstation == null ? null : workstation.name()
        ), TraceContext.currentTraceId());
    }

    private static DemoIdentity identity(RoleCode role) {
        return switch (role) {
            case ADMIN -> new DemoIdentity("90001", "demo_admin", Set.of(), "1001");
            case RESIDENT -> new DemoIdentity("90002", "demo_resident", Set.of("W01"), "1001");
            case ATTENDING -> new DemoIdentity("90003", "demo_attending", Set.of("W01"), "1001");
            case CHIEF -> new DemoIdentity("90004", "demo_chief", Set.of("W01"), "1001");
            case NURSE -> new DemoIdentity("90005", "demo_nurse", Set.of("W01"), "1001");
            case HEAD_NURSE -> new DemoIdentity("90006", "demo_head_nurse", Set.of("W01"), "1001");
            case QC_OFFICER -> new DemoIdentity("90007", "demo_qc", Set.of(), "1001");
            case PATIENT -> new DemoIdentity("10001", "demo_patient", Set.of(), null);
        };
    }

    public record DemoTokenCommand(String role, String workstation) {
    }

    public record DemoTokenView(
            String token,
            String userId,
            String username,
            List<String> roles,
            List<String> wardIds,
            String departmentId,
            long expiresInSeconds,
            String workstation
    ) {
    }

    private record DemoIdentity(String userId, String username, Set<String> wardIds, String departmentId) {
    }
}
