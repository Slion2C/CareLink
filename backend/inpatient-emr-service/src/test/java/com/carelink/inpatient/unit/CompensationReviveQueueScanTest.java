package com.carelink.inpatient.unit;

import com.carelink.inpatient.application.common.AuditRecorder;
import com.carelink.inpatient.application.compensation.CompensationEnqueuer;
import com.carelink.inpatient.application.compensation.CompensationTaskService;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.persistence.entity.CompensationTaskEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.CompensationTaskMapper;
import com.carelink.inpatient.infrastructure.security.ActorAuthenticationToken;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.core.context.SecurityContextHolder;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 联调必修 6：补偿死信管理员复活（FAILED→PENDING + 审计）+
 * 存量扫描覆盖叫号队列未同步条目（死信不被 dedupe 静默吞）。
 */
class CompensationReviveQueueScanTest {

    private CompensationTaskMapper taskMapper;
    private CompensationEnqueuer enqueuer;
    private AuditRecorder auditRecorder;
    private CompensationTaskService service;
    private JdbcTemplate jdbc;

    @BeforeEach
    void setUp() {
        // 纯单测无 Spring/MyBatis 上下文，手动初始化 lambda 列缓存
        com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(
                new org.apache.ibatis.builder.MapperBuilderAssistant(
                        new com.baomidou.mybatisplus.core.MybatisConfiguration(), ""),
                CompensationTaskEntity.class);
        taskMapper = mock(CompensationTaskMapper.class);
        enqueuer = mock(CompensationEnqueuer.class);
        auditRecorder = mock(AuditRecorder.class);
        service = new CompensationTaskService(
                taskMapper, enqueuer, null, null, null, null,
                null, null, null, null, new ObjectMapper(), Clock.systemUTC());
        service.setAuditRecorder(auditRecorder);
        DriverManagerDataSource ds = new DriverManagerDataSource(
                "jdbc:h2:mem:comp" + System.nanoTime() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        jdbc = new JdbcTemplate(ds);
        jdbc.execute("""
                CREATE TABLE outpatient_call_queue (
                  registration_id VARCHAR(64) NOT NULL, patient_id VARCHAR(64),
                  doctor_id VARCHAR(64) NOT NULL, department_id VARCHAR(64),
                  visit_date DATE NOT NULL, queue_no INT, status VARCHAR(32) NOT NULL,
                  check_in_synced TINYINT NOT NULL DEFAULT 0,
                  complete_synced TINYINT NOT NULL DEFAULT 0,
                  updated_at DATETIME(3) NOT NULL,
                  PRIMARY KEY (registration_id))""");
        service.setJdbcTemplate(jdbc);
    }

    @AfterEach
    void clearActor() {
        SecurityContextHolder.clearContext();
    }

    private static void loginAs(RoleCode... roles) {
        SecurityContextHolder.getContext().setAuthentication(new ActorAuthenticationToken(
                new AuthenticatedActor("90001", "admin", Set.of(roles), Set.of(), "10", "JWT")));
    }

    private static CompensationTaskEntity task(long id, String dedupeKey, String status) {
        CompensationTaskEntity task = new CompensationTaskEntity();
        task.setId(id);
        task.setTaskType(CompensationEnqueuer.OUTPATIENT_CHECK_IN_SYNC);
        task.setDedupeKey(dedupeKey);
        task.setStatus(status);
        task.setAttempts(8);
        task.setLastError("余组不可用");
        task.setVersion(3);
        task.setNextRetryAt(LocalDateTime.now(ZoneOffset.UTC).minusDays(1));
        return task;
    }

    @Test
    void adminRevivesDeadLetterResettingAttemptsAndAuditing() {
        loginAs(RoleCode.ADMIN);
        CompensationTaskEntity dead = task(7L, "outpatient-check-in-sync:60001", "FAILED");
        when(taskMapper.selectById(7L)).thenReturn(dead);
        when(taskMapper.update(any(), any())).thenReturn(1);
        CompensationTaskService.CompensationTaskView revived = service.reviveDeadLetter(7L);
        assertThat(revived.status()).isEqualTo("PENDING");
        assertThat(revived.attempts()).isZero();
        assertThat(revived.lastError()).isNull();
        assertThat(revived.nextRetryAt()).isAfter(LocalDateTime.now(ZoneOffset.UTC).minusMinutes(1));
        assertThat(dead.getVersion()).isEqualTo(4);
        verify(auditRecorder).record("COMPENSATION_REVIVE", "COMPENSATION_TASK", 7L);
    }

    @Test
    void reviveRejectsNonAdminNonDeadAndMissing() {
        loginAs(RoleCode.DOCTOR);
        assertThatThrownBy(() -> service.reviveDeadLetter(7L))
                .isInstanceOf(DomainExceptions.AccessDeniedForResourceException.class);
        loginAs(RoleCode.ADMIN);
        when(taskMapper.selectById(8L)).thenReturn(task(8L, "k8", "PENDING"));
        assertThatThrownBy(() -> service.reviveDeadLetter(8L))
                .isInstanceOf(DomainExceptions.StateConflictException.class);
        when(taskMapper.selectById(9L)).thenReturn(null);
        assertThatThrownBy(() -> service.reviveDeadLetter(9L))
                .isInstanceOf(DomainExceptions.ResourceNotFoundException.class);
        verify(auditRecorder, never()).record(any(), any(), any());
    }

    private void insertQueueRow(String regId, String status, int checkInSynced,
                                int completeSynced, LocalDateTime updatedAt) {
        jdbc.update("INSERT INTO outpatient_call_queue VALUES (?, '10001', '3001', '10', "
                        + "CURRENT_DATE, 1, ?, ?, ?, ?)",
                regId, status, checkInSynced, completeSynced, java.sql.Timestamp.valueOf(updatedAt));
    }

    @Test
    void staleScanEnqueuesUnsyncedQueueRowsAndSkipsCoveredAndDead() {
        LocalDateTime old = LocalDateTime.now(ZoneOffset.UTC).minusHours(2);
        insertQueueRow("60001", "CHECKED_IN", 0, 0, old);   // 无任务 → 补签到同步
        insertQueueRow("60002", "VISITED", 1, 0, old);      // 无任务 → 补完成同步
        insertQueueRow("60003", "RESERVED", 0, 0, old);     // 未签到 → 不同步
        insertQueueRow("60004", "IN_PROGRESS", 0, 0, old);  // 已有 PENDING → 跳过
        insertQueueRow("60005", "SKIPPED", 0, 0, old);      // 死信 → 告警不入队吞掉
        insertQueueRow("60006", "VISITED", 0, 0, old);      // DONE → 经 enqueuer 复活
        insertQueueRow("60007", "CHECKED_IN", 0, 0,
                LocalDateTime.now(ZoneOffset.UTC));           // 未超 stale 窗口 → 本轮不扫
        insertQueueRow("60008", "CHECKED_IN", 1, 0, old);   // 已同步 → 不扫
        when(taskMapper.selectList(any())).thenReturn(List.of(
                task(4L, "outpatient-check-in-sync:60004", "PENDING"),
                task(5L, "outpatient-check-in-sync:60005", "FAILED"),
                task(6L, "outpatient-visit-complete-sync:60006", "DONE")));

        int enqueued = service.enqueueOutpatientQueueSyncRecoveries(Duration.ofMinutes(10), 50);

        assertThat(enqueued).isEqualTo(3);
        verify(enqueuer).enqueueCheckInSync("60001", "3001", "3001");
        verify(enqueuer).enqueueVisitCompleteSync("60002", "3001", "3001");
        verify(enqueuer).enqueueVisitCompleteSync("60006", "3001", "3001");
        verify(enqueuer, never()).enqueueCheckInSync("60004", "3001", "3001");
        verify(enqueuer, never()).enqueueCheckInSync("60005", "3001", "3001");
        verify(enqueuer, never()).enqueueCheckInSync("60003", "3001", "3001");
        verify(enqueuer, never()).enqueueCheckInSync("60007", "3001", "3001");
    }

    @Test
    void staleScanWithoutJdbcDegradesToNoop() {
        CompensationTaskService noJdbc = new CompensationTaskService(
                taskMapper, enqueuer, null, null, null, null,
                null, null, null, null, new ObjectMapper(), Clock.systemUTC());
        assertThat(noJdbc.enqueueOutpatientQueueSyncRecoveries(Duration.ofMinutes(10), 50)).isZero();
    }
}
