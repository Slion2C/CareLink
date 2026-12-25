package com.carelink.inpatient.infrastructure.integration.port;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;

/**
 * 挂号来源防腐层，对接 R026、R035，以及 v2.0 门诊签到叫号 N-01～05。
 * 急诊或院内申请没有挂号单时不调用本端口。sourceRegistrationId 不能代替 sourceVisitId。
 */
public interface OutpatientPort {

    /** R026：错配以 valid=false 为准，不依赖 status 取值。 */
    VisitValidity isVisitValid(String registrationId, String patientId, LocalDate visitDate);

    /** R035：patientId 必填（joint 模式本地校验）；本地 stub 为演示反查保留可选。 */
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

    /**
     * N-07 过号恢复：SKIPPED → CHECKED_IN 回到候诊队列。
     * 口径：排到当前候诊队尾（新 queueNo = 同医生当日现有最大 queueNo + 1，
     * 无其他候诊时保留原号），避免插队影响已候诊患者；恢复后由医生叫号/重呼。
     * 本地队列状态机实现，余组无对应接口，不同步（挂号本身仍为已签到）。
     */
    default OutpatientCallView restoreSkipped(String registrationId, String doctorId, String idempotencyKey) {
        throw new UnsupportedOperationException("当前适配器未实现过号恢复");
    }

    /**
     * N-06 完成接诊：本地置 VISITED 释放叫号位，joint 同步余组 R021，
     * 同步失败降级本地不阻断；重复调用幂等并重试未成功的同步。
     */
    default OutpatientCallView completeVisit(String registrationId, String doctorId, String idempotencyKey) {
        throw new UnsupportedOperationException("当前适配器未实现完成接诊");
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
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

    @JsonIgnoreProperties(ignoreUnknown = true)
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
            List<OutpatientCallView> waiting,
            List<OutpatientCallView> skipped
    ) {
        public OutpatientCallQueueView {
            waiting = waiting == null ? List.of() : List.copyOf(waiting);
            skipped = skipped == null ? List.of() : List.copyOf(skipped);
        }

        /** 兼容旧构造：无过号列表时 skipped 为空。 */
        public OutpatientCallQueueView(
                String doctorId,
                LocalDate visitDate,
                OutpatientCallView currentCall,
                List<OutpatientCallView> waiting
        ) {
            this(doctorId, visitDate, currentCall, waiting, List.of());
        }
    }
}
