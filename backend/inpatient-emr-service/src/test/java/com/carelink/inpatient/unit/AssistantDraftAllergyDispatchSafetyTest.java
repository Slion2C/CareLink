package com.carelink.inpatient.unit;

import com.carelink.inpatient.application.ai.AiModels.ToolExecuteRequest;
import com.carelink.inpatient.application.ai.AiModels.ToolExecutionResult;
import com.carelink.inpatient.application.ai.AiToolService;
import com.carelink.inpatient.application.ai.AssistantChatService;
import com.carelink.inpatient.application.ai.AssistantClinicalFormatter;
import com.carelink.inpatient.application.ai.RagKnowledgeService;
import com.carelink.inpatient.application.allergy.AllergyStatusText;
import com.carelink.inpatient.application.discharge.ChargeService;
import com.carelink.inpatient.application.emr.EmrCommandService;
import com.carelink.inpatient.application.emr.EmrModels.EmrPatientBox;
import com.carelink.inpatient.application.emr.EmrQueryService;
import com.carelink.inpatient.application.nursing.NurseAssignmentRecommendService;
import com.carelink.inpatient.application.nursing.NursingCommandService;
import com.carelink.inpatient.application.nursing.NursingModels.ExecutionTask;
import com.carelink.inpatient.application.nursing.NursingQueryService;
import com.carelink.inpatient.infrastructure.integration.port.AiPort;
import com.carelink.inpatient.infrastructure.integration.port.StaffPort;
import com.carelink.inpatient.infrastructure.persistence.entity.WardEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.AiToolCallMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.WardMapper;
import com.carelink.inpatient.infrastructure.security.ActorAuthenticationToken;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.carelink.inpatient.interfaces.rest.PageResult;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.context.SecurityContextHolder;

import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 住院助手三项安全修复回归：
 * 1. 病历草稿患者一致性（无已选拒绝、指定与已选不一致拒绝、原话提他人拒绝）；
 * 2. 过敏三态统一口径（状态码与明细不一致以明细为准）+ 模型二次组织不改写过敏结论；
 * 3. 派工认指定护士（不在本病区拒绝并列可选）+ 指定任务匹配（非永远第一项）。
 */
class AssistantDraftAllergyDispatchSafetyTest {

    private ObjectMapper objectMapper;
    private AiPort aiPort;
    private AiToolService aiToolService;
    private EmrQueryService emrQueries;
    private NurseAssignmentRecommendService nurseRecommend;
    private NursingQueryService nursingQueries;
    private WardMapper wardMapper;
    private StaffPort staffPort;
    private AssistantChatService service;

    @BeforeEach
    void setUp() {
        objectMapper = new ObjectMapper();
        aiPort = mock(AiPort.class);
        aiToolService = mock(AiToolService.class);
        emrQueries = mock(EmrQueryService.class);
        nurseRecommend = mock(NurseAssignmentRecommendService.class);
        nursingQueries = mock(NursingQueryService.class);
        wardMapper = mock(WardMapper.class);
        staffPort = mock(StaffPort.class);
        service = new AssistantChatService(
                mock(RagKnowledgeService.class), nurseRecommend, aiToolService, aiPort,
                objectMapper, mock(JdbcTemplate.class), wardMapper,
                mock(AiToolCallMapper.class), emrQueries, nursingQueries,
                mock(NursingCommandService.class), mock(EmrCommandService.class),
                mock(ChargeService.class), staffPort);
        when(emrQueries.myPatients()).thenReturn(List.of(
                box("10001", "张心远", "E1", "IP-20261223-1001"),
                box("10005", "周过敏", "E2", "IP-20261224-1002")));
        asAttending();
    }

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    // ---------- 1. 病历草稿患者一致性 ----------

    @Test
    void draftWithoutSelectedPatientIsRefusedEvenWhenModelNamesPatient() throws Exception {
        selectTool("draft_emr_record",
                "{\"patientName\":\"周过敏\",\"content\":\"气促较前减轻\"}");

        var reply = service.chat(new AssistantChatService.ChatRequest(
                "把周过敏气促减轻写进病历", null, null, null));

        assertThat(reply.reply()).contains("请先在 AI 助手顶部选择患者").contains("周过敏");
        assertThat(reply.action()).isNull();
    }

    @Test
    void draftForOtherPatientThanSelectedIsRefusedAndNotWrittenToSelected() throws Exception {
        selectTool("draft_emr_record",
                "{\"patientName\":\"周过敏\",\"content\":\"气促较前减轻\"}");

        var reply = service.chat(new AssistantChatService.ChatRequest(
                "把气促减轻写进病历", null, null, "E1"));

        assertThat(reply.reply())
                .contains("不一致").contains("张心远").contains("周过敏")
                .contains("未生成草稿").contains("重新选择患者");
        assertThat(reply.action()).isNull();
    }

    @Test
    void draftMentioningOtherPatientInMessageIsRefused() throws Exception {
        selectTool("draft_emr_record", "{\"content\":\"气促较前减轻\"}");

        var reply = service.chat(new AssistantChatService.ChatRequest(
                "周过敏今天气促减轻，写进病历", null, null, "E1"));

        assertThat(reply.reply()).contains("不一致").contains("未生成草稿");
        assertThat(reply.action()).isNull();
    }

    @Test
    void draftMatchingSelectedPatientByInpatientNoIsPrepared() throws Exception {
        selectTool("draft_emr_record",
                "{\"patientName\":\"IP-20261223-1001\",\"content\":\"胸闷较前缓解\"}");

        var reply = service.chat(new AssistantChatService.ChatRequest(
                "把胸闷缓解写进病历", null, null, "E1"));

        assertThat(reply.reply()).contains("张心远").contains("IP-20261223-1001").contains("胸闷较前缓解");
        assertThat(reply.action()).isNotNull();
        assertThat(reply.action().confirmToken()).isNotBlank();
        assertThat(reply.action().payload()).containsEntry("encounterId", "E1");
    }

    // ---------- 2. 过敏三态统一 + 模型不改写 ----------

    @Test
    void allergyConclusionTriStateUsesItemsOverProfileStatus() {
        // NONE_KNOWN 但有待核明细 → 未知待核实，不得说已核实无过敏
        var pendingOnly = AllergyStatusText.conclude("NONE_KNOWN",
                List.of(new AllergyStatusText.Item("头孢克洛", "PENDING")));
        assertThat(pendingOnly.state()).isEqualTo(AllergyStatusText.ConclusionState.UNKNOWN_PENDING);
        assertThat(pendingOnly.headline()).contains("未知待核实").contains("不能视为无过敏");
        assertThat(pendingOnly.statusCode()).isEqualTo("UNKNOWN");

        // UNKNOWN 但有已确认明细 → 已核实有过敏
        var confirmed = AllergyStatusText.conclude("UNKNOWN",
                List.of(new AllergyStatusText.Item("青霉素", "CONFIRMED")));
        assertThat(confirmed.state()).isEqualTo(AllergyStatusText.ConclusionState.VERIFIED_HAS_ALLERGY);
        assertThat(confirmed.headline()).contains("已核实有过敏");

        // NONE_KNOWN 且无明细 → 已核实无过敏；HAS_ALLERGY 无明细 → 已核实有过敏
        assertThat(AllergyStatusText.conclude("NONE_KNOWN", List.of()).state())
                .isEqualTo(AllergyStatusText.ConclusionState.VERIFIED_NO_ALLERGY);
        assertThat(AllergyStatusText.conclude("HAS_ALLERGY", List.of()).state())
                .isEqualTo(AllergyStatusText.ConclusionState.VERIFIED_HAS_ALLERGY);
        assertThat(AllergyStatusText.conclude(null, List.of()).state())
                .isEqualTo(AllergyStatusText.ConclusionState.UNKNOWN_PENDING);
    }

    @Test
    void patientInfoAllergyLinesFollowTriStateNotRawStatus() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("allergyStatus", "NONE_KNOWN");
        data.put("allergies", List.of(Map.of(
                "allergen", "头孢克洛", "severity", "MODERATE", "status", "PENDING")));

        String block = AssistantClinicalFormatter.allergyBlock(data);

        assertThat(block).contains("未知待核实").contains("头孢克洛").contains("待核实")
                .doesNotContain("已核实无过敏").doesNotContain("过敏项：无");
        assertThat(AssistantClinicalFormatter.extractAllergyBlock("【过敏信息】\n" + block))
                .isEqualTo(block);
    }

    @Test
    void modelRewritingAllergyConclusionIsReplacedWithToolOriginal() throws Exception {
        stubPatientContext("UNKNOWN", List.of(Map.of(
                "allergen", "头孢克洛", "severity", "MODERATE", "status", "PENDING")));
        selectTool("patient_info", "{\"patientName\":\"周过敏\",\"aspect\":\"allergy\"}");
        ObjectNode output = objectMapper.createObjectNode();
        output.put("reply", "该患者无过敏，可以放心用药。");
        when(aiPort.structured(any())).thenReturn(
                new AiPort.AiStructuredResponse("req", "deepseek-chat", "1", output));

        var reply = service.chat(new AssistantChatService.ChatRequest(
                "周过敏过敏信息", null, null, null));

        assertThat(reply.reply())
                .contains("未知待核实").contains("不能视为无过敏").contains("头孢克洛")
                .doesNotContain("无过敏，可以放心").doesNotContain("可以放心用药");
    }

    @Test
    void modelOverviewKeepsOtherContentButAllergySegmentIsToolOriginal() throws Exception {
        stubPatientContext("HAS_ALLERGY", List.of(Map.of(
                "allergen", "青霉素", "severity", "SEVERE", "status", "CONFIRMED")));
        selectTool("patient_info", "{\"patientName\":\"周过敏\"}");
        ObjectNode output = objectMapper.createObjectNode();
        output.put("reply", "患者住在502-01床。过敏方面已核实无过敏。");
        when(aiPort.structured(any())).thenReturn(
                new AiPort.AiStructuredResponse("req", "deepseek-chat", "1", output));

        var reply = service.chat(new AssistantChatService.ChatRequest(
                "周过敏患者信息概览", null, null, null));

        assertThat(reply.reply())
                .contains("502-01")
                .contains("已核实有过敏").contains("青霉素").contains("重度")
                .doesNotContain("已核实无过敏");
    }

    // ---------- 3. 派工指定护士 / 指定任务 ----------

    @Test
    void designatedNurseIsAssignedInsteadOfRecommendedTop() throws Exception {
        asHeadNurse();
        stubDispatch();
        selectTool("nurse_assignment_recommendation",
                "{\"nurseName\":\"王护士\",\"taskDescription\":\"输液\"}");

        var reply = service.chat(new AssistantChatService.ChatRequest(
                "把输液任务派给王护士", null, null, null));

        assertThat(reply.reply()).contains("按指定派给 王护士").contains("静脉输液");
        assertThat(reply.action()).isNotNull();
        assertThat(reply.action().payload())
                .containsEntry("nurseId", "4022")
                .containsEntry("nurseName", "王护士")
                .containsEntry("taskId", "T2");
        assertThat(reply.action().confirmToken()).isNotBlank();
        assertThat(reply.action().confirmSummary()).contains("静脉输液").contains("王护士")
                .contains("指定护士");
    }

    @Test
    void designatedNurseOutsideWardListIsRefusedWithOptions() throws Exception {
        asHeadNurse();
        stubDispatch();
        selectTool("nurse_assignment_recommendation", "{\"nurseName\":\"赵外院\"}");

        var reply = service.chat(new AssistantChatService.ChatRequest(
                "派工给赵外院", null, null, null));

        assertThat(reply.reply())
                .contains("不在本病区护士列表").contains("未派工")
                .contains("李护士").contains("王护士").contains("刘护士");
        assertThat(reply.action()).isNull();
    }

    @Test
    void designatedNurseFromMessageWithoutModelArgs() {
        asHeadNurse();
        stubDispatch();
        // 无模型规则降级：原话指定护士 + 输液任务
        var reply = service.chat(new AssistantChatService.ChatRequest(
                "派工：把输液任务派给王护士", null, null, null));

        assertThat(reply.toolUsed()).isEqualTo("nurse_assignment_recommendation");
        assertThat(reply.reply()).contains("按指定派给 王护士");
        assertThat(reply.action().payload()).containsEntry("taskId", "T2");
    }

    @Test
    void unspecifiedNurseStillUsesRecommendationAndEarliestTask() throws Exception {
        asHeadNurse();
        stubDispatch();
        selectTool("nurse_assignment_recommendation", "{}");

        var reply = service.chat(new AssistantChatService.ChatRequest(
                "有新任务派给谁", null, null, null));

        assertThat(reply.reply()).contains("建议派给 李护士");
        assertThat(reply.action().payload())
                .containsEntry("nurseId", "4011")
                .containsEntry("taskId", "T1");
    }

    @Test
    void designatedTaskByIdIsMatchedNotFirstUnassigned() throws Exception {
        asHeadNurse();
        stubDispatch();
        selectTool("nurse_assignment_recommendation", "{\"taskId\":\"T3\"}");

        var reply = service.chat(new AssistantChatService.ChatRequest(
                "派工任务编号T3派给谁", null, null, null));

        assertThat(reply.action().payload()).containsEntry("taskId", "T3");
        assertThat(reply.action().confirmSummary()).contains("测血压");
    }

    @Test
    void designatedTaskNotFoundIsRefusedWithUnassignedList() throws Exception {
        asHeadNurse();
        stubDispatch();
        selectTool("nurse_assignment_recommendation",
                "{\"taskDescription\":\"心电监护\"}");

        var reply = service.chat(new AssistantChatService.ChatRequest(
                "把心电监护任务派出去", null, null, null));

        assertThat(reply.reply())
                .contains("未找到指定的未分派任务").contains("未派工")
                .contains("晨间巡视").contains("静脉输液").contains("测血压");
        assertThat(reply.action()).isNull();
    }

    // ---------- helpers ----------

    private void asAttending() {
        AuthenticatedActor actor = new AuthenticatedActor(
                "3001", "attending_w1", Set.of(RoleCode.ATTENDING), Set.of("W01"), "D01", "JWT");
        SecurityContextHolder.getContext().setAuthentication(new ActorAuthenticationToken(actor));
    }

    private void asHeadNurse() {
        AuthenticatedActor actor = new AuthenticatedActor(
                "90006", "head_nurse_w1", Set.of(RoleCode.HEAD_NURSE), Set.of("1"), "D01", "JWT");
        SecurityContextHolder.getContext().setAuthentication(new ActorAuthenticationToken(actor));
    }

    private EmrPatientBox box(String patientId, String name, String encounterId, String inpatientNo) {
        return new EmrPatientBox(patientId, name, encounterId, inpatientNo, "W01", "502-01",
                "诊断", OffsetDateTime.parse("2026-12-22T01:00:00Z"),
                "IN_HOSPITAL", "UNKNOWN", 0, null, null, null, null);
    }

    private void selectTool(String toolName, String argsJson) throws Exception {
        when(aiPort.toolCall(any())).thenReturn(new AiPort.AiToolCallResponse(
                toolName, objectMapper.readTree(argsJson), "deepseek-chat", null, "call_" + toolName));
    }

    private void stubPatientContext(String allergyStatus, List<Map<String, String>> allergies) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("patientId", "10005");
        data.put("inpatientNo", "IP-20261224-1002");
        data.put("status", "IN_HOSPITAL");
        data.put("admissionDiagnosisName", "慢性阻塞性肺疾病急性加重");
        data.put("wardCode", "W01");
        data.put("wardName", "心内科一病区");
        data.put("roomNo", "502");
        data.put("bedCode", "502-01");
        data.put("bedStatus", "OCCUPIED");
        data.put("allergyStatus", allergyStatus);
        data.put("allergies", allergies);
        data.put("clinicalOverview", Map.of());
        when(aiToolService.execute(eq("get_patient_context"), anyString(), any(ToolExecuteRequest.class)))
                .thenReturn(new ToolExecutionResult("get_patient_context", "SUCCEEDED", data,
                        false, null, null, null));
    }

    private void stubDispatch() {
        // 推荐第一是李护士；王护士在目录中（今日无已分派任务，不在工作量候选里）
        when(nurseRecommend.recommend(eq("1"), isNull(), isNull(), anyString()))
                .thenReturn(new NurseAssignmentRecommendService.Recommendation("RULE", List.of(
                        new NurseAssignmentRecommendService.Candidate(
                                "4011", "李护士", 1, 3, 2.0, 90.0, List.of("待执行任务 1 项")))));
        WardEntity ward = new WardEntity();
        ward.setId(1L);
        ward.setWardCode("W01");
        ward.setDepartmentId(1001L);
        when(wardMapper.selectById(1L)).thenReturn(ward);
        when(staffPort.listNurses(any())).thenReturn(new StaffPort.PortPage<>(List.of(
                new StaffPort.NurseBrief("4011", "90005", "EMP-4011", "李护士",
                        "1001", "心内科", "INPATIENT", "NURSE", "ACTIVE"),
                new StaffPort.NurseBrief("4022", "90022", "EMP-4022", "王护士",
                        "1001", "心内科", "BOTH", "NURSE", "ACTIVE"),
                new StaffPort.NurseBrief("4033", "90033", "EMP-4033", "刘护士",
                        "1001", "心内科", "INPATIENT", "NURSE", "ACTIVE")),
                1, 100, 3));
        List<ExecutionTask> tasks = List.of(
                task("T1", "晨间巡视", 8),
                task("T2", "静脉输液", 9),
                task("T3", "测血压", 10));
        when(nursingQueries.list(eq("1"), any(), isNull(), isNull(), isNull(), anyInt(), anyInt()))
                .thenReturn(PageResult.of(tasks, 1, 100, tasks.size()));
    }

    private ExecutionTask task(String taskId, String title, int hour) {
        return new ExecutionTask(taskId, "P" + taskId, "E1", "1", "NURSING", title, title + "说明",
                null, null, "DAY",
                OffsetDateTime.parse("2026-12-26T" + String.format("%02d", hour) + ":00:00+08:00"),
                "PENDING", false, null, null, null, null, null, null, null, null, 1);
    }
}
