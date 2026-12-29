package com.carelink.inpatient.application.config;

import com.carelink.inpatient.application.common.PersistenceFailures;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.carelink.inpatient.application.bed.BedModels;
import com.carelink.inpatient.application.common.DisplayNameResolver;
import com.carelink.inpatient.application.common.WardAccessGuard;
import com.carelink.inpatient.application.common.NaturalOrder;
import com.carelink.inpatient.application.config.ConfigModels.BedLayoutCommand;
import com.carelink.inpatient.application.config.ConfigModels.BedLayoutView;
import com.carelink.inpatient.application.config.ConfigModels.BedView;
import com.carelink.inpatient.application.config.ConfigModels.RoomLayoutCommand;
import com.carelink.inpatient.application.config.ConfigModels.RoomLayoutView;
import com.carelink.inpatient.application.config.ConfigModels.WardCommand;
import com.carelink.inpatient.application.config.ConfigModels.WardLayoutCommand;
import com.carelink.inpatient.application.config.ConfigModels.WardLayoutView;
import com.carelink.inpatient.application.config.ConfigModels.WardView;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.idempotency.IdempotencyGuard;
import com.carelink.inpatient.application.port.StaffPort;
import com.carelink.inpatient.application.port.InpatientEncounterRepository;
import com.carelink.inpatient.infrastructure.persistence.entity.BedEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientEncounterEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.RoomEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.RoomTypeEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.WardEntity;
import com.carelink.inpatient.application.port.BedRepository;
import com.carelink.inpatient.infrastructure.persistence.mapper.RoomMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.RoomTypeMapper;
import com.carelink.inpatient.application.port.WardRepository;
import com.carelink.inpatient.infrastructure.security.ActorContext;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.ibatis.session.SqlSession;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;

@Service
public class WardConfigService {

    static final Set<String> WARD_STATUS = Set.of("ACTIVE", "INACTIVE");
    static final Set<String> GENDER = Set.of("MIXED", "MALE", "FEMALE");
    static final Set<String> ISOLATION = Set.of("NONE", "CONTACT", "DROPLET", "AIRBORNE");
    static final Set<String> BED_TYPES = Set.of("STANDARD", "TEMPORARY", "ICU");
    static final Set<String> LAYOUT_BED_STATUS = Set.of("AVAILABLE", "MAINTENANCE", "DISABLED");
    private static final Set<String> PROTECTED = Set.of("OCCUPIED", "RESERVED");
    private static final Set<String> UNAVAILABLE = Set.of("DISABLED", "MAINTENANCE", "CLEANING");

    private final WardRepository wardRepository;
    private final RoomMapper roomMapper;
    private final BedRepository bedRepository;
    private final RoomTypeMapper roomTypeMapper;
    private final StaffPort staffPort;
    private final InpatientEncounterRepository encounterRepository;
    private final IdempotencyGuard idempotencyGuard;
    private final ObjectMapper objectMapper;
    private final SqlSession sqlSession;
    private final TransactionTemplate transactionTemplate;

    public WardConfigService(
            WardRepository wardRepository,
            RoomMapper roomMapper,
            BedRepository bedRepository,
            RoomTypeMapper roomTypeMapper,
            StaffPort staffPort,
            InpatientEncounterRepository encounterRepository,
            IdempotencyGuard idempotencyGuard,
            ObjectMapper objectMapper,
            SqlSession sqlSession,
            PlatformTransactionManager transactionManager
    ) {
        this.wardRepository = wardRepository;
        this.roomMapper = roomMapper;
        this.bedRepository = bedRepository;
        this.roomTypeMapper = roomTypeMapper;
        this.staffPort = staffPort;
        this.encounterRepository = encounterRepository;
        this.idempotencyGuard = idempotencyGuard;
        this.objectMapper = objectMapper;
        this.sqlSession = sqlSession;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
    }

    public List<WardView> listWards(String departmentId, String status) {
        ActorContext.requireStaff();
        LambdaQueryWrapper<WardEntity> query = new LambdaQueryWrapper<WardEntity>()
                .orderByAsc(WardEntity::getSortNo)
                .orderByAsc(WardEntity::getId);
        if (departmentId != null && !departmentId.isBlank()) {
            query.eq(WardEntity::getDepartmentId, ConfigChecks.requiredId(departmentId, "科室编号"));
        }
        if (status != null && !status.isBlank()) {
            query.eq(WardEntity::getStatus, status.trim());
        }
        List<WardEntity> wards = wardRepository.selectList(query);
        Map<String, String> departmentNames = new DisplayNameResolver(staffPort, null)
                .departmentNames(wards.stream()
                        .map(ward -> ConfigChecks.idText(ward.getDepartmentId())).toList());
        return wards.stream()
                .map(ward -> toWard(ward,
                        departmentNames.get(ConfigChecks.idText(ward.getDepartmentId()))))
                .toList();
    }

    public WardView createWard(String idempotencyKey, WardCommand command) {
        AuthenticatedActor actor = ActorContext.requireRole(RoleCode.ADMIN);
        validateWardShape(command);
        return idempotencyGuard.execute(actor.userId(), "I-13:" + command.wardCode(), idempotencyKey, ConfigChecks.canonical(objectMapper, command),
                () -> {
                    requireDepartment(command);
                    ensureWardCode(command.wardCode(), null);
                    // 科室名远程查名在事务外组装，事务只落库返回实体。
                    return toWard(write(() -> insertWard(actor, command)));
                });
    }

    public WardView updateWard(String wardId, String idempotencyKey, WardCommand command) {
        AuthenticatedActor actor = ActorContext.requireRole(RoleCode.ADMIN);
        long id = ConfigChecks.requiredId(wardId, "病区编号");
        validateWardShape(command);
        return idempotencyGuard.execute(actor.userId(), "I-14:" + id, idempotencyKey, ConfigChecks.canonical(objectMapper, command),
                () -> {
                    requireDepartment(command);
                    WardEntity entity = WardAccessGuard.requireWard(wardRepository, id);
                    ensureWardCode(command.wardCode(), id);
                    return toWard(write(() -> updateWard(actor, entity, command)));
                });
    }

    public WardLayoutView saveLayout(String wardId, String idempotencyKey, WardLayoutCommand command) {
        AuthenticatedActor actor = ActorContext.requireRole(RoleCode.ADMIN);
        long id = ConfigChecks.requiredId(wardId, "病区编号");
        return idempotencyGuard.execute(actor.userId(), "I-15:" + id, idempotencyKey, ConfigChecks.canonical(objectMapper, command),
                () -> {
                    LayoutPlan plan = prepareLayout(actor, id, command);
                    return write(() -> applyLayout(actor, plan));
                });
    }

    public List<BedView> listBeds(String wardId, String status, String roomTypeId, String bedType) {
        AuthenticatedActor actor = ActorContext.requireStaff();
        long id = ConfigChecks.requiredId(wardId, "病区编号");
        WardEntity ward = WardAccessGuard.requireWard(wardRepository, id);
        assertBedBoardRead(actor, ward);
        Long typeFilter = roomTypeId == null || roomTypeId.isBlank() ? null : ConfigChecks.requiredId(roomTypeId, "房型编号");
        Map<Long, RoomEntity> rooms = roomsOf(id);
        Map<Long, RoomTypeEntity> types = roomTypes(rooms.values());
        return bedsOf(id).stream()
                .filter(bed -> status == null || status.isBlank() || status.trim().equals(bed.getStatus()))
                .filter(bed -> bedType == null || bedType.isBlank() || bedType.trim().equals(bed.getBedType()))
                .filter(bed -> typeFilter == null || typeFilter.equals(roomOf(rooms, bed).getRoomTypeId()))
                .sorted(Comparator.comparing(BedEntity::getBedNo, NaturalOrder.comparator())
                        .thenComparing(BedEntity::getRoomId, Comparator.nullsLast(Long::compareTo)))
                .map(bed -> toBed(bed, rooms, types))
                .toList();
    }

    /**
     * 床位看板只读范围：病区/科室命中（ADMIN/QC 放行，科室单独放行走 assertCanRead 审计）
     * 为既有口径；未命中时按全站同一口径回落责任关系——本人为该病区在院/预住院/待出院
     * 患者的责任主治、住院医师或责任护士，或为拟入本科室病区的待分床（预住院且尚未
     * 落病区）患者的责任人时，可只读查看该病区床位（含空床，供医生推荐空床）。
     * 联调下登录科室与本地病区科室编号未对齐、wardIds 未下发时责任关系是唯一可靠依据；
     * 不放大到同科室非责任人，分床/转床等写操作权限不在此处放宽。
     */
    private void assertBedBoardRead(AuthenticatedActor actor, WardEntity ward) {
        if (canReadWardDirect(actor, ward) || responsibleForWard(actor, ward)) {
            return;
        }
        throw new DomainExceptions.AccessDeniedForResourceException("无权查看该病区床位");
    }

    private static boolean canReadWardDirect(AuthenticatedActor actor, WardEntity ward) {
        if (actor == null || !actor.isStaff()) {
            return false;
        }
        if (actor.hasRole(RoleCode.ADMIN) || actor.hasRole(RoleCode.QC_OFFICER)) {
            return true;
        }
        if ((ward.getId() != null && actor.canAccessWard(Long.toString(ward.getId())))
                || (ward.getWardCode() != null && actor.canAccessWard(ward.getWardCode()))) {
            return true;
        }
        if (ward.getId() != null && actor.isNurseWardReader()) {
            return true;
        }
        return ward.getDepartmentId() != null && actor.departmentId() != null
                && Long.toString(ward.getDepartmentId()).equals(actor.departmentId().trim());
    }

    private boolean responsibleForWard(AuthenticatedActor actor, WardEntity ward) {
        if (encounterRepository == null || ward.getId() == null || actor.isOutpatientWorkstation()) {
            return false;
        }
        List<InpatientEncounterEntity> encounters = encounterRepository.selectList(
                new LambdaQueryWrapper<InpatientEncounterEntity>()
                        .in(InpatientEncounterEntity::getStatus,
                                "PRE_ADMISSION", "IN_HOSPITAL", "PENDING_DISCHARGE")
                        .and(wrapper -> wrapper
                                .eq(InpatientEncounterEntity::getWardId, ward.getId())
                                .or(inner -> inner
                                        .eq(InpatientEncounterEntity::getStatus, "PRE_ADMISSION")
                                        .eq(ward.getDepartmentId() != null,
                                                InpatientEncounterEntity::getAdmittingDepartmentId,
                                                ward.getDepartmentId()))));
        if (encounters == null || encounters.isEmpty()) {
            return false;
        }
        List<InpatientEncounterEntity> inScope = encounters.stream()
                .filter(encounter -> encounter != null && inWardScope(encounter, ward))
                .toList();
        return hasResponsibleEncounter(actor, inScope);
    }

    private boolean hasResponsibleEncounter(AuthenticatedActor actor, List<InpatientEncounterEntity> inScope) {
        if (inScope.isEmpty() || staffPort == null || actor.userId() == null || actor.userId().isBlank()) {
            return false;
        }
        Long doctorId = resolveDoctorId(actor);
        Long nurseId = resolveNurseId(actor);
        for (InpatientEncounterEntity enc : inScope) {
            if (doctorId != null && (doctorId.equals(enc.getAttendingDoctorId())
                    || doctorId.equals(enc.getResidentDoctorId()))) {
                return true;
            }
            if (nurseId != null && nurseId.equals(enc.getPrimaryNurseId())) {
                return true;
            }
        }
        return false;
    }

    private Long resolveDoctorId(AuthenticatedActor actor) {
        boolean isDoc = actor.hasRole(RoleCode.DOCTOR) || actor.hasRole(RoleCode.RESIDENT)
                || actor.hasRole(RoleCode.ATTENDING) || actor.hasRole(RoleCode.CHIEF);
        if (!isDoc) { return null; }
        try {
            StaffPort.DoctorIdentity id = staffPort.getDoctorByUser(actor.userId());
            return id == null || !"ACTIVE".equals(id.status()) || id.doctorId() == null
                    ? null : Long.valueOf(id.doctorId().trim());
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private Long resolveNurseId(AuthenticatedActor actor) {
        if (!actor.hasRole(RoleCode.NURSE) && !actor.hasRole(RoleCode.HEAD_NURSE)) { return null; }
        try {
            StaffPort.NurseIdentity id = staffPort.getNurseByUser(actor.userId());
            return id == null || !"ACTIVE".equals(id.status()) || id.nurseId() == null
                    ? null : Long.valueOf(id.nurseId().trim());
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private static boolean inWardScope(InpatientEncounterEntity encounter, WardEntity ward) {
        String status = encounter.getStatus();
        if (!"PRE_ADMISSION".equals(status) && !"IN_HOSPITAL".equals(status)
                && !"PENDING_DISCHARGE".equals(status)) {
            return false;
        }
        if (Objects.equals(encounter.getWardId(), ward.getId())) {
            return true;
        }
        return "PRE_ADMISSION".equals(status)
                && ward.getDepartmentId() != null
                && Objects.equals(encounter.getAdmittingDepartmentId(), ward.getDepartmentId());
    }

    private WardEntity insertWard(AuthenticatedActor actor, WardCommand command) {
        WardEntity entity = new WardEntity();
        entity.setVersion(0);
        entity.setCreatedBy(ConfigChecks.actorId(actor));
        copyWard(entity, actor, command);
        PersistenceFailures.insert(() -> wardRepository.insert(entity), "病区编码已存在");
        return entity;
    }

    private WardEntity updateWard(AuthenticatedActor actor, WardEntity entity, WardCommand command) {
        copyWard(entity, actor, command);
        PersistenceFailures.update(() -> wardRepository.updateById(entity), "病区编码已存在");
        return wardRepository.selectById(entity.getId());
    }

    private void copyWard(WardEntity entity, AuthenticatedActor actor, WardCommand command) {
        entity.setWardCode(command.wardCode().trim());
        entity.setWardName(command.wardName().trim());
        entity.setDepartmentId(ConfigChecks.requiredId(command.departmentId(), "科室编号"));
        entity.setLocation(ConfigChecks.optional(command.location()));
        entity.setGenderPolicy(command.genderPolicy().trim());
        entity.setIsolationSupported(Boolean.TRUE.equals(command.isolationSupported()) ? 1 : 0);
        entity.setStatus(command.status().trim());
        entity.setSortNo(ConfigChecks.sortNo(command.sortNo()));
        entity.setUpdatedBy(ConfigChecks.actorId(actor));
    }

    private void validateWardShape(WardCommand command) {
        if (command == null) {
            throw new DomainExceptions.ValidationException("病区不能为空");
        }
        ConfigChecks.required(command.wardCode(), "病区编码");
        ConfigChecks.required(command.wardName(), "病区名称");
        ConfigChecks.required(command.departmentId(), "科室编号");
        ConfigChecks.requiredId(command.departmentId(), "科室编号");
        ConfigChecks.oneOf(command.genderPolicy(), GENDER, "收治性别");
        if (command.isolationSupported() == null) {
            throw new DomainExceptions.ValidationException("是否支持隔离不能为空");
        }
        ConfigChecks.oneOf(command.status(), WARD_STATUS, "病区状态");
        ConfigChecks.sortNo(command.sortNo());
    }

    private void requireDepartment(WardCommand command) {
        staffPort.getDepartment(command.departmentId().trim());
    }

    private void ensureWardCode(String wardCode, Long excludeId) {
        WardEntity existing = wardRepository.selectOne(new LambdaQueryWrapper<WardEntity>()
                .eq(WardEntity::getWardCode, wardCode.trim()));
        if (existing != null && (excludeId == null || !existing.getId().equals(excludeId))) {
            throw new DomainExceptions.StateConflictException("病区编码已存在");
        }
    }

    private LayoutPlan prepareLayout(AuthenticatedActor actor, long wardId, WardLayoutCommand command) {
        sqlSession.clearCache();
        WardEntity ward = WardAccessGuard.requireWard(wardRepository, wardId);
        if (command == null || command.rooms() == null) {
            throw new DomainExceptions.ValidationException("病房布局不能为空");
        }
        Map<String, RoomEntity> roomsByNo = new HashMap<>();
        for (RoomEntity room : roomsOf(wardId).values()) {
            roomsByNo.put(room.getRoomNo(), room);
        }
        Map<Long, List<BedEntity>> bedsByRoom = new HashMap<>();
        for (BedEntity bed : bedsOf(wardId)) {
            bedsByRoom.computeIfAbsent(bed.getRoomId(), ignored -> new ArrayList<>()).add(bed);
        }
        Map<Long, RoomTypeEntity> roomTypes = requireRoomTypes(command.rooms());
        Set<String> requestedRoomNos = new HashSet<>();
        for (RoomLayoutCommand room : command.rooms()) {
            validateRoom(room, roomTypes);
            if (!requestedRoomNos.add(room.roomNo().trim())) {
                throw new DomainExceptions.ValidationException("同一病区的病房号不能重复");
            }
            Set<String> codesInRoom = new HashSet<>();
            for (BedLayoutCommand bed : room.beds()) {
                if (!codesInRoom.add(bed.bedCode().trim())) {
                    throw new DomainExceptions.ValidationException("同一病房内床位号不能重复");
                }
            }
        }
        for (RoomEntity room : roomsByNo.values()) {
            long requestedType = requestedTypeId(command.rooms(), room.getRoomNo());
            boolean typeChange = requestedType > 0 && !room.getRoomTypeId().equals(requestedType);
            for (BedEntity bed : bedsByRoom.getOrDefault(room.getId(), List.of())) {
                if (!protectedStatus(bed.getStatus())) {
                    continue;
                }
                RoomLayoutCommand requestedRoom = roomCommand(command.rooms(), room.getRoomNo());
                if (requestedRoom == null) {
                    throw new DomainExceptions.StateConflictException("病房仍有占用或预留床位，不能移出布局");
                }
                if (typeChange) {
                    throw new DomainExceptions.StateConflictException("有在院占用时不能修改病房类型");
                }
                BedLayoutCommand requestedBed = bedCommand(requestedRoom, bed.getBedNo());
                if (requestedBed == null) {
                    throw new DomainExceptions.StateConflictException("占用或预留床位不能从布局中移除");
                }
                if (!bed.getBedType().equals(requestedBed.bedType().trim())) {
                    throw new DomainExceptions.StateConflictException("占用或预留床位不能修改床位类型");
                }
                if (!"AVAILABLE".equals(requestedBed.status().trim())) {
                    throw new DomainExceptions.StateConflictException("占用或预留床位不能改为停用或维修");
                }
            }
        }
        ward.setUpdatedBy(ConfigChecks.actorId(actor));
        return new LayoutPlan(ward, roomsByNo, bedsByRoom, List.copyOf(command.rooms()));
    }

    private WardLayoutView applyLayout(AuthenticatedActor actor, LayoutPlan plan) {
        PersistenceFailures.update(() -> wardRepository.updateById(plan.ward()), "病区布局保存冲突");
        Set<String> requestedRoomNos = new HashSet<>();
        for (RoomLayoutCommand roomCommand : plan.rooms()) {
            String roomNo = roomCommand.roomNo().trim();
            requestedRoomNos.add(roomNo);
            RoomEntity existingRoom = plan.roomsByNo().get(roomNo);
            RoomEntity room = upsertRoom(actor, plan.ward().getId(), existingRoom, roomCommand);
            List<BedEntity> existingBeds = existingRoom == null
                    ? List.of()
                    : plan.bedsByRoom().getOrDefault(existingRoom.getId(), List.of());
            Set<String> keep = new HashSet<>();
            for (BedLayoutCommand bedCommand : roomCommand.beds()) {
                String code = bedCommand.bedCode().trim();
                keep.add(code);
                upsertBed(actor, plan.ward().getId(), room, bedInRoom(existingBeds, code), bedCommand);
            }
            for (BedEntity existing : existingBeds) {
                if (!keep.contains(existing.getBedNo()) && !protectedStatus(existing.getStatus())) {
                    disableBed(actor, existing);
                }
            }
        }
        for (RoomEntity existing : plan.roomsByNo().values()) {
            if (requestedRoomNos.contains(existing.getRoomNo())) {
                continue;
            }
            for (BedEntity bed : plan.bedsByRoom().getOrDefault(existing.getId(), List.of())) {
                if (!protectedStatus(bed.getStatus())) {
                    disableBed(actor, bed);
                }
            }
            existing.setStatus("INACTIVE");
            existing.setUpdatedBy(ConfigChecks.actorId(actor));
            PersistenceFailures.update(() -> roomMapper.updateById(existing), "病房保存冲突");
        }
        return layoutOf(wardRepository.selectById(plan.ward().getId()));
    }

    private RoomEntity upsertRoom(AuthenticatedActor actor, long wardId, RoomEntity existing, RoomLayoutCommand command) {
        RoomEntity room = existing == null ? new RoomEntity() : existing;
        if (existing == null) {
            room.setVersion(0);
            room.setCreatedBy(ConfigChecks.actorId(actor));
            room.setWardId(wardId);
        }
        room.setRoomNo(command.roomNo().trim());
        room.setRoomTypeId(ConfigChecks.requiredId(command.roomTypeId(), "房型编号"));
        room.setFloorNo(ConfigChecks.optional(command.floorNo()));
        room.setGenderRestriction(command.genderRestriction().trim());
        room.setIsolationLevel(command.isolationLevel().trim());
        room.setStatus("ACTIVE");
        room.setUpdatedBy(ConfigChecks.actorId(actor));
        if (existing == null) {
            PersistenceFailures.insert(() -> roomMapper.insert(room), "病房号已存在");
        } else {
            PersistenceFailures.update(() -> roomMapper.updateById(room), "病房号已存在");
        }
        return room;
    }

    private void upsertBed(AuthenticatedActor actor, long wardId, RoomEntity room, BedEntity existing, BedLayoutCommand command) {
        if (existing != null && protectedStatus(existing.getStatus())) {
            return;
        }
        BedEntity bed = existing == null ? new BedEntity() : existing;
        if (existing == null) {
            bed.setVersion(0);
            bed.setCreatedBy(ConfigChecks.actorId(actor));
            bed.setAddedBed(0);
            bed.setLocked(0);
        }
        bed.setWardId(wardId);
        bed.setRoomId(room.getId());
        bed.setBedNo(command.bedCode().trim());
        bed.setBedNoSortKey(NaturalOrder.sortKey(command.bedCode()));
        bed.setBedType(command.bedType().trim());
        bed.setStatus(command.status().trim());
        bed.setUpdatedBy(ConfigChecks.actorId(actor));
        if (existing == null) {
            PersistenceFailures.insert(() -> bedRepository.insert(bed), "床位号已存在");
        } else {
            PersistenceFailures.update(() -> bedRepository.updateById(bed), "床位号已存在");
        }
    }

    private void disableBed(AuthenticatedActor actor, BedEntity bed) {
        if ("DISABLED".equals(bed.getStatus())) {
            return;
        }
        bed.setStatus("DISABLED");
        bed.setUpdatedBy(ConfigChecks.actorId(actor));
        PersistenceFailures.update(() -> bedRepository.updateById(bed), "床位保存冲突");
    }

    private BedEntity bedInRoom(List<BedEntity> beds, String bedNo) {
        for (BedEntity bed : beds) {
            if (bedNo.equals(bed.getBedNo())) {
                return bed;
            }
        }
        return null;
    }

    private RoomLayoutCommand roomCommand(List<RoomLayoutCommand> rooms, String roomNo) {
        for (RoomLayoutCommand room : rooms) {
            if (room != null && room.roomNo() != null && roomNo.equals(room.roomNo().trim())) {
                return room;
            }
        }
        return null;
    }

    private BedLayoutCommand bedCommand(RoomLayoutCommand room, String bedNo) {
        for (BedLayoutCommand bed : room.beds()) {
            if (bed != null && bed.bedCode() != null && bedNo.equals(bed.bedCode().trim())) {
                return bed;
            }
        }
        return null;
    }

    private long requestedTypeId(List<RoomLayoutCommand> rooms, String roomNo) {
        RoomLayoutCommand room = roomCommand(rooms, roomNo);
        if (room == null || room.roomTypeId() == null || room.roomTypeId().isBlank()) {
            return -1L;
        }
        return ConfigChecks.requiredId(room.roomTypeId(), "房型编号");
    }

    private boolean protectedStatus(String status) {
        return status != null && PROTECTED.contains(status);
    }

    private void validateRoom(RoomLayoutCommand room, Map<Long, RoomTypeEntity> roomTypes) {
        if (room == null) {
            throw new DomainExceptions.ValidationException("病房不能为空");
        }
        ConfigChecks.required(room.roomNo(), "病房号");
        long roomTypeId = ConfigChecks.requiredId(room.roomTypeId(), "房型编号");
        if (!roomTypes.containsKey(roomTypeId)) {
            throw new DomainExceptions.ResourceNotFoundException("病房类型不存在");
        }
        ConfigChecks.oneOf(room.genderRestriction(), GENDER, "病房性别限制");
        ConfigChecks.oneOf(room.isolationLevel(), ISOLATION, "隔离等级");
        if (room.beds() == null) {
            throw new DomainExceptions.ValidationException("床位列表不能为空");
        }
        for (BedLayoutCommand bed : room.beds()) {
            if (bed == null) {
                throw new DomainExceptions.ValidationException("床位不能包含空行");
            }
            ConfigChecks.required(bed.bedCode(), "床位号");
            ConfigChecks.oneOf(bed.bedType(), BED_TYPES, "床位类型");
            ConfigChecks.oneOf(bed.status(), LAYOUT_BED_STATUS, "床位状态");
        }
    }

    private Map<Long, RoomTypeEntity> requireRoomTypes(List<RoomLayoutCommand> rooms) {
        Set<Long> ids = new HashSet<>();
        for (RoomLayoutCommand room : rooms) {
            if (room != null && room.roomTypeId() != null && !room.roomTypeId().isBlank()) {
                ids.add(ConfigChecks.requiredId(room.roomTypeId(), "房型编号"));
            }
        }
        if (ids.isEmpty()) {
            return Map.of();
        }
        Map<Long, RoomTypeEntity> found = new HashMap<>();
        for (RoomTypeEntity entity : roomTypeMapper.selectList(new LambdaQueryWrapper<RoomTypeEntity>().in(RoomTypeEntity::getId, ids))) {
            found.put(entity.getId(), entity);
        }
        return found;
    }

    private WardLayoutView layoutOf(WardEntity ward) {
        sqlSession.clearCache();
        Map<Long, RoomEntity> rooms = roomsOf(ward.getId());
        List<BedEntity> beds = bedsOf(ward.getId());
        List<RoomLayoutView> roomViews = new ArrayList<>();
        rooms.values().stream()
                .filter(room -> "ACTIVE".equals(room.getStatus()))
                .sorted(Comparator.comparing(RoomEntity::getRoomNo, Comparator.nullsLast(String::compareTo)))
                .forEach(room -> {
                    List<BedLayoutView> bedViews = beds.stream()
                            .filter(bed -> room.getId().equals(bed.getRoomId()))
                            .filter(bed -> !"DISABLED".equals(bed.getStatus()))
                            .sorted(Comparator.comparing(BedEntity::getBedNo, Comparator.nullsLast(String::compareTo)))
                            .map(bed -> new BedLayoutView(bed.getBedNo(), bed.getBedType(), bed.getStatus()))
                            .toList();
                    roomViews.add(new RoomLayoutView(
                            room.getRoomNo(),
                            ConfigChecks.idText(room.getRoomTypeId()),
                            room.getFloorNo(),
                            room.getGenderRestriction(),
                            room.getIsolationLevel(),
                            bedViews
                    ));
                });
        WardEntity fresh = wardRepository.selectById(ward.getId());
        WardEntity shown = fresh == null ? ward : fresh;
        return new WardLayoutView(
                ConfigChecks.idText(shown.getId()),
                shown.getWardName(),
                List.copyOf(roomViews),
                ConfigChecks.utc(shown.getUpdatedAt())
        );
    }

    private BedView toBed(BedEntity bed, Map<Long, RoomEntity> rooms, Map<Long, RoomTypeEntity> types) {
        RoomEntity room = roomOf(rooms, bed);
        RoomTypeEntity type = room.getRoomTypeId() == null ? null : types.get(room.getRoomTypeId());
        return new BedView(
                ConfigChecks.idText(bed.getId()),
                ConfigChecks.idText(bed.getWardId()),
                ConfigChecks.idText(bed.getRoomId()),
                room.getRoomNo(),
                bed.getBedNo(),
                bed.getBedType(),
                bed.getStatus(),
                ConfigChecks.flag(bed.getAddedBed()),
                ConfigChecks.flag(bed.getLocked()),
                bed.getLockReason(),
                ConfigChecks.idText(bed.getCurrentEncounterId()),
                ConfigChecks.utc(bed.getCleaningUntil()),
                ConfigChecks.utc(bed.getArchivedAt()),
                // 床位列表日费与计费/床位看板同口径：临时床展示其定价日费，
                // 已定价时不回退房型标准价；无标记/正式床才回退标准价。
                BedModels.TemporaryBedFee.resolveDailyFee(
                        ConfigChecks.flag(bed.getAddedBed()), bed.getRemark(),
                        type == null ? null : type.getDailyFee()),
                unavailableReason(bed)
        );
    }

    private String unavailableReason(BedEntity bed) {
        if (bed.getStatus() == null || !UNAVAILABLE.contains(bed.getStatus())) {
            return null;
        }
        String remark = BedApprovalMarks.visible(bed.getRemark());
        if (remark != null && !remark.isBlank()) {
            return remark;
        }
        return bed.getStatus();
    }

    private RoomEntity roomOf(Map<Long, RoomEntity> rooms, BedEntity bed) {
        RoomEntity room = rooms.get(bed.getRoomId());
        if (room == null) {
            throw new DomainExceptions.ResourceNotFoundException("床位所属病房不存在");
        }
        return room;
    }

    private Map<Long, RoomEntity> roomsOf(long wardId) {
        Map<Long, RoomEntity> rooms = new HashMap<>();
        for (RoomEntity room : roomMapper.selectList(new LambdaQueryWrapper<RoomEntity>().eq(RoomEntity::getWardId, wardId))) {
            rooms.put(room.getId(), room);
        }
        return rooms;
    }

    private List<BedEntity> bedsOf(long wardId) {
        return bedRepository.selectList(new LambdaQueryWrapper<BedEntity>().eq(BedEntity::getWardId, wardId));
    }

    private Map<Long, RoomTypeEntity> roomTypes(Iterable<RoomEntity> rooms) {
        Set<Long> ids = new HashSet<>();
        for (RoomEntity room : rooms) {
            if (room.getRoomTypeId() != null) {
                ids.add(room.getRoomTypeId());
            }
        }
        Map<Long, RoomTypeEntity> found = new HashMap<>();
        if (!ids.isEmpty()) {
            for (RoomTypeEntity entity : roomTypeMapper.selectList(new LambdaQueryWrapper<RoomTypeEntity>().in(RoomTypeEntity::getId, ids))) {
                found.put(entity.getId(), entity);
            }
        }
        return found;
    }

    private WardView toWard(WardEntity entity) {
        return toWard(entity, new DisplayNameResolver(staffPort, null)
                .departmentName(ConfigChecks.idText(entity.getDepartmentId())));
    }

    private WardView toWard(WardEntity entity, String departmentName) {
        return new WardView(
                ConfigChecks.idText(entity.getId()),
                entity.getWardCode(),
                entity.getWardName(),
                ConfigChecks.idText(entity.getDepartmentId()),
                entity.getLocation(),
                entity.getGenderPolicy(),
                ConfigChecks.flag(entity.getIsolationSupported()),
                entity.getStatus(),
                departmentName
        );
    }

    private <T> T write(Supplier<T> action) {
        T result = transactionTemplate.execute(status -> action.get());
        if (result == null) {
            throw new IllegalStateException("写入事务没有返回结果");
        }
        return result;
    }

    private record LayoutPlan(
            WardEntity ward,
            Map<String, RoomEntity> roomsByNo,
            Map<Long, List<BedEntity>> bedsByRoom,
            List<RoomLayoutCommand> rooms
    ) {
    }
}
