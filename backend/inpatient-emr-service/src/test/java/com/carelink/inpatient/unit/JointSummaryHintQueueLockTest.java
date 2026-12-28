package com.carelink.inpatient.unit;

import com.carelink.inpatient.application.outpatient.OutpatientCallService;
import com.carelink.inpatient.application.port.OutpatientPort;
import com.carelink.inpatient.application.port.StaffPort;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.idempotency.IdempotencyGuard;
import com.carelink.inpatient.infrastructure.integration.joint.JointOutpatientAdapter;
import com.carelink.inpatient.infrastructure.integration.joint.RegistrationInternalFeignClient;
import com.carelink.inpatient.infrastructure.integration.joint.RemoteEnvelope;
import com.carelink.inpatient.infrastructure.security.ActorAuthenticationToken;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.core.context.SecurityContextHolder;

import java.time.Clock;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 联调必修 1/5：summary patientId 经医生今日订单兜底（首次签到不断链）+
 * 医生-日 DB 锁行保 callNext/restore 跨实例不变量 + GET 刷新只写变更行。
 */
class JointSummaryHintQueueLockTest {

    private static final LocalDate TODAY = LocalDate.now(java.time.ZoneId.of("Asia/Shanghai"));
    private JdbcTemplate jdbc;
    private RegistrationInternalFeignClient registration;
    private JointOutpatientAdapter adapter;
    private final AtomicReference<List<RegistrationInternalFeignClient.RegistrationOrderView>> orders =
            new AtomicReference<>();

    @BeforeEach
    void setUp() {
        DriverManagerDataSource ds = new DriverManagerDataSource(
                "jdbc:h2:mem:lock" + System.nanoTime()
                        + ";MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000", "sa", "");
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
        jdbc.execute("""
                CREATE TABLE outpatient_doctor_day_lock (
                  doctor_id VARCHAR(64) NOT NULL, visit_date DATE NOT NULL,
                  updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
                  PRIMARY KEY (doctor_id, visit_date))""");
        registration = mock(RegistrationInternalFeignClient.class);
        orders.set(List.of(
                order("60001", "100060001", 1, "RESERVED"),
                order("60002", "100060002", 2, "RESERVED"),
                order("60003", "100060003", 3, "RESERVED")));
        when(registration.orders(any(), any(), any(), any(), any(), any(), any(), any()))
                .thenAnswer(inv -> {
                    String doctorId = inv.getArgument(1);
                    List<RegistrationInternalFeignClient.RegistrationOrderView> items =
                            doctorId == null || "3001".equals(doctorId) ? orders.get() : List.of();
                    return new RemoteEnvelope<>(200, "ok",
                            new RegistrationInternalFeignClient.RegistrationOrderPage(
                                    items, 1, 100, (long) items.size()),
                            "t", "2026-12-28T00:00:00Z");
                });
        when(registration.summary(anyString(), anyString())).thenAnswer(inv ->
                new RemoteEnvelope<>(200, "ok",
                        new OutpatientPort.RegistrationSummary(inv.getArgument(0), inv.getArgument(1),
                                "3001", "10", TODAY, null, null, "RESERVED"),
                        "t", "2026-12-28T00:00:00Z"));
        when(registration.checkInOrder(anyString(), anyString(), anyString(), any()))
                .thenAnswer(inv -> new RemoteEnvelope<>(200, "ok",
                        order(inv.getArgument(0), "1000" + inv.getArgument(0), 1, "CHECKED_IN"),
                        "t", "2026-12-28T00:00:00Z"));
        adapter = new JointOutpatientAdapter(registration, jdbc, null);
    }

    @AfterEach
    void clearActor() {
        SecurityContextHolder.clearContext();
    }

    private static RegistrationInternalFeignClient.RegistrationOrderView order(
            String regId, String patientId, int queueNo, String status) {
        return new RegistrationInternalFeignClient.RegistrationOrderView(
                regId, patientId, "3001", "10", null, TODAY, null, null,
                queueNo, status, null, null, null, null);
    }

    private static void loginAs(String userId, RoleCode... roles) {
        SecurityContextHolder.getContext().setAuthentication(new ActorAuthenticationToken(
                new AuthenticatedActor(userId, "u" + userId, Set.of(roles), Set.of(), "10", "JWT")));
    }

    @Test
    void summaryWithoutPatientIdResolvesViaDoctorTodayOrders() {
        // 本地无任何记录（首次签到前资格校验）：医生提示 → R024 解析 patientId → R035
        OutpatientPort.RegistrationSummary summary =
                adapter.getRegistrationSummary("60001", null, "3001");
        assertThat(summary.patientId()).isEqualTo("100060001");
        assertThat(summary.doctorId()).isEqualTo("3001");
        verify(registration).summary("60001", "100060001");
    }

    @Test
    void summaryTwoArgFallsBackToCurrentActorAsDoctorHint() {
        loginAs("3001", RoleCode.DOCTOR);
        assertThat(adapter.getRegistrationSummary("60002", null).patientId())
                .isEqualTo("100060002");
        verify(registration).summary("60002", "100060002");
    }

    @Test
    void summaryWithUnknownDoctorHintStillFailsClosed() {
        assertThatThrownBy(() -> adapter.getRegistrationSummary("60001", null, "9999"))
                .isInstanceOf(DomainExceptions.ValidationException.class)
                .hasMessageContaining("patientId");
    }

    @Test
    void outpatientCallServicePassesDoctorHintForFirstCheckIn() {
        OutpatientPort port = mock(OutpatientPort.class);
        StaffPort staff = mock(StaffPort.class);
        IdempotencyGuard guard = mock(IdempotencyGuard.class);
        when(staff.getDoctorByUser("90001")).thenReturn(new StaffPort.DoctorIdentity("3001", "ACTIVE"));
        when(port.getRegistrationSummary(eq("60001"), isNull(), eq("3001")))
                .thenReturn(new OutpatientPort.RegistrationSummary(
                        "60001", "100060001", "3001", "10", TODAY, null, null, "RESERVED"));
        when(port.checkIn("60001", "3001", "k-first")).thenReturn(
                new OutpatientPort.OutpatientCheckInView(
                        "60001", "100060001", "3001", "10", TODAY, 1, "CHECKED_IN", null));
        when(guard.execute(anyString(), anyString(), anyString(), anyString(), any()))
                .thenAnswer(inv -> ((Supplier<?>) inv.getArgument(4)).get());
        loginAs("90001", RoleCode.DOCTOR);
        OutpatientCallService service =
                new OutpatientCallService(port, staff, guard, Clock.systemUTC());
        assertThat(service.checkIn("60001", "k-first").status()).isEqualTo("CHECKED_IN");
        verify(port).getRegistrationSummary("60001", null, "3001");
    }

    @Test
    void concurrentCallNextAcrossInstancesKeepsSingleInProgress() throws Exception {
        adapter.checkIn("60001", "3001", "k-ci-a");
        adapter.checkIn("60002", "3001", "k-ci-b");
        JointOutpatientAdapter other = new JointOutpatientAdapter(registration, jdbc, null);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        Future<String> first = pool.submit(() -> callNextOutcome(adapter, "k-next-a", start));
        Future<String> second = pool.submit(() -> callNextOutcome(other, "k-next-b", start));
        start.countDown();
        List<String> outcomes = List.of(first.get(30, TimeUnit.SECONDS), second.get(30, TimeUnit.SECONDS));
        pool.shutdown();
        assertThat(outcomes).containsExactlyInAnyOrder("OK", "CONFLICT");
        Integer inProgress = jdbc.queryForObject(
                "SELECT COUNT(*) FROM outpatient_call_queue WHERE doctor_id='3001' AND status='IN_PROGRESS'",
                Integer.class);
        assertThat(inProgress).isEqualTo(1);
    }

    private static String callNextOutcome(JointOutpatientAdapter instance, String key,
                                          CountDownLatch start) throws Exception {
        start.await();
        try {
            instance.callNext("3001", TODAY, key);
            return "OK";
        } catch (DomainExceptions.StateConflictException expected) {
            return "CONFLICT";
        }
    }

    @Test
    void concurrentRestoreSkippedAcrossInstancesNeverCollidesQueueNo() throws Exception {
        adapter.checkIn("60001", "3001", "k-ci-1");
        adapter.checkIn("60002", "3001", "k-ci-2");
        adapter.checkIn("60003", "3001", "k-ci-3");
        adapter.skipPatient("60001", "3001", "过号", "k-skip-1");
        adapter.skipPatient("60002", "3001", "过号", "k-skip-2");
        adapter.skipPatient("60003", "3001", "过号", "k-skip-3");
        JointOutpatientAdapter other = new JointOutpatientAdapter(registration, jdbc, null);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        Future<Integer> first = pool.submit(() -> {
            start.await();
            return adapter.restoreSkipped("60002", "3001", "k-restore-a").queueNo();
        });
        Future<Integer> second = pool.submit(() -> {
            start.await();
            return other.restoreSkipped("60003", "3001", "k-restore-b").queueNo();
        });
        start.countDown();
        List<Integer> queueNos = List.of(first.get(30, TimeUnit.SECONDS), second.get(30, TimeUnit.SECONDS));
        pool.shutdown();
        // 原号 1/2/3 均过号：先恢复者取其他最大号+1（恢复 60003 得 3、恢复 60002 得 4，
        // 反之先 60002 得 4、后 60003 得 5），跨实例串行化后两号必不撞且保持恢复先后序
        assertThat(queueNos).doesNotHaveDuplicates();
        assertThat(List.of(3, 4).equals(queueNos.stream().sorted().toList())
                || List.of(4, 5).equals(queueNos.stream().sorted().toList())).isTrue();
        List<Integer> persisted = jdbc.queryForList(
                "SELECT queue_no FROM outpatient_call_queue WHERE status='CHECKED_IN' ORDER BY queue_no",
                Integer.class);
        assertThat(persisted).containsExactlyElementsOf(queueNos.stream().sorted().toList());
    }

    @Test
    void queueRefreshPersistsOnlyChangedRows() {
        adapter.getCallQueue("3001", TODAY);
        assertThat(versions()).containsExactly(0L, 0L, 0L);
        // 远程无变化的重复 GET 刷新：不逐行 persist，version 不涨
        adapter.getCallQueue("3001", TODAY);
        adapter.getCallQueue("3001", TODAY);
        assertThat(versions()).containsExactly(0L, 0L, 0L);
        // 仅 60001 远程状态变化：只写该行
        orders.set(List.of(
                order("60001", "100060001", 1, "CHECKED_IN"),
                order("60002", "100060002", 2, "RESERVED"),
                order("60003", "100060003", 3, "RESERVED")));
        adapter.getCallQueue("3001", TODAY);
        assertThat(versions()).containsExactly(1L, 0L, 0L);
    }

    private List<Long> versions() {
        return jdbc.queryForList(
                "SELECT version FROM outpatient_call_queue ORDER BY registration_id", Long.class);
    }
}
