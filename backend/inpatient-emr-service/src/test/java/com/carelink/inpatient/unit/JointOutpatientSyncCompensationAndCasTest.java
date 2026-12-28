package com.carelink.inpatient.unit;

import com.carelink.inpatient.application.compensation.CompensationEnqueuer;
import com.carelink.inpatient.application.compensation.CompensationTaskService;
import com.carelink.inpatient.application.port.OutpatientPort;
import com.carelink.inpatient.application.port.OutpatientSyncCompensationPort;
import com.carelink.inpatient.application.port.OutpatientSyncRetryPort;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.integration.joint.JointOutpatientAdapter;
import com.carelink.inpatient.infrastructure.integration.joint.RegistrationInternalFeignClient;
import com.carelink.inpatient.infrastructure.integration.joint.RemoteEnvelope;
import com.carelink.inpatient.infrastructure.persistence.entity.CompensationTaskEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.CompensationTaskMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.time.Clock;
import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 必修 C-4a/4b：门诊 R020/R021/R024 同步失败落补偿（不静默假绿）+
 * 叫号队列 version CAS 防多实例丢更新。
 */
class JointOutpatientSyncCompensationAndCasTest {

    private static final LocalDate TODAY = LocalDate.now(java.time.ZoneId.of("Asia/Shanghai"));
    private JdbcTemplate jdbc;
    private RegistrationInternalFeignClient registration;
    private OutpatientSyncCompensationPort compensation;
    private JointOutpatientAdapter adapter;

    @BeforeEach
    void setUp() {
        DriverManagerDataSource ds = new DriverManagerDataSource(
                "jdbc:h2:mem:cas" + System.nanoTime() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        jdbc = new JdbcTemplate(ds);
        jdbc.execute("""
                CREATE TABLE outpatient_call_queue (
                  registration_id VARCHAR(64) NOT NULL, patient_id VARCHAR(64),
                  doctor_id VARCHAR(64) NOT NULL, department_id VARCHAR(64),
                  visit_date DATE NOT NULL, queue_no INT, status VARCHAR(32) NOT NULL,
                  checked_in_at DATETIME(3), called_at DATETIME(3), called_by VARCHAR(64),
                  call_count INT NOT NULL DEFAULT 0, skip_reason VARCHAR(255),
                  check_in_synced TINYINT NOT NULL DEFAULT 0,
                  complete_synced TINYINT NOT NULL DEFAULT 0, arrived_at DATETIME(3),
                  version BIGINT NOT NULL DEFAULT 0,
                  updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
                  PRIMARY KEY (registration_id))""");
        registration = mock(RegistrationInternalFeignClient.class);
        compensation = mock(OutpatientSyncCompensationPort.class);
        when(registration.summary(anyString(), anyString())).thenAnswer(inv ->
                new RemoteEnvelope<>(200, "ok",
                        new OutpatientPort.RegistrationSummary(inv.getArgument(0), inv.getArgument(1),
                                "3001", "10", TODAY, null, null, "RESERVED"),
                        "t", "2026-12-27T00:00:00Z"));
        when(registration.orders(any(), any(), any(), any(), any(), any(), any(), any()))
                .thenAnswer(inv -> new RemoteEnvelope<>(200, "ok",
                        new RegistrationInternalFeignClient.RegistrationOrderPage(List.of(
                                order("60001", "100060001", 1, "RESERVED"),
                                order("60002", "100060002", 2, "RESERVED")), 1, 100, 2L),
                        "t", "2026-12-27T00:00:00Z"));
        adapter = new JointOutpatientAdapter(registration, jdbc, compensation);
    }

    private static RegistrationInternalFeignClient.RegistrationOrderView order(
            String regId, String patientId, int queueNo, String status) {
        return new RegistrationInternalFeignClient.RegistrationOrderView(
                regId, patientId, "3001", "10", null, TODAY, null, null,
                queueNo, status, null, null, null, null);
    }

    private RemoteEnvelope<RegistrationInternalFeignClient.RegistrationOrderView> ok(
            RegistrationInternalFeignClient.RegistrationOrderView view) {
        return new RemoteEnvelope<>(200, "ok", view, "t", "2026-12-27T00:00:00Z");
    }

    @Test
    void checkInSyncFailureEnqueuesCompensationAndStaysUnsynced() {
        when(registration.checkInOrder(anyString(), anyString(), anyString(), any()))
                .thenThrow(new RuntimeException("余组不可用"));
        OutpatientPort.OutpatientCheckInView view = adapter.checkIn("60001", "3001", "k-ci-1");
        assertThat(view.status()).isEqualTo("CHECKED_IN"); // 本地流程不阻断
        verify(compensation).enqueueCheckInSync(eq("60001"), eq("3001"), anyString());
        Integer synced = jdbc.queryForObject(
                "SELECT check_in_synced FROM outpatient_call_queue WHERE registration_id='60001'",
                Integer.class);
        assertThat(synced).isZero(); // 未同步标记可见，不假绿
    }

    @Test
    void completeSyncFailureEnqueuesCompensation() {
        when(registration.checkInOrder(anyString(), anyString(), anyString(), any()))
                .thenReturn(ok(order("60001", "100060001", 1, "CHECKED_IN")));
        when(registration.visitCompleteOrder(anyString(), anyString(), anyString(), any()))
                .thenThrow(new RuntimeException("余组不可用"));
        adapter.checkIn("60001", "3001", "k-ci-2");
        adapter.callNext("3001", TODAY, "k-call-2");
        assertThat(adapter.completeVisit("60001", "3001", "k-done-2").status()).isEqualTo("VISITED");
        verify(compensation).enqueueVisitCompleteSync(eq("60001"), eq("3001"), anyString());
        Integer synced = jdbc.queryForObject(
                "SELECT complete_synced FROM outpatient_call_queue WHERE registration_id='60001'",
                Integer.class);
        assertThat(synced).isZero();
    }

    @Test
    void queueRefreshAndPatientTodayFailureEnqueueCompensation() {
        when(registration.orders(any(), any(), any(), any(), any(), any(), any(), any()))
                .thenThrow(new RuntimeException("R024 不可用"));
        adapter.getCallQueue("3001", TODAY);
        verify(compensation).enqueueQueueRefreshSync("3001", TODAY);
        assertThat(adapter.findTodayRegistrationByPatient("100060001")).isNull();
        verify(compensation).enqueuePatientTodaySync("100060001");
    }

    @Test
    void retryCheckInSyncThrowsWhileDownAndConvergesWhenRecovered() {
        when(registration.checkInOrder(anyString(), anyString(), anyString(), any()))
                .thenThrow(new RuntimeException("余组不可用"));
        adapter.checkIn("60001", "3001", "k-ci-3");
        // 补偿重试仍失败必须抛错，由 outbox 退避/死信
        assertThatThrownBy(() -> adapter.retryCheckInSync("60001", "3001", "90001"))
                .isInstanceOf(RuntimeException.class);
        org.mockito.Mockito.doReturn(ok(order("60001", "100060001", 1, "CHECKED_IN")))
                .when(registration).checkInOrder(anyString(), anyString(), anyString(), any());
        adapter.retryCheckInSync("60001", "3001", "90001");
        Integer synced = jdbc.queryForObject(
                "SELECT check_in_synced FROM outpatient_call_queue WHERE registration_id='60001'",
                Integer.class);
        assertThat(synced).isEqualTo(1);
        // 已同步后重试幂等直接返回，不再调 R020
        adapter.retryCheckInSync("60001", "3001", "90001");
    }

    @Test
    void enqueuerWritesOutpatientSyncTaskWithDedupeKey() {
        CompensationTaskMapper mapper = mock(CompensationTaskMapper.class);
        CompensationEnqueuer enqueuer = new CompensationEnqueuer(mapper, new ObjectMapper(), Clock.systemUTC());
        enqueuer.enqueueCheckInSync("60001", "3001", "90001");
        ArgumentCaptor<CompensationTaskEntity> captor = ArgumentCaptor.forClass(CompensationTaskEntity.class);
        verify(mapper).insert(captor.capture());
        CompensationTaskEntity task = captor.getValue();
        assertThat(task.getTaskType()).isEqualTo(CompensationEnqueuer.OUTPATIENT_CHECK_IN_SYNC);
        assertThat(task.getDedupeKey()).isEqualTo("outpatient-check-in-sync:60001");
        assertThat(task.getStatus()).isEqualTo("PENDING");
        assertThat(task.getPayloadJson()).contains("\"registrationId\":\"60001\"")
                .contains("\"actorUserId\":\"90001\"");
    }

    @Test
    void compensationExecutorDispatchesOutpatientSyncRetry() {
        // 纯单测无 Spring/MyBatis 上下文，手动初始化 lambda 列缓存（全量跑时由上下文完成）
        com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(
                new org.apache.ibatis.builder.MapperBuilderAssistant(
                        new com.baomidou.mybatisplus.core.MybatisConfiguration(), ""),
                CompensationTaskEntity.class);
        CompensationTaskMapper taskMapper = mock(CompensationTaskMapper.class);
        CompensationTaskEntity task = new CompensationTaskEntity();
        task.setId(1L);
        task.setVersion(0);
        task.setAttempts(0);
        task.setStatus("PENDING");
        task.setTaskType(CompensationEnqueuer.OUTPATIENT_VISIT_COMPLETE_SYNC);
        task.setDedupeKey("outpatient-visit-complete-sync:60001");
        task.setPayloadJson("{\"registrationId\":\"60001\",\"doctorId\":\"3001\",\"actorUserId\":\"90001\"}");
        when(taskMapper.selectList(any())).thenReturn(List.of(task));
        when(taskMapper.update(any(), any())).thenReturn(1);
        OutpatientSyncRetryPort retry = mock(OutpatientSyncRetryPort.class);
        @SuppressWarnings("unchecked")
        ObjectProvider<OutpatientSyncRetryPort> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(retry);
        CompensationTaskService service = new CompensationTaskService(
                taskMapper, mock(CompensationEnqueuer.class), null, null, null, null,
                null, null, null, null, new ObjectMapper(), Clock.systemUTC(), provider);
        assertThat(service.retryPending(10)).isEqualTo(1);
        verify(retry).retryVisitCompleteSync("60001", "3001", "90001");
    }

    @Test
    void staleInstanceDoesNotOverwriteNewerQueueState() {
        when(registration.checkInOrder(anyString(), anyString(), anyString(), any()))
                .thenReturn(ok(order("60001", "100060001", 1, "CHECKED_IN")));
        adapter.checkIn("60001", "3001", "k-ci-4");
        adapter.callNext("3001", TODAY, "k-call-4"); // IN_PROGRESS callCount=1
        // 另一实例/终端已重呼多次并落库（version 前进、call_count=5）
        jdbc.update("UPDATE outpatient_call_queue SET call_count=5, version=version+10 "
                + "WHERE registration_id='60001'");
        // 本实例内存仍是 callCount=1 的旧状态；过号时必须以库为准，不覆盖 call_count
        OutpatientPort.OutpatientCallView skipped = adapter.skipPatient("60001", "3001", "过号", "k-skip-4");
        assertThat(skipped.status()).isEqualTo("SKIPPED");
        Integer callCount = jdbc.queryForObject(
                "SELECT call_count FROM outpatient_call_queue WHERE registration_id='60001'", Integer.class);
        assertThat(callCount).isEqualTo(5);
    }

    @Test
    void concurrentRecallAcrossInstancesNeverLosesIncrement() throws Exception {
        when(registration.checkInOrder(anyString(), anyString(), anyString(), any()))
                .thenReturn(ok(order("60001", "100060001", 1, "CHECKED_IN")));
        adapter.checkIn("60001", "3001", "k-ci-5");
        adapter.callNext("3001", TODAY, "k-call-5"); // callCount=1
        JointOutpatientAdapter other = new JointOutpatientAdapter(registration, jdbc, compensation);
        int threads = 8;
        AtomicInteger successes = new AtomicInteger();
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        for (int i = 0; i < threads; i++) {
            JointOutpatientAdapter instance = i % 2 == 0 ? adapter : other;
            String key = "k-recall-" + i;
            pool.submit(() -> {
                start.await();
                try {
                    instance.callPatient("60001", "3001", key);
                    successes.incrementAndGet();
                } catch (DomainExceptions.StateConflictException expected) {
                    // CAS 冲突报错不覆盖，属预期
                }
                return null;
            });
        }
        start.countDown();
        pool.shutdown();
        assertThat(pool.awaitTermination(30, TimeUnit.SECONDS)).isTrue();
        Integer callCount = jdbc.queryForObject(
                "SELECT call_count FROM outpatient_call_queue WHERE registration_id='60001'", Integer.class);
        // 每次成功重呼恰好 +1，冲突不写入：最终计数与成功数严格一致，无丢更新
        assertThat(callCount).isEqualTo(1 + successes.get());
        assertThat(successes.get()).isPositive();
    }
}
