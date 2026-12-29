package com.carelink.inpatient.unit;

import com.carelink.inpatient.application.bed.BedDomainSupport;
import com.carelink.inpatient.application.bed.BedRecommendationQueryService;
import com.carelink.inpatient.application.bed.TemporaryBedService;
import com.carelink.inpatient.application.config.WardConfigService;
import com.carelink.inpatient.application.doctor.DoctorAssignmentService;
import com.carelink.inpatient.application.encounter.EncounterQueryService;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.config.BedProperties;
import com.carelink.inpatient.infrastructure.idempotency.IdempotencyGuard;
import com.carelink.inpatient.application.port.AiPort;
import com.carelink.inpatient.application.port.PatientPort;
import com.carelink.inpatient.application.port.StaffPort;
import com.carelink.inpatient.infrastructure.persistence.entity.BedEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientEncounterEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.RoomEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.WardEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.AiRecommendationMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.BedAssignmentMapper;
import com.carelink.inpatient.application.port.BedRepository;
import com.carelink.inpatient.infrastructure.persistence.mapper.CareLevelMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.DoctorAssignmentMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientApplicationMapper;
import com.carelink.inpatient.application.port.InpatientEncounterRepository;
import com.carelink.inpatient.infrastructure.persistence.mapper.RoomMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.RoomTypeMapper;
import com.carelink.inpatient.application.port.WardRepository;
import com.carelink.inpatient.infrastructure.security.ActorAuthenticationToken;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.ibatis.session.SqlSession;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.PlatformTransactionManager;

import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * requireStaff-only 入口数据范围：住院时间轴、医生分配历史、病区床位列表、
 * 空床列表均按病区/科室/责任人断言或过滤，ADMIN/QC 放行。
 */
class DataScopeGuardrailTest {

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    private static void login(AuthenticatedActor actor) {
        SecurityContextHolder.getContext().setAuthentication(new ActorAuthenticationToken(actor));
    }

    private static AuthenticatedActor nurse(String departmentId, Set<String> wardIds) {
        return new AuthenticatedActor("90005", "nurse", Set.of(RoleCode.NURSE),
                wardIds, departmentId, "JWT");
    }

    private static InpatientEncounterEntity encounter() {
        InpatientEncounterEntity encounter = new InpatientEncounterEntity();
        encounter.setId(7001L);
        encounter.setPatientId(10001L);
        encounter.setWardId(11L);
        encounter.setAdmittingDepartmentId(1001L);
        encounter.setAttendingDoctorId(3001L);
        encounter.setPrimaryNurseId(4001L);
        encounter.setStatus("IN_HOSPITAL");
        return encounter;
    }

    private static WardEntity ward(long id, String code, long departmentId) {
        WardEntity ward = new WardEntity();
        ward.setId(id);
        ward.setWardCode(code);
        ward.setDepartmentId(departmentId);
        ward.setStatus("ACTIVE");
        return ward;
    }

    @Test
    void encounterTimelineRequiresDataScope() {
        InpatientEncounterRepository encounterRepository = mock(InpatientEncounterRepository.class);
        when(encounterRepository.selectById(7001L)).thenReturn(encounter());
        WardRepository wardRepository = mock(WardRepository.class);
        when(wardRepository.selectById(11L)).thenReturn(ward(11L, "W01", 1001L));
        EncounterQueryService service = new EncounterQueryService(
                encounterRepository, mock(InpatientApplicationMapper.class),
                mock(BedAssignmentMapper.class), mock(DoctorAssignmentMapper.class),
                mock(BedRepository.class), null, wardRepository, mock(StaffPort.class));

        // 跨病区跨科室护士：拒绝（此前 timeline 仅 requireStaff 可越权读）
        login(nurse("1002", Set.of("W02")));
        assertThatThrownBy(() -> service.timeline("7001", null, null, null, 1, 20))
                .isInstanceOf(DomainExceptions.AccessDeniedForResourceException.class);

        // 本病区护士 / 本科室护士（wardIds 为空但科室命中）/ ADMIN：放行
        login(nurse("1002", Set.of("W01")));
        assertThat(service.timeline("7001", null, null, null, 1, 20)).isNotNull();
        login(nurse("1001", Set.of()));
        assertThat(service.timeline("7001", null, null, null, 1, 20)).isNotNull();
        login(new AuthenticatedActor("1", "admin", Set.of(RoleCode.ADMIN), Set.of(), null, "JWT"));
        assertThat(service.timeline("7001", null, null, null, 1, 20)).isNotNull();
        login(new AuthenticatedActor("2", "qc", Set.of(RoleCode.QC_OFFICER), Set.of(), null, "JWT"));
        assertThat(service.timeline("7001", null, null, null, 1, 20)).isNotNull();
    }

    @Test
    void doctorAssignmentHistoryRequiresDataScope() {
        InpatientEncounterRepository encounterRepository = mock(InpatientEncounterRepository.class);
        when(encounterRepository.selectById(7001L)).thenReturn(encounter());
        DoctorAssignmentService service = new DoctorAssignmentService(
                encounterRepository, mock(DoctorAssignmentMapper.class),
                mock(AiRecommendationMapper.class), mock(StaffPort.class), mock(AiPort.class),
                mock(IdempotencyGuard.class), new ObjectMapper(), mock(SqlSession.class),
                Clock.systemUTC(), mock(PlatformTransactionManager.class));

        login(nurse("1002", Set.of("W02")));
        assertThatThrownBy(() -> service.history("7001"))
                .isInstanceOf(DomainExceptions.AccessDeniedForResourceException.class);

        login(nurse("1001", Set.of()));
        assertThat(service.history("7001")).isEmpty();
    }

    @Test
    void wardBedListRequiresWardOrDepartmentScope() {
        WardRepository wardRepository = mock(WardRepository.class);
        when(wardRepository.selectById(11L)).thenReturn(ward(11L, "W01", 1001L));
        WardConfigService service = new WardConfigService(
                wardRepository, mock(RoomMapper.class), mock(BedRepository.class),
                mock(RoomTypeMapper.class), mock(StaffPort.class),
                mock(InpatientEncounterRepository.class), mock(IdempotencyGuard.class),
                new ObjectMapper(), mock(SqlSession.class), mock(PlatformTransactionManager.class));

        login(nurse("1002", Set.of("W02")));
        assertThatThrownBy(() -> service.listBeds("11", null, null, null))
                .isInstanceOf(DomainExceptions.AccessDeniedForResourceException.class);

        login(nurse("1001", Set.of()));
        assertThat(service.listBeds("11", null, null, null)).isEmpty();
        login(new AuthenticatedActor("1", "admin", Set.of(RoleCode.ADMIN), Set.of(), null, "JWT"));
        assertThat(service.listBeds("11", null, null, null)).isEmpty();
    }

    @Test
    void bedAvailabilityFiltersToActorScope() {
        WardRepository wardRepository = mock(WardRepository.class);
        RoomMapper roomMapper = mock(RoomMapper.class);
        BedRepository bedRepository = mock(BedRepository.class);
        RoomTypeMapper roomTypeMapper = mock(RoomTypeMapper.class);
        when(wardRepository.selectList(any())).thenReturn(List.of(
                ward(11L, "W01", 1001L), ward(12L, "W02", 1002L)));
        RoomEntity room1 = new RoomEntity();
        room1.setId(21L);
        room1.setWardId(11L);
        room1.setRoomNo("101");
        room1.setStatus("ACTIVE");
        RoomEntity room2 = new RoomEntity();
        room2.setId(22L);
        room2.setWardId(12L);
        room2.setRoomNo("201");
        room2.setStatus("ACTIVE");
        // DB 分页语义：病房查询按允许病区收敛（mock 按参数中的病区集合过滤）
        when(roomMapper.selectList(any())).thenAnswer(invocation -> {
            com.baomidou.mybatisplus.core.conditions.query.QueryWrapper<RoomEntity> query =
                    invocation.getArgument(0);
            query.getSqlSegment();
            java.util.Set<Long> wardIds = new java.util.HashSet<>();
            query.getParamNameValuePairs().values().forEach(value -> {
                if (value instanceof Number number) {
                    wardIds.add(number.longValue());
                }
            });
            return List.of(room1, room2).stream()
                    .filter(room -> wardIds.contains(room.getWardId())).toList();
        });
        BedEntity bed1 = new BedEntity();
        bed1.setId(31L);
        bed1.setWardId(11L);
        bed1.setRoomId(21L);
        bed1.setBedNo("1");
        bed1.setStatus("AVAILABLE");
        BedEntity bed2 = new BedEntity();
        bed2.setId(32L);
        bed2.setWardId(12L);
        bed2.setRoomId(22L);
        bed2.setBedNo("2");
        bed2.setStatus("AVAILABLE");
        // 床位 selectPage：按参数中的病房集合过滤并分页（排序键下推 SQL）
        when(bedRepository.selectPage(any(), any())).thenAnswer(invocation -> {
            com.baomidou.mybatisplus.extension.plugins.pagination.Page<BedEntity> page =
                    invocation.getArgument(0);
            com.baomidou.mybatisplus.core.conditions.query.QueryWrapper<BedEntity> query =
                    invocation.getArgument(1);
            assertThat(query.getSqlSegment()).contains("bed_no_sort_key");
            java.util.Set<Long> roomIds = new java.util.HashSet<>();
            query.getParamNameValuePairs().values().forEach(value -> {
                if (value instanceof Number number) {
                    roomIds.add(number.longValue());
                }
            });
            List<BedEntity> matched = List.of(bed1, bed2).stream()
                    .filter(bed -> roomIds.contains(bed.getRoomId())).toList();
            page.setRecords(new ArrayList<>(matched));
            page.setTotal(matched.size());
            return page;
        });
        when(roomTypeMapper.selectBatchIds(any())).thenReturn(List.of());

        BedDomainSupport support = new BedDomainSupport(
                bedRepository, roomMapper, wardRepository, roomTypeMapper, mock(CareLevelMapper.class),
                mock(InpatientEncounterRepository.class), mock(BedAssignmentMapper.class),
                mock(AiRecommendationMapper.class), mock(PatientPort.class), new ObjectMapper(),
                mock(SqlSession.class), Clock.systemUTC(), mock(PlatformTransactionManager.class),
                mock(BedProperties.class), mock(InpatientApplicationMapper.class));
        BedRecommendationQueryService service = new BedRecommendationQueryService(
                support, mock(TemporaryBedService.class), mock(IdempotencyGuard.class),
                mock(StaffPort.class));

        // 普通护士 wardIds 未下发：病区级读可见本地 ACTIVE 病区空床（跨科室亦然，只读）
        login(nurse("1001", Set.of()));
        var scoped = service.availability(null, null, null, null, false, 1, 20);
        assertThat(scoped.items()).hasSize(2);
        // wardIds 非空只认授权病区：W01 护士只看到本科室病区空床
        login(nurse("1001", Set.of("W01")));
        var restricted = service.availability(null, null, null, null, false, 1, 20);
        assertThat(restricted.items()).hasSize(1);
        assertThat(restricted.items().get(0).bedId()).isEqualTo("31");

        // ADMIN 不限
        login(new AuthenticatedActor("1", "admin", Set.of(RoleCode.ADMIN), Set.of(), null, "JWT"));
        assertThat(service.availability(null, null, null, null, false, 1, 20).items()).hasSize(2);
    }
}
