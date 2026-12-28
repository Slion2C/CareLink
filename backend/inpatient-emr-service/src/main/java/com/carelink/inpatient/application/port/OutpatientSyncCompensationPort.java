package com.carelink.inpatient.application.port;

import java.time.LocalDate;

/**
 * 门诊出站同步失败补偿入队端口（joint 模式）：R020 签到 / R021 完成就诊 /
 * R024 队列刷新同步余组失败时不再静默降级假绿，落通用补偿 outbox
 * （compensation_task）由扫描器指数退避重试，超限转死信告警。
 * 实现见 CompensationEnqueuer；入队失败只打日志不抛错，不盖住主流程结果。
 */
public interface OutpatientSyncCompensationPort {

    /** R020 签到同步失败入队；actorUserId 为出站 X-Actor-User-Id，重试时原样带上。 */
    void enqueueCheckInSync(String registrationId, String doctorId, String actorUserId);

    /** R021 完成就诊同步失败入队。 */
    void enqueueVisitCompleteSync(String registrationId, String doctorId, String actorUserId);

    /** R024 按医生刷新候诊队列失败入队（重试重新拉取并种子本地队列）。 */
    void enqueueQueueRefreshSync(String doctorId, LocalDate visitDate);

    /** R024 按患者查今日挂号失败入队（重试重新拉取并种子本地队列）。 */
    void enqueuePatientTodaySync(String patientId);
}
