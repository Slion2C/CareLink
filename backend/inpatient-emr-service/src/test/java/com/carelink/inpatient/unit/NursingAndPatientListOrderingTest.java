package com.carelink.inpatient.unit;

import com.carelink.inpatient.application.encounter.EncounterModels.Encounter;
import com.carelink.inpatient.application.encounter.EncounterQueryService;
import com.carelink.inpatient.application.nursing.NursingModels.ExecutionTask;
import com.carelink.inpatient.application.nursing.NursingQueryService;
import com.carelink.inpatient.application.nursing.NursingWorkloadService;
import com.carelink.inpatient.infrastructure.integration.port.StaffPort;
import com.carelink.inpatient.infrastructure.persistence.entity.BedEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.ExecutionTaskEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientEncounterEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.WardEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.BedAssignmentMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.BedMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.DoctorAssignmentMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.ExecutionTaskMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientApplicationMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientEncounterMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.WardMapper;
import com.carelink.inpatient.infrastructure.security.ActorAuthenticationToken;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.carelink.inpatient.interfaces.rest.PageResult;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.ibatis.session.SqlSession;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.PlatformTransactionManager;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 第二批第 4+5 项：护理任务状态权重排序与患者列表床位序排序。
 * 护理：逾期 → 待执行 → 执行中 → 已完成沉底，组内计划时间升序；
 * 患者：床号自然序（2 床在 10 床前），无床位沉底按入院最久在前。
 */
class NursingAndPatientListOrderingTest {

    /** 固定当前时刻 2026-12-25T04:00Z（上海 12:00）。 */
    private static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 25, 4, 0);

    private ExecutionTaskMapper taskMapper;
    private NursingQueryService nursingService;
    private InpatientEncounterMapper encounterMapper;
    private BedMapper bedMapper;
    private EncounterQueryService encounterService;

    @BeforeEach
    void setUp() {
        taskMapper = mock(ExecutionTaskMapper.class);
        WardMapper wardMapper = mock(WardMapper.class);
        WardEntity ward = new WardEntity();
        ward.setId(1L);
        ward.setWardCode("W1");
        when(wardMapper.selectById(1L)).thenReturn(ward);
        nursingService = new NursingQueryService(
                taskMapper,
                wardMapper,
                mock(NursingWorkloadService.class),
                mock(StaffPort.class),
                new ObjectMapper().findAndRegisterModules(),
                mock(SqlSession.class),
                Clock.fixed(Instant.parse("2026-12-25T04:00:00Z"), ZoneOffset.UTC),
                mock(PlatformTransactionManager.class));

        encounterMapper = mock(InpatientEncounterMapper.class);
        bedMapper = mock(BedMapper.class);
        encounterService = new EncounterQueryService(
                encounterMapper,
                mock(InpatientApplicationMapper.class),
                mock(BedAssignmentMapper.class),
                mock(DoctorAssignmentMapper.class),
                bedMapper);

        AuthenticatedActor actor = new AuthenticatedActor(
                "3001", "head-nurse", Set.of(RoleCode.HEAD_NURSE), Set.of("1"), null, "test", Set.of());
        SecurityContextHolder.getContext().setAuthentication(new ActorAuthenticationToken(actor));
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    private ExecutionTaskEntity task(long id, String status, LocalDateTime plannedAt) {
        ExecutionTaskEntity row = new ExecutionTaskEntity();
        row.setId(id);
        row.setWardId(1L);
        row.setStatus(status);
        row.setPlannedAt(plannedAt);
        row.setVersion(0);
        return row;
    }

    @Test
    @DisplayName("护理任务：逾期→待执行→执行中→已完成沉底，组内计划时间升序")
    void nursingTasksOrderByStatusWeightThenPlannedAt() {
        // 故意乱序：已完成计划时间最早，也不得排到待执行/逾期前面。
        when(taskMapper.selectList(any())).thenReturn(List.of(
                task(1, "COMPLETED", NOW.minusHours(4)),
                task(2, "PENDING", NOW.plusHours(2)),
                task(3, "ASSIGNED", NOW.minusHours(2)),
                task(4, "IN_PROGRESS", NOW.plusHours(1)),
                task(5, "IN_PROGRESS", NOW.minusHours(1)),
                task(6, "DELAYED", NOW.plusMinutes(30)),
                task(7, "SKIPPED", NOW.minusHours(3)),
                task(8, "DELAYED", NOW.minusMinutes(150))));

        PageResult<ExecutionTask> page = nursingService.list("1", "2026-12-25", null, null, null, 1, 50);

        // 逾期 8/3/5（计划升序）→ 待执行 6/2 → 执行中 4 → 已完成/跳过 1/7 沉底
        assertThat(page.items()).extracting(ExecutionTask::taskId)
                .containsExactly("8", "3", "5", "6", "2", "4", "1", "7");
        assertThat(page.total()).isEqualTo(8);
    }

    @Test
    @DisplayName("护理任务：已完成超过一页也不占满第一页，待执行仍在首页")
    void completedTasksDoNotCrowdOutPendingOnFirstPage() {
        List<ExecutionTaskEntity> rows = new ArrayList<>();
        for (long id = 1; id <= 55; id++) {
            rows.add(task(id, "COMPLETED", NOW.minusHours(3).plusMinutes(id)));
        }
        rows.add(task(99, "PENDING", NOW.plusHours(1)));
        rows.add(task(100, "PENDING", NOW.minusMinutes(30)));
        when(taskMapper.selectList(any())).thenReturn(rows);

        PageResult<ExecutionTask> first = nursingService.list("1", "2026-12-25", null, null, null, 1, 50);

        assertThat(first.total()).isEqualTo(57);
        assertThat(first.items()).hasSize(50);
        // 逾期 100 置顶、待执行 99 次之，已完成沉底补满本页
        assertThat(first.items().get(0).taskId()).isEqualTo("100");
        assertThat(first.items().get(1).taskId()).isEqualTo("99");
    }

    private InpatientEncounterEntity encounter(
            long id, Long bedId, LocalDateTime admissionTime, LocalDateTime createdAt) {
        InpatientEncounterEntity row = new InpatientEncounterEntity();
        row.setId(id);
        row.setInpatientNo("IP-" + id);
        row.setPatientId(1000L + id);
        row.setStatus("IN_HOSPITAL");
        row.setWardId(1L);
        row.setBedId(bedId);
        row.setAdmissionTime(admissionTime);
        row.setCreatedAt(createdAt);
        row.setVersion(0);
        return row;
    }

    private BedEntity bed(long id, String bedNo) {
        BedEntity row = new BedEntity();
        row.setId(id);
        row.setWardId(1L);
        row.setBedNo(bedNo);
        return row;
    }

    @Test
    @DisplayName("患者列表：床号自然序（2床<10床、501-2<501-10），无床沉底按入院最久在前")
    void patientsOrderByBedNaturalThenNoBedByAdmission() {
        LocalDateTime base = LocalDateTime.of(2026, 12, 20, 0, 0);
        // 故意乱序且创建时间与床位序相反：入院最久者创建时间最早，不得被倒序截掉/沉底。
        when(encounterMapper.selectList(any())).thenReturn(List.of(
                encounter(1, 11L, base.plusDays(4), base.plusDays(4)),   // 10床
                encounter(2, 12L, base, base),                           // 2床，入院最久
                encounter(3, 13L, base.plusDays(3), base.plusDays(3)),   // 501-10
                encounter(4, 14L, base.plusDays(2), base.plusDays(2)),   // 501-2
                encounter(5, null, base.plusDays(1), base.plusDays(1)),  // 无床，入院较久
                encounter(6, null, base.plusDays(5), base.plusDays(5)),  // 无床，入院最新
                encounter(7, 99L, base.plusHours(12), base.plusHours(12)))); // bedId 查不到床号→无床兜底
        when(bedMapper.selectBatchIds(anyCollection())).thenReturn(List.of(
                bed(11, "10床"), bed(12, "2床"), bed(13, "501-10"), bed(14, "501-2")));

        PageResult<Encounter> page = encounterService.list(
                "IN_HOSPITAL", null, null, null, null, 1, 50);

        assertThat(page.items()).extracting(Encounter::encounterId)
                .containsExactly("2", "1", "4", "3", "7", "5", "6");
        assertThat(page.total()).isEqualTo(7);

        // 分页截取在排序之后：第一页即床位序最前者
        PageResult<Encounter> firstTwo = encounterService.list(
                "IN_HOSPITAL", null, null, null, null, 1, 2);
        assertThat(firstTwo.items()).extracting(Encounter::encounterId)
                .containsExactly("2", "1");
        assertThat(firstTwo.total()).isEqualTo(7);
    }
}
