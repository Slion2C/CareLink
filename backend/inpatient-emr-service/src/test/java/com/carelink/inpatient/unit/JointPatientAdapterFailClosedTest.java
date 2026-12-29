package com.carelink.inpatient.unit;

import com.carelink.inpatient.application.allergy.LocalAllergyLookup;
import com.carelink.inpatient.application.port.LocalInpatientAccessPort;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.integration.joint.CommonInternalFeignClient;
import com.carelink.inpatient.infrastructure.integration.joint.JointPatientAdapter;
import com.carelink.inpatient.infrastructure.integration.joint.RemoteEnvelope;
import com.carelink.inpatient.application.port.PatientPort;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class JointPatientAdapterFailClosedTest {

    private final CommonInternalFeignClient common = mock(CommonInternalFeignClient.class);
    private final LocalAllergyLookup local = mock(LocalAllergyLookup.class);
    private final JointPatientAdapter adapter = new JointPatientAdapter(common, local);
    private final PatientPort.PatientAccessContext access = new PatientPort.PatientAccessContext(
            PatientPort.PatientAccessContext.PURPOSE_INPATIENT_APPLICATION, "APP-1", null, null);

    @Test
    void verifySelfRejectsNonPositivePatientIdBeforeRemoteCall() {
        assertThatThrownBy(() -> adapter.verifySelf("abc", "abc"))
                .isInstanceOf(DomainExceptions.ValidationException.class);
        assertThatThrownBy(() -> adapter.verifySelf("0", "0"))
                .isInstanceOf(DomainExceptions.ValidationException.class);
        assertThatThrownBy(() -> adapter.verifySelf("-1", "-1"))
                .isInstanceOf(DomainExceptions.ValidationException.class);
        verify(common, never()).verifySelf(any(), any());
    }

    @Test
    void verifySelfMapsNonBusinessFailureToExternalExceptionAndPreservesBusinessFailure() {
        org.mockito.Mockito.doThrow(new RuntimeException("connect timeout"))
                .when(common).verifySelf("10001", "10001");
        assertThatThrownBy(() -> adapter.verifySelf("10001", "10001"))
                .isInstanceOf(DomainExceptions.ExternalServiceException.class);

        // COM-18 拒绝双兼容：403 与 200+isSelf=false 同义，不抛错
        org.mockito.Mockito.doReturn(new RemoteEnvelope<>(403, "forbidden", null, "t", "2026-12-21T00:00:00Z"))
                .when(common).verifySelf("10002", "10001");
        assertThat(adapter.verifySelf("10002", "10001").isSelf()).isFalse();

        org.mockito.Mockito.doThrow(new DomainExceptions.AccessDeniedForResourceException("forbidden"))
                .when(common).verifySelf("10003", "10001");
        assertThat(adapter.verifySelf("10003", "10001").isSelf()).isFalse();

        org.mockito.Mockito.doReturn(new RemoteEnvelope<>(
                        200, "ok", new PatientPort.SelfCheckResult(true), "t", "2026-12-21T00:00:00Z"))
                .when(common).verifySelf("10001", "10001");
        assertThat(adapter.verifySelf("10001", "10001").isSelf()).isTrue();
    }

    @Test
    void verifyAccessTreats403AndBooleanFalseBothAsRejection() {
        when(common.verifyAccess(any())).thenReturn(new RemoteEnvelope<>(
                45003, "权限不足", null, "t", "2026-12-21T00:00:00Z"));
        PatientPort.AccessCheckResult denied = adapter.verifyAccess("10001", access);
        assertThat(denied.allowed()).isFalse();
        assertThat(denied.patientId()).isEqualTo("10001");

        when(common.verifyAccess(any())).thenReturn(new RemoteEnvelope<>(
                200, "ok", new PatientPort.AccessCheckResult(false, null, null), "t", "2026-12-21T00:00:00Z"));
        PatientPort.AccessCheckResult falseResult = adapter.verifyAccess("10001", access);
        assertThat(falseResult.allowed()).isFalse();
        assertThat(falseResult.patientId()).isEqualTo("10001");
    }

    @Test
    void getAllergiesValidatesPatientIdAndAccessResultIdentity() {
        assertThatThrownBy(() -> adapter.getAllergies("abc", access))
                .isInstanceOf(DomainExceptions.ValidationException.class);

        when(common.verifyAccess(any())).thenReturn(new RemoteEnvelope<>(
                200, "ok", new PatientPort.AccessCheckResult(true, "99999", "STAFF"), "t", "2026-12-21T00:00:00Z"));
        assertThatThrownBy(() -> adapter.getAllergies("10001", access))
                .isInstanceOf(DomainExceptions.AccessDeniedForResourceException.class);

        when(common.verifyAccess(any())).thenReturn(new RemoteEnvelope<>(
                200, "ok", new PatientPort.AccessCheckResult(false, "10001", "SELF"), "t", "2026-12-21T00:00:00Z"));
        assertThatThrownBy(() -> adapter.getAllergies("10001", access))
                .isInstanceOf(DomainExceptions.AccessDeniedForResourceException.class);

        org.mockito.Mockito.doThrow(new RuntimeException("gateway down")).when(common).verifyAccess(any());
        assertThatThrownBy(() -> adapter.getAllergies("10001", access))
                .isInstanceOf(DomainExceptions.ExternalServiceException.class);
    }

    @Test
    void getAllergiesReadsLocalDomainAfterVerifiedAccessAndFallsBackToUnknown() {
        PatientPort.AllergyProfile localProfile = new PatientPort.AllergyProfile(
                "HAS_ALLERGY",
                List.of(new PatientPort.AllergyItem("1", "DRUG", "青霉素", "皮疹", "SEVERE", "STAFF_RECORDED", "CONFIRMED"))
        );
        when(common.verifyAccess(any())).thenReturn(new RemoteEnvelope<>(
                200, "ok", new PatientPort.AccessCheckResult(true, "10001", "STAFF"), "t", "2026-12-21T00:00:00Z"));
        when(local.lookup("10001")).thenReturn(localProfile);
        assertThat(adapter.getAllergies("10001", access).allergyStatus()).isEqualTo("HAS_ALLERGY");

        when(local.lookup("10001")).thenReturn(null);
        PatientPort.AllergyProfile fallback = adapter.getAllergies("10001", access);
        assertThat(fallback.allergyStatus()).isEqualTo("UNKNOWN");
        assertThat(fallback.items()).isEmpty();
        verify(common, org.mockito.Mockito.times(2)).verifyAccess(any());
    }

    @Test
    void getAllergiesFallsBackToLocalForResponsibleInpatientDoctorWhenYuDenies() {
        LocalInpatientAccessPort localAccess = mock(LocalInpatientAccessPort.class);
        JointPatientAdapter joint = new JointPatientAdapter(common, local, null, localAccess);
        PatientPort.PatientAccessContext inpatient = new PatientPort.PatientAccessContext(
                PatientPort.PatientAccessContext.PURPOSE_INPATIENT_RECORD, null, "9001", null);
        when(common.verifyAccess(any())).thenReturn(new RemoteEnvelope<>(
                200, "ok", new PatientPort.AccessCheckResult(false, "10004", null),
                "t", "2026-12-21T00:00:00Z"));
        when(local.lookup("10004")).thenReturn(null);

        when(localAccess.isResponsibleForEncounter("10004", "9001")).thenReturn(true);
        assertThat(joint.getAllergies("10004", inpatient).allergyStatus()).isEqualTo("UNKNOWN");

        when(localAccess.isResponsibleForEncounter("10004", "9001")).thenReturn(false);
        assertThatThrownBy(() -> joint.getAllergies("10004", inpatient))
                .isInstanceOf(DomainExceptions.AccessDeniedForResourceException.class)
                .hasMessage("无权查询患者过敏 10004");
    }

    @Test
    void getPatientBasicFallsBackToPlaceholderForResponsibleInpatientDoctorWhenYuDenies() {
        LocalInpatientAccessPort localAccess = mock(LocalInpatientAccessPort.class);
        JointPatientAdapter joint = new JointPatientAdapter(common, local, null, localAccess);
        PatientPort.PatientAccessContext inpatient = new PatientPort.PatientAccessContext(
                PatientPort.PatientAccessContext.PURPOSE_INPATIENT_RECORD, null, "9001", null);
        when(common.getPatientBasic(eq("10004"), any(), any(), eq("9001"), any(), any()))
                .thenReturn(new RemoteEnvelope<>(45003, "权限不足", null, "t", "2026-12-21T00:00:00Z"));

        when(localAccess.isResponsibleForEncounter("10004", "9001")).thenReturn(true);
        PatientPort.PatientBasic basic = joint.getPatientBasic("10004", inpatient);
        assertThat(basic.patientId()).isEqualTo("10004");
        assertThat(basic.patientName()).isNull();
        assertThat(basic.gender()).isEqualTo("UNKNOWN");

        when(localAccess.isResponsibleForEncounter("10004", "9001")).thenReturn(false);
        assertThatThrownBy(() -> joint.getPatientBasic("10004", inpatient))
                .isInstanceOf(DomainExceptions.AccessDeniedForResourceException.class);
    }

    @Test
    void getPatientBasicFallsBackForAuthorizedApplicationAndStaysFailClosedOtherwise() {
        LocalInpatientAccessPort localAccess = mock(LocalInpatientAccessPort.class);
        JointPatientAdapter joint = new JointPatientAdapter(common, local, null, localAccess);
        PatientPort.PatientAccessContext appCtx = new PatientPort.PatientAccessContext(
                PatientPort.PatientAccessContext.PURPOSE_INPATIENT_APPLICATION, "8001", null, null);
        when(common.getPatientBasic(eq("10006"), any(), eq("8001"), any(), any(), any()))
                .thenReturn(new RemoteEnvelope<>(45003, "权限不足", null, "t", "2026-12-29T00:00:00Z"));

        when(localAccess.canAccessApplication("10006", "8001")).thenReturn(true);
        PatientPort.PatientBasic fallback = joint.getPatientBasic("10006", appCtx);
        assertThat(fallback.patientId()).isEqualTo("10006");
        assertThat(fallback.patientName()).isNull();
        assertThat(fallback.gender()).isEqualTo("UNKNOWN");

        when(localAccess.canAccessApplication("10006", "8001")).thenReturn(false);
        assertThatThrownBy(() -> joint.getPatientBasic("10006", appCtx))
                .isInstanceOf(DomainExceptions.AccessDeniedForResourceException.class);

        PatientPort.PatientAccessContext createCtx = new PatientPort.PatientAccessContext(
                PatientPort.PatientAccessContext.PURPOSE_INPATIENT_APPLICATION, null, null, null);
        when(common.getPatientBasic(eq("10006"), any(), eq(null), any(), any(), any()))
                .thenReturn(new RemoteEnvelope<>(45003, "权限不足", null, "t", "2026-12-29T00:00:00Z"));
        assertThatThrownBy(() -> joint.getPatientBasic("10006", createCtx))
                .isInstanceOf(DomainExceptions.AccessDeniedForResourceException.class);
    }

    @Test
    void nurseSessionAdaptsInpatientRecordPurposeToNursingForYuCom02() {
        var nurseActor = new com.carelink.inpatient.infrastructure.security.AuthenticatedActor(
                "2137887609777201154", "演示护士长",
                java.util.Set.of(com.carelink.inpatient.infrastructure.security.RoleCode.HEAD_NURSE,
                        com.carelink.inpatient.infrastructure.security.RoleCode.NURSE),
                java.util.Set.of("2136419946375458818"), "211", "JWT");
        org.springframework.security.core.context.SecurityContextHolder.getContext().setAuthentication(
                new com.carelink.inpatient.infrastructure.security.ActorAuthenticationToken(nurseActor));
        try {
            PatientPort.PatientAccessContext ctx = new PatientPort.PatientAccessContext(
                    PatientPort.PatientAccessContext.PURPOSE_INPATIENT_RECORD, null, "9001", null);
            when(common.getPatientBasic(eq("2001"), eq("NURSING"), eq(null), eq("9001"), eq(null), eq(null)))
                    .thenReturn(new RemoteEnvelope<>(200, "ok",
                            new PatientPort.PatientBasic("2001", "DEMO-P001", "演示患者甲", "FEMALE", null, null, null, null),
                            "t", "2026-12-29T00:00:00Z"));
            PatientPort.PatientBasic basic = adapter.getPatientBasic("2001", ctx);
            assertThat(basic.patientName()).isEqualTo("演示患者甲");
            verify(common).getPatientBasic(eq("2001"), eq("NURSING"), eq(null), eq("9001"), eq(null), eq(null));
        } finally {
            org.springframework.security.core.context.SecurityContextHolder.clearContext();
        }
    }
}
