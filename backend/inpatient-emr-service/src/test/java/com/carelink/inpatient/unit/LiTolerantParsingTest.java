package com.carelink.inpatient.unit;

import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.integration.joint.JointLiExamAdapter;
import com.carelink.inpatient.infrastructure.integration.joint.LiInternalFeignClient;
import com.carelink.inpatient.infrastructure.integration.joint.RemoteEnvelope;
import com.carelink.inpatient.infrastructure.integration.port.LiDrugPort;
import com.carelink.inpatient.infrastructure.integration.port.LiExamPort;
import com.carelink.inpatient.infrastructure.integration.stub.StubLiExamPort;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 李组侧宽容解析（沈组适配、李组零改动）：07 文档未定义字段缺失、枚举同义词/未知值、
 * LI-EXAM-05 按 07 文档请求/响应与覆盖核对、stub 分页上限 100。
 */
class LiTolerantParsingTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    @DisplayName("LI-DRUG-01/02 enabled 缺失按启用，仅明确 false 停用，未知字段忽略")
    void drugEnabledMissingMeansEnabled() throws Exception {
        LiDrugPort.LiDrugItem missing = mapper.readValue("""
                {"drugId":"5","drugName":"阿莫西林胶囊","drugFormat":"0.25g*24粒",
                 "drugPrice":18.00,"stockQuantity":100,"substituteGroup":"BETA_LACTAM",
                 "someNewLiField":"ignored"}
                """, LiDrugPort.LiDrugItem.class);
        assertThat(missing.enabled()).isNull();
        assertThat(missing.isEnabled()).isTrue();

        LiDrugPort.LiDrugItem disabled = mapper.readValue("""
                {"drugId":"99","drugName":"已停用历史药","drugPrice":5.00,"enabled":false}
                """, LiDrugPort.LiDrugItem.class);
        assertThat(disabled.isEnabled()).isFalse();
    }

    @Test
    @DisplayName("LI-CAT orderable/unavailableReason 缺失按 enabled 回退，仅带原因判不可开")
    void catalogOrderableMissingFallsBackToEnabled() throws Exception {
        LiExamPort.MedicalTechItem legacy = mapper.readValue("""
                {"medicalTechnologyId":"21","techName":"血常规","techType":"INSPECTION",
                 "techPrice":25.00,"requiredEquipType":"LAB","departmentId":"1001","enabled":true}
                """, LiExamPort.MedicalTechItem.class);
        assertThat(legacy.orderable()).isNull();
        assertThat(legacy.unavailableReason()).isNull();
        assertThat(legacy.isOrderable()).isTrue();
        assertThat(legacy.effectiveUnavailableReason()).isNull();

        LiExamPort.MedicalTechItem legacyDisabled = mapper.readValue("""
                {"medicalTechnologyId":"99","techName":"停用项目","techType":"CHECK",
                 "techPrice":10.00,"enabled":false}
                """, LiExamPort.MedicalTechItem.class);
        assertThat(legacyDisabled.isOrderable()).isFalse();
        assertThat(legacyDisabled.effectiveUnavailableReason()).isEqualTo("DISABLED");

        LiExamPort.MedicalTechItem reasonOnly = mapper.readValue("""
                {"medicalTechnologyId":"35","techName":"胸部CT","techType":"CHECK","techPrice":260.00,
                 "enabled":true,"unavailableReason":" all_equipment_maintenance "}
                """, LiExamPort.MedicalTechItem.class);
        assertThat(reasonOnly.isOrderable()).isFalse();
        assertThat(reasonOnly.effectiveUnavailableReason()).isEqualTo("ALL_EQUIPMENT_MAINTENANCE");
    }

    @Test
    @DisplayName("LI-DRUG-04 blocked 缺失按 HIGH 推导阻断、unchecked 缺失默认 true、未知 severity 不崩")
    void interactionMissingFieldsDerivedSafely() throws Exception {
        LiDrugPort.InteractionCheckResult highOnly = mapper.readValue("""
                {"warnings":[{"drugId":"7","relatedDrugId":"8","severity":"HIGH","message":"禁止联用"}]}
                """, LiDrugPort.InteractionCheckResult.class);
        assertThat(highOnly.isBlocked()).isTrue();
        assertThat(highOnly.isUnchecked()).isTrue();

        LiDrugPort.InteractionCheckResult empty = mapper.readValue("{}", LiDrugPort.InteractionCheckResult.class);
        assertThat(empty.isBlocked()).isFalse();
        assertThat(empty.isUnchecked()).isTrue();
        assertThat(empty.warnings()).isEmpty();

        LiDrugPort.InteractionCheckResult unknownSeverity = mapper.readValue("""
                {"unchecked":false,"warnings":[
                  {"drugId":"5","severity":"SOME_NEW_LEVEL","message":"新等级"},
                  {"drugId":"6","message":"无 severity"},
                  null]}
                """, LiDrugPort.InteractionCheckResult.class);
        assertThat(unknownSeverity.isBlocked()).isFalse();
        assertThat(unknownSeverity.isUnchecked()).isFalse();
        assertThat(unknownSeverity.warnings()).hasSize(2);
        assertThat(unknownSeverity.warnings().get(0).severity()).isEqualTo("SOME_NEW_LEVEL");
        assertThat(unknownSeverity.warnings().get(1).severity()).isEqualTo("UNKNOWN");

        // 李组明确 blocked=false 时以其为准，不被 HIGH 推导覆盖
        LiDrugPort.InteractionCheckResult explicit = mapper.readValue("""
                {"unchecked":false,"blocked":false,
                 "warnings":[{"drugId":"7","severity":"HIGH","message":"已评估可联用"}]}
                """, LiDrugPort.InteractionCheckResult.class);
        assertThat(explicit.isBlocked()).isFalse();
    }

    @Test
    @DisplayName("LI-EXAM-04 examState 同义词映射、未知枚举透传不崩、pending 缺失按状态推导")
    void examStateSynonymsAndUnknown() throws Exception {
        assertThat(stateOf("COMPLETED")).isEqualTo("DONE");
        assertThat(stateOf("IN_PROGRESS")).isEqualTo("EXECUTING");
        assertThat(stateOf("STOPPED")).isEqualTo("CANCELLED");
        assertThat(stateOf("WAITING")).isEqualTo("PAID");
        assertThat(stateOf("SOME_FUTURE_STATE")).isEqualTo("SOME_FUTURE_STATE");

        LiExamPort.LiExamRequestResult doneNoPending = mapper.readValue("""
                {"examRequestId":"701","examState":"DONE","examResult":"正常"}
                """, LiExamPort.LiExamRequestResult.class);
        assertThat(doneNoPending.isPending()).isFalse();

        LiExamPort.LiExamRequestResult executingNoPending = mapper.readValue("""
                {"examRequestId":"701","examState":"EXECUTING"}
                """, LiExamPort.LiExamRequestResult.class);
        assertThat(executingNoPending.isPending()).isTrue();
    }

    private String stateOf(String raw) throws Exception {
        return mapper.readValue(
                "{\"examRequestId\":\"701\",\"examState\":\"" + raw + "\"}",
                LiExamPort.LiExamRequestResult.class).examState();
    }

    @Test
    @DisplayName("LI-AI-01 allergyStatus 同义词映射到沈组三值，缺失/未知归 UNKNOWN 不冒充无过敏")
    void allergyStatusSynonyms() throws Exception {
        assertThat(allergyOf("NO_ALLERGY")).isEqualTo("NONE_KNOWN");
        assertThat(allergyOf("HAS_ALLERGIES")).isEqualTo("HAS_ALLERGY");
        assertThat(allergyOf("NONE_KNOWN")).isEqualTo("NONE_KNOWN");
        assertThat(allergyOf("HAS_ALLERGY")).isEqualTo("HAS_ALLERGY");
        assertThat(allergyOf("WHATEVER")).isEqualTo("UNKNOWN");

        LiExamPort.LiDiagnosisAdvice missing = mapper.readValue(
                "{\"adviceId\":\"A1\",\"examOrderId\":\"7001\",\"status\":\"SUCCESS\"}",
                LiExamPort.LiDiagnosisAdvice.class);
        assertThat(missing.allergyStatus()).isEqualTo("UNKNOWN");
        assertThat(missing.status()).isEqualTo("READY");
    }

    private String allergyOf(String raw) throws Exception {
        return mapper.readValue(
                "{\"adviceId\":\"A1\",\"allergyStatus\":\"" + raw + "\",\"status\":\"READY\"}",
                LiExamPort.LiDiagnosisAdvice.class).allergyStatus();
    }

    @Test
    @DisplayName("LI-EXAM-05 joint 请求带 examRequestIds[]+reason，stopped 覆盖全部才确认")
    void jointCancelSendsRequestIdsAndVerifiesCoverage() {
        LiInternalFeignClient li = mock(LiInternalFeignClient.class);
        JointLiExamAdapter adapter = new JointLiExamAdapter(li);
        when(li.cancelExamExecution(eq("7001"), eq("k1"), any())).thenReturn(new RemoteEnvelope<>(
                200, "ok",
                new LiExamPort.ExamExecutionCancelResult(
                        "7001", null, List.of("701", "702"), "STOPPED", null),
                "t", "2026-12-24T00:00:00+08:00"));

        LiExamPort.ExamExecutionCancelResult result =
                adapter.cancelExamExecution("7001", List.of("701", "702"), "患者取消", "k1");
        assertThat(result.isCancelledFor(List.of("701", "702"))).isTrue();

        ArgumentCaptor<LiExamPort.ExamExecutionCancelRequest> captor =
                ArgumentCaptor.forClass(LiExamPort.ExamExecutionCancelRequest.class);
        verify(li).cancelExamExecution(eq("7001"), eq("k1"), captor.capture());
        assertThat(captor.getValue().examRequestIds()).containsExactly("701", "702");
        assertThat(captor.getValue().reason()).isEqualTo("患者取消");
    }

    @Test
    @DisplayName("LI-EXAM-05 stopped 部分覆盖判未确认；旧 cancelled=true / status=STOPPED 兼容；全缺失拒绝")
    void jointCancelPartialCoverageRejectedAndLegacyAccepted() throws Exception {
        LiInternalFeignClient li = mock(LiInternalFeignClient.class);
        JointLiExamAdapter adapter = new JointLiExamAdapter(li);

        // 部分覆盖：哪怕 status=STOPPED 也未确认（防未停分项被退款）
        when(li.cancelExamExecution(eq("7001"), eq("k-partial"), any())).thenReturn(new RemoteEnvelope<>(
                200, "ok",
                mapper.readValue("{\"stoppedRequestIds\":[\"701\"],\"status\":\"STOPPED\"}",
                        LiExamPort.ExamExecutionCancelResult.class),
                "t", "2026-12-24T00:00:00+08:00"));
        assertThatThrownBy(() -> adapter.cancelExamExecution(
                "7001", List.of("701", "702"), "患者取消", "k-partial"))
                .isInstanceOf(DomainExceptions.StateConflictException.class);

        // 旧响应 cancelled=true
        when(li.cancelExamExecution(eq("7001"), eq("k-legacy"), any())).thenReturn(new RemoteEnvelope<>(
                200, "ok",
                mapper.readValue("{\"cancelled\":true,\"message\":\"已撤销\"}",
                        LiExamPort.ExamExecutionCancelResult.class),
                "t", "2026-12-24T00:00:00+08:00"));
        assertThat(adapter.cancelExamExecution("7001", List.of("701", "702"), "患者取消", "k-legacy")
                .isCancelledFor(List.of("701", "702"))).isTrue();

        // 07 响应仅 status=STOPPED（stopped 缺失）
        when(li.cancelExamExecution(eq("7001"), eq("k-status"), any())).thenReturn(new RemoteEnvelope<>(
                200, "ok",
                mapper.readValue("{\"status\":\"STOPPED\"}", LiExamPort.ExamExecutionCancelResult.class),
                "t", "2026-12-24T00:00:00+08:00"));
        assertThat(adapter.cancelExamExecution("7001", List.of("701"), "患者取消", "k-status")
                .isCancelledFor(List.of("701"))).isTrue();

        // 全缺失：未确认，拒绝
        when(li.cancelExamExecution(eq("7001"), eq("k-empty"), any())).thenReturn(new RemoteEnvelope<>(
                200, "ok",
                mapper.readValue("{}", LiExamPort.ExamExecutionCancelResult.class),
                "t", "2026-12-24T00:00:00+08:00"));
        assertThatThrownBy(() -> adapter.cancelExamExecution("7001", List.of("701"), "患者取消", "k-empty"))
                .isInstanceOf(DomainExceptions.StateConflictException.class);

        // joint 模式不传分项 ID 本地拒绝，不触 Feign 语义由校验顺序保证
        assertThatThrownBy(() -> adapter.cancelExamExecution("7001", List.of(), "患者取消", "k-none"))
                .isInstanceOf(DomainExceptions.ValidationException.class);
    }

    @Test
    @DisplayName("stub 分页 size 上限 100：100 放行、101 拒绝")
    void stubPageSizeCappedAt100() {
        StubLiExamPort port = new StubLiExamPort();
        assertThat(port.listMedicalTechnologies(null, null, null, 1, 100).size()).isEqualTo(100);
        assertThatThrownBy(() -> port.listMedicalTechnologies(null, null, null, 1, 101))
                .isInstanceOf(DomainExceptions.ValidationException.class);
    }
}
