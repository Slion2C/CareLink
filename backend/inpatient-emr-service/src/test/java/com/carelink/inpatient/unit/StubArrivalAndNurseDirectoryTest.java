package com.carelink.inpatient.unit;

import com.carelink.inpatient.infrastructure.integration.port.OutpatientPort;
import com.carelink.inpatient.infrastructure.integration.stub.StubOutpatientPort;
import com.carelink.inpatient.infrastructure.integration.stub.StubStaffPort;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 中6 到诊跨会话（stub 落本地队列表）+ 低 演示护士派工 ID 与护士目录对齐。
 */
class StubArrivalAndNurseDirectoryTest {

    private static final LocalDate TODAY = LocalDate.now(ZoneId.of("Asia/Shanghai"));

    @SuppressWarnings("unchecked")
    private static StubOutpatientPort stubWith(JdbcTemplate jdbc) {
        ObjectProvider<JdbcTemplate> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(jdbc);
        return new StubOutpatientPort(provider);
    }

    @Test
    void confirmArrivalPersistsAndNewInstanceRecoversCurrentCall() {
        DriverManagerDataSource ds = new DriverManagerDataSource(
                "jdbc:h2:mem:stubqueue" + System.nanoTime() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        JdbcTemplate jdbc = new JdbcTemplate(ds);
        jdbc.execute("""
                CREATE TABLE outpatient_call_queue (
                  registration_id VARCHAR(64) NOT NULL, patient_id VARCHAR(64),
                  doctor_id VARCHAR(64) NOT NULL, department_id VARCHAR(64),
                  visit_date DATE NOT NULL, queue_no INT, status VARCHAR(32) NOT NULL,
                  checked_in_at DATETIME(3), called_at DATETIME(3), called_by VARCHAR(64),
                  call_count INT NOT NULL DEFAULT 0, skip_reason VARCHAR(255),
                  check_in_synced TINYINT NOT NULL DEFAULT 0,
                  complete_synced TINYINT NOT NULL DEFAULT 0, arrived_at DATETIME(3),
                  updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
                  PRIMARY KEY (registration_id))""");

        StubOutpatientPort first = stubWith(jdbc);
        // 固定开诊时段锚定签到候诊，避免深夜运行时队列为预约未签到
        first.seedLocalDemoQueue(TODAY, LocalDateTime.of(TODAY, java.time.LocalTime.of(10, 0)));
        OutpatientPort.OutpatientCallView called = first.callNext("3001", TODAY, "k-call-stub");
        assertThat(called.registrationId()).isEqualTo("60001");
        assertThat(called.arrivedAt()).isNull();
        OutpatientPort.OutpatientCallView arrived = first.confirmArrival("60001", "3001", "k-arr-stub");
        assertThat(arrived.arrivedAt()).isNotNull();
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM outpatient_call_queue WHERE registration_id='60001' AND arrived_at IS NOT NULL",
                Integer.class)).isEqualTo(1);

        // 重登录/新实例：队列恢复当前叫号与到诊状态
        StubOutpatientPort relogin = stubWith(jdbc);
        OutpatientPort.OutpatientCallQueueView queue = relogin.getCallQueue("3001", TODAY);
        assertThat(queue.currentCall()).isNotNull();
        assertThat(queue.currentCall().registrationId()).isEqualTo("60001");
        assertThat(queue.currentCall().status()).isEqualTo("IN_PROGRESS");
        assertThat(queue.currentCall().arrivedAt()).isNotNull();
    }

    @Test
    void demoNurseDirectoryAlignsWithDemoAccounts() {
        StubStaffPort staff = new StubStaffPort();
        // 目录 userId 与演示账号一致：4011↔90005（演示护士）、4010↔90006（演示护士长）
        assertThat(staff.getNurse("4011").userId()).isEqualTo("90005");
        assertThat(staff.getNurse("4010").userId()).isEqualTo("90006");
        assertThat(staff.getNurseByUser("90005").nurseId()).isEqualTo("4011");
        assertThat(staff.getNurseByUser("90006").nurseId()).isEqualTo("4010");
        // 旧账号别名仍可用
        assertThat(staff.getNurseByUser("2011").nurseId()).isEqualTo("4011");
        assertThat(staff.getNurseByUser("2010").nurseId()).isEqualTo("4010");
    }
}
