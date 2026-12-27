package com.carelink.inpatient.unit;

import com.carelink.inpatient.application.ai.AssistantChatService;
import com.carelink.inpatient.application.ai.AssistantConfirmStore;
import com.carelink.inpatient.application.ai.AssistantSessionStore;
import com.carelink.inpatient.application.common.ConfirmTokenHasher;
import com.carelink.inpatient.application.compensation.CompensationEnqueuer;
import com.carelink.inpatient.application.compensation.CompensationTaskService;
import com.carelink.inpatient.application.discharge.DischargeService;
import com.carelink.inpatient.application.emr.EmrArchiveService;
import com.carelink.inpatient.application.exam.ExamCancelService;
import com.carelink.inpatient.application.port.NotificationPort;
import com.carelink.inpatient.infrastructure.integration.OutboundCallBudget;
import com.carelink.inpatient.infrastructure.persistence.entity.CompensationTaskEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.CompensationTaskMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrArchiveMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.ExamOrderMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientChargeItemMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientDischargeMapper;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 数据/补偿 P1：令牌哈希、会话列表查 DB、补偿退避/死信、出站总预算。 */
class DataCompensationP1UnitTest {

    private static AuthenticatedActor actor() {
        return new AuthenticatedActor("90001", "demo_resident",
                Set.of(RoleCode.RESIDENT), Set.of("W01"), "1001", "JWT");
    }

    @Test
    @DisplayName("确认令牌哈希存库：签发只写 SHA-256，校验双读兼容存量明文")
    void confirmTokenHashedAtRestWithLegacyDualRead() {
        assertThat(ConfirmTokenHasher.hash("abc")).hasSize(64);
        assertThat(ConfirmTokenHasher.matches(ConfirmTokenHasher.hash("abc"), "abc")).isTrue();
        assertThat(ConfirmTokenHasher.matches("abc", "abc")).isTrue();
        assertThat(ConfirmTokenHasher.matches(ConfirmTokenHasher.hash("abc"), "abd")).isFalse();

        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.update(anyString(), any(Object[].class))).thenReturn(1);
        AssistantConfirmStore store = new AssistantConfirmStore(new ObjectMapper(), jdbc);
        String token = store.issue(actor(), "nurse-assign", Map.of("summary", "分派"));
        ArgumentCaptor<Object[]> args = ArgumentCaptor.forClass(Object[].class);
        verify(jdbc).update(anyString(), args.capture());
        assertThat(args.getValue()).contains(ConfirmTokenHasher.hash(token));
        assertThat(args.getValue()).doesNotContain(token);
    }

    @Test
    @DisplayName("助手会话列表查 DB：内存为空时仍返回库内历史会话")
    void sessionListReadsFromDb() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        Map<String, Object> row = Map.of(
                "id", "a".repeat(32) + "-e123",
                "title", "张三·查病历",
                "turns_json", "[{\"role\":\"user\",\"text\":\"查张三病历\"},{\"role\":\"assistant\",\"text\":\"好的\"}]",
                "updated_at", Timestamp.from(Instant.parse("2026-12-20T00:00:00Z")));
        when(jdbc.queryForList(anyString(), any(Object[].class))).thenReturn(List.of(row));
        AssistantSessionStore store = new AssistantSessionStore(new ObjectMapper(), jdbc);

        List<AssistantChatService.SessionInfo> sessions = store.listSessions(actor());
        assertThat(sessions).hasSize(1);
        assertThat(sessions.get(0).encounterId()).isEqualTo("123");
        assertThat(sessions.get(0).turnCount()).isEqualTo(1);
        assertThat(sessions.get(0).updatedAt()).isEqualTo("2026-12-20T00:00:00Z");
    }

    @Test
    @DisplayName("补偿指数退避 1,2,4,8... 上限 240 分钟")
    void compensationBackoffIsExponential() {
        assertThat(CompensationTaskService.backoffMinutes(1)).isEqualTo(1);
        assertThat(CompensationTaskService.backoffMinutes(2)).isEqualTo(2);
        assertThat(CompensationTaskService.backoffMinutes(3)).isEqualTo(4);
        assertThat(CompensationTaskService.backoffMinutes(4)).isEqualTo(8);
        assertThat(CompensationTaskService.backoffMinutes(20)).isEqualTo(240);
    }

    @Test
    @DisplayName("补偿通知重试同幂等键派发，成功标 DONE")
    void compensationNotificationDispatch() {
        CompensationTaskMapper taskMapper = mock(CompensationTaskMapper.class);
        when(taskMapper.update(any(), any())).thenReturn(1);
        NotificationPort notificationPort = mock(NotificationPort.class);
        CompensationTaskService service = compensationService(taskMapper, notificationPort);

        CompensationTaskEntity task = new CompensationTaskEntity();
        task.setId(1L);
        task.setTaskType(CompensationEnqueuer.NOTIFICATION);
        task.setDedupeKey("notify:k1");
        task.setPayloadJson("{\"userIds\":[\"u1\"],\"template\":\"NURSING_TASK\","
                + "\"params\":{\"orderId\":\"9\"},\"bizType\":\"ORDER\",\"bizId\":\"9\","
                + "\"idempotencyKey\":\"k1\"}");
        task.setStatus("PENDING");
        task.setAttempts(0);
        task.setVersion(0);
        when(taskMapper.selectList(any())).thenReturn(List.of(task));

        assertThat(service.retryPending(10)).isEqualTo(1);
        verify(notificationPort).sendBatch(List.of("u1"), "NURSING_TASK",
                Map.of("orderId", "9"), "ORDER", "9", "k1");
    }

    @Test
    @DisplayName("出站总预算：剩余收敛单次超时，耗尽后拒绝新调用")
    void outboundBudgetCapsAndBlocks() throws Exception {
        assertThat(OutboundCallBudget.capTimeoutMs(10_000, "测试")).isEqualTo(10_000);
        try (OutboundCallBudget.Scope ignored = OutboundCallBudget.begin(Duration.ofMillis(50))) {
            assertThat(OutboundCallBudget.capTimeoutMs(10_000, "测试")).isLessThanOrEqualTo(50);
            Thread.sleep(70);
            assertThatThrownBy(() -> OutboundCallBudget.checkOrThrow("测试"))
                    .hasMessageContaining("总预算已耗尽");
        }
        assertThat(OutboundCallBudget.active()).isFalse();
    }

    private static CompensationTaskService compensationService(
            CompensationTaskMapper taskMapper, NotificationPort notificationPort) {
        return new CompensationTaskService(
                taskMapper,
                mock(CompensationEnqueuer.class),
                mock(EmrArchiveService.class),
                mock(DischargeService.class),
                mock(ExamCancelService.class),
                notificationPort,
                mock(EmrArchiveMapper.class),
                mock(InpatientChargeItemMapper.class),
                mock(InpatientDischargeMapper.class),
                mock(ExamOrderMapper.class),
                new ObjectMapper(),
                Clock.fixed(Instant.parse("2026-12-20T00:00:00Z"), ZoneOffset.UTC));
    }
}
