package com.carelink.inpatient.unit;

import com.carelink.inpatient.application.ai.AiModels.ToolExecuteRequest;
import com.carelink.inpatient.application.ai.AiModels.ToolExecutionResult;
import com.carelink.inpatient.application.ai.AiToolService;
import com.carelink.inpatient.application.ai.AssistantChatService;
import com.carelink.inpatient.application.ai.RagKnowledgeService;
import com.carelink.inpatient.application.discharge.ChargeService;
import com.carelink.inpatient.application.discharge.DischargeModels.AccountSummary;
import com.carelink.inpatient.application.discharge.DischargeModels.CategorySummary;
import com.carelink.inpatient.application.emr.EmrCommandService;
import com.carelink.inpatient.application.emr.EmrModels.EmrPatientBox;
import com.carelink.inpatient.application.emr.EmrQueryService;
import com.carelink.inpatient.application.nursing.NurseAssignmentRecommendService;
import com.carelink.inpatient.application.nursing.NursingCommandService;
import com.carelink.inpatient.application.nursing.NursingQueryService;
import com.carelink.inpatient.application.port.AiPort;
import com.carelink.inpatient.infrastructure.persistence.mapper.AiToolCallMapper;
import com.carelink.inpatient.application.port.WardRepository;
import com.carelink.inpatient.infrastructure.security.ActorAuthenticationToken;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.context.SecurityContextHolder;

import java.math.BigDecimal;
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
    private ChargeService chargeService;
    private AssistantChatService service;

    @BeforeEach
    void setUp() {
        objectMapper = new ObjectMapper();
        aiPort = mock(AiPort.class);
        aiToolService = mock(AiToolService.class);
        emrQueries = mock(EmrQueryService.class);
        chargeService = mock(ChargeService.class);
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
                chargeService);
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
                boxOf("10004", "孙降级", "E3", "IP-20261221-1003", "W02", "B-501", "社区获得性肺炎", "IN_HOSPITAL"),
                boxOf("10005", "周过敏", "E2", "IP-20261224-1002", "W01", "B-502", "慢性阻塞性肺疾病急性加重", "IN_HOSPITAL")));
        selectTool("list_my_patients", "{}");

        AssistantChatService.ChatReply reply = service.chat(new AssistantChatService.ChatRequest("我有哪些患者", null, null, null));

        assertThat(reply.toolUsed()).isEqualTo("list_my_patients");
        assertThat(reply.reply())
                .contains("共 2 位可访问的在院患者")
                .contains("孙降级").contains("10004").contains("IP-20261221-1003")
                .contains("周过敏").contains("10005").contains("IP-20261224-1002")
                .contains("慢性阻塞性肺疾病急性加重")
                .contains("W01").contains("B-502")
                .contains("在院状态：在院").doesNotContain("IN_HOSPITAL")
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
                boxOf("10005", "周过敏", "E2", "IP-20261224-1002", "W01", "B-502", "慢性阻塞性肺疾病急性加重", "IN_HOSPITAL")));
        // AiPort.toolCall 默认返回 null -> 关键词降级路径

        for (String message : List.of("我的患者", "我有哪些患者", "患者列表", "管床患者", "我管的病人", "住院患者", "我的病人")) {
            AssistantChatService.ChatReply reply = service.chat(new AssistantChatService.ChatRequest(message, null, null, null));
            assertThat(reply.toolUsed()).as("message=%s", message).isEqualTo("list_my_patients");
            assertThat(reply.reply()).as("message=%s", message).contains("周过敏").contains("IP-20261224-1002");
        }
    }

    @Test
    void unselectedPatientResolvesByNameForPatientInfoAndOrdersWithoutNoPatientSelected() throws Exception {
        when(emrQueries.myPatients()).thenReturn(List.of(
                boxOf("10001", "张心远", "E1", "IP-20261223-1001", "W01", "B-501", "社区获得性肺炎", "IN_HOSPITAL"),
                boxOf("10005", "周过敏", "E2", "IP-20261224-1002", "W01", "B-502", "慢性阻塞性肺疾病急性加重", "IN_HOSPITAL")));
        when(aiToolService.execute(eq("get_patient_context"), anyString(), any(ToolExecuteRequest.class)))
                .thenReturn(new ToolExecutionResult("get_patient_context", "SUCCEEDED", Map.ofEntries(
                        Map.entry("encounterId", "E2"),
                        Map.entry("patientId", "10005"),
                        Map.entry("departmentId", "1001"),
                        Map.entry("gender", "M"),
                        Map.entry("age", 67),
                        Map.entry("allergyStatus", "HAS_ALLERGY"),
                        Map.entry("inpatientNo", "IP-20261224-1002"),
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
        assertThat(infoReply.reply()).contains("10005").contains("IP-20261224-1002").contains("慢性阻塞性肺疾病急性加重")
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
        selectTool("patient_orders", "{\"patientName\":\"IP-20261224-1002\"}");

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
                boxOf("10005", "周过敏", "E2", "IP-20261224-1002", "W01", "B-502", "慢性阻塞性肺疾病急性加重", "IN_HOSPITAL")));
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
                boxOf("10001", "张心远", "E1", "IP-20261223-1001", "W01", "B-501", "社区获得性肺炎", "IN_HOSPITAL")));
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
                boxOf("10005", "周过敏", "E2", "IP-20261224-1002", "W01", "B-502", "慢性阻塞性肺疾病急性加重", "IN_HOSPITAL")));
        selectTool("patient_info", "{}");

        AssistantChatService.ChatReply reply = service.chat(
                new AssistantChatService.ChatRequest("查看患者信息", null, null, null));

        assertThat(reply.toolUsed()).isEqualTo("patient_info");
        assertThat(reply.reply()).isEqualTo(NO_PATIENT_SELECTED);
        verify(aiToolService, never()).execute(anyString(), anyString(), any(ToolExecuteRequest.class));
    }

    @Test
    void keywordFallbackChargesSelfPayAnswersOnlySelfPayAmount() {
        when(emrQueries.myPatients()).thenReturn(List.of(
                boxOf("10004", "孙降级", "E3", "IP-20261221-1003", "W02", "B-501", "社区获得性肺炎", "IN_HOSPITAL")));
        when(chargeService.account("E3")).thenReturn(accountOf());
        // AiPort.toolCall 默认返回 null -> 关键词降级，姓名从消息解析

        AssistantChatService.ChatReply reply = service.chat(
                new AssistantChatService.ChatRequest("孙降级自付多少钱", null, null, null));

        assertThat(reply.toolUsed()).isEqualTo("patient_charges");
        assertThat(reply.reply())
                .contains("自付金额 ¥300.00").contains("职工医保")
                .doesNotContain("费用总额").doesNotContain("可报销").doesNotContain("药品费")
                .doesNotContain("¥1000.00").doesNotContain("¥600.00");
        verify(chargeService).account("E3");
    }

    @Test
    void keywordFallbackChargesOverviewIncludesTotalsAndCategories() {
        when(emrQueries.myPatients()).thenReturn(List.of(
                boxOf("10004", "孙降级", "E3", "IP-20261221-1003", "W02", "B-501", "社区获得性肺炎", "IN_HOSPITAL")));
        when(chargeService.account("E3")).thenReturn(accountOf());

        AssistantChatService.ChatReply reply = service.chat(
                new AssistantChatService.ChatRequest("孙降级费用概览", null, null, null));

        assertThat(reply.toolUsed()).isEqualTo("patient_charges");
        assertThat(reply.reply())
                .contains("费用总额：¥1000.00").contains("自付金额：¥300.00")
                .contains("可报销金额：¥600.00").contains("待确认拆分：¥100.00")
                .contains("已结算：¥400.00").contains("待结算：¥600.00")
                .contains("职工医保")
                .contains("药品费：¥700.00（3 项）").contains("检查费：¥300.00（2 项）");
    }

    @Test
    void modelAspectReimbursableAnswersOnlyReimbursableAmount() throws Exception {
        when(emrQueries.myPatients()).thenReturn(List.of(
                boxOf("10004", "孙降级", "E3", "IP-20261221-1003", "W02", "B-501", "社区获得性肺炎", "IN_HOSPITAL")));
        when(chargeService.account("E3")).thenReturn(accountOf());
        selectTool("patient_charges", "{\"patientName\":\"孙降级\",\"aspect\":\"reimbursable\"}");

        AssistantChatService.ChatReply reply = service.chat(
                new AssistantChatService.ChatRequest("孙降级能报销多少", null, null, null));

        assertThat(reply.toolUsed()).isEqualTo("patient_charges");
        assertThat(reply.reply()).contains("可报销金额 ¥600.00")
                .doesNotContain("自付").doesNotContain("费用总额").doesNotContain("药品费");
    }

    @Test
    void headNurseAspectCareLevelAnswersOnlyCareLevelStageEffectiveDateAndAssessor() throws Exception {
        setActor(RoleCode.HEAD_NURSE);
        when(emrQueries.myPatients()).thenReturn(List.of(
                boxOf("10005", "周过敏", "E2", "IP-20261224-1002", "W01", "B-502", "慢性阻塞性肺疾病急性加重", "IN_HOSPITAL")));
        when(aiToolService.execute(eq("get_patient_context"), anyString(), any(ToolExecuteRequest.class)))
                .thenReturn(patientContextWithCareLevel(true));
        selectTool("patient_info", "{\"patientName\":\"周过敏\",\"aspect\":\"care_level\"}");

        AssistantChatService.ChatReply reply = service.chat(
                new AssistantChatService.ChatRequest("周过敏护理级别是什么", null, null, null));

        assertThat(reply.toolUsed()).isEqualTo("patient_info");
        assertThat(reply.reply())
                .contains("一级护理").contains("分期：进展期")
                .contains("生效日期：2026-12-24").contains("评估人：护士长")
                .doesNotContain("过敏").doesNotContain("青霉素")
                .doesNotContain("入院诊断").doesNotContain("住院位置")
                .doesNotContain("慢性阻塞性肺疾病").doesNotContain(NO_PATIENT_SELECTED);
        assertThat(reply.encounterId()).isEqualTo("E2");
    }

    @Test
    void keywordFallbackCareLevelAndStageResolvePatientByNameInMessage() {
        setActor(RoleCode.HEAD_NURSE);
        when(emrQueries.myPatients()).thenReturn(List.of(
                boxOf("10005", "周过敏", "E2", "IP-20261224-1002", "W01", "B-502", "慢性阻塞性肺疾病急性加重", "IN_HOSPITAL")));
        when(aiToolService.execute(eq("get_patient_context"), anyString(), any(ToolExecuteRequest.class)))
                .thenReturn(patientContextWithCareLevel(true));
        // AiPort.toolCall 默认返回 null -> 关键词降级；未选患者按消息中姓名解析

        for (String message : List.of("周过敏护理级别", "周过敏的护理分期", "周过敏分期", "查看周过敏护理级别")) {
            AssistantChatService.ChatReply reply = service.chat(
                    new AssistantChatService.ChatRequest(message, null, null, null));
            assertThat(reply.toolUsed()).as("message=%s", message).isEqualTo("patient_info");
            assertThat(reply.reply()).as("message=%s", message)
                    .contains("一级护理").contains("分期：进展期")
                    .doesNotContain("青霉素").doesNotContain("入院诊断")
                    .doesNotContain(NO_PATIENT_SELECTED);
        }
    }

    @Test
    void patientInfoOverviewIncludesCareLevelAndUnassessedFallbackNotesNoStage() throws Exception {
        when(emrQueries.myPatients()).thenReturn(List.of(
                boxOf("10005", "周过敏", "E2", "IP-20261224-1002", "W01", "B-502", "慢性阻塞性肺疾病急性加重", "IN_HOSPITAL")));
        when(aiToolService.execute(eq("get_patient_context"), anyString(), any(ToolExecuteRequest.class)))
                .thenReturn(patientContextWithCareLevel(true));
        selectTool("patient_info", "{\"patientName\":\"周过敏\"}");

        AssistantChatService.ChatReply overview = service.chat(
                new AssistantChatService.ChatRequest("周过敏患者信息概览", null, null, null));

        assertThat(overview.reply())
                .contains("护理级别：一级护理（分期：进展期，生效日期：2026-12-24，评估人：护士长）")
                .contains("过敏状态").contains("入院诊断");

        when(aiToolService.execute(eq("get_patient_context"), anyString(), any(ToolExecuteRequest.class)))
                .thenReturn(patientContextWithCareLevel(false));
        AssistantChatService.ChatReply unassessed = service.chat(
                new AssistantChatService.ChatRequest("周过敏患者信息概览", null, null, null));

        assertThat(unassessed.reply())
                .contains("护理级别：二级护理（未评估分期，为住院记录当前护理级别）")
                .doesNotContain("分期：").doesNotContain("生效日期：").doesNotContain("评估人：");
    }

    private void setActor(RoleCode role) {
        AuthenticatedActor actor = new AuthenticatedActor(
                "90006", "head_nurse_w1", Set.of(role), Set.of("W01"), "1001", "JWT");
        SecurityContextHolder.getContext().setAuthentication(new ActorAuthenticationToken(actor));
    }

    private static ToolExecutionResult patientContextWithCareLevel(boolean assessed) {
        Map<String, Object> careLevel = new java.util.LinkedHashMap<>();
        careLevel.put("assessed", assessed);
        careLevel.put("careLevelId", assessed ? "11" : "12");
        careLevel.put("careLevelName", assessed ? "一级护理" : "二级护理");
        careLevel.put("stage", assessed ? "PROGRESSIVE" : null);
        careLevel.put("stageLabel", assessed ? "进展期" : null);
        careLevel.put("effectiveDate", assessed ? "2026-12-24" : null);
        careLevel.put("assessorId", assessed ? "2010" : null);
        careLevel.put("assessorName", assessed ? "护士长" : null);
        return new ToolExecutionResult("get_patient_context", "SUCCEEDED", Map.ofEntries(
                Map.entry("encounterId", "E2"),
                Map.entry("patientId", "10005"),
                Map.entry("departmentId", "1001"),
                Map.entry("gender", "F"),
                Map.entry("age", 67),
                Map.entry("allergyStatus", "HAS_ALLERGY"),
                Map.entry("inpatientNo", "IP-20261224-1002"),
                Map.entry("status", "IN_HOSPITAL"),
                Map.entry("admissionDiagnosisName", "慢性阻塞性肺疾病急性加重"),
                Map.entry("wardCode", "W01"),
                Map.entry("wardName", "心内科一病区"),
                Map.entry("roomNo", "502"),
                Map.entry("bedCode", "502-01"),
                Map.entry("bedStatus", "OCCUPIED"),
                Map.entry("attendingDoctorId", "3001"),
                Map.entry("careLevel", careLevel),
                Map.entry("allergies", List.of(Map.of("allergen", "青霉素", "severity", "SEVERE", "status", "CONFIRMED")))
        ), false, null, null, null);
    }

    @Test
    void chargesWithoutRecordsAndPermissionFailureReturnFriendlyReplies() {
        when(chargeService.account("E3")).thenReturn(new AccountSummary(
                "E3", "IP-20261221-1003", BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO,
                "UNSETTLED", null, null, "LOCAL", OffsetDateTime.parse("2026-12-25T01:00:00Z"),
                null, null, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, List.of(), List.of()));

        AssistantChatService.ChatReply empty = service.chat(
                new AssistantChatService.ChatRequest("费用多少", null, null, "E3"));
        assertThat(empty.toolUsed()).isEqualTo("patient_charges");
        assertThat(empty.reply()).contains("暂无费用记录");

        when(chargeService.account("E9")).thenThrow(new RuntimeException("无权访问该病区"));
        AssistantChatService.ChatReply denied = service.chat(
                new AssistantChatService.ChatRequest("账单多少", null, null, "E9"));
        assertThat(denied.toolUsed()).isEqualTo("patient_charges");
        assertThat(denied.reply()).contains("无法读取该患者费用信息")
                .doesNotContain("无权访问该病区");
    }

    private static AccountSummary accountOf() {
        return new AccountSummary(
                "E3", "IP-20261221-1003",
                new BigDecimal("1000.00"), new BigDecimal("400.00"), new BigDecimal("600.00"),
                "UNSETTLED", null, null, "LOCAL", OffsetDateTime.parse("2026-12-25T01:00:00Z"),
                null, "EMPLOYEE_MI",
                new BigDecimal("300.00"), new BigDecimal("600.00"), new BigDecimal("100.00"),
                List.of(new CategorySummary("DRUG", "药品费", new BigDecimal("700.00"),
                                new BigDecimal("210.00"), new BigDecimal("420.00"), 3),
                        new CategorySummary("EXAM", "检查费", new BigDecimal("300.00"),
                                new BigDecimal("90.00"), new BigDecimal("180.00"), 2)),
                List.of());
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
        // wardId/bedId 为雪花编号，展示只用 wardName/bedNo
        return new EmrPatientBox(
                patientId, patientName, encounterId, inpatientNo, "9001", "8001", wardId, bedId, diagnosis,
                OffsetDateTime.parse("2026-12-22T01:00:00Z"), status, "UNKNOWN",
                0, null, null, null, null);
    }
}
