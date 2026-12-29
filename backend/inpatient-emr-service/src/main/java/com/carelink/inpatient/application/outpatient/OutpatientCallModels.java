package com.carelink.inpatient.application.outpatient;

import com.carelink.inpatient.application.port.OutpatientPort;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;

/**
 * 门诊签到与候诊叫号应用层 DTO 集合，字段顺序/名称/类型与 Port 视图保持一致。
 */
public final class OutpatientCallModels {

    private OutpatientCallModels() {
    }

    public record RegistrationSummaryDto(
            String registrationId,
            String patientId,
            String doctorId,
            String departmentId,
            LocalDate visitDate,
            String startTime,
            String endTime,
            String status,
            String payerUserId
    ) {
        public static RegistrationSummaryDto from(OutpatientPort.RegistrationSummary view) {
            if (view == null) {
                return null;
            }
            return new RegistrationSummaryDto(
                    view.registrationId(),
                    view.patientId(),
                    view.doctorId(),
                    view.departmentId(),
                    view.visitDate(),
                    view.startTime(),
                    view.endTime(),
                    view.status(),
                    view.userId()
            );
        }
    }

    /** 付款账号自动填入结果：payerUserId 为空表示余组未提供且无历史记录，需手填。 */
    public record PayerAccountDto(String patientId, String registrationId, String payerUserId, String source) {
    }

    public record OutpatientCheckInDto(
            String registrationId,
            String patientId,
            String doctorId,
            String departmentId,
            LocalDate visitDate,
            Integer queueNo,
            String status,
            OffsetDateTime checkedInAt,
            String patientName
    ) {
        public static OutpatientCheckInDto from(OutpatientPort.OutpatientCheckInView view) {
            if (view == null) {
                return null;
            }
            return new OutpatientCheckInDto(
                    view.registrationId(),
                    view.patientId(),
                    view.doctorId(),
                    view.departmentId(),
                    view.visitDate(),
                    view.queueNo(),
                    view.status(),
                    view.checkedInAt(),
                    view.patientName()
            );
        }

        public OutpatientCheckInDto withPatientName(String name) {
            return new OutpatientCheckInDto(
                    registrationId, patientId, doctorId, departmentId,
                    visitDate, queueNo, status, checkedInAt, name);
        }
    }

    public record OutpatientCallDto(
            String registrationId,
            String patientId,
            String doctorId,
            String departmentId,
            LocalDate visitDate,
            Integer queueNo,
            String status,
            OffsetDateTime calledAt,
            String calledBy,
            int callCount,
            String skipReason,
            OffsetDateTime arrivedAt,
            String patientName
    ) {
        public static OutpatientCallDto from(OutpatientPort.OutpatientCallView view) {
            if (view == null) {
                return null;
            }
            return new OutpatientCallDto(
                    view.registrationId(),
                    view.patientId(),
                    view.doctorId(),
                    view.departmentId(),
                    view.visitDate(),
                    view.queueNo(),
                    view.status(),
                    view.calledAt(),
                    view.calledBy(),
                    view.callCount(),
                    view.skipReason(),
                    view.arrivedAt(),
                    view.patientName()
            );
        }

        public OutpatientCallDto withPatientName(String name) {
            return new OutpatientCallDto(
                    registrationId, patientId, doctorId, departmentId,
                    visitDate, queueNo, status, calledAt, calledBy, callCount,
                    skipReason, arrivedAt, name);
        }
    }

    public record OutpatientCallQueueDto(
            String doctorId,
            LocalDate visitDate,
            OutpatientCallDto currentCall,
            List<OutpatientCallDto> waiting,
            List<OutpatientCallDto> skipped
    ) {
        public OutpatientCallQueueDto {
            waiting = waiting == null ? List.of() : List.copyOf(waiting);
            skipped = skipped == null ? List.of() : List.copyOf(skipped);
        }

        public static OutpatientCallQueueDto from(OutpatientPort.OutpatientCallQueueView view) {
            if (view == null) {
                return null;
            }
            List<OutpatientCallDto> waiting = view.waiting() == null
                    ? List.of()
                    : view.waiting().stream().map(OutpatientCallDto::from).toList();
            List<OutpatientCallDto> skipped = view.skipped() == null
                    ? List.of()
                    : view.skipped().stream().map(OutpatientCallDto::from).toList();
            return new OutpatientCallQueueDto(
                    view.doctorId(),
                    view.visitDate(),
                    OutpatientCallDto.from(view.currentCall()),
                    waiting,
                    skipped
            );
        }
    }
}
