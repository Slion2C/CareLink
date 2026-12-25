package com.carelink.inpatient.unit;

import com.carelink.inpatient.application.ai.AiModelNames;
import com.carelink.inpatient.application.ai.AiToolService;
import com.carelink.inpatient.application.ai.AssistantChatService;
import com.carelink.inpatient.application.ai.RagKnowledgeService;
import com.carelink.inpatient.application.discharge.ChargeService;
import com.carelink.inpatient.application.emr.EmrCommandService;
import com.carelink.inpatient.application.emr.EmrQueryService;
import com.carelink.inpatient.application.nursing.NurseAssignmentRecommendService;
import com.carelink.inpatient.application.nursing.NursingCommandService;
import com.carelink.inpatient.application.nursing.NursingModels;
import com.carelink.inpatient.application.nursing.NursingQueryService;
import com.carelink.inpatient.infrastructure.integration.port.AiPort;
import com.carelink.inpatient.infrastructure.persistence.mapper.AiToolCallMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.WardMapper;
import com.carelink.inpatient.infrastructure.security.ActorAuthenticationToken;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.context.SecurityContextHolder;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 低项 1/3/7 回归：助手耗时单位、模型名统一来源、确认令牌并发原子抢占。
 */
class AssistantDurationModelConfirmTest {

    private AiPort aiPort;
    private NursingCommandService nursingCommands;
    private AssistantChatService service;
    private AuthenticatedActor actor;

    @BeforeEach
    void setUp() {
        aiPort = mock(AiPort.class);
        nursingCommands = mock(NursingCommandService.class);
        service = new AssistantChatService(
                mock(RagKnowledgeService.class),
                mock(NurseAssignmentRecommendService.class),
                mock(AiToolService.class),
                aiPort,
                new ObjectMapper(),
                mock(JdbcTemplate.class),
                mock(WardMapper.class),
                mock(AiToolCallMapper.class),
                mock(EmrQueryService.class),
                mock(NursingQueryService.class),
                nursingCommands,
                mock(EmrCommandService.class),
                mock(ChargeService.class));
        actor = new AuthenticatedActor(
                "3001", "head_nurse_w1", Set.of(RoleCode.HEAD_NURSE), Set.of("W01"), "N01", "JWT");
        SecurityContextHolder.getContext().setAuthentication(new ActorAuthenticationToken(actor));
    }

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void durationMsConvertsNanosToMillisAndNeverNegative() {
        // 1.4842 秒的纳秒差必须得到 1484 毫秒（前端显示 1.5s），而非 1484.2s
        assertThat(AssistantChatService.durationMs(1_000_000_000L, 2_484_200_000L)).isEqualTo(1484L);
        assertThat(AssistantChatService.durationMs(5_000_000L, 5_000_000L)).isZero();
        assertThat(AssistantChatService.durationMs(9_000_000L, 1_000_000L)).isZero();
    }

    @Test
    void stepDurationIsMillisAndIncludesModelSelectionTime() {
        when(aiPort.toolCall(any())).thenAnswer(invocation -> {
            Thread.sleep(30);
            return new AiPort.AiToolCallResponse("navigate", new ObjectMapper().createObjectNode()
                    .put("page", "beds"), "deepseek-chat", null, "call-1");
        });

        AssistantChatService.ChatReply reply = service.chat(
                new AssistantChatService.ChatRequest("打开床位", null, null, null));

        assertThat(reply.steps()).hasSize(1);
        long durationMs = reply.steps().get(0).durationMs();
        // 含模型选工具的约 30ms，且单位为毫秒（远小于 1 秒量级误报）
        assertThat(durationMs).isBetween(20L, 10_000L);
        assertThat(reply.modelName()).isEqualTo("deepseek-chat");
    }

    @Test
    void degradedChatReportsRuleModelName() {
        when(aiPort.toolCall(any())).thenReturn(null);
        when(aiPort.structured(any())).thenReturn(new AiPort.AiStructuredResponse(
                "req-1", "stub", "1", new ObjectMapper().createObjectNode().put("reply", "STUB")));

        AssistantChatService.ChatReply reply = service.chat(
                new AssistantChatService.ChatRequest("你好", null, null, null));

        assertThat(reply.modelName()).isEqualTo(AiModelNames.RULE);
        assertThat(AiModelNames.displayLabel(reply.modelName())).isEqualTo("规则/模拟降级");
    }

    @Test
    void modelNamesNormalizeAndLabelConsistently() {
        assertThat(AiModelNames.normalize(null)).isEqualTo("stub");
        assertThat(AiModelNames.normalize("  deepseek-chat ")).isEqualTo("deepseek-chat");
        assertThat(AiModelNames.normalize("x".repeat(100))).hasSize(64);
        assertThat(AiModelNames.isDegraded("stub")).isTrue();
        assertThat(AiModelNames.isDegraded("rule")).isTrue();
        assertThat(AiModelNames.isDegraded("deepseek-chat")).isFalse();
        assertThat(AiModelNames.displayLabel("deepseek-chat")).isEqualTo("deepseek-chat");
        assertThat(AiModelNames.displayLabel("stub")).isEqualTo("规则/模拟降级");
        assertThat(AiModelNames.displayLabel(null)).isEqualTo("模型待确定");
    }

    @Test
    void concurrentConfirmOnlyOneSucceeds() throws Exception {
        String token = issueToken();
        AtomicInteger executions = new AtomicInteger();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(nursingCommands.assign(anyString(), anyString(), any())).thenAnswer(invocation -> {
            executions.incrementAndGet();
            entered.countDown();
            // 第一个确认执行期间阻塞，第二个并发确认必须被原子抢占拒绝
            release.await(5, TimeUnit.SECONDS);
            return new NursingModels.ExecutionTask(
                    "1", null, null, null, null, null, null, "2", "护士甲", "DAY",
                    null, "ASSIGNED", false, null, null, null, null, null, null, null, null, 1);
        });

        Callable<AssistantChatService.ConfirmResult> confirm = () -> {
            SecurityContextHolder.getContext().setAuthentication(new ActorAuthenticationToken(actor));
            try {
                return service.confirmAction(token, null);
            } finally {
                SecurityContextHolder.clearContext();
            }
        };
        try (var pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(confirm);
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            var second = pool.submit(confirm);
            AssistantChatService.ConfirmResult secondResult = second.get(5, TimeUnit.SECONDS);
            release.countDown();
            AssistantChatService.ConfirmResult firstResult = first.get(5, TimeUnit.SECONDS);

            assertThat(firstResult.ok()).isTrue();
            assertThat(secondResult.ok()).isFalse();
            assertThat(secondResult.message()).contains("已确认过");
        }
        assertThat(executions).hasValue(1);
        verify(nursingCommands, times(1)).assign(anyString(), anyString(), any());
        // 成功后顺序重复确认同样拒绝
        assertThat(service.confirmAction(token, null).ok()).isFalse();
    }

    @Test
    void failedConfirmReleasesClaimForSequentialRetry() throws Exception {
        String token = issueToken();
        when(nursingCommands.assign(anyString(), anyString(), any()))
                .thenThrow(new IllegalStateException("版本冲突"))
                .thenReturn(new NursingModels.ExecutionTask(
                        "1", null, null, null, null, null, null, "2", "护士甲", "DAY",
                        null, "ASSIGNED", false, null, null, null, null, null, null, null, null, 1));

        assertThat(service.confirmAction(token, null).ok()).isFalse();
        AssistantChatService.ConfirmResult retry = service.confirmAction(token, null);
        assertThat(retry.ok()).isTrue();
        assertThat(retry.message()).contains("护士甲");
    }

    private String issueToken() throws Exception {
        Method issue = AssistantChatService.class.getDeclaredMethod(
                "issueConfirmToken", AuthenticatedActor.class, String.class, Map.class);
        issue.setAccessible(true);
        return (String) issue.invoke(service, actor, "nurse-assign", Map.of(
                "taskId", "1", "nurseId", "2", "shiftCode", "DAY",
                "comment", "助手确认", "version", "0", "summary", "派工"));
    }

    @Test
    void chatReplyDefaultsToRuleModelName() {
        AssistantChatService.ChatReply reply = new AssistantChatService.ChatReply(
                "ok", null, List.of(), "s1", null, null, null);
        assertThat(reply.modelName()).isEqualTo(AiModelNames.RULE);
    }
}
