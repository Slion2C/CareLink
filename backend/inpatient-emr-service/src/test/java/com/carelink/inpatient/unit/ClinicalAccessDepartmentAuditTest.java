package com.carelink.inpatient.unit;

import com.carelink.inpatient.application.emr.ClinicalAccess;
import com.carelink.inpatient.application.port.AuditPort;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientEncounterEntity;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * 科室单独放行审计：跨病区但同科室读取/写操作放行不变，但必须写审计；
 * 病区命中、责任人、管理员/质控放行不写科室审计；跨科室跨病区仍拒绝。
 */
class ClinicalAccessDepartmentAuditTest {

    private AuditPort auditPort;

    @BeforeEach
    void setUp() {
        auditPort = mock(AuditPort.class);
        ClinicalAccess.setAuditPort(auditPort);
    }

    @AfterEach
    void tearDown() {
        ClinicalAccess.setAuditPort(null);
    }

    @Test
    void departmentOnlyEncounterReadPassesAndWritesAudit() {
        // 本科室（1001）医生，授权病区 W01，患者在本科室另一病区（wardId=902/W02），非责任人
        AuthenticatedActor doctor = actor("3001", RoleCode.ATTENDING, Set.of("W01"), "1001");
        InpatientEncounterEntity encounter = encounter(5001L, 1001L, 902L, 3999L, 2999L);

        assertThatCode(() -> ClinicalAccess.assertEncounterRead(
                doctor, encounter, "W02", 3001L, null, "无权查看"))
                .doesNotThrowAnyException();

        ArgumentCaptor<AuditPort.AuditEvent> captor = ArgumentCaptor.forClass(AuditPort.AuditEvent.class);
        verify(auditPort).log(captor.capture());
        AuditPort.AuditEvent event = captor.getValue();
        assertThat(event.actorId()).isEqualTo("3001");
        assertThat(event.action()).isEqualTo("DEPARTMENT_SCOPE_READ");
        assertThat(event.bizType()).isEqualTo("INPATIENT_ENCOUNTER");
        assertThat(event.bizId()).isEqualTo("5001");
        assertThat(event.traceId()).isNotBlank();
        assertThat(event.occurredAt()).isNotNull();
    }

    @Test
    void wardHitResponsibleAndAdminReadsPassWithoutDepartmentAudit() {
        InpatientEncounterEntity encounter = encounter(5001L, 1001L, 902L, 3001L, 2001L);

        // 病区命中（同科室但已授权该病区）
        ClinicalAccess.assertEncounterRead(
                actor("3002", RoleCode.ATTENDING, Set.of("W02"), "1001"),
                encounter, "W02", 3002L, null, "无权查看");
        // 责任主治（跨科室跨病区也凭责任关系放行）
        ClinicalAccess.assertEncounterRead(
                actor("3001", RoleCode.ATTENDING, Set.of("W09"), "2002"),
                encounter, "W02", 3001L, null, "无权查看");
        // 管理员
        ClinicalAccess.assertEncounterRead(
                actor("1", RoleCode.ADMIN, Set.of(), "2002"),
                encounter, "W02", null, null, "无权查看");

        verify(auditPort, never()).log(org.mockito.ArgumentMatchers.any());
    }

    @Test
    void crossDepartmentCrossWardReadStillDeniedWithoutAudit() {
        AuthenticatedActor doctor = actor("3001", RoleCode.ATTENDING, Set.of("W01"), "2002");
        InpatientEncounterEntity encounter = encounter(5001L, 1001L, 902L, 3999L, 2999L);

        assertThatThrownBy(() -> ClinicalAccess.assertEncounterRead(
                doctor, encounter, "W02", 3001L, null, "无权查看该患者的住院病历"))
                .isInstanceOf(DomainExceptions.AccessDeniedForResourceException.class);
        verify(auditPort, never()).log(org.mockito.ArgumentMatchers.any());
    }

    @Test
    void departmentOnlyAssertCanReadAndNurseWardWriteWriteAudit() {
        AuthenticatedActor nurse = actor("2001", RoleCode.NURSE, Set.of("W01"), "1001");

        // 读：本科室另一病区
        ClinicalAccess.assertCanRead(nurse, 1001L, 902L, "W02");
        // 写：护士操作本科室另一病区
        ClinicalAccess.assertNurseWardScope(nurse, 902L, "W02", 1001L);

        ArgumentCaptor<AuditPort.AuditEvent> captor = ArgumentCaptor.forClass(AuditPort.AuditEvent.class);
        verify(auditPort, org.mockito.Mockito.times(2)).log(captor.capture());
        List<AuditPort.AuditEvent> events = captor.getAllValues();
        assertThat(events.get(0).action()).isEqualTo("DEPARTMENT_SCOPE_READ");
        assertThat(events.get(0).bizType()).isEqualTo("WARD");
        assertThat(events.get(0).bizId()).isEqualTo("902");
        assertThat(events.get(1).action()).isEqualTo("DEPARTMENT_SCOPE_WRITE");
        assertThat(events.get(1).actorId()).isEqualTo("2001");
    }

    @Test
    void auditFailureDoesNotBlockDepartmentOnlyRead() {
        doThrow(new RuntimeException("审计表不可用")).when(auditPort)
                .log(org.mockito.ArgumentMatchers.any());
        AuthenticatedActor doctor = actor("3001", RoleCode.ATTENDING, Set.of("W01"), "1001");
        InpatientEncounterEntity encounter = encounter(5001L, 1001L, 902L, 3999L, 2999L);

        assertThatCode(() -> ClinicalAccess.assertEncounterRead(
                doctor, encounter, "W02", 3001L, null, "无权查看"))
                .doesNotThrowAnyException();
    }

    @Test
    void canReadWardBooleanSemanticsUnchangedForListFiltering() {
        AuthenticatedActor nurse = actor("2001", RoleCode.NURSE, Set.of("W01"), "1001");
        assertThat(ClinicalAccess.canReadWard(nurse, 1001L, 902L, "W02")).isTrue();
        assertThat(ClinicalAccess.canReadWard(nurse, 2002L, 902L, "W02")).isFalse();
        assertThat(ClinicalAccess.canReadWard(nurse, 2002L, 901L, "W01")).isTrue();
        // 列表过滤不逐行审计
        verify(auditPort, never()).log(org.mockito.ArgumentMatchers.any());
    }

    private static AuthenticatedActor actor(String userId, RoleCode role, Set<String> wardIds, String departmentId) {
        return new AuthenticatedActor(userId, "user_" + userId, Set.of(role), wardIds, departmentId, "JWT");
    }

    private static InpatientEncounterEntity encounter(
            long id, long departmentId, long wardId, long attendingDoctorId, long primaryNurseId) {
        InpatientEncounterEntity encounter = new InpatientEncounterEntity();
        encounter.setId(id);
        encounter.setAdmittingDepartmentId(departmentId);
        encounter.setWardId(wardId);
        encounter.setAttendingDoctorId(attendingDoctorId);
        encounter.setPrimaryNurseId(primaryNurseId);
        return encounter;
    }
}
