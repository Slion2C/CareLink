package com.carelink.inpatient.unit;

import com.carelink.inpatient.application.encounter.EncounterModels.Encounter;
import com.carelink.inpatient.application.encounter.EncounterQueryService;
import com.carelink.inpatient.application.nursing.NursingModels.ExecutionTask;
import com.carelink.inpatient.application.nursing.NursingQueryService;
import com.carelink.inpatient.application.nursing.NursingWorkloadService;
import com.carelink.inpatient.application.port.StaffPort;
import com.carelink.inpatient.infrastructure.persistence.entity.BedEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.ExecutionTaskEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientEncounterEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.WardEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.BedAssignmentMapper;
import com.carelink.inpatient.application.port.BedRepository;
import com.carelink.inpatient.infrastructure.persistence.mapper.DoctorAssignmentMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.ExecutionTaskMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientApplicationMapper;
import com.carelink.inpatient.application.port.InpatientEncounterRepository;
import com.carelink.inpatient.application.port.WardRepository;
import com.carelink.inpatient.infrastructure.security.ActorAuthenticationToken;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.carelink.inpatient.application.common.PageResult;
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
    private InpatientEncounterRepository encounterRepository;
    private BedRepository bedRepository;
    private EncounterQueryService encounterService;

    @BeforeEach
    void setUp() {
        taskMapper = mock(ExecutionTaskMapper.class);
        WardRepository wardRepository = mock(WardRepository.class);
        WardEntity ward = new WardEntity();
        ward.setId(1L);
        ward.setWardCode("W1");
        when(wardRepository.selectById(1L)).thenReturn(ward);
        nursingService = new NursingQueryService(
                taskMapper,
                wardRepository,
                mock(NursingWorkloadService.class),
                mock(StaffPort.class),
                new ObjectMapper().findAndRegisterModules(),
                mock(SqlSession.class),
                Clock.fixed(Instant.parse("2026-12-25T04:00:00Z"), ZoneOffset.UTC),
                mock(PlatformTransactionManager.class));

        encounterRepository = mock(InpatientEncounterRepository.class);
        bedRepository = mock(BedRepository.class);
        encounterService = new EncounterQueryService(
                encounterRepository,
                mock(InpatientApplicationMapper.class),
                mock(BedAssignmentMapper.class),
                mock(DoctorAssignmentMapper.class),
                bedRepository);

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
        mockDbPage(List.of(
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
        mockDbPage(rows);

        PageResult<ExecutionTask> first = nursingService.list("1", "2026-12-25", null, null, null, 1, 50);

        assertThat(first.total()).isEqualTo(57);
        assertThat(first.items()).hasSize(50);
        // 逾期 100 置顶、待执行 99 次之，已完成沉底补满本页
        assertThat(first.items().get(0).taskId()).isEqualTo("100");
        assertThat(first.items().get(1).taskId()).isEqualTo("99");
    }


    /** 模拟 DB 分页：断言排序下推 SQL（CASE 权重），并按同口径返回分页结果。 */
    private void mockDbPage(List<ExecutionTaskEntity> rows) {
        when(taskMapper.selectPage(any(), any())).thenAnswer(invocation -> {
            com.baomidou.mybatisplus.extension.plugins.pagination.Page<ExecutionTaskEntity> page =
                    invocation.getArgument(0);
            com.baomidou.mybatisplus.core.conditions.query.QueryWrapper<ExecutionTaskEntity> query =
                    invocation.getArgument(1);
            assertThat(query.getSqlSegment()).contains("CASE WHEN status IN");
            List<ExecutionTaskEntity> sorted = new ArrayList<>(rows);
            sorted.sort(java.util.Comparator
                    .comparingInt((ExecutionTaskEntity row) -> weight(row))
                    .thenComparing(ExecutionTaskEntity::getPlannedAt,
                            java.util.Comparator.nullsLast(java.util.Comparator.naturalOrder()))
                    .thenComparing(ExecutionTaskEntity::getId));
            int from = (int) ((page.getCurrent() - 1) * page.getSize());
            List<ExecutionTaskEntity> records = from >= sorted.size() ? List.of()
                    : sorted.subList(from, Math.min(from + (int) page.getSize(), sorted.size()));
            page.setRecords(new ArrayList<>(records));
            page.setTotal(sorted.size());
            return page;
        });
    }

    private static int weight(ExecutionTaskEntity row) {
        java.util.Set<String> open = java.util.Set.of("PENDING", "ASSIGNED", "DELAYED", "IN_PROGRESS");
        if (open.contains(row.getStatus()) && row.getPlannedAt() != null
                && row.getPlannedAt().isBefore(NOW)) {
            return 0;
        }
        return switch (row.getStatus()) {
            case "PENDING", "ASSIGNED", "DELAYED" -> 1;
            case "IN_PROGRESS" -> 2;
            default -> 3;
        };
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
    @DisplayName("患者列表：DB 分页透传（床号自然序 SQL 排序由集成测试验证）")
    void patientsOrderByBedNaturalThenNoBedByAdmission() {
        LocalDateTime base = LocalDateTime.of(2026, 12, 20, 0, 0);
        // DB 已按床号自然序（2床<10床、501-2<501-10）+无床沉底排序分页，
        // 本单测只验证服务透传分页与 total；真实 SQL 排序见
        // IdempotencyConcurrencyCompensationDbTest。
        List<InpatientEncounterEntity> dbOrdered = List.of(
                encounter(2, 12L, base, base),                           // 2床
                encounter(1, 11L, base.plusDays(4), base.plusDays(4)),   // 10床
                encounter(4, 14L, base.plusDays(2), base.plusDays(2)),   // 501-2
                encounter(3, 13L, base.plusDays(3), base.plusDays(3)),   // 501-10
                encounter(7, 99L, base.plusHours(12), base.plusHours(12)), // 无床兜底
                encounter(5, null, base.plusDays(1), base.plusDays(1)),
                encounter(6, null, base.plusDays(5), base.plusDays(5)));
        when(encounterRepository.selectPage(any(), any())).thenAnswer(invocation -> {
            com.baomidou.mybatisplus.extension.plugins.pagination.Page<InpatientEncounterEntity> page =
                    invocation.getArgument(0);
            int from = (int) ((page.getCurrent() - 1) * page.getSize());
            int to = (int) Math.min(from + page.getSize(), dbOrdered.size());
            page.setRecords(from >= dbOrdered.size() ? List.of() : dbOrdered.subList(from, to));
            page.setTotal(dbOrdered.size());
            return page;
        });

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
