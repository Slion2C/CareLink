package com.carelink.inpatient.contract;

import com.carelink.inpatient.infrastructure.config.DemoSeedNumbers;
import com.carelink.inpatient.application.ai.AiToolService;
import com.carelink.inpatient.application.ai.AssistantChatService;
import com.carelink.inpatient.application.ai.RagKnowledgeService;
import com.carelink.inpatient.application.ai.RagRanking;
import com.carelink.inpatient.application.discharge.ChargeService;
import com.carelink.inpatient.application.emr.EmrCommandService;
import com.carelink.inpatient.application.emr.EmrQueryService;
import com.carelink.inpatient.application.nursing.NurseAssignmentRecommendService;
import com.carelink.inpatient.application.nursing.NursingCommandService;
import com.carelink.inpatient.application.nursing.NursingQueryService;
import com.carelink.inpatient.infrastructure.integration.port.AiPort;
import com.carelink.inpatient.infrastructure.persistence.mapper.AiToolCallMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.WardMapper;
import com.carelink.inpatient.infrastructure.security.ActorAuthenticationToken;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.carelink.inpatient.infrastructure.security.TraceContext;
import com.carelink.inpatient.infrastructure.security.WorkstationMode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 主控第一批个人 Agent 安全、隔离与并发稳定性红灯契约测试（严禁实现方删改断言）：
 * 1. 审计表 ai_tool_call 写入前必须对患者姓名/住院号/床号/电话脱敏，工具异常必须记 FAILED；
 * 2. 未知 RuntimeException 原始错误细节（如 SQL/内部堆栈）严禁拼接返回前端；
 * 3. OUTPATIENT 工作站严禁暴露或调用住院工具、严禁跳转住院路由、严禁读取住院患者列表；
 * 4. SSE 流式虚拟线程必须透传 X-Request-Id / TraceContext，且客户端取消后停止执行后续 Agent 步骤；
 * 5. 同会话并发提问不丢失对话轮次且异常路径不残留 ThreadLocal。
 */
@SpringBootTest(properties = {
        "carelink.security.demo-auth-enabled=true",
        "carelink.seed.enabled=true",
        "carelink.integration.mode=local-stub"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Transactional
class AssistantHardeningContractTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JdbcTemplate jdbcTemplate;

    @AfterEach
    void cleanupContext() {
        SecurityContextHolder.clearContext();
        MDC.remove(TraceContext.MDC_TRACE_ID);
        if (jdbcTemplate != null) {
            jdbcTemplate.update("DELETE FROM ai_tool_call WHERE trace_id = ?", "trace-sse-propagate-001");
        }
    }

    private String login(String role, String workstation) throws Exception {
        MvcResult res = mockMvc.perform(post("/api/inpatient/v1/demo-auth/token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"role\":\"" + role + "\",\"workstation\":\"" + workstation + "\"}"))
                .andExpect(status().isOk())
                .andReturn();
        return "Bearer " + objectMapper.readTree(res.getResponse().getContentAsString())
                .path("data").path("token").asText();
    }

    @Test
    @DisplayName("审计表落库必须脱敏患者姓名/床号/住院号/电话，严禁原文泄露")
    void auditMustSanitizePatientIdentifiersBeforeInsert() throws Exception {
        String token = login("ATTENDING", "INPATIENT");
        String traceId = "trace-audit-sanitize-001";

        mockMvc.perform(post("/api/inpatient/v1/ai/assistant/chat")
                        .header("Authorization", token)
                        .header(TraceContext.HEADER_REQUEST_ID, traceId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"请问患者张心远在501-01床住院号" + DemoSeedNumbers.inpatientNo(1) + "电话13812345678的过敏交叉注意事项\"}"))
                .andExpect(status().isOk());

        List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT id, trace_id, request_args_json, response_summary_json, status FROM ai_tool_call WHERE trace_id = ?",
                traceId);
        assertThat(rows).isNotEmpty();
        for (Map<String, Object> row : rows) {
            String reqJson = String.valueOf(row.get("REQUEST_ARGS_JSON") != null
                    ? row.get("REQUEST_ARGS_JSON") : row.get("request_args_json"));
            String respJson = String.valueOf(row.get("RESPONSE_SUMMARY_JSON") != null
                    ? row.get("RESPONSE_SUMMARY_JSON") : row.get("response_summary_json"));
            assertThat(reqJson).doesNotContain("张心远", "501-01", DemoSeedNumbers.inpatientNo(1), "13812345678");
            assertThat(respJson).doesNotContain("张心远", "501-01", DemoSeedNumbers.inpatientNo(1), "13812345678");
        }
    }

    @Test
    @DisplayName("SSE 流式对话虚拟线程必须透传请求 X-Request-Id 到审计表 trace_id")
    void streamingChatMustPropagateTraceIdToVirtualThreadAudit() throws Exception {
        String token = login("ATTENDING", "INPATIENT");
        String traceId = "trace-sse-propagate-001";

        MvcResult asyncResult = mockMvc.perform(post("/api/inpatient/v1/ai/assistant/chat/stream")
                        .header("Authorization", token)
                        .header(TraceContext.HEADER_REQUEST_ID, traceId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"查一下过敏规范\"}"))
                .andExpect(request().asyncStarted())
                .andReturn();

        mockMvc.perform(asyncDispatch(asyncResult))
                .andExpect(status().isOk());

        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM ai_tool_call WHERE trace_id = ?", Integer.class, traceId);
        assertThat(count).isNotNull().isGreaterThan(0);
    }

    @Test
    @DisplayName("工具抛出未知内部异常时：回复不泄露原始 SQL/堆栈文本，且审计状态必须为 FAILED")
    void toolUnexpectedRuntimeExceptionMustHideRawDetailsAndAuditFailed() {
        AiPort aiPort = mock(AiPort.class);
        RagKnowledgeService rag = mock(RagKnowledgeService.class);
        JdbcTemplate mockJdbc = mock(JdbcTemplate.class);
        EmrQueryService emrQueries = mock(EmrQueryService.class);
        when(emrQueries.myPatients()).thenReturn(List.of());

        when(aiPort.toolCall(any())).thenReturn(new AiPort.AiToolCallResponse(
                "search_rag_knowledge", new ObjectMapper().createObjectNode().put("query", "青霉素"),
                "deepseek-chat", null, "call-1"));
        when(rag.retrieve(any(), any(), any())).thenThrow(
                new RuntimeException("SQLSyntaxErrorException: table secret_internal_table missing at 10.0.0.9"));

        AssistantChatService service = new AssistantChatService(
                rag,
                mock(NurseAssignmentRecommendService.class),
                mock(AiToolService.class),
                aiPort,
                new ObjectMapper(),
                mockJdbc,
                mock(WardMapper.class),
                mock(AiToolCallMapper.class),
                emrQueries,
                mock(NursingQueryService.class),
                mock(NursingCommandService.class),
                mock(EmrCommandService.class),
                mock(ChargeService.class));

        AuthenticatedActor actor = new AuthenticatedActor(
                "90003", "attending_w1", Set.of(RoleCode.ATTENDING), Set.of("W01"), "1001", "JWT",
                Set.of(), WorkstationMode.INPATIENT);
        SecurityContextHolder.getContext().setAuthentication(new ActorAuthenticationToken(actor));
        MDC.put(TraceContext.MDC_TRACE_ID, "trace-unit-fail-001");

        AssistantChatService.ChatReply reply = service.chat(
                new AssistantChatService.ChatRequest("查青霉素过敏规范", "W01", null, null));

        assertThat(reply.reply())
                .doesNotContain("SQLSyntaxErrorException", "secret_internal_table", "10.0.0.9");

        verify(mockJdbc).update(
                org.mockito.ArgumentMatchers.contains("INSERT INTO ai_tool_call"),
                any(), any(), any(), any(), any(), any(), any(),
                org.mockito.ArgumentMatchers.eq("FAILED"),
                any(), any(), any());
    }

    @Test
    @DisplayName("OUTPATIENT 工作站严禁暴露住院工具、严禁跳转住院页、严禁读取住院患者列表")
    void outpatientWorkstationMustIsolateToolsAndNavigation() {
        AiPort aiPort = mock(AiPort.class);
        EmrQueryService emrQueries = mock(EmrQueryService.class);
        RagKnowledgeService rag = mock(RagKnowledgeService.class);
        when(rag.retrieve(any(), any(), any())).thenReturn(
                new RagRanking.Retrieval(false, null, 0.6d, List.of(), List.of(), RagRanking.Status.OK, false));

        ArgumentCaptor<AiPort.AiToolCallRequest> toolReqCaptor =
                ArgumentCaptor.forClass(AiPort.AiToolCallRequest.class);
        when(aiPort.toolCall(toolReqCaptor.capture())).thenReturn(null);

        AssistantChatService service = new AssistantChatService(
                rag,
                mock(NurseAssignmentRecommendService.class),
                mock(AiToolService.class),
                aiPort,
                new ObjectMapper(),
                mock(JdbcTemplate.class),
                mock(WardMapper.class),
                mock(AiToolCallMapper.class),
                emrQueries,
                mock(NursingQueryService.class),
                mock(NursingCommandService.class),
                mock(EmrCommandService.class),
                mock(ChargeService.class));

        AuthenticatedActor outpatientDoctor = new AuthenticatedActor(
                "90003", "demo_attending", Set.of(RoleCode.ATTENDING), Set.of(), "1001", "JWT",
                Set.of(), WorkstationMode.OUTPATIENT);
        SecurityContextHolder.getContext().setAuthentication(new ActorAuthenticationToken(outpatientDoctor));

        // 1. 门诊会话发给模型的工具清单不得包含任何住院专属工具
        service.chat(new AssistantChatService.ChatRequest("打开住院医嘱并查我的患者", null, null, "99999"));
        assertThat(toolReqCaptor.getAllValues()).isNotEmpty();
        List<String> offeredTools = toolReqCaptor.getValue().tools().stream()
                .map(AiPort.AiToolDefinition::name)
                .toList();
        assertThat(offeredTools).contains("search_rag_knowledge", "navigate");
        assertThat(offeredTools).doesNotContain(
                "patient_info", "patient_emr", "patient_orders", "patient_diagnostics",
                "patient_charges", "list_my_patients", "prefill_orders", "prefill_discharge",
                "prefill_qc_return", "prefill_admission", "nurse_assignment_recommendation");

        // 2. 门诊会话不得调用住院患者列表接口，且不得返回住院页面跳转
        AssistantChatService.ChatReply navReply = service.chat(
                new AssistantChatService.ChatRequest("打开住院床位", null, null, "99999"));
        assertThat(navReply.navigateTo()).isNull();
        assertThat(navReply.encounterId()).isNull();
        verify(emrQueries, never()).myPatients();

        // 3. 门诊会话跳转门诊医生站必须正常放行
        AssistantChatService.ChatReply opNavReply = service.chat(
                new AssistantChatService.ChatRequest("打开门诊医生站", null, null, null));
        assertThat(opNavReply.navigateTo()).isEqualTo("/outpatient");
    }

    @Test
    @DisplayName("SSE 客户端取消后必须停止后续 Agent 循环步骤，避免后端空跑")
    void cancelledStreamMustStopSubsequentAgentSteps() {
        AiPort aiPort = mock(AiPort.class);
        RagKnowledgeService rag = mock(RagKnowledgeService.class);
        when(rag.retrieve(any(), any(), any())).thenReturn(
                new RagRanking.Retrieval(false, null, 0.6d, List.of(), List.of(), RagRanking.Status.OK, false));

        AtomicBoolean cancelled = new AtomicBoolean(false);
        AtomicInteger toolCalls = new AtomicInteger(0);
        when(aiPort.toolCall(any())).thenAnswer(inv -> {
            int n = toolCalls.incrementAndGet();
            if (n == 1) {
                cancelled.set(true);
                return new AiPort.AiToolCallResponse(
                        "search_rag_knowledge",
                        new ObjectMapper().createObjectNode().put("query", "第1步"),
                        "deepseek-chat", null, "call-1");
            }
            return new AiPort.AiToolCallResponse(
                    "search_rag_knowledge",
                    new ObjectMapper().createObjectNode().put("query", "第2步"),
                    "deepseek-chat", null, "call-2");
        });

        AssistantChatService service = new AssistantChatService(
                rag,
                mock(NurseAssignmentRecommendService.class),
                mock(AiToolService.class),
                aiPort,
                new ObjectMapper(),
                mock(JdbcTemplate.class),
                mock(WardMapper.class),
                mock(AiToolCallMapper.class),
                mock(EmrQueryService.class),
                mock(NursingQueryService.class),
                mock(NursingCommandService.class),
                mock(EmrCommandService.class),
                mock(ChargeService.class));

        AuthenticatedActor actor = new AuthenticatedActor(
                "90003", "attending_w1", Set.of(RoleCode.ATTENDING), Set.of("W01"), "1001", "JWT",
                Set.of(), WorkstationMode.INPATIENT);
        SecurityContextHolder.getContext().setAuthentication(new ActorAuthenticationToken(actor));

        List<AssistantChatService.StreamEvent> events = new ArrayList<>();
        service.chat(
                new AssistantChatService.ChatRequest("连续查两个规范", "W01", null, null),
                events::add,
                cancelled::get);

        // 客户端在第一步返回后即取消，不应继续触发第二步 toolCall 或 rag.retrieve
        assertThat(toolCalls.get()).isEqualTo(1);
        verify(rag, never()).retrieve(anyString(), any(), any());
    }

    @Test
    @DisplayName("同会话并发提问必须串行写回历史，不得丢失任何一轮对话")
    void concurrentChatOnSameSessionMustNotLoseTurns() throws Exception {
        AiPort aiPort = mock(AiPort.class);
        CountDownLatch firstEntered = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        when(aiPort.toolCall(any())).thenAnswer(inv -> {
            int n = calls.incrementAndGet();
            if (n == 1) {
                firstEntered.countDown();
                Thread.sleep(60);
            }
            return new AiPort.AiToolCallResponse(null, null, "deepseek-chat", "回复" + n, null);
        });

        AssistantChatService service = new AssistantChatService(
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
                mock(NursingCommandService.class),
                mock(EmrCommandService.class),
                mock(ChargeService.class));

        AuthenticatedActor actor = new AuthenticatedActor(
                "90003", "attending_w1", Set.of(RoleCode.ATTENDING), Set.of("W01"), "1001", "JWT",
                Set.of(), WorkstationMode.INPATIENT);
        SecurityContextHolder.getContext().setAuthentication(new ActorAuthenticationToken(actor));

        AssistantChatService.ChatReply init = service.chat(
                new AssistantChatService.ChatRequest("初始化会话", "W01", null, null));
        String sessionId = init.sessionId();

        try (var pool = Executors.newFixedThreadPool(2)) {
            var f1 = pool.submit(() -> {
                SecurityContextHolder.getContext().setAuthentication(new ActorAuthenticationToken(actor));
                try {
                    return service.chat(new AssistantChatService.ChatRequest("并发问题一", "W01", sessionId, null));
                } finally {
                    SecurityContextHolder.clearContext();
                }
            });
            firstEntered.await(3, TimeUnit.SECONDS);
            var f2 = pool.submit(() -> {
                SecurityContextHolder.getContext().setAuthentication(new ActorAuthenticationToken(actor));
                try {
                    return service.chat(new AssistantChatService.ChatRequest("并发问题二", "W01", sessionId, null));
                } finally {
                    SecurityContextHolder.clearContext();
                }
            });
            f1.get(5, TimeUnit.SECONDS);
            f2.get(5, TimeUnit.SECONDS);
        }

        AssistantChatService.ChatReply loaded = service.openSession(sessionId);
        List<String> userTexts = loaded.history().stream()
                .filter(t -> "user".equals(t.role()))
                .map(AssistantChatService.Turn::text)
                .toList();
        assertThat(userTexts).contains("初始化会话", "并发问题一", "并发问题二");
    }
}
