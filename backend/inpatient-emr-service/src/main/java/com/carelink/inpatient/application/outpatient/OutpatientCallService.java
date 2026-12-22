package com.carelink.inpatient.application.outpatient;

import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.idempotency.IdempotencyGuard;
import com.carelink.inpatient.infrastructure.integration.port.OutpatientPort;
import com.carelink.inpatient.infrastructure.integration.port.OutpatientPort.OutpatientCallQueueView;
import com.carelink.inpatient.infrastructure.integration.port.OutpatientPort.OutpatientCallView;
import com.carelink.inpatient.infrastructure.integration.port.OutpatientPort.OutpatientCheckInView;
import com.carelink.inpatient.infrastructure.integration.port.StaffPort;
import com.carelink.inpatient.infrastructure.security.ActorContext;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;

/**
 * 门诊签到与候诊叫号 N-01～N-05。
 */
@Service
public class OutpatientCallService {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final RoleCode[] DOCTOR_ROLES = {
            RoleCode.RESIDENT, RoleCode.ATTENDING, RoleCode.CHIEF
    };

    private final OutpatientPort outpatientPort;
    private final StaffPort staffPort;
    private final IdempotencyGuard idempotencyGuard;
    private final Clock clock;

    public OutpatientCallService(
            OutpatientPort outpatientPort,
            StaffPort staffPort,
            IdempotencyGuard idempotencyGuard,
            Clock clock
    ) {
        this.outpatientPort = outpatientPort;
        this.staffPort = staffPort;
        this.idempotencyGuard = idempotencyGuard;
        this.clock = clock;
    }

    public OutpatientCheckInView checkIn(String registrationId, String idempotencyKey) {
        AuthenticatedActor actor = ActorContext.requireRole(DOCTOR_ROLES);
        String doctorId = requireDoctorId(actor);
        String body = canonical("N-01", doctorId, registrationId == null ? "" : registrationId.trim());
        return idempotencyGuard.execute(actor.userId(), "N-01", idempotencyKey, body, () -> {
            String regId = required(registrationId, "挂号单编号");
            return outpatientPort.checkIn(regId, doctorId, idempotencyKey);
        });
    }

    public OutpatientCallQueueView getCallQueue(String visitDate) {
        AuthenticatedActor actor = ActorContext.requireRole(DOCTOR_ROLES);
        String doctorId = requireDoctorId(actor);
        LocalDate date = parseVisitDate(visitDate);
        return outpatientPort.getCallQueue(doctorId, date);
    }

    public OutpatientCallView callNext(String visitDate, String idempotencyKey) {
        AuthenticatedActor actor = ActorContext.requireRole(DOCTOR_ROLES);
        String doctorId = requireDoctorId(actor);
        String rawDate = visitDate == null ? "" : visitDate.trim();
        String body = canonical("N-03", doctorId, rawDate);
        return idempotencyGuard.execute(actor.userId(), "N-03", idempotencyKey, body, () -> {
            LocalDate date = parseVisitDate(visitDate);
            return outpatientPort.callNext(doctorId, date, idempotencyKey);
        });
    }

    public OutpatientCallView callPatient(String registrationId, String idempotencyKey) {
        AuthenticatedActor actor = ActorContext.requireRole(DOCTOR_ROLES);
        String doctorId = requireDoctorId(actor);
        String body = canonical("N-04", doctorId, registrationId == null ? "" : registrationId.trim());
        return idempotencyGuard.execute(actor.userId(), "N-04", idempotencyKey, body, () -> {
            String regId = required(registrationId, "挂号单编号");
            return outpatientPort.callPatient(regId, doctorId, idempotencyKey);
        });
    }

    public OutpatientCallView skipPatient(String registrationId, String reason, String idempotencyKey) {
        AuthenticatedActor actor = ActorContext.requireRole(DOCTOR_ROLES);
        String doctorId = requireDoctorId(actor);
        String rawReason = reason == null ? "" : reason.trim();
        String body = canonical("N-05", doctorId,
                registrationId == null ? "" : registrationId.trim(), rawReason);
        return idempotencyGuard.execute(actor.userId(), "N-05", idempotencyKey, body, () -> {
            String regId = required(registrationId, "挂号单编号");
            return outpatientPort.skipPatient(regId, doctorId, rawReason.isEmpty() ? null : rawReason, idempotencyKey);
        });
    }

    private String requireDoctorId(AuthenticatedActor actor) {
        StaffPort.DoctorIdentity identity;
        try {
            identity = staffPort.getDoctorByUser(actor.userId());
        } catch (DomainExceptions.ResourceNotFoundException
                 | DomainExceptions.AccessDeniedForResourceException ex) {
            throw new DomainExceptions.AccessDeniedForResourceException("当前账号没有可用的医生档案");
        } catch (DomainExceptions.ExternalServiceException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            throw new DomainExceptions.AccessDeniedForResourceException("当前账号没有可用的医生档案");
        }
        if (identity == null || identity.doctorId() == null || identity.doctorId().isBlank()
                || !"ACTIVE".equals(identity.status())) {
            throw new DomainExceptions.AccessDeniedForResourceException("当前医生未启用");
        }
        return identity.doctorId().trim();
    }

    private LocalDate parseVisitDate(String visitDate) {
        if (visitDate == null || visitDate.isBlank()) {
            return LocalDate.now(clock.withZone(SHANGHAI));
        }
        try {
            return LocalDate.parse(visitDate.trim());
        } catch (DateTimeParseException ex) {
            throw new DomainExceptions.ValidationException("visitDate 格式必须为 YYYY-MM-DD");
        }
    }

    private static String required(String value, String label) {
        if (value == null || value.isBlank()) {
            throw new DomainExceptions.ValidationException(label + "不能为空");
        }
        return value.trim();
    }

    private static String canonical(String operation, String doctorId, String... parts) {
        StringBuilder builder = new StringBuilder(operation).append('|').append(doctorId);
        for (String part : parts) {
            builder.append('|').append(part == null ? "" : part);
        }
        return builder.toString();
    }
}
