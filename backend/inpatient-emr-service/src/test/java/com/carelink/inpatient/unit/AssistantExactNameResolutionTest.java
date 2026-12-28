package com.carelink.inpatient.unit;

import com.carelink.inpatient.application.ai.AiModels.ToolExecuteRequest;
import com.carelink.inpatient.application.ai.AiModels.ToolExecutionResult;
import com.carelink.inpatient.application.ai.AiToolService;
import com.carelink.inpatient.application.ai.AssistantChatService;
import com.carelink.inpatient.application.ai.RagKnowledgeService;
import com.carelink.inpatient.application.discharge.ChargeService;
import com.carelink.inpatient.application.emr.EmrCommandService;
import com.carelink.inpatient.application.emr.EmrModels.EmrPatientBox;
import com.carelink.inpatient.application.emr.EmrQueryService;
import com.carelink.inpatient.application.nursing.NurseAssignmentRecommendService;
import com.carelink.inpatient.application.nursing.NursingCommandService;
import com.carelink.inpatient.application.nursing.NursingQueryService;
import com.carelink.inpatient.application.port.AiPort;
import com.carelink.inpatient.application.port.WardRepository;
import com.carelink.inpatient.infrastructure.persistence.mapper.AiToolCallMapper;
import com.carelink.inpatient.infrastructure.security.ActorAuthenticationToken;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.context.SecurityContextHolder;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * AI 助手姓名解析精确匹配：同名多患者列候选请确认、近名只建议不自动选、
 * 精确单命中（含同前缀长名在前）才读取该患者；澄清为终态（模型不得自行消歧、
 * 汇总不得改写），规则降级原话点名与已选不一致须拦截，病历草稿子串不算精确匹配。
 */
class AssistantExactNameResolutionTest {

    private ObjectMapper objectMapper;
    private AiPort aiPort;
    private AiToolService aiToolService;
    private EmrQueryService emrQueries;
    private AssistantChatService service;

    @BeforeEach
    void setUp() {
        objectMapper = new ObjectMapper();
        aiPort = mock(AiPort.class);
        aiToolService = mock(AiToolService.class);
        emrQueries = mock(EmrQueryService.class);
        service = new AssistantChatService(
                mock(RagKnowledgeService.class),
                mock(NurseAssignmentRecommendService.class),
                aiToolService,
                aiPort,
                objectMapper,
                mock(JdbcTemplate.class),
                mock(WardRepository.class),
                mock(AiToolCallMapper.class),
                emrQueries,
                mock(NursingQueryService.class),
                mock(NursingCommandService.class),
                mock(EmrCommandService.class),
                mock(ChargeService.class));
        AuthenticatedActor attendant = new AuthenticatedActor(
                "3001", "attending_w1", Set.of(RoleCode.ATTENDING), Set.of("W01"), "1001", "JWT");
        SecurityContextHolder.getContext().setAuthentication(new ActorAuthenticationToken(attendant));
    }

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void sameNameMultiplePatientsAsksClarificationAndReadsNobody() throws Exception {
        when(emrQueries.myPatients()).thenReturn(List.of(
                boxOf("10001", "张伟", "E1", "IP-1001", "心内科一病区", "501-01"),
                boxOf("10002", "张伟", "E2", "IP-1002", "心内科二病区", "502-01")));
        selectTool("patient_info", "{\"patientName\":\"张伟\"}");

        AssistantChatService.ChatReply reply = service.chat(
                new AssistantChatService.ChatRequest("张伟的患者信息", null, null, null));

        assertThat(reply.reply())
                .contains("2 位与「张伟」精确匹配")
                .contains("没有自动选择")
                .contains("10001").contains("IP-1001").contains("501-01")
                .contains("10002").contains("IP-1002").contains("502-01")
                .contains("补充患者编号或住院号");
        assertThat(reply.encounterId()).isNull();
        verify(aiToolService, never()).execute(anyString(), anyString(), any(ToolExecuteRequest.class));
    }

    @Test
    void sameNameDisambiguatedByInpatientNoResolvesExactly() throws Exception {
        when(emrQueries.myPatients()).thenReturn(List.of(
                boxOf("10001", "张伟", "E1", "IP-1001", "心内科一病区", "501-01"),
                boxOf("10002", "张伟", "E2", "IP-1002", "心内科二病区", "502-01")));
        when(aiToolService.execute(eq("get_patient_context"), anyString(), any(ToolExecuteRequest.class)))
                .thenReturn(patientContext("E2", "10002", "IP-1002"));
        selectTool("patient_info", "{\"patientName\":\"IP-1002\"}");

        AssistantChatService.ChatReply reply = service.chat(
                new AssistantChatService.ChatRequest("住院号IP-1002的患者信息", null, null, null));

        assertThat(reply.encounterId()).isEqualTo("E2");
        verify(aiToolService).execute(eq("get_patient_context"), anyString(),
                argThat(command -> "E2".equals(command.encounterId())));
    }

    @Test
    void nearNameSubstringAndTypoOnlySuggestAndReadNobody() throws Exception {
        when(emrQueries.myPatients()).thenReturn(List.of(
                boxOf("10005", "周过敏", "E2", "IP-1002", "心内科一病区", "502-01")));

        // 子串近名：旧逻辑 contains 取首个会直接选人，现只建议
        selectTool("patient_info", "{\"patientName\":\"周过\"}");
        AssistantChatService.ChatReply substring = service.chat(
                new AssistantChatService.ChatRequest("周过的信息", null, null, null));
        assertThat(substring.reply())
                .contains("未找到与「周过」精确匹配")
                .contains("没有自动选择相近姓名")
                .contains("周过敏").contains("10005").contains("IP-1002");
        assertThat(substring.encounterId()).isNull();

        // 一字之差近名：同样只建议
        selectTool("patient_info", "{\"patientName\":\"周过民\"}");
        AssistantChatService.ChatReply typo = service.chat(
                new AssistantChatService.ChatRequest("周过民的信息", null, null, null));
        assertThat(typo.reply())
                .contains("未找到与「周过民」精确匹配")
                .contains("周过敏");
        assertThat(typo.encounterId()).isNull();

        verify(aiToolService, never()).execute(anyString(), anyString(), any(ToolExecuteRequest.class));
    }

    @Test
    void exactSingleHitWinsOverLongerNameSharingPrefixListedFirst() throws Exception {
        // 张三丰在列表在前：旧 contains 逻辑查「张三」会先命中张三丰，现精确命中张三本人
        when(emrQueries.myPatients()).thenReturn(List.of(
                boxOf("10009", "张三丰", "E9", "IP-1009", "心内科一病区", "509-01"),
                boxOf("10003", "张三", "E3", "IP-1003", "心内科一病区", "503-01")));
        when(aiToolService.execute(eq("get_patient_context"), anyString(), any(ToolExecuteRequest.class)))
                .thenReturn(patientContext("E3", "10003", "IP-1003"));
        selectTool("patient_info", "{\"patientName\":\"张三\"}");

        AssistantChatService.ChatReply reply = service.chat(
                new AssistantChatService.ChatRequest("张三的患者信息", null, null, null));

        assertThat(reply.encounterId()).isEqualTo("E3");
        verify(aiToolService).execute(eq("get_patient_context"), anyString(),
                argThat(command -> "E3".equals(command.encounterId())));
    }

    @Test
    void clarificationIsTerminalModelCannotDisambiguateOrRewriteViaSseSynthesis() throws Exception {
        when(emrQueries.myPatients()).thenReturn(List.of(
                boxOf("10001", "张伟", "E1", "IP-1001", "心内科一病区", "501-01"),
                boxOf("10002", "张伟", "E2", "IP-1002", "心内科二病区", "502-01")));
        // 模型第一步查同名得澄清后，第二步试图拿候选住院号自行消歧——不得被执行
        AtomicInteger selections = new AtomicInteger();
        when(aiPort.toolCall(any())).thenAnswer(invocation -> selections.incrementAndGet() == 1
                ? new AiPort.AiToolCallResponse("patient_info",
                        objectMapper.readTree("{\"patientName\":\"张伟\"}"), "deepseek-chat", null, "call_1")
                : new AiPort.AiToolCallResponse("patient_info",
                        objectMapper.readTree("{\"patientName\":\"IP-1001\"}"), "deepseek-chat", null, "call_2"));
        // 若 SSE 汇总改写澄清文本，会经 structured/chatStream 产出这句——不得出现
        when(aiPort.structured(any())).thenReturn(new AiPort.AiStructuredResponse(
                "req-1", "deepseek-chat", "1",
                objectMapper.createObjectNode().put("reply", "模型改写：已为你选择第一位张伟")));

        List<AssistantChatService.StreamEvent> events = new ArrayList<>();
        AssistantChatService.ChatReply reply = service.chat(
                new AssistantChatService.ChatRequest("张伟的患者信息", null, null, null), events::add);

        assertThat(reply.reply())
                .contains("2 位与「张伟」精确匹配")
                .contains("没有自动选择")
                .contains("10001").contains("10002")
                .doesNotContain("模型改写");
        assertThat(reply.steps()).hasSize(1);
        assertThat(reply.encounterId()).isNull();
        assertThat(events).noneMatch(event -> "token".equals(event.type()));
        verify(aiPort, times(1)).toolCall(any());
        verify(aiPort, never()).structured(any());
        verify(aiPort, never()).chatStream(any());
        verify(aiToolService, never()).execute(anyString(), anyString(), any(ToolExecuteRequest.class));
    }

    @Test
    void ruleFallbackMentionedOtherPatientThanSelectedIsClarifiedNotReadSelected() {
        when(emrQueries.myPatients()).thenReturn(List.of(
                boxOf("10003", "张三", "E3", "IP-1003", "心内科一病区", "503-01"),
                boxOf("10009", "张三丰", "E9", "IP-1009", "心内科一病区", "509-01")));
        // AiPort.toolCall 默认返回 null -> 规则/joint 降级，无 patientName 参数
        AssistantChatService.ChatReply reply = service.chat(
                new AssistantChatService.ChatRequest("张三丰的患者信息", null, null, "E3"));

        assertThat(reply.reply())
                .contains("原话提到「张三丰」")
                .contains("与当前已选患者「张三（住院号：IP-1003）」不一致")
                .contains("没有按已选患者查询")
                .contains("10009").contains("IP-1009");
        // 不静默切换到点名患者，已选保持不变
        assertThat(reply.encounterId()).isEqualTo("E3");
        verify(aiToolService, never()).execute(anyString(), anyString(), any(ToolExecuteRequest.class));

        // 正对照：已选张三丰、原话点名张三丰（「张三」只是其子串）照常读取已选患者
        when(aiToolService.execute(eq("get_patient_context"), anyString(), any(ToolExecuteRequest.class)))
                .thenReturn(patientContext("E9", "10009", "IP-1009"));
        AssistantChatService.ChatReply selected = service.chat(
                new AssistantChatService.ChatRequest("张三丰的患者信息", null, null, "E9"));
        assertThat(selected.reply()).doesNotContain("不一致");
        assertThat(selected.encounterId()).isEqualTo("E9");
        verify(aiToolService).execute(eq("get_patient_context"), anyString(),
                argThat(command -> "E9".equals(command.encounterId())));
    }

    @Test
    void draftSubstringNameIsNotExactMatchAndDoesNotWriteToLongerNamedSelectedPatient() throws Exception {
        when(emrQueries.myPatients()).thenReturn(List.of(
                boxOf("10009", "张三丰", "E9", "IP-1009", "心内科一病区", "509-01"),
                boxOf("10003", "张三", "E3", "IP-1003", "心内科一病区", "503-01")));

        // 模型传参「张三」、已选张三丰：子串不算精确匹配，不得串写进张三丰病历
        selectTool("draft_emr_record", "{\"patientName\":\"张三\",\"content\":\"病情较前好转\"}");
        AssistantChatService.ChatReply byLabel = service.chat(
                new AssistantChatService.ChatRequest("把病情好转写进病历", null, null, "E9"));
        assertThat(byLabel.reply()).contains("不一致").contains("未生成草稿");
        assertThat(byLabel.action()).isNull();

        // 原话点名张三、已选张三丰：同样拦截（旧逻辑因已选姓名包含「张三」而放行串写）
        selectTool("draft_emr_record", "{\"content\":\"病情较前好转\"}");
        AssistantChatService.ChatReply byMessage = service.chat(
                new AssistantChatService.ChatRequest("张三今天病情好转，写进病历", null, null, "E9"));
        assertThat(byMessage.reply()).contains("不一致").contains("未生成草稿");
        assertThat(byMessage.action()).isNull();

        // 正对照：原话与传参均为已选患者完整姓名张三丰，草稿照常准备
        selectTool("draft_emr_record", "{\"patientName\":\"张三丰\",\"content\":\"病情较前好转\"}");
        AssistantChatService.ChatReply matched = service.chat(
                new AssistantChatService.ChatRequest("张三丰今天病情好转，写进病历", null, null, "E9"));
        assertThat(matched.action()).isNotNull();
        assertThat(matched.action().payload()).containsEntry("encounterId", "E9");
    }

    private void selectTool(String toolName, String argsJson) throws Exception {
        when(aiPort.toolCall(any())).thenReturn(new AiPort.AiToolCallResponse(
                toolName, objectMapper.readTree(argsJson), "deepseek-chat", null, "call_" + toolName));
    }

    private static ToolExecutionResult patientContext(String encounterId, String patientId, String inpatientNo) {
        return new ToolExecutionResult("get_patient_context", "SUCCEEDED", Map.of(
                "encounterId", encounterId,
                "patientId", patientId,
                "inpatientNo", inpatientNo,
                "status", "IN_HOSPITAL",
                "admissionDiagnosisName", "社区获得性肺炎",
                "allergyStatus", "UNKNOWN"), false, null, null, null);
    }

    private static EmrPatientBox boxOf(String patientId, String patientName, String encounterId,
                                       String inpatientNo, String wardName, String bedNo) {
        return new EmrPatientBox(
                patientId, patientName, encounterId, inpatientNo, "9001", "8001", wardName, bedNo,
                "社区获得性肺炎", OffsetDateTime.parse("2026-12-22T01:00:00Z"), "IN_HOSPITAL",
                "UNKNOWN", 0, null, null, null, null);
    }
}
