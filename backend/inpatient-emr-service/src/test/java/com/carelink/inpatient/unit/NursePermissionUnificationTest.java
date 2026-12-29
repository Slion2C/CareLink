package com.carelink.inpatient.unit;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.carelink.inpatient.application.common.WardAccessGuard;
import com.carelink.inpatient.application.emr.ClinicalAccess;
import com.carelink.inpatient.application.emr.EmrQueryService;
import com.carelink.inpatient.application.nursing.NursingModels;
import com.carelink.inpatient.application.nursing.NursingQueryService;
import com.carelink.inpatient.application.nursing.NursingWorkloadService;
import com.carelink.inpatient.application.port.BedRepository;
import com.carelink.inpatient.application.port.EmrRecordRepository;
import com.carelink.inpatient.application.port.InpatientEncounterRepository;
import com.carelink.inpatient.application.port.OutpatientPort;
import com.carelink.inpatient.application.port.PatientPort;
import com.carelink.inpatient.application.port.StaffPort;
import com.carelink.inpatient.application.port.WardRepository;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.domain.service.NurseEligibilityRules;
import com.carelink.inpatient.infrastructure.persistence.entity.ExecutionTaskEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientEncounterEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.WardEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.ExecutionTaskMapper;
import com.carelink.inpatient.infrastructure.security.ActorAuthenticationToken;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.ibatis.session.SqlSession;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.PlatformTransactionManager;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 护士权限统一：余组护士科室 201、wardIds 未下发，本地病区科室 1001。
 * 护士长管理本地 ACTIVE 病区；普通护士 wardIds 未下发时病区级读本地 ACTIVE 病区
 * （2026-12-29 定版），写入口仍限责任/指派/护士长，wardIds 非空尊重授权。
 */
class NursePermissionUnificationTest {

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    private static AuthenticatedActor actor(String userId, RoleCode role, Set<String> wardIds) {
        return new AuthenticatedActor(userId, "user_" + userId, Set.of(role), wardIds, "201", "JWT");
    }

    private static void login(AuthenticatedActor actor) {
        SecurityContextHolder.getContext().setAuthentication(new ActorAuthenticationToken(actor));
    }

    private static WardEntity ward(String status) {
        WardEntity ward = new WardEntity();
        ward.setId(11L);
        ward.setWardCode("W01");
        ward.setDepartmentId(1001L);
        ward.setStatus(status);
        return ward;
    }

    private static InpatientEncounterEntity encounter(Long primaryNurseId) {
        InpatientEncounterEntity encounter = new InpatientEncounterEntity();
        encounter.setId(5001L);
        encounter.setPatientId(10001L);
        encounter.setWardId(11L);
        encounter.setAdmittingDepartmentId(1001L);
        encounter.setPrimaryNurseId(primaryNurseId);
        encounter.setStatus("IN_HOSPITAL");
        return encounter;
    }

    @Test
    void eligibilityIgnoresUnalignedDepartmentButKeepsActiveAndInpatientType() {
        // 科室 201 vs 本地 1001 不一致不再拒绝（护理执行/派工/校对/皮试第二道门）
        assertThatCode(() -> NurseEligibilityRules.requireEligible(
                "ACTIVE", "201", "INPATIENT", "1001")).doesNotThrowAnyException();
        assertThatCode(() -> NurseEligibilityRules.requireEligible(
                "ACTIVE", "201", "BOTH", "1001")).doesNotThrowAnyException();
        assertThatThrownBy(() -> NurseEligibilityRules.requireEligible(
                "ACTIVE", "201", "OUTPATIENT", "1001"))
                .isInstanceOf(DomainExceptions.AccessDeniedForResourceException.class);
        assertThatThrownBy(() -> NurseEligibilityRules.requireEligible(
                "INACTIVE", "201", "INPATIENT", "1001"))
                .isInstanceOf(DomainExceptions.AccessDeniedForResourceException.class);
    }

    @Test
    void headNurseWithoutWardIdsManagesLocalActiveWardOnly() {
        AuthenticatedActor head = actor("1008", RoleCode.HEAD_NURSE, Set.of());
        assertThat(ClinicalAccess.isHeadNurseWardManager(head)).isTrue();
        assertThatCode(() -> ClinicalAccess.assertNurseWardScope(
                head, 11L, "W01", 1001L, true)).doesNotThrowAnyException();
        // 非本地 ACTIVE 病区不放行
        assertThatThrownBy(() -> ClinicalAccess.assertNurseWardScope(
                head, 11L, "W01", 1001L, false))
                .isInstanceOf(DomainExceptions.AccessDeniedForResourceException.class);
        // wardIds 非空的护士长尊重授权范围，不因本地 ACTIVE 放大
        AuthenticatedActor restrictedHead = actor("1008", RoleCode.HEAD_NURSE, Set.of("W02"));
        assertThat(ClinicalAccess.isHeadNurseWardManager(restrictedHead)).isFalse();
        assertThatThrownBy(() -> ClinicalAccess.assertNurseWardScope(
                restrictedHead, 11L, "W01", 1001L, true))
                .isInstanceOf(DomainExceptions.AccessDeniedForResourceException.class);
        // 普通护士无写管理回落（病区级读不放大写）
        AuthenticatedActor nurse = actor("1007", RoleCode.NURSE, Set.of());
        assertThat(ClinicalAccess.isHeadNurseWardManager(nurse)).isFalse();
        assertThat(ClinicalAccess.isNurseWardReader(nurse)).isTrue();
        assertThatThrownBy(() -> ClinicalAccess.assertNurseWardScope(
                nurse, 11L, "W01", 1001L, true))
                .isInstanceOf(DomainExceptions.AccessDeniedForResourceException.class);

        assertThat(WardAccessGuard.canAccessLocalWard(head, ward("ACTIVE"))).isTrue();
        assertThat(WardAccessGuard.canAccessLocalWard(head, ward("INACTIVE"))).isFalse();
        assertThat(WardAccessGuard.canAccessLocalWard(restrictedHead, ward("ACTIVE"))).isFalse();
        assertThat(WardAccessGuard.canAccessLocalWard(nurse, ward("ACTIVE"))).isFalse();
        // 病区级读：普通护士可读本地 ACTIVE 病区，INACTIVE 不放行
        assertThat(WardAccessGuard.canReadLocalWard(nurse, ward("ACTIVE"))).isTrue();
        assertThat(WardAccessGuard.canReadLocalWard(nurse, ward("INACTIVE"))).isFalse();
        // wardIds 非空的普通护士尊重授权，不因本地 ACTIVE 放大读
        AuthenticatedActor restrictedNurse = actor("1007", RoleCode.NURSE, Set.of("W02"));
        assertThat(ClinicalAccess.isNurseWardReader(restrictedNurse)).isFalse();
        assertThat(WardAccessGuard.canReadLocalWard(restrictedNurse, ward("ACTIVE"))).isFalse();

        // 读范围：护士长与普通非责任护士（wardIds 空）均可病区级读本地病区患者
        assertThat(ClinicalAccess.canReadWard(head, 1001L, 11L, "W01")).isTrue();
        assertThat(ClinicalAccess.canReadWard(nurse, 1001L, 11L, "W01")).isTrue();
        assertThat(ClinicalAccess.canReadWard(restrictedNurse, 1001L, 11L, "W01")).isFalse();
        assertThat(ClinicalAccess.canReadEncounter(head, encounter(4001L), "W01", null, null)).isTrue();
        assertThat(ClinicalAccess.canReadEncounter(nurse, encounter(4001L), "W01", null, 4009L)).isTrue();
        assertThat(ClinicalAccess.canReadEncounter(restrictedNurse, encounter(4001L), "W01", null, 4009L)).isFalse();
        // 费用/出院等只读断言放行病区级读，写断言仍拒绝非责任普通护士
        StaffPort staffPort = mock(StaffPort.class);
        when(staffPort.getNurseByUser("1007"))
                .thenReturn(new StaffPort.NurseIdentity("4009", "201", "NURSE", "ACTIVE"));
        assertThatCode(() -> ClinicalAccess.assertWardReadOrResponsible(
                nurse, encounter(4001L), "W01", staffPort, "无权")).doesNotThrowAnyException();
        assertThatThrownBy(() -> ClinicalAccess.assertWardOrResponsible(
                nurse, encounter(4001L), "W01", staffPort, "无权"))
                .isInstanceOf(DomainExceptions.AccessDeniedForResourceException.class);
    }

    @Test
    void nursingListAndWorkloadScopeForHeadAndAssignedNurse() {
        ExecutionTaskMapper taskMapper = mock(ExecutionTaskMapper.class);
        WardRepository wardRepository = mock(WardRepository.class);
        NursingWorkloadService workload = mock(NursingWorkloadService.class);
        StaffPort staffPort = mock(StaffPort.class);
        InpatientEncounterRepository encounterRepository = mock(InpatientEncounterRepository.class);
        when(wardRepository.selectById(11L)).thenReturn(ward("ACTIVE"));
        when(encounterRepository.selectList(any())).thenReturn(List.of(encounter(4001L)));
        when(taskMapper.selectPage(any(), any())).thenReturn(new Page<ExecutionTaskEntity>(1, 50));
        NursingQueryService service = new NursingQueryService(
                taskMapper, wardRepository, workload, staffPort, new ObjectMapper(),
                mock(SqlSession.class),
                Clock.fixed(Instant.parse("2026-12-29T02:00:00Z"), ZoneOffset.UTC),
                mock(PlatformTransactionManager.class));
        service.setEncounterRepository(encounterRepository);

        // 护士长 wardIds 空：全病区列表（含未分派），查询不带责任/指派收敛
        login(actor("1008", RoleCode.HEAD_NURSE, Set.of()));
        service.list("11", "2026-12-29", null, null, null, 1, 50);
        ArgumentCaptor<QueryWrapper<ExecutionTaskEntity>> query =
                ArgumentCaptor.forClass(QueryWrapper.class);
        verify(taskMapper).selectPage(any(), query.capture());
        assertThat(query.getValue().getSqlSegment()).doesNotContain("encounter_id IN");

        // 护士长工作量不收窄到本人
        List<NursingModels.NurseWorkload> rows = List.of(
                workloadRow("4001"), workloadRow("4002"));
        when(workload.preview(eq(11L), any(LocalDate.class), eq(null))).thenReturn(rows);
        when(workload.withNurseNames(rows)).thenReturn(rows);
        assertThat(service.workload("11", "2026-12-29", null)).hasSize(2);

        // 普通护士 wardIds 空、非责任无指派：病区级读全病区列表与工作量，不 403 不收窄本人
        when(staffPort.getNurseByUser("1007"))
                .thenReturn(new StaffPort.NurseIdentity("4009", "201", "NURSE", "ACTIVE"));
        when(taskMapper.selectCount(any())).thenReturn(0L);
        login(actor("1007", RoleCode.NURSE, Set.of()));
        assertThatCode(() -> service.list("11", "2026-12-29", null, null, null, 1, 50))
                .doesNotThrowAnyException();
        assertThat(service.workload("11", "2026-12-29", null)).hasSize(2);

        // wardIds 非空且未授权本病区的普通护士既非责任又无指派：仍拒绝
        login(actor("1007", RoleCode.NURSE, Set.of("W02")));
        assertThatThrownBy(() -> service.list("11", "2026-12-29", null, null, null, 1, 50))
                .isInstanceOf(DomainExceptions.AccessDeniedForResourceException.class);
    }

    private static NursingModels.NurseWorkload workloadRow(String nurseId) {
        return new NursingModels.NurseWorkload("11", nurseId, "护士" + nurseId,
                LocalDate.of(2026, 12, 29), "DAY", 1, 0, 0, 1, BigDecimal.ONE, null);
    }

    @Test
    void myPatientsFallsBackToResponsibleNurseAndHeadManager() {
        InpatientEncounterRepository encounterRepository = mock(InpatientEncounterRepository.class);
        WardRepository wardRepository = mock(WardRepository.class);
        StaffPort staffPort = mock(StaffPort.class);
        PatientPort patientPort = mock(PatientPort.class);
        EmrRecordRepository emrRecordRepository = mock(EmrRecordRepository.class);
        when(encounterRepository.selectList(any())).thenReturn(List.of(encounter(4001L)));
        when(wardRepository.selectById(11L)).thenReturn(ward("ACTIVE"));
        when(wardRepository.selectBatchIds(any())).thenReturn(List.of(ward("ACTIVE")));
        when(emrRecordRepository.selectList(any())).thenReturn(List.of());
        when(patientPort.batchGetBasic(any(), any())).thenReturn(List.of());
        EmrQueryService service = new EmrQueryService(
                emrRecordRepository, mock(com.carelink.inpatient.infrastructure.persistence.mapper.EmrRecordVersionMapper.class),
                mock(com.carelink.inpatient.infrastructure.persistence.mapper.EmrEvidenceMapper.class),
                mock(com.carelink.inpatient.infrastructure.persistence.mapper.EmrConflictMapper.class),
                mock(com.carelink.inpatient.infrastructure.persistence.mapper.EmrArchiveMapper.class),
                encounterRepository, wardRepository, mock(BedRepository.class),
                patientPort, staffPort, mock(OutpatientPort.class),
                new ObjectMapper(), mock(SqlSession.class));

        // 责任护士 wardIds 空、科室 201：患者列表可见（AI 列表同源）
        when(staffPort.getNurseByUser("1007"))
                .thenReturn(new StaffPort.NurseIdentity("4001", "201", "NURSE", "ACTIVE"));
        login(actor("1007", RoleCode.NURSE, Set.of()));
        assertThat(service.myPatients()).hasSize(1);

        // 非责任普通护士 wardIds 空：病区级读可见本地病区患者
        when(staffPort.getNurseByUser("1009"))
                .thenReturn(new StaffPort.NurseIdentity("4009", "201", "NURSE", "ACTIVE"));
        login(actor("1009", RoleCode.NURSE, Set.of()));
        assertThat(service.myPatients()).hasSize(1);
        // wardIds 非空未授权本病区：不可见
        login(actor("1009", RoleCode.NURSE, Set.of("W02")));
        assertThat(service.myPatients()).isEmpty();

        // 护士长 wardIds 空：本地 ACTIVE 病区患者可见
        when(staffPort.getNurseByUser("1008"))
                .thenReturn(new StaffPort.NurseIdentity("4010", "201", "HEAD_NURSE", "ACTIVE"));
        login(actor("1008", RoleCode.HEAD_NURSE, Set.of()));
        assertThat(service.myPatients()).hasSize(1);
    }
}
