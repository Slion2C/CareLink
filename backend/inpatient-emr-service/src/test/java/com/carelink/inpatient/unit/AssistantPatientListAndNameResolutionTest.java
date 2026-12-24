package com.carelink.inpatient.unit;

import com.carelink.inpatient.application.ai.AiModels.ToolExecuteRequest;
import com.carelink.inpatient.application.ai.AiModels.ToolExecutionResult;
import com.carelink.inpatient.application.ai.AiToolService;
import com.carelink.inpatient.application.ai.AssistantChatService;
import com.carelink.inpatient.application.ai.RagKnowledgeService;
import com.carelink.inpatient.application.emr.EmrCommandService;
import com.carelink.inpatient.application.emr.EmrModels.EmrPatientBox;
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
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.context.SecurityContextHolder;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 未选患者时的患者列表 list_my_patients 与按 patientName（姓名/患者编号/住院号）解析行为单测。
 * 权限来源统一 mock EmrQueryService.myPatients()（真实实现已按登录人/角色/病区/主管关系过滤）。
 */
class AssistantPatientListAndNameResolutionTest {

    private static final String NO_PATIENT_SELECTED = "请先在 AI 助手顶部选择患者后再查询。";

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
                mock(WardMapper.class),
                mock(AiToolCallMapper.class),
                emrQueries,
                mock(NursingQueryService.class),
                mock(NursingCommandService.class),
                mock(EmrCommandService.class));
        AuthenticatedActor attendant = new AuthenticatedActor(
                "3001", "attending_w1", Set.of(RoleCode.ATTENDING), Set.of("W01"), "D01", "JWT");
        SecurityContextHolder.getContext().setAuthentication(new ActorAuthenticationToken(attendant));
    }

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void modelCallsListMyPatientsAndReturnsOnlyAuthorizedPatientsFromMyPatients() throws Exception {
        when(emrQueries.myPatients()).thenReturn(List.of(
                boxOf("10004", "孙降级", "E3", "IP-DEMO-003", "W02", "B-501", "社区获得性肺炎", "IN_HOSPITAL"),
                boxOf("10005", "周过敏", "E2", "IP-DEMO-002", "W01", "B-502", "慢性阻塞性肺疾病急性加重", "IN_HOSPITAL")));
        selectTool("list_my_patients", "{}");

        AssistantChatService.ChatReply reply = service.chat(new AssistantChatService.ChatRequest("我有哪些患者", null, null, null));

        assertThat(reply.toolUsed()).isEqualTo("list_my_patients");
        assertThat(reply.reply())
                .contains("共 2 位可访问的在院患者")
                .contains("孙降级").contains("10004").contains("IP-DEMO-003")
                .contains("周过敏").contains("10005").contains("IP-DEMO-002")
                .contains("慢性阻塞性肺疾病急性加重")
                .contains("W01").contains("B-502")
                .contains("IN_HOSPITAL").contains("在院")
                .doesNotContain("无权访问患者");
        verify(emrQueries, org.mockito.Mockito.atLeastOnce()).myPatients();
    }

    @Test
    void listMyPatientsReturnsClearEmptyMessageWhenNoAccessiblePatientsAndDoesNotThrow() throws Exception {
        when(emrQueries.myPatients()).thenReturn(List.of());
        selectTool("list_my_patients", "{}");

        AssistantChatService.ChatReply reply = service.chat(new AssistantChatService.ChatRequest("我的患者", null, null, null));

        assertThat(reply.toolUsed()).isEqualTo("list_my_patients");
        assertThat(reply.reply()).contains("当前没有可访问的在院患者");
        assertThat(reply.reply()).doesNotContain(NO_PATIENT_SELECTED);
    }

    @Test
    void listMyPatientsLimitsToTwentyAndMarksTotalAndTruncation() throws Exception {
        List<EmrPatientBox> many = new ArrayList<>();
        for (int i = 1; i <= 25; i++) {
            many.add(boxOf("P%04d".formatted(i), "患者" + i, "E" + i, "IP-" + i, "W01", "B-" + i, "诊断" + i, "IN_HOSPITAL"));
        }
        when(emrQueries.myPatients()).thenReturn(many);
        selectTool("list_my_patients", "{}");

        AssistantChatService.ChatReply reply = service.chat(new AssistantChatService.ChatRequest("患者列表", null, null, null));

        assertThat(reply.toolUsed()).isEqualTo("list_my_patients");
        assertThat(reply.reply())
                .contains("共 25 位可访问的在院患者")
                .contains("仅显示前 20 位")
                .contains("其余 5 位未显示")
                .contains("P0001").contains("P0020")
                .doesNotContain("P0021").doesNotContain("P0025");
    }

    @Test
    void keywordFallbackRoutesPatientListPhrasesToMyPatientsWithoutModel() throws Exception {
        when(emrQueries.myPatients()).thenReturn(List.of(
                boxOf("10005", "周过敏", "E2", "IP-DEMO-002", "W01", "B-502", "慢性阻塞性肺疾病急性加重", "IN_HOSPITAL")));
        // AiPort.toolCall 默认返回 null -> 关键词降级路径

        for (String message : List.of("我的患者", "我有哪些患者", "患者列表", "管床患者", "我管的病人", "住院患者", "我的病人")) {
            AssistantChatService.ChatReply reply = service.chat(new AssistantChatService.ChatRequest(message, null, null, null));
            assertThat(reply.toolUsed()).as("message=%s", message).isEqualTo("list_my_patients");
            assertThat(reply.reply()).as("message=%s", message).contains("周过敏").contains("IP-DEMO-002");
        }
    }

    @Test
    void unselectedPatientResolvesByNameForPatientInfoAndOrdersWithoutNoPatientSelected() throws Exception {
        when(emrQueries.myPatients()).thenReturn(List.of(
                boxOf("10001", "张心远", "E1", "IP-DEMO-001", "W01", "B-501", "社区获得性肺炎", "IN_HOSPITAL"),
                boxOf("10005", "周过敏", "E2", "IP-DEMO-002", "W01", "B-502", "慢性阻塞性肺疾病急性加重", "IN_HOSPITAL")));
        when(aiToolService.execute(eq("get_patient_context"), anyString(), any(ToolExecuteRequest.class)))
                .thenReturn(new ToolExecutionResult("get_patient_context", "SUCCEEDED", Map.ofEntries(
                        Map.entry("encounterId", "E2"),
                        Map.entry("patientId", "10005"),
                        Map.entry("departmentId", "1001"),
                        Map.entry("gender", "M"),
                        Map.entry("age", 67),
                        Map.entry("allergyStatus", "HAS_ALLERGY"),
                        Map.entry("inpatientNo", "IP-DEMO-002"),
                        Map.entry("status", "IN_HOSPITAL"),
                        Map.entry("admissionDiagnosisName", "慢性阻塞性肺疾病急性加重"),
                        Map.entry("wardCode", "W01"),
                        Map.entry("wardName", "心内科一病区"),
                        Map.entry("roomNo", "502"),
                        Map.entry("bedCode", "502-01"),
                        Map.entry("bedStatus", "OCCUPIED"),
                        Map.entry("attendingDoctorId", "3001"),
                        Map.entry("allergies", List.of(Map.of("allergen", "青霉素", "severity", "SEVERE", "status", "CONFIRMED")))
                ), false, null, null, null));
        selectTool("patient_info", "{\"patientName\":\"周过敏\"}");

        AssistantChatService.ChatReply infoReply = service.chat(
                new AssistantChatService.ChatRequest("周过敏的患者信息", null, null, null));

        assertThat(infoReply.toolUsed()).isEqualTo("patient_info");
        assertThat(infoReply.reply()).contains("10005").contains("IP-DEMO-002").contains("慢性阻塞性肺疾病急性加重")
                .doesNotContain(NO_PATIENT_SELECTED).doesNotContain("请先在 AI 助手顶部选择患者");
        assertThat(infoReply.encounterId()).isEqualTo("E2");
        verify(aiToolService).execute(eq("get_patient_context"), anyString(),
                argThat(command -> "E2".equals(command.encounterId())));

        when(aiToolService.execute(eq("get_active_orders"), anyString(), any(ToolExecuteRequest.class)))
                .thenReturn(new ToolExecutionResult("get_active_orders", "SUCCEEDED", Map.of(
                        "orders", List.of(Map.of(
                                "orderId", "O-1",
                                "orderType", "LONG",
                                "items", List.of("异丙托溴铵"),
                                "executionPlans", Map.of("total", 1, "byStatus", Map.of("PENDING", 1))))
                ), false, null, null, null));
        selectTool("patient_orders", "{\"patientName\":\"IP-DEMO-002\"}");

        AssistantChatService.ChatReply ordersReply = service.chat(
                new AssistantChatService.ChatRequest("周过敏的有效医嘱", null, null, null));

        assertThat(ordersReply.toolUsed()).isEqualTo("patient_orders");
        assertThat(ordersReply.reply()).contains("异丙托溴铵").doesNotContain(NO_PATIENT_SELECTED);
        verify(aiToolService).execute(eq("get_active_orders"), anyString(),
                argThat(command -> "E2".equals(command.encounterId())));
    }

    @Test
    void unselectedInvalidOrUnauthorizedPatientNameReturnsNotFoundInsteadOfNoPatientSelectedAndNeverLeaks() throws Exception {
        when(emrQueries.myPatients()).thenReturn(List.of(
                boxOf("10005", "周过敏", "E2", "IP-DEMO-002", "W01", "B-502", "慢性阻塞性肺疾病急性加重", "IN_HOSPITAL")));
        selectTool("patient_info", "{\"patientName\":\"无权限患者\"}");

        AssistantChatService.ChatReply reply = service.chat(
                new AssistantChatService.ChatRequest("无权限患者的信息", null, null, null));

        assertThat(reply.toolUsed()).isEqualTo("patient_info");
        assertThat(reply.reply())
                .contains("未找到你有权访问的患者「无权限患者」")
                .contains("我有哪些患者")
                .doesNotContain(NO_PATIENT_SELECTED);
        verify(aiToolService, never()).execute(anyString(), anyString(), any(ToolExecuteRequest.class));
    }

    @Test
    void selectedPatientWithMismatchedInvalidNameReturnsNotFoundAndDoesNotReadSelectedPatient() throws Exception {
        when(emrQueries.myPatients()).thenReturn(List.of(
                boxOf("10001", "张心远", "E1", "IP-DEMO-001", "W01", "B-501", "社区获得性肺炎", "IN_HOSPITAL")));
        selectTool("patient_orders", "{\"patientName\":\"李不存在\"}");

        AssistantChatService.ChatReply reply = service.chat(
                new AssistantChatService.ChatRequest("李不存在有什么医嘱", null, null, "E1"));

        assertThat(reply.toolUsed()).isEqualTo("patient_orders");
        assertThat(reply.reply())
                .contains("未找到你有权访问的患者「李不存在」")
                .doesNotContain(NO_PATIENT_SELECTED);
        verify(aiToolService, never()).execute(anyString(), anyString(), any(ToolExecuteRequest.class));
    }

    @Test
    void unselectedWithoutPatientNameStillReturnsNoPatientSelectedSafeFallback() throws Exception {
        when(emrQueries.myPatients()).thenReturn(List.of(
                boxOf("10005", "周过敏", "E2", "IP-DEMO-002", "W01", "B-502", "慢性阻塞性肺疾病急性加重", "IN_HOSPITAL")));
        selectTool("patient_info", "{}");

        AssistantChatService.ChatReply reply = service.chat(
                new AssistantChatService.ChatRequest("查看患者信息", null, null, null));

        assertThat(reply.toolUsed()).isEqualTo("patient_info");
        assertThat(reply.reply()).isEqualTo(NO_PATIENT_SELECTED);
        verify(aiToolService, never()).execute(anyString(), anyString(), any(ToolExecuteRequest.class));
    }

    private void selectTool(String toolName, String argsJson) throws Exception {
        when(aiPort.toolCall(any())).thenReturn(new AiPort.AiToolCallResponse(
                toolName, objectMapper.readTree(argsJson), "deepseek-chat", null, "call_" + toolName));
    }

    private static EmrPatientBox boxOf(
            String patientId,
            String patientName,
            String encounterId,
            String inpatientNo,
            String wardId,
            String bedId,
            String diagnosis,
            String status
    ) {
        return new EmrPatientBox(
                patientId, patientName, encounterId, inpatientNo, wardId, bedId, diagnosis,
                OffsetDateTime.parse("2026-12-22T01:00:00Z"), status, "UNKNOWN",
                0, null, null, null, null);
    }
}
