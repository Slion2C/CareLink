package com.carelink.inpatient.unit;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.carelink.inpatient.application.ai.AssistantChatService;
import com.carelink.inpatient.application.discharge.ChargeDailyGenerationService;
import com.carelink.inpatient.application.discharge.ChargeDomainSupport;
import com.carelink.inpatient.application.emr.ClinicalAccess;
import com.carelink.inpatient.application.nursing.NursingWorkloadService;
import com.carelink.inpatient.infrastructure.integration.joint.JointAiFeignConfig;
import com.carelink.inpatient.infrastructure.persistence.entity.ExecutionTaskEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientApplicationEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientChargeItemEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientEncounterEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.ExecutionTaskMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientChargeItemMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.NurseWorkloadDailyMapper;
import com.carelink.inpatient.application.port.WardRepository;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import org.apache.ibatis.session.SqlSession;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 性能/数据范围批次：核心读接口范围口径、AI 超时预算收敛、护理工作量与费用 GET 只读化。
 */
class PerformanceScopeReadonlyTest {

    private static AuthenticatedActor actor(RoleCode role, Set<String> wardIds, String departmentId) {
        return new AuthenticatedActor("u1", "测试", Set.of(role), wardIds, departmentId, "test");
    }

    private static InpatientEncounterEntity encounter() {
        InpatientEncounterEntity encounter = new InpatientEncounterEntity();
        encounter.setId(10L);
        encounter.setWardId(1L);
        encounter.setAdmittingDepartmentId(1001L);
        encounter.setAttendingDoctorId(501L);
        encounter.setResidentDoctorId(502L);
        encounter.setPrimaryNurseId(601L);
        return encounter;
    }

    @Test
    void encounterReadScopeAllowsAdminQcWardDepartmentAndResponsibleStaff() {
        InpatientEncounterEntity encounter = encounter();
        // 管理员/质控合法跨病区（与费用模块一致）
        assertThat(ClinicalAccess.canReadEncounter(
                actor(RoleCode.ADMIN, Set.of(), null), encounter, "W01", null, null)).isTrue();
        assertThat(ClinicalAccess.canReadEncounter(
                actor(RoleCode.QC_OFFICER, Set.of(), null), encounter, "W01", null, null)).isTrue();
        // 病区编码授权
        assertThat(ClinicalAccess.canReadEncounter(
                actor(RoleCode.NURSE, Set.of("W01"), null), encounter, "W01", null, null)).isTrue();
        // 本科室
        assertThat(ClinicalAccess.canReadEncounter(
                actor(RoleCode.RESIDENT, Set.of(), "1001"), encounter, "W01", null, null)).isTrue();
        // 责任医生/责任护士（未下发 wardIds 也不误伤）
        assertThat(ClinicalAccess.canReadEncounter(
                actor(RoleCode.ATTENDING, Set.of(), "2002"), encounter, "W01", 501L, null)).isTrue();
        assertThat(ClinicalAccess.canReadEncounter(
                actor(RoleCode.NURSE, Set.of(), "2002"), encounter, "W01", null, 601L)).isTrue();
    }

    @Test
    void encounterReadScopeDeniesCrossWardCrossDepartmentStranger() {
        InpatientEncounterEntity encounter = encounter();
        assertThat(ClinicalAccess.canReadEncounter(
                actor(RoleCode.RESIDENT, Set.of("W02"), "2002"), encounter, "W01", 999L, null)).isFalse();
        assertThat(ClinicalAccess.canReadEncounter(
                actor(RoleCode.NURSE, Set.of("W02"), null), encounter, "W01", null, 999L)).isFalse();
        assertThat(ClinicalAccess.canReadEncounter(
                actor(RoleCode.PATIENT, Set.of("W01"), "1001"), encounter, "W01", null, null)).isFalse();
    }

    @Test
    void applicationReadScopeAllowsApplicantDepartmentWardDepartmentAdminQc() {
        InpatientApplicationEntity application = new InpatientApplicationEntity();
        application.setId(20L);
        application.setApplicantDoctorId(501L);
        application.setApplicantDepartmentId(3003L);
        application.setTargetDepartmentId(1001L);
        assertThat(ClinicalAccess.canReadApplication(
                actor(RoleCode.DOCTOR, Set.of(), "3003"), application, 501L, Set.of())).isTrue();
        assertThat(ClinicalAccess.canReadApplication(
                actor(RoleCode.HEAD_NURSE, Set.of("W01"), null), application, null, Set.of(1001L))).isTrue();
        assertThat(ClinicalAccess.canReadApplication(
                actor(RoleCode.QC_OFFICER, Set.of(), null), application, null, Set.of())).isTrue();
        assertThat(ClinicalAccess.canReadApplication(
                actor(RoleCode.RESIDENT, Set.of("W02"), "2002"), application, 999L, Set.of(2002L))).isFalse();
    }

    @Test
    void assistantModelCallBudgetDeadlineIsNinetySeconds() {
        long started = 1_000_000_000L;
        assertThat(AssistantChatService.modelCallBudgetExceeded(
                started, started + 90_000L * 1_000_000L)).isFalse();
        assertThat(AssistantChatService.modelCallBudgetExceeded(
                started, started + 90_001L * 1_000_000L)).isTrue();
    }

    @Test
    void jointAiFeignReadTimeoutCapsAtSixtySeconds() {
        JointAiFeignConfig config = new JointAiFeignConfig();
        assertThat(config.jointAiRequestOptions(2000, 120_000).readTimeoutMillis())
                .isEqualTo(60_000);
        assertThat(config.jointAiRequestOptions(2000, 30_000).readTimeoutMillis())
                .isEqualTo(30_000);
    }

    @Test
    void workloadPreviewAggregatesWithoutLockingOrWriting() {
        ExecutionTaskMapper taskMapper = mock(ExecutionTaskMapper.class);
        NurseWorkloadDailyMapper workloadMapper = mock(NurseWorkloadDailyMapper.class);
        WardRepository wardRepository = mock(WardRepository.class);
        ExecutionTaskEntity task = new ExecutionTaskEntity();
        task.setWardId(1L);
        task.setAssignedNurseId(601L);
        task.setShiftCode("DAY");
        task.setStatus("COMPLETED");
        task.setPoints(new BigDecimal("2.00"));
        task.setPlannedAt(LocalDateTime.of(2026, 12, 26, 2, 0));
        when(taskMapper.selectList(any())).thenReturn(List.of(task));
        NursingWorkloadService service = new NursingWorkloadService(
                taskMapper, workloadMapper, wardRepository, mock(
                        com.carelink.inpatient.application.port.StaffPort.class),
                mock(SqlSession.class),
                Clock.fixed(Instant.parse("2026-12-26T02:00:00Z"), ZoneOffset.UTC));

        var rows = service.preview(1L, LocalDate.of(2026, 12, 26), "DAY");

        assertThat(rows).hasSize(1);
        assertThat(rows.get(0).taskTotal()).isEqualTo(1);
        assertThat(rows.get(0).taskCompleted()).isEqualTo(1);
        assertThat(rows.get(0).workloadPoints()).isEqualByComparingTo("2.00");
        // 只读：不锁病区、不写工作量统计表
        verify(wardRepository, never()).selectList(any());
        verify(workloadMapper, never()).insert(any(com.carelink.inpatient.infrastructure.persistence.entity.NurseWorkloadDailyEntity.class));
        verify(workloadMapper, never()).updateById(any(com.carelink.inpatient.infrastructure.persistence.entity.NurseWorkloadDailyEntity.class));
        verify(workloadMapper, never()).deleteById(any(java.io.Serializable.class));
        // 聚合查询不得带 FOR UPDATE
        var captor = org.mockito.ArgumentCaptor.forClass(LambdaQueryWrapper.class);
        verify(taskMapper).selectList(captor.capture());
        assertThat(captor.getValue().getSqlSegment()).doesNotContain("FOR UPDATE");
    }

    @Test
    void chargeRefundProjectionIsInMemoryOnly() throws Exception {
        ExecutionTaskMapper taskMapper = mock(ExecutionTaskMapper.class);
        InpatientChargeItemMapper chargeMapper = mock(InpatientChargeItemMapper.class);
        ChargeDomainSupport support = new ChargeDomainSupport(
                mock(com.carelink.inpatient.application.port.InpatientEncounterRepository.class),
                mock(com.carelink.inpatient.infrastructure.persistence.mapper.InpatientDischargeMapper.class),
                chargeMapper,
                mock(WardRepository.class),
                mock(com.carelink.inpatient.infrastructure.persistence.mapper.BedAssignmentMapper.class),
                mock(com.carelink.inpatient.application.port.BedRepository.class),
                mock(com.carelink.inpatient.infrastructure.persistence.mapper.RoomMapper.class),
                mock(com.carelink.inpatient.infrastructure.persistence.mapper.RoomTypeMapper.class),
                mock(com.carelink.inpatient.infrastructure.persistence.mapper.CareLevelMapper.class),
                mock(com.carelink.inpatient.infrastructure.persistence.mapper.CareLevelAssessmentMapper.class),
                taskMapper,
                mock(com.carelink.inpatient.application.port.BillingPort.class),
                mock(com.carelink.inpatient.application.port.NotificationPort.class),
                mock(com.carelink.inpatient.application.port.StaffPort.class),
                mock(com.carelink.inpatient.infrastructure.idempotency.IdempotencyGuard.class),
                new com.fasterxml.jackson.databind.ObjectMapper(),
                mock(SqlSession.class),
                Clock.systemUTC(),
                mock(com.carelink.inpatient.application.discharge.InsuranceSplitService.class),
                mock(PlatformTransactionManager.class));
        ExecutionTaskEntity task = new ExecutionTaskEntity();
        task.setId(77L);
        task.setStatus("SKIPPED");
        when(taskMapper.selectList(any())).thenReturn(List.of(task));
        InpatientChargeItemEntity charge = new InpatientChargeItemEntity();
        charge.setId(88L);
        charge.setSourceType("NURSING_SERVICE");
        charge.setSourceId(77L);
        charge.setStatus("UNBILLED");
        charge.setAmount(new BigDecimal("30.00"));

        ChargeDailyGenerationService service = new ChargeDailyGenerationService(support);
        var method = ChargeDailyGenerationService.class
                .getDeclaredMethod("applyRefundProjection", List.class);
        method.setAccessible(true);
        method.invoke(service, List.of(charge));

        // 内存投影作废展示，但不落库
        assertThat(charge.getStatus()).isEqualTo("VOID");
        assertThat(charge.getVoidReason()).contains("跳过");
        verify(chargeMapper, never()).updateById(any(InpatientChargeItemEntity.class));
        verify(chargeMapper, never()).insert(any(InpatientChargeItemEntity.class));
    }
}
