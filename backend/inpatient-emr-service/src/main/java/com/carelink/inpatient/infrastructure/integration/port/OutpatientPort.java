package com.carelink.inpatient.infrastructure.integration.port;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;

/**
 * 挂号来源防腐层，对接 R026、R035，以及 v2.0 门诊签到叫号 N-01～05。
 * 急诊或院内申请没有挂号单时不调用本端口。sourceRegistrationId 不能代替 sourceVisitId。
 */
public interface OutpatientPort {

    VisitValidity isVisitValid(String registrationId, String patientId, LocalDate visitDate);

    RegistrationSummary getRegistrationSummary(String registrationId, String patientId);

    /** 按患者查今日门诊挂号（入院申请自动带入）；无则返回 null。 */
    default RegistrationSummary findTodayRegistrationByPatient(String patientId) {
        return null;
    }

    /** N-01 门诊签到（医生代办） */
    OutpatientCheckInView checkIn(String registrationId, String doctorId, String idempotencyKey);

    /** N-02 当前医生候诊队列 */
    OutpatientCallQueueView getCallQueue(String doctorId, LocalDate visitDate);

    /** N-03 叫下一位；无候诊返回 null */
    OutpatientCallView callNext(String doctorId, LocalDate visitDate, String idempotencyKey);

    /** N-04 指定患者叫号/重呼 */
    OutpatientCallView callPatient(String registrationId, String doctorId, String idempotencyKey);

    /** N-05 过号跳过 */
    OutpatientCallView skipPatient(String registrationId, String doctorId, String reason, String idempotencyKey);

    record VisitValidity(
            boolean valid,
            String registrationId,
            String patientId,
            String doctorId,
            String departmentId,
            LocalDate visitDate,
            String slotId,
            String status
    ) {
    }

    record RegistrationSummary(
            String registrationId,
            String patientId,
            String doctorId,
            String departmentId,
            LocalDate visitDate,
            String startTime,
            String endTime,
            String status
    ) {
    }

    record OutpatientCheckInView(
            String registrationId,
            String patientId,
            String doctorId,
            String departmentId,
            LocalDate visitDate,
            Integer queueNo,
            String status,
            OffsetDateTime checkedInAt
    ) {
    }

    record OutpatientCallView(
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
            String skipReason
    ) {
    }

    record OutpatientCallQueueView(
            String doctorId,
            LocalDate visitDate,
            OutpatientCallView currentCall,
            List<OutpatientCallView> waiting
    ) {
        public OutpatientCallQueueView {
            waiting = waiting == null ? List.of() : List.copyOf(waiting);
        }
    }
}
