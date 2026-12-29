package com.carelink.inpatient.unit;

import com.carelink.inpatient.application.bed.BedDomainSupport;
import com.carelink.inpatient.application.bed.BedRecommendationQueryService;
import com.carelink.inpatient.application.bed.TemporaryBedService;
import com.carelink.inpatient.application.config.WardConfigService;
import com.carelink.inpatient.application.port.BedRepository;
import com.carelink.inpatient.application.port.InpatientEncounterRepository;
import com.carelink.inpatient.application.port.PatientPort;
import com.carelink.inpatient.application.port.StaffPort;
import com.carelink.inpatient.application.port.WardRepository;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.config.BedProperties;
import com.carelink.inpatient.infrastructure.idempotency.IdempotencyGuard;
import com.carelink.inpatient.infrastructure.persistence.entity.BedEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientEncounterEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.RoomEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.WardEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.AiRecommendationMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.BedAssignmentMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.CareLevelMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientApplicationMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.RoomMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.RoomTypeMapper;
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
 * 床位看板无权回落：登录科室 201、wardIds 未下发，本地病区心内科一病区科室 1001
 * 未命中时，责任主治/住院医师/责任护士可只读查看责任患者所在病区床位与空床；
 * 待分床患者拟入科室病区同样放行；非责任人仍拒绝，不放大到同科室/全住院角色。
 */
class BedBoardResponsibleAccessTest {

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    private static void login(AuthenticatedActor actor) {
        SecurityContextHolder.getContext().setAuthentication(new ActorAuthenticationToken(actor));
    }

    private static AuthenticatedActor actor(String userId, RoleCode role) {
        // 林知夏口径：科室 201、wardIds 未下发
        return new AuthenticatedActor(userId, "user_" + userId, Set.of(role), Set.of(), "201", "JWT");
    }

    private static WardEntity ward(long id, String code, long departmentId) {
        WardEntity ward = new WardEntity();
        ward.setId(id);
        ward.setWardCode(code);
        ward.setWardName(code);
        ward.setDepartmentId(departmentId);
        ward.setStatus("ACTIVE");
        ward.setIsolationSupported(0);
        return ward;
    }

    private static InpatientEncounterEntity encounter(
            long id, Long wardId, long departmentId, String status,
            Long attending, Long resident, Long nurse) {
        InpatientEncounterEntity encounter = new InpatientEncounterEntity();
        encounter.setId(id);
        encounter.setWardId(wardId);
        encounter.setAdmittingDepartmentId(departmentId);
        encounter.setStatus(status);
        encounter.setAttendingDoctorId(attending);
        encounter.setResidentDoctorId(resident);
        encounter.setPrimaryNurseId(nurse);
        return encounter;
    }

    /** 病区 11（科室 1001）一张空床 + 一张占用床的看板服务。 */
    private WardConfigService boardService(
            StaffPort staffPort, List<InpatientEncounterEntity> encounters) {
        WardRepository wardRepository = mock(WardRepository.class);
        when(wardRepository.selectById(11L)).thenReturn(ward(11L, "W01", 1001L));
        RoomMapper roomMapper = mock(RoomMapper.class);
        RoomEntity room = new RoomEntity();
        room.setId(21L);
        room.setWardId(11L);
        room.setRoomNo("101");
        room.setStatus("ACTIVE");
        when(roomMapper.selectList(any())).thenReturn(List.of(room));
        BedRepository bedRepository = mock(BedRepository.class);
        BedEntity empty = bed(31L, 11L, 21L, "101-01", "AVAILABLE", null);
        BedEntity occupied = bed(32L, 11L, 21L, "101-02", "OCCUPIED", 7001L);
        when(bedRepository.selectList(any())).thenReturn(List.of(empty, occupied));
        RoomTypeMapper roomTypeMapper = mock(RoomTypeMapper.class);
        when(roomTypeMapper.selectList(any())).thenReturn(List.of());
        InpatientEncounterRepository encounterRepository = mock(InpatientEncounterRepository.class);
        when(encounterRepository.selectList(any())).thenReturn(encounters);
        return new WardConfigService(
                wardRepository, roomMapper, bedRepository, roomTypeMapper, staffPort,
                encounterRepository, mock(IdempotencyGuard.class), new ObjectMapper(),
                mock(SqlSession.class), mock(PlatformTransactionManager.class));
    }

    private static BedEntity bed(
            long id, long wardId, long roomId, String bedNo, String status, Long encounterId) {
        BedEntity bed = new BedEntity();
        bed.setId(id);
        bed.setWardId(wardId);
        bed.setRoomId(roomId);
        bed.setBedNo(bedNo);
        bed.setBedType("STANDARD");
        bed.setStatus(status);
        bed.setAddedBed(0);
        bed.setLocked(0);
        bed.setCurrentEncounterId(encounterId);
        return bed;
    }

    @Test
    void responsibleAttendingResidentAndNurseCanReadWardBeds() {
        StaffPort staffPort = mock(StaffPort.class);
        when(staffPort.getDoctorByUser("1003"))
                .thenReturn(new StaffPort.DoctorIdentity("3001", "ACTIVE"));
        when(staffPort.getDoctorByUser("1004"))
                .thenReturn(new StaffPort.DoctorIdentity("3002", "ACTIVE"));
        when(staffPort.getNurseByUser("1007"))
                .thenReturn(new StaffPort.NurseIdentity("4001", "201", "NURSE", "ACTIVE"));
        WardConfigService service = boardService(staffPort, List.of(
                encounter(7001L, 11L, 1001L, "IN_HOSPITAL", 3001L, 3002L, 4001L)));

        login(actor("1003", RoleCode.ATTENDING));
        assertThat(service.listBeds("11", null, null, null)).hasSize(2);
        login(actor("1004", RoleCode.RESIDENT));
        assertThat(service.listBeds("11", null, null, null)).hasSize(2);
        login(actor("1007", RoleCode.NURSE));
        assertThat(service.listBeds("11", null, null, null)).hasSize(2);
    }

    @Test
    void nonResponsibleDoctorStillDenied() {
        StaffPort staffPort = mock(StaffPort.class);
        when(staffPort.getDoctorByUser("1005"))
                .thenReturn(new StaffPort.DoctorIdentity("3009", "ACTIVE"));
        WardConfigService service = boardService(staffPort, List.of(
                encounter(7001L, 11L, 1001L, "IN_HOSPITAL", 3001L, 3002L, 4001L)));

        login(actor("1005", RoleCode.ATTENDING));
        assertThatThrownBy(() -> service.listBeds("11", null, null, null))
                .isInstanceOf(DomainExceptions.AccessDeniedForResourceException.class)
                .hasMessage("无权查看该病区床位");
    }

    @Test
    void dischargedResponsiblePatientDoesNotGrantBoard() {
        StaffPort staffPort = mock(StaffPort.class);
        when(staffPort.getDoctorByUser("1003"))
                .thenReturn(new StaffPort.DoctorIdentity("3001", "ACTIVE"));
        WardConfigService service = boardService(staffPort, List.of(
                encounter(7001L, 11L, 1001L, "DISCHARGED", 3001L, null, null)));

        login(actor("1003", RoleCode.ATTENDING));
        assertThatThrownBy(() -> service.listBeds("11", null, null, null))
                .isInstanceOf(DomainExceptions.AccessDeniedForResourceException.class);
    }

    @Test
    void preAdmissionResponsibleCanReadTargetDepartmentWardBeds() {
        StaffPort staffPort = mock(StaffPort.class);
        when(staffPort.getDoctorByUser("1003"))
                .thenReturn(new StaffPort.DoctorIdentity("3001", "ACTIVE"));
        // 待分床：尚未落病区，拟入科室 1001，医生需看空床推荐
        WardConfigService service = boardService(staffPort, List.of(
                encounter(7002L, null, 1001L, "PRE_ADMISSION", 3001L, null, null)));

        login(actor("1003", RoleCode.ATTENDING));
        assertThat(service.listBeds("11", null, null, null)).hasSize(2);
    }

    @Test
    void preAdmissionForOtherDepartmentDoesNotGrantBoard() {
        StaffPort staffPort = mock(StaffPort.class);
        when(staffPort.getDoctorByUser("1003"))
                .thenReturn(new StaffPort.DoctorIdentity("3001", "ACTIVE"));
        WardConfigService service = boardService(staffPort, List.of(
                encounter(7002L, null, 1002L, "PRE_ADMISSION", 3001L, null, null)));

        login(actor("1003", RoleCode.ATTENDING));
        assertThatThrownBy(() -> service.listBeds("11", null, null, null))
                .isInstanceOf(DomainExceptions.AccessDeniedForResourceException.class);
    }

    @Test
    void availabilityFallsBackToResponsibleWardOnly() {
        WardRepository wardRepository = mock(WardRepository.class);
        when(wardRepository.selectList(any())).thenReturn(List.of(
                ward(11L, "W01", 1001L), ward(12L, "W02", 1002L)));
        RoomMapper roomMapper = mock(RoomMapper.class);
        RoomEntity room1 = room(21L, 11L, "101");
        RoomEntity room2 = room(22L, 12L, "201");
        when(roomMapper.selectList(any())).thenAnswer(invocation -> {
            com.baomidou.mybatisplus.core.conditions.query.QueryWrapper<RoomEntity> query =
                    invocation.getArgument(0);
            query.getSqlSegment();
            Set<Long> wardIds = new java.util.HashSet<>();
            query.getParamNameValuePairs().values().forEach(value -> {
                if (value instanceof Number number) {
                    wardIds.add(number.longValue());
                }
            });
            return List.of(room1, room2).stream()
                    .filter(room -> wardIds.contains(room.getWardId())).toList();
        });
        BedRepository bedRepository = mock(BedRepository.class);
        BedEntity bed1 = bed(31L, 11L, 21L, "101-01", "AVAILABLE", null);
        BedEntity bed2 = bed(32L, 12L, 22L, "201-01", "AVAILABLE", null);
        when(bedRepository.selectPage(any(), any())).thenAnswer(invocation -> {
            com.baomidou.mybatisplus.extension.plugins.pagination.Page<BedEntity> page =
                    invocation.getArgument(0);
            com.baomidou.mybatisplus.core.conditions.query.QueryWrapper<BedEntity> query =
                    invocation.getArgument(1);
            query.getSqlSegment();
            Set<Long> roomIds = new java.util.HashSet<>();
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
        RoomTypeMapper roomTypeMapper = mock(RoomTypeMapper.class);
        when(roomTypeMapper.selectBatchIds(any())).thenReturn(List.of());
        InpatientEncounterRepository encounterRepository = mock(InpatientEncounterRepository.class);
        when(encounterRepository.selectList(any())).thenReturn(List.of(
                encounter(7001L, 11L, 1001L, "IN_HOSPITAL", 3001L, null, null)));
        StaffPort staffPort = mock(StaffPort.class);
        when(staffPort.getDoctorByUser("1003"))
                .thenReturn(new StaffPort.DoctorIdentity("3001", "ACTIVE"));
        when(staffPort.getDoctorByUser("1005"))
                .thenReturn(new StaffPort.DoctorIdentity("3009", "ACTIVE"));

        BedDomainSupport support = new BedDomainSupport(
                bedRepository, roomMapper, wardRepository, roomTypeMapper, mock(CareLevelMapper.class),
                encounterRepository, mock(BedAssignmentMapper.class),
                mock(AiRecommendationMapper.class), mock(PatientPort.class), new ObjectMapper(),
                mock(SqlSession.class), Clock.systemUTC(), mock(PlatformTransactionManager.class),
                mock(BedProperties.class), mock(InpatientApplicationMapper.class));
        BedRecommendationQueryService service = new BedRecommendationQueryService(
                support, mock(TemporaryBedService.class), mock(IdempotencyGuard.class), staffPort);

        // 责任医生只看到责任病区空床，另一病区仍过滤
        login(actor("1003", RoleCode.ATTENDING));
        var scoped = service.availability(null, null, null, null, false, 1, 20);
        assertThat(scoped.items()).hasSize(1);
        assertThat(scoped.items().get(0).bedId()).isEqualTo("31");

        // 非责任医生仍为 0
        login(actor("1005", RoleCode.ATTENDING));
        assertThat(service.availability(null, null, null, null, false, 1, 20).items()).isEmpty();
    }

    private static RoomEntity room(long id, long wardId, String roomNo) {
        RoomEntity room = new RoomEntity();
        room.setId(id);
        room.setWardId(wardId);
        room.setRoomNo(roomNo);
        room.setStatus("ACTIVE");
        return room;
    }
}
