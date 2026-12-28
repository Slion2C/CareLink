package com.carelink.inpatient.application.port;

import java.time.LocalDate;

/**
 * 门诊出站同步补偿重试端口：由 joint 模式 JointOutpatientAdapter 实现，
 * 供通用补偿 outbox 执行器（CompensationTaskService）回调。
 * 同步仍失败时必须抛 RuntimeException，由执行器记录退避/死信，
 * 不得吞错假装成功；本地已同步（幂等收敛）时直接返回。
 * local-stub 模式无此 Bean，执行器取不到时按失败处理转退避/死信可见。
 */
public interface OutpatientSyncRetryPort {

    void retryCheckInSync(String registrationId, String doctorId, String actorUserId);

    void retryVisitCompleteSync(String registrationId, String doctorId, String actorUserId);

    void retryQueueRefreshSync(String doctorId, LocalDate visitDate);

    void retryPatientTodaySync(String patientId);
}
