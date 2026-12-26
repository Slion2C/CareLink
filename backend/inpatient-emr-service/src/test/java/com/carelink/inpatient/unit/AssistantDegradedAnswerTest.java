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
import com.carelink.inpatient.infrastructure.integration.port.AiPort;
import com.carelink.inpatient.infrastructure.persistence.mapper.AiToolCallMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.WardMapper;
import com.carelink.inpatient.infrastructure.security.ActorAuthenticationToken;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.context.SecurityContextHolder;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 问题3回归：无模型降级时助手回答走 aspect 裁剪 + 中文标签映射，
 * 不整段转储工具结果，内部长数字 ID 与英文状态码不出现在回答里。
 * 默认 AiPort mock 返回 null（选工具与结构化组织均不可用），即规则降级路径。
 */
class AssistantDegradedAnswerTest {

    private static final String LONG_ENCOUNTER_ID = "1987654321098765432";
    private static final String LONG_DEPARTMENT_ID = "1987654321098765001";
    private static final String LONG_DOCTOR_ID = "1987654321098765002";
    private static final String LONG_ORDER_ID = "1987654321098765003";
    private static final String LONG_RECORD_ID = "1987654321098765004";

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
                mock(WardMapper.class),
                mock(AiToolCallMapper.class),
                emrQueries,
                mock(NursingQueryService.class),
                mock(NursingCommandService.class),
                mock(EmrCommandService.class),
                chargeService);
        AuthenticatedActor attendant = new AuthenticatedActor(
                "3001", "attending_w1", Set.of(RoleCode.ATTENDING), Set.of("W01"), "D01", "JWT");
        SecurityContextHolder.getContext().setAuthentication(new ActorAuthenticationToken(attendant));
        when(emrQueries.myPatients()).thenReturn(List.of(new EmrPatientBox(
                "10005", "周过敏", LONG_ENCOUNTER_ID, "IP-20261224-1002", "W01", "502-01",
                "慢性阻塞性肺疾病急性加重", OffsetDateTime.parse("2026-12-22T01:00:00Z"),
                "IN_HOSPITAL", "HAS_ALLERGY", 0, null, null, null, null)));
    }

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void degradedAllergyAspectAnswersOnlyAllergyInChineseWithoutInternalIdsOrCodes() {
        stubPatientContext();

        AssistantChatService.ChatReply reply = service.chat(
                new AssistantChatService.ChatRequest("周过敏过敏信息", null, null, null));

        assertThat(reply.toolUsed()).isEqualTo("patient_info");
        assertThat(reply.reply())
                .contains("有过敏史").contains("青霉素").contains("重度").contains("已确认")
                .doesNotContain("HAS_ALLERGY").doesNotContain("SEVERE").doesNotContain("CONFIRMED")
                .doesNotContain("IN_HOSPITAL").doesNotContain("OCCUPIED")
                .doesNotContain(LONG_ENCOUNTER_ID).doesNotContain(LONG_DEPARTMENT_ID)
                .doesNotContain(LONG_DOCTOR_ID)
                // aspect 裁剪：只问过敏不带诊断/位置/用药整包
                .doesNotContain("慢性阻塞性肺疾病").doesNotContain("502-01").doesNotContain("异丙托溴铵");
    }

    @Test
    void degradedLocationAspectAnswersOnlyLocationInChinese() {
        stubPatientContext();

        AssistantChatService.ChatReply reply = service.chat(
                new AssistantChatService.ChatRequest("周过敏住在哪个床位", null, null, null));

        assertThat(reply.toolUsed()).isEqualTo("patient_info");
        assertThat(reply.reply())
                .contains("心内科一病区").contains("502-01").contains("已占用").contains("在院")
                .doesNotContain("IN_HOSPITAL").doesNotContain("OCCUPIED")
                .doesNotContain(LONG_ENCOUNTER_ID).doesNotContain(LONG_DOCTOR_ID)
                .doesNotContain("青霉素").doesNotContain("慢性阻塞性肺疾病").doesNotContain("异丙托溴铵");
    }

    @Test
    void degradedOverviewIsFullyChineseWithoutInternalIdsOrEnglishCodes() {
        stubPatientContext();

        AssistantChatService.ChatReply reply = service.chat(
                new AssistantChatService.ChatRequest("周过敏患者信息概览", null, null, null));

        assertThat(reply.toolUsed()).isEqualTo("patient_info");
        assertThat(reply.reply())
                .contains("患者编号：10005").contains("在院").contains("已占用")
                .contains("主管医生：王建军").contains("责任护士：李护士")
                .contains("有过敏史").contains("青霉素")
                .contains("异丙托溴铵").contains("每8小时一次").contains("口服")
                .contains("演示样本").contains("未核实")
                .contains("血钾").contains("未签收")
                .doesNotContain("IN_HOSPITAL").doesNotContain("OCCUPIED").doesNotContain("HAS_ALLERGY")
                .doesNotContain("SEVERE").doesNotContain("CONFIRMED").doesNotContain("Q8H")
                .doesNotContain("PROTOTYPE_SAMPLE").doesNotContain("UNACKED")
                .doesNotContain(LONG_ENCOUNTER_ID).doesNotContain(LONG_DEPARTMENT_ID)
                .doesNotContain(LONG_DOCTOR_ID);
    }

    @Test
    void degradedOrdersRenderChineseTypeAndExecutionStatusWithoutOrderId() {
        when(aiToolService.execute(eq("get_active_orders"), anyString(), any(ToolExecuteRequest.class)))
                .thenReturn(new ToolExecutionResult("get_active_orders", "SUCCEEDED", Map.of(
                        "orders", List.of(Map.of(
                                "orderId", LONG_ORDER_ID,
                                "orderType", "LONG",
                                "items", List.of("异丙托溴铵"),
                                "executionPlans", Map.of("total", 3,
                                        "byStatus", Map.of("PENDING", 2, "IN_PROGRESS", 1))))
                ), false, null, null, null));

        AssistantChatService.ChatReply reply = service.chat(
                new AssistantChatService.ChatRequest("周过敏当前有效医嘱", null, null, null));

        assertThat(reply.toolUsed()).isEqualTo("patient_orders");
        assertThat(reply.reply())
                .contains("长期医嘱").contains("异丙托溴铵")
                .contains("待执行 2 条").contains("执行中 1 条")
                .doesNotContain("LONG").doesNotContain("PENDING").doesNotContain("IN_PROGRESS")
                .doesNotContain(LONG_ORDER_ID);
    }

    @Test
    void degradedEmrSummaryRendersChineseRecordTypeAndStatusWithoutRecordId() {
        when(aiToolService.execute(eq("get_emr_history"), anyString(), any(ToolExecuteRequest.class)))
                .thenReturn(new ToolExecutionResult("get_emr_history", "SUCCEEDED", Map.of(
                        "items", List.of(Map.of(
                                "recordId", LONG_RECORD_ID,
                                "recordType", "DAILY_COURSE",
                                "recordDate", "2026-12-24",
                                "status", "PENDING_SIGN",
                                "summary", "气促较入院时减轻"))
                ), false, null, null, null));

        AssistantChatService.ChatReply reply = service.chat(
                new AssistantChatService.ChatRequest("周过敏病历摘要", null, null, null));

        assertThat(reply.toolUsed()).isEqualTo("patient_emr");
        assertThat(reply.reply())
                .contains("日常病程记录").contains("待签名").contains("气促较入院时减轻")
                .doesNotContain("DAILY_COURSE").doesNotContain("PENDING_SIGN")
                .doesNotContain(LONG_RECORD_ID);
    }

    @Test
    void degradedDiagnosticsRenderChineseSourceAndCriticalStatus() {
        stubDiagnostics();

        AssistantChatService.ChatReply reply = service.chat(
                new AssistantChatService.ChatRequest("周过敏检验检查结果", null, null, null));

        assertThat(reply.toolUsed()).isEqualTo("patient_diagnostics");
        assertThat(reply.reply())
                .contains("演示样本").contains("未核实").contains("血钾").contains("未签收")
                .doesNotContain("PROTOTYPE_SAMPLE").doesNotContain("UNACKED");
    }

    @Test
    void degradedCriticalOnlyQuestionAnswersOnlyCriticalValues() throws Exception {
        stubDiagnostics();
        selectTool("patient_diagnostics", "{\"patientName\":\"周过敏\"}");

        AssistantChatService.ChatReply reply = service.chat(
                new AssistantChatService.ChatRequest("周过敏危急值", null, null, null));

        assertThat(reply.toolUsed()).isEqualTo("patient_diagnostics");
        assertThat(reply.reply())
                .contains("血钾").contains("未签收")
                .doesNotContain("UNACKED").doesNotContain("演示样本").doesNotContain("风险提示");
    }

    @Test
    void degradedChargeCategoriesMapEnglishCategoryCodeToChinese() {
        when(chargeService.account(LONG_ENCOUNTER_ID)).thenReturn(new AccountSummary(
                LONG_ENCOUNTER_ID, "IP-20261224-1002",
                new BigDecimal("1000.00"), new BigDecimal("400.00"), new BigDecimal("600.00"),
                "UNSETTLED", null, null, "LOCAL", OffsetDateTime.parse("2026-12-25T01:00:00Z"),
                null, "EMPLOYEE_MI",
                new BigDecimal("300.00"), new BigDecimal("600.00"), new BigDecimal("100.00"),
                List.of(new CategorySummary("DRUG", null, new BigDecimal("700.00"),
                                new BigDecimal("210.00"), new BigDecimal("420.00"), 3),
                        new CategorySummary("BED_DAILY", "BED_DAILY", new BigDecimal("300.00"),
                                new BigDecimal("90.00"), new BigDecimal("180.00"), 2)),
                List.of()));

        AssistantChatService.ChatReply reply = service.chat(
                new AssistantChatService.ChatRequest("周过敏费用分类", null, null, null));

        assertThat(reply.toolUsed()).isEqualTo("patient_charges");
        assertThat(reply.reply())
                .contains("药品费：¥700.00（3 项）").contains("床位费：¥300.00（2 项）")
                .doesNotContain("DRUG").doesNotContain("BED_DAILY")
                .doesNotContain(LONG_ENCOUNTER_ID);
    }

    @Test
    void degradedPatientListRendersChineseInpatientStatus() {
        AssistantChatService.ChatReply reply = service.chat(
                new AssistantChatService.ChatRequest("我的患者", null, null, null));

        assertThat(reply.toolUsed()).isEqualTo("list_my_patients");
        assertThat(reply.reply())
                .contains("周过敏").contains("在院状态：在院")
                .doesNotContain("IN_HOSPITAL").doesNotContain(LONG_ENCOUNTER_ID);
    }

    @Test
    void modelAnswerLeakingInternalIdOrEnglishCodeFallsBackToTrimmedChineseAnswer() throws Exception {
        stubPatientContext();
        selectTool("patient_info", "{\"patientName\":\"周过敏\",\"aspect\":\"allergy\"}");
        ObjectNode output = objectMapper.createObjectNode();
        output.put("reply", "患者 HAS_ALLERGY，住院记录 " + LONG_ENCOUNTER_ID + "，青霉素过敏。");
        when(aiPort.structured(any())).thenReturn(
                new AiPort.AiStructuredResponse("req", "stub-model", "1", output));

        AssistantChatService.ChatReply reply = service.chat(
                new AssistantChatService.ChatRequest("周过敏过敏信息", null, null, null));

        assertThat(reply.reply())
                .contains("有过敏史").contains("青霉素").contains("重度")
                .doesNotContain("HAS_ALLERGY").doesNotContain(LONG_ENCOUNTER_ID)
                .doesNotContain("慢性阻塞性肺疾病");
    }

    @Test
    void modelCleanComposedAnswerIsUsedAsIs() throws Exception {
        stubPatientContext();
        selectTool("patient_info", "{\"patientName\":\"周过敏\",\"aspect\":\"location\"}");
        ObjectNode output = objectMapper.createObjectNode();
        output.put("reply", "患者目前住在心内科一病区 502-01 床。");
        when(aiPort.structured(any())).thenReturn(
                new AiPort.AiStructuredResponse("req", "stub-model", "1", output));

        AssistantChatService.ChatReply reply = service.chat(
                new AssistantChatService.ChatRequest("周过敏住在哪个床位", null, null, null));

        assertThat(reply.reply()).isEqualTo("患者目前住在心内科一病区 502-01 床。");
    }

    private void stubPatientContext() {
        Map<String, Object> overview = new LinkedHashMap<>();
        overview.put("vitalSigns", Map.of("available", true, "text", "体温 37.3℃",
                "recordTitle", "日常病程记录", "recordDate", "2026-12-24",
                "note", "来源于病历体格检查文本，非实时床旁监护数据"));
        overview.put("medications", List.of(Map.of(
                "itemName", "异丙托溴铵", "dosage", "0.5", "dosageUnit", "mg",
                "frequencyCode", "Q8H", "routeCode", "PO")));
        overview.put("diagnostics", Map.of(
                "labs", List.of(Map.of("itemName", "血钾", "sourceLabel", "PROTOTYPE_SAMPLE",
                        "verified", false)),
                "exams", List.of(),
                "note", "结果未标注为已核实，不能作为已确认检验结果"));
        overview.put("criticalValues", List.of(Map.of(
                "itemName", "血钾", "valueText", "6.8 mmol/L", "refRange", "3.5-5.5",
                "sourceType", "LAB", "status", "UNACKED")));
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("encounterId", LONG_ENCOUNTER_ID);
        data.put("patientId", "10005");
        data.put("departmentId", LONG_DEPARTMENT_ID);
        data.put("gender", "F");
        data.put("age", 67);
        data.put("allergyStatus", "HAS_ALLERGY");
        data.put("inpatientNo", "IP-20261224-1002");
        data.put("status", "IN_HOSPITAL");
        data.put("admissionDiagnosisName", "慢性阻塞性肺疾病急性加重");
        data.put("admissionDiagnosisCode", "J44.1");
        data.put("wardCode", "W01");
        data.put("wardName", "心内科一病区");
        data.put("roomNo", "502");
        data.put("bedCode", "502-01");
        data.put("bedStatus", "OCCUPIED");
        data.put("attendingDoctorId", LONG_DOCTOR_ID);
        data.put("attendingDoctorName", "王建军");
        data.put("primaryNurseId", "4011");
        data.put("primaryNurseName", "李护士");
        data.put("allergies", List.of(Map.of(
                "allergen", "青霉素", "severity", "SEVERE", "status", "CONFIRMED")));
        data.put("clinicalOverview", overview);
        when(aiToolService.execute(eq("get_patient_context"), anyString(), any(ToolExecuteRequest.class)))
                .thenReturn(new ToolExecutionResult("get_patient_context", "SUCCEEDED", data,
                        false, null, null, null));
    }

    private void stubDiagnostics() {
        when(aiToolService.execute(eq("get_diagnostic_results"), anyString(), any(ToolExecuteRequest.class)))
                .thenReturn(new ToolExecutionResult("get_diagnostic_results", "SUCCEEDED", Map.of(
                        "labs", List.of(Map.of("itemName", "血钾", "sourceLabel", "PROTOTYPE_SAMPLE",
                                "verified", false)),
                        "exams", List.of(),
                        "note", "结果未标注为已核实，不能作为已确认检验结果",
                        "criticalValues", List.of(Map.of(
                                "itemName", "血钾", "valueText", "6.8 mmol/L",
                                "sourceType", "LAB", "status", "UNACKED"))
                ), false, null, null, null));
    }

    private void selectTool(String toolName, String argsJson) throws Exception {
        when(aiPort.toolCall(any())).thenReturn(new AiPort.AiToolCallResponse(
                toolName, objectMapper.readTree(argsJson), "deepseek-chat", null, "call_" + toolName));
    }
}
