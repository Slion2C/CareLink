package com.carelink.inpatient.unit;

import com.carelink.inpatient.application.ai.AiToolService;
import com.carelink.inpatient.application.ai.AssistantChatService;
import com.carelink.inpatient.application.ai.RagKnowledgeService;
import com.carelink.inpatient.application.discharge.ChargeService;
import com.carelink.inpatient.application.emr.EmrCommandService;
import com.carelink.inpatient.application.emr.EmrModels.EmrRecord;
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
import com.carelink.inpatient.infrastructure.security.WorkstationMode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.context.SecurityContextHolder;

import java.lang.reflect.Method;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * fix-agent-emr-draft-01 回归：saveDraft 失败补偿清理空壳草稿、同令牌可重试成功、
 * 每次尝试独立 attemptId 避免 IdempotencyGuard 同键异体冲突。
 */
class AssistantEmrDraftCompensationUnitTest {

    @AfterEach
    void clearContext() {
        SecurityContextHolder.clearContext();
    }

    private AuthenticatedActor actor() {
        return new AuthenticatedActor(
                "3003", "attending_w1", Set.of(RoleCode.ATTENDING), Set.of("W01"), "1001", "JWT",
                Set.of(), WorkstationMode.INPATIENT);
    }

    private EmrRecord draftRecord(String recordId) {
        return new EmrRecord(
                recordId, "MR" + recordId, "INPATIENT", "10001", null, "10001",
                "DAILY_COURSE", "日常病程记录（2026-12-25）", LocalDate.now(), 1,
                "7001", "1.0", "3003", "1001", "DRAFT", "RESIDENT_DRAFT", null, null,
                null, null, false, "V1", "AI_ASSISTED", null, null, null, 0, null);
    }

    @Test
    @DisplayName("saveDraft 失败补偿清理空壳草稿，且同一确认令牌可重试成功并生成不同 attemptId 幂等键")
    void saveDraftFailureCompensatesAndSameTokenRetriesWithFreshAttemptId() throws Exception {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForList(anyString(), any(Object[].class))).thenAnswer(invocation -> {
            String sql = invocation.getArgument(0);
            if (sql.contains("FROM ai_tool_call")) {
                return List.of();
            }
            if (sql.contains("FROM emr_template")) {
                return List.<Map<String, Object>>of(Map.of("id", 7001L, "record_type", "DAILY_COURSE"));
            }
            return List.of();
        });
        when(jdbc.queryForObject(anyString(), eq(Object.class), any(Object[].class))).thenReturn(0);

        EmrCommandService emrCommands = mock(EmrCommandService.class);
        EmrRecord created = draftRecord("99001");
        when(emrCommands.createInpatient(anyString(), anyString(), any())).thenReturn(created);
        when(emrCommands.saveDraft(anyString(), anyString(), any()))
                .thenThrow(new RuntimeException("simulated save failure"))
                .thenReturn(created);

        EmrQueryService emrQueries = mock(EmrQueryService.class);
        when(emrQueries.myPatients()).thenReturn(List.of());
        AssistantChatService service = new AssistantChatService(
                mock(RagKnowledgeService.class),
                mock(NurseAssignmentRecommendService.class),
                mock(AiToolService.class),
                mock(AiPort.class),
                new ObjectMapper(),
                jdbc,
                mock(WardMapper.class),
                mock(AiToolCallMapper.class),
                emrQueries,
                mock(NursingQueryService.class),
                mock(NursingCommandService.class),
                emrCommands,
                mock(ChargeService.class));

        AuthenticatedActor actor = actor();
        SecurityContextHolder.getContext().setAuthentication(new ActorAuthenticationToken(actor));
        Method issue = AssistantChatService.class.getDeclaredMethod(
                "issueConfirmToken", AuthenticatedActor.class, String.class, Map.class);
        issue.setAccessible(true);
        String token = (String) issue.invoke(service, actor, "emr-draft", Map.of(
                "encounterId", "10001",
                "recordType", "DAILY_COURSE",
                "title", "日常病程记录（2026-12-25）",
                "draftContent", "患者自诉病情好转",
                "summary", "创建病历草稿：日常病程记录（2026-12-25）"));

        AssistantChatService.ConfirmResult first = service.confirmAction(token, "医生编辑后的草稿正文");
        assertThat(first.ok()).isFalse();

        // 首次 saveDraft 失败后必须清理刚创建的空壳草稿版本与记录
        verify(jdbc).update(contains("DELETE FROM emr_record_version"), eq(99001L));
        verify(jdbc).update(contains("DELETE FROM emr_record WHERE id = ?"), eq(99001L));

        // 同一令牌第二次确认应成功（release 已释放 claimed，且 attemptId 已变化）
        AssistantChatService.ConfirmResult second = service.confirmAction(token, "医生编辑后的草稿正文");
        assertThat(second.ok()).isTrue();
        assertThat(second.navigateTo()).isEqualTo("/emr?encounterId=10001&recordId=99001");
        assertThat(second.actionLabel()).isEqualTo("打开刚创建的病历草稿");

        ArgumentCaptor<String> createKeyCaptor = ArgumentCaptor.forClass(String.class);
        verify(emrCommands, times(2)).createInpatient(anyString(), createKeyCaptor.capture(), any());
        List<String> createKeys = new ArrayList<>(createKeyCaptor.getAllValues());
        assertThat(createKeys).hasSize(2);
        assertThat(createKeys.get(0)).startsWith("assistant-emr-create-");
        assertThat(createKeys.get(1)).startsWith("assistant-emr-create-");
        assertThat(createKeys.get(0)).isNotEqualTo(createKeys.get(1));

        ArgumentCaptor<String> saveKeyCaptor = ArgumentCaptor.forClass(String.class);
        verify(emrCommands, times(2)).saveDraft(anyString(), saveKeyCaptor.capture(), any());
        List<String> saveKeys = new ArrayList<>(saveKeyCaptor.getAllValues());
        assertThat(saveKeys.get(0)).startsWith("assistant-emr-save-");
        assertThat(saveKeys.get(1)).startsWith("assistant-emr-save-");
        assertThat(saveKeys.get(0)).isNotEqualTo(saveKeys.get(1));
    }
}
