package com.carelink.inpatient.unit;

import com.carelink.inpatient.application.ai.AiToolService;
import com.carelink.inpatient.application.ai.AssistantChatService;
import com.carelink.inpatient.application.discharge.ChargeService;
import com.carelink.inpatient.application.ai.RagKnowledgeService;
import com.carelink.inpatient.application.emr.EmrCommandService;
import com.carelink.inpatient.application.emr.EmrQueryService;
import com.carelink.inpatient.application.nursing.NurseAssignmentRecommendService;
import com.carelink.inpatient.application.nursing.NursingCommandService;
import com.carelink.inpatient.application.nursing.NursingQueryService;
import com.carelink.inpatient.infrastructure.integration.port.AiPort;
import com.carelink.inpatient.infrastructure.persistence.mapper.AiToolCallMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.WardMapper;
import com.carelink.inpatient.infrastructure.security.ActorAuthenticationToken;
import com.carelink.inpatient.infrastructure.security.ActorContext;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * 关键词降级路由内部单测：通用“查看+页面词”保持导航优先，
 * 同时“查看当前有效医嘱”等患者只读专有查询仍命中 patient_* 工具。
 */
class AssistantKeywordFallbackRoutingTest {

    private AssistantChatService service;

    @BeforeEach
    void setUp() {
        service = new AssistantChatService(
                mock(RagKnowledgeService.class),
                mock(NurseAssignmentRecommendService.class),
                mock(AiToolService.class),
                mock(AiPort.class),
                new ObjectMapper(),
                mock(JdbcTemplate.class),
                mock(WardMapper.class),
                mock(AiToolCallMapper.class),
                mock(EmrQueryService.class),
                mock(NursingQueryService.class),
                mock(NursingCommandService.class),
                mock(EmrCommandService.class),
                mock(ChargeService.class));
        AuthenticatedActor attendant = new AuthenticatedActor(
                "3001", "attending_w1", Set.of(RoleCode.ATTENDING), Set.of("W01"), "D01", "JWT");
        SecurityContextHolder.getContext().setAuthentication(new ActorAuthenticationToken(attendant));
    }

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void genericViewPageCommandsStillNavigate() {
        assertNavigate("查看病历", "/emr");
        assertNavigate("查看医嘱", "/orders");
        assertNavigate("查看床位", "/beds");
        assertNavigate("查看护理", "/nursing");
        assertNavigate("查看出院", "/discharge");
        assertNavigate("查看质控", "/qc");
        assertNavigate("查看交接", "/handover");
        assertNavigate("打开病历", "/emr");
        assertNavigate("打开医嘱", "/orders");
    }

    @Test
    void specificPatientReadQueriesRouteToPatientTools() {
        assertPatientTool("查看当前有效医嘱", "patient_orders");
        assertPatientTool("查看当前医嘱", "patient_orders");
        assertPatientTool("查看病历摘要", "patient_emr");
        assertPatientTool("查看检验检查结果", "patient_diagnostics");
        assertPatientTool("查看患者信息", "patient_info");
        assertPatientTool("查看患者医嘱", "patient_orders");
    }

    private void assertNavigate(String message, String expectedPath) {
        AssistantChatService.ChatReply reply = chat(message);
        assertThat(reply.toolUsed()).as("message=%s", message).isEqualTo("navigate");
        assertThat(reply.navigateTo()).as("message=%s", message).isEqualTo(expectedPath);
    }

    private void assertPatientTool(String message, String expectedTool) {
        AssistantChatService.ChatReply reply = chat(message);
        assertThat(reply.toolUsed()).as("message=%s", message).isEqualTo(expectedTool);
        assertThat(reply.navigateTo()).as("message=%s", message).isNull();
    }

    private AssistantChatService.ChatReply chat(String message) {
        SecurityContextHolder.getContext().getAuthentication();
        assertThat(ActorContext.requireStaff()).isNotNull();
        return service.chat(new AssistantChatService.ChatRequest(message, null, null, null));
    }
}
