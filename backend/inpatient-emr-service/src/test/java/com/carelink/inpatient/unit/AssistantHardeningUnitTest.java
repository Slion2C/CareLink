package com.carelink.inpatient.unit;

import com.baomidou.mybatisplus.core.incrementer.DefaultIdentifierGenerator;
import com.baomidou.mybatisplus.core.incrementer.IdentifierGenerator;
import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.carelink.inpatient.application.ai.AiToolService;
import com.carelink.inpatient.application.ai.AssistantChatService;
import com.carelink.inpatient.application.ai.RagKnowledgeService;
import com.carelink.inpatient.application.discharge.ChargeService;
import com.carelink.inpatient.application.emr.EmrCommandService;
import com.carelink.inpatient.application.emr.EmrQueryService;
import com.carelink.inpatient.application.nursing.NurseAssignmentRecommendService;
import com.carelink.inpatient.application.nursing.NursingCommandService;
import com.carelink.inpatient.application.nursing.NursingQueryService;
import com.carelink.inpatient.infrastructure.config.MyBatisPlusConfig;
import com.carelink.inpatient.application.port.AiPort;
import com.carelink.inpatient.infrastructure.persistence.mapper.AiToolCallMapper;
import com.carelink.inpatient.application.port.WardRepository;
import com.carelink.inpatient.infrastructure.security.ActorAuthenticationToken;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.carelink.inpatient.infrastructure.security.WorkstationMode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.when;

/**
 * 修复 review-agent-hardening-01 三项 MAJOR 的局部回归单测：
 * 1) navigate(page="consultation") 统一映射 /consultations 并受工作站白名单约束；
 * 2) 规则降级命中受限导航路由时返回温和说明而非通用兜底；
 * 3) 冷缓存并发同 sessionId 只加载一次并复用同一 Session 锁，不丢对话轮次。
 */
class AssistantHardeningUnitTest {

    @AfterEach
    void clearContext() {
        SecurityContextHolder.clearContext();
    }

    private AssistantChatService newService(AiPort aiPort, JdbcTemplate jdbc, EmrQueryService emrQueries) {
        return new AssistantChatService(
                mock(RagKnowledgeService.class),
                mock(NurseAssignmentRecommendService.class),
                mock(AiToolService.class),
                aiPort,
                new ObjectMapper(),
                jdbc,
                mock(WardRepository.class),
                mock(AiToolCallMapper.class),
                emrQueries,
                mock(NursingQueryService.class),
                mock(NursingCommandService.class),
                mock(EmrCommandService.class),
                mock(ChargeService.class));
    }

    private AuthenticatedActor actor(WorkstationMode mode) {
        Set<String> wards = mode == WorkstationMode.OUTPATIENT ? Set.of() : Set.of("W01");
        return new AuthenticatedActor(
                "90003", mode == WorkstationMode.OUTPATIENT ? "demo_attending" : "attending_w1",
                Set.of(RoleCode.ATTENDING), wards, "1001", "JWT", Set.of(), mode);
    }

    private void authenticate(AuthenticatedActor actor) {
        SecurityContextHolder.getContext().setAuthentication(new ActorAuthenticationToken(actor));
    }

    @Test
    @DisplayName("navigate(page=consultation) 映射 /consultations：门诊放行、住院拒绝")
    void consultationPagePathRespectsWorkstationIsolation() {
        AiPort aiPort = mock(AiPort.class);
        var args = new ObjectMapper().createObjectNode().put("page", "consultation");
        when(aiPort.toolCall(any())).thenReturn(new AiPort.AiToolCallResponse(
                "navigate", args, "deepseek-chat", null, "call-nav-1"));
        AssistantChatService service = newService(aiPort, mock(JdbcTemplate.class), mock(EmrQueryService.class));

        authenticate(actor(WorkstationMode.OUTPATIENT));
        AssistantChatService.ChatReply outpatientReply = service.chat(
                new AssistantChatService.ChatRequest("打开医生问病", null, null, null));
        assertThat(outpatientReply.navigateTo()).isEqualTo("/consultations");

        authenticate(actor(WorkstationMode.INPATIENT));
        AssistantChatService.ChatReply inpatientReply = service.chat(
                new AssistantChatService.ChatRequest("打开医生问病", "W01", null, null));
        assertThat(inpatientReply.navigateTo()).isNull();
        assertThat(inpatientReply.reply())
                .contains("当前为住院工作站")
                .contains("无法跳转到门诊模块");
    }

    @Test
    @DisplayName("规则降级命中受限导航路由时返回温和受限说明且 navigateTo=null")
    void ruleFallbackRestrictedNavigationReturnsGentleHint() {
        AiPort aiPort = mock(AiPort.class);
        when(aiPort.toolCall(any())).thenReturn(null);
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        EmrQueryService emrQueries = mock(EmrQueryService.class);
        when(emrQueries.myPatients()).thenReturn(List.of());
        AssistantChatService service = newService(aiPort, jdbc, emrQueries);

        authenticate(actor(WorkstationMode.OUTPATIENT));
        AssistantChatService.ChatReply outpatientReply = service.chat(
                new AssistantChatService.ChatRequest("打开住院床位", null, null, null));
        assertThat(outpatientReply.navigateTo()).isNull();
        assertThat(outpatientReply.reply()).contains("当前为门诊医生工作站");
        assertThat(outpatientReply.reply()).doesNotContain("推荐护士派工");

        authenticate(actor(WorkstationMode.INPATIENT));
        AssistantChatService.ChatReply inpatientReply = service.chat(
                new AssistantChatService.ChatRequest("打开门诊医生站", "W01", null, null));
        assertThat(inpatientReply.navigateTo()).isNull();
        assertThat(inpatientReply.reply()).contains("当前为住院工作站");
        assertThat(inpatientReply.reply()).contains("无法跳转到门诊模块");
    }

    @Test
    @DisplayName("MyBatisPlusConfig 注册 JVM 级单例雪花生成器：与 IdWorker 交替高频生成 2000 个 ID 零重复")
    void myBatisPlusConfigUsesSingletonSnowflakeGeneratorWithoutCollisions() {
        IdentifierGenerator generator = new MyBatisPlusConfig().identifierGenerator(
                new com.carelink.inpatient.infrastructure.config.SnowflakeProperties());
        assertThat(generator).isSameAs(DefaultIdentifierGenerator.getInstance());
        assertThat(DefaultIdentifierGenerator.getInstance().nextId(null)).isPositive();

        Set<Long> ids = new HashSet<>();
        for (int i = 0; i < 1000; i++) {
            assertThat(ids.add(IdWorker.getId())).isTrue();
            assertThat(ids.add(generator.nextId(null).longValue())).isTrue();
        }
        assertThat(ids).hasSize(2000);
    }

    @Test
    @DisplayName("冷缓存并发同 sessionId：数据库仅加载一次且两轮对话均完整保留")
    void coldCacheConcurrentChatLoadsSessionOnceAndKeepsBothTurns() throws Exception {
        AiPort aiPort = mock(AiPort.class);
        AtomicInteger toolCalls = new AtomicInteger();
        when(aiPort.toolCall(any())).thenAnswer(inv -> {
            int n = toolCalls.incrementAndGet();
            Thread.sleep(60);
            return new AiPort.AiToolCallResponse(null, null, "deepseek-chat", "回复" + n, null);
        });

        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        AtomicInteger loadCount = new AtomicInteger();
        CountDownLatch firstLoadEntered = new CountDownLatch(1);
        CountDownLatch releaseFirstLoad = new CountDownLatch(1);
        when(jdbc.queryForList(anyString(), org.mockito.ArgumentMatchers.<Object>any(),
                org.mockito.ArgumentMatchers.<Object>any())).thenAnswer(inv -> {
            int n = loadCount.incrementAndGet();
            if (n == 1) {
                firstLoadEntered.countDown();
                releaseFirstLoad.await(3, TimeUnit.SECONDS);
            }
            Map<String, Object> row = new HashMap<>();
            row.put("title", "既有会话");
            row.put("summary", "");
            row.put("turns_json", "[]");
            return List.of(row);
        });

        EmrQueryService emrQueries = mock(EmrQueryService.class);
        when(emrQueries.myPatients()).thenReturn(List.of());
        AssistantChatService service = newService(aiPort, jdbc, emrQueries);
        AuthenticatedActor actor = actor(WorkstationMode.INPATIENT);
        String sessionId = "0123456789abcdef0123456789abcdef";

        Callable<AssistantChatService.ChatReply> firstTask = () -> {
            authenticate(actor);
            try {
                return service.chat(new AssistantChatService.ChatRequest(
                        "冷缓存问题一", "W01", sessionId, null));
            } finally {
                SecurityContextHolder.clearContext();
            }
        };
        Callable<AssistantChatService.ChatReply> secondTask = () -> {
            authenticate(actor);
            try {
                return service.chat(new AssistantChatService.ChatRequest(
                        "冷缓存问题二", "W01", sessionId, null));
            } finally {
                SecurityContextHolder.clearContext();
            }
        };

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<AssistantChatService.ChatReply> first = pool.submit(firstTask);
            assertThat(firstLoadEntered.await(3, TimeUnit.SECONDS)).isTrue();
            Future<AssistantChatService.ChatReply> second = pool.submit(secondTask);
            Thread.sleep(80);
            releaseFirstLoad.countDown();

            AssistantChatService.ChatReply firstReply = first.get(5, TimeUnit.SECONDS);
            AssistantChatService.ChatReply secondReply = second.get(5, TimeUnit.SECONDS);
            assertThat(firstReply.sessionId()).isEqualTo(sessionId);
            assertThat(secondReply.sessionId()).isEqualTo(sessionId);
        } finally {
            pool.shutdownNow();
        }

        assertThat(loadCount.get()).isEqualTo(1);
        verify(jdbc, times(1)).queryForList(anyString(), org.mockito.ArgumentMatchers.<Object>any(),
                org.mockito.ArgumentMatchers.<Object>any());

        authenticate(actor);
        try {
            AssistantChatService.ChatReply loaded = service.openSession(sessionId);
            List<String> userTexts = loaded.history().stream()
                    .filter(turn -> "user".equals(turn.role()))
                    .map(AssistantChatService.Turn::text)
                    .toList();
            assertThat(userTexts).contains("冷缓存问题一", "冷缓存问题二");
        } finally {
            SecurityContextHolder.clearContext();
        }
    }
}
