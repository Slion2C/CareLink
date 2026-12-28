package com.carelink.inpatient.application.compensation;

import com.carelink.inpatient.application.ai.AiGenerationService;
import com.carelink.inpatient.application.discharge.ChargeSettlementSubmitService;
import com.carelink.inpatient.application.emr.TreatmentPlanSyncService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * 部分失败补偿扫描：处理计划同步 outbox 重试、AI 生成队列重启恢复、
 * 结算 SETTLING 卡死恢复、通用补偿 outbox（归档上传/退款/通知）重试与
 * 存量卡死行补落单、死信告警。启动后先扫一轮（重启恢复），其后定时扫描。
 *
 * <p>默认关闭（{@code carelink.compensation.enabled}），生产配置开启；
 * 测试档不开启，避免扫描干扰用例数据。各恢复动作本身幂等
 * （dedupeKey/CAS 接管/原批次号建单/原幂等键），多实例并发扫描安全。</p>
 */
@Component
@EnableScheduling
public class CompensationRecoveryScanner {

    private static final Logger log = LoggerFactory.getLogger(CompensationRecoveryScanner.class);

    private final TreatmentPlanSyncService treatmentPlanSync;
    private final AiGenerationService aiGeneration;
    private final ChargeSettlementSubmitService settlementSubmit;
    private final CompensationTaskService compensationTasks;
    private final boolean enabled;
    private final Duration aiQueuedTimeout;
    private final Duration aiRunningTimeout;
    private final Duration settlingStaleAfter;

    public CompensationRecoveryScanner(
            TreatmentPlanSyncService treatmentPlanSync,
            AiGenerationService aiGeneration,
            ChargeSettlementSubmitService settlementSubmit,
            CompensationTaskService compensationTasks,
            @Value("${carelink.compensation.enabled:false}") boolean enabled,
            @Value("${carelink.compensation.ai-queued-timeout-minutes:5}") long aiQueuedTimeoutMinutes,
            @Value("${carelink.compensation.ai-running-timeout-minutes:15}") long aiRunningTimeoutMinutes,
            @Value("${carelink.compensation.settling-stale-minutes:10}") long settlingStaleMinutes
    ) {
        this.treatmentPlanSync = treatmentPlanSync;
        this.aiGeneration = aiGeneration;
        this.settlementSubmit = settlementSubmit;
        this.compensationTasks = compensationTasks;
        this.enabled = enabled;
        this.aiQueuedTimeout = Duration.ofMinutes(Math.max(1, aiQueuedTimeoutMinutes));
        this.aiRunningTimeout = Duration.ofMinutes(Math.max(1, aiRunningTimeoutMinutes));
        this.settlingStaleAfter = Duration.ofMinutes(Math.max(1, settlingStaleMinutes));
    }

    @EventListener(ApplicationReadyEvent.class)
    public void recoverOnStartup() {
        scan();
    }

    @Scheduled(
            fixedDelayString = "${carelink.compensation.scan-delay-ms:60000}",
            initialDelayString = "${carelink.compensation.scan-initial-delay-ms:60000}")
    public void scanPeriodically() {
        scan();
    }

    /** 单轮扫描（供启动/定时调用与单测直调）；任一类失败不阻断其他类。 */
    public void scan() {
        if (!enabled) {
            return;
        }
        runQuietly("处理计划同步重试", () -> treatmentPlanSync.retryPending(100));
        runQuietly("AI 生成队列恢复",
                () -> aiGeneration.recoverStaleGenerations(aiQueuedTimeout, aiRunningTimeout, 50));
        runQuietly("结算 SETTLING 恢复",
                () -> settlementSubmit.recoverStaleSettling(settlingStaleAfter, 50));
        // 归档/退款/叫号队列未同步存量卡死行补落单后统一走 outbox 指数退避重试。
        runQuietly("归档/退款/叫号同步存量恢复落单",
                () -> compensationTasks.enqueueStaleRecoveries(settlingStaleAfter, 50));
        runQuietly("通用补偿重试（归档/退款/通知）",
                () -> compensationTasks.retryPending(100));
        alertDeadLetters();
    }

    /** 死信告警：存在 FAILED 补偿任务时每轮 error 日志，供日志告警规则抓取。 */
    private void alertDeadLetters() {
        try {
            long dead = compensationTasks.deadLetterCount();
            if (dead > 0) {
                log.error("补偿死信告警：{} 条补偿任务已超重试上限待人工核查"
                        + "（compensation_task status=FAILED，管理员经死信复活入口处理）", dead);
            }
        } catch (RuntimeException ex) {
            log.warn("补偿死信计数失败: {}", ex.getMessage());
        }
    }

    private void runQuietly(String label, java.util.function.IntSupplier action) {
        try {
            int recovered = action.getAsInt();
            if (recovered > 0) {
                log.info("补偿扫描{}完成: {} 条", label, recovered);
            }
        } catch (RuntimeException ex) {
            log.warn("补偿扫描{}失败，下轮重试: {}", label, ex.getMessage());
        }
    }
}
