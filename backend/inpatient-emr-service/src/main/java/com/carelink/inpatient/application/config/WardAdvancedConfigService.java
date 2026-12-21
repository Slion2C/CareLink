package com.carelink.inpatient.application.config;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.carelink.inpatient.application.config.AdvancedConfigModels.NurseZoneRequest;
import com.carelink.inpatient.application.config.AdvancedConfigModels.NurseZoneRoomView;
import com.carelink.inpatient.application.config.AdvancedConfigModels.NurseZoneView;
import com.carelink.inpatient.application.config.AdvancedConfigModels.WardFloorLayoutRequest;
import com.carelink.inpatient.application.config.AdvancedConfigModels.WardFloorLayoutView;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.domain.exception.InpatientException;
import com.carelink.inpatient.infrastructure.idempotency.IdempotencyGuard;
import com.carelink.inpatient.infrastructure.integration.port.StaffPort;
import com.carelink.inpatient.infrastructure.persistence.entity.NurseZoneEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.NurseZoneRoomEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.RoomEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.WardEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.WardFloorLayoutEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.NurseZoneMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.NurseZoneRoomMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.RoomMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.WardFloorLayoutMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.WardMapper;
import com.carelink.inpatient.infrastructure.security.ActorContext;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.ibatis.session.SqlSession;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/**
 * 模块 I 病区高级配置：I-16/I-17 楼层 CAD 布局，I-18～I-20 责任护士分区与所辖病房。
 */
@Service
public class WardAdvancedConfigService {

    private static final Set<String> ZONE_STATUS = Set.of("ACTIVE", "INACTIVE");
    private static final Set<String> INPATIENT_NURSE_TYPES = Set.of("INPATIENT", "BOTH");

    private final WardMapper wardMapper;
    private final RoomMapper roomMapper;
    private final WardFloorLayoutMapper layoutMapper;
    private final NurseZoneMapper zoneMapper;
    private final NurseZoneRoomMapper zoneRoomMapper;
    private final StaffPort staffPort;
    private final IdempotencyGuard idempotencyGuard;
    private final ObjectMapper objectMapper;
    private final SqlSession sqlSession;
    private final Clock clock;
    private final TransactionTemplate transactionTemplate;

    public WardAdvancedConfigService(
            WardMapper wardMapper,
            RoomMapper roomMapper,
            WardFloorLayoutMapper layoutMapper,
            NurseZoneMapper zoneMapper,
            NurseZoneRoomMapper zoneRoomMapper,
            StaffPort staffPort,
            IdempotencyGuard idempotencyGuard,
            ObjectMapper objectMapper,
            SqlSession sqlSession,
            Clock clock,
            PlatformTransactionManager transactionManager
    ) {
        this.wardMapper = wardMapper;
        this.roomMapper = roomMapper;
        this.layoutMapper = layoutMapper;
        this.zoneMapper = zoneMapper;
        this.zoneRoomMapper = zoneRoomMapper;
        this.staffPort = staffPort;
        this.idempotencyGuard = idempotencyGuard;
        this.objectMapper = objectMapper;
        this.sqlSession = sqlSession;
        this.clock = clock;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
    }

    public List<WardFloorLayoutView> listFloorLayouts(String wardId, String floorCode) {
        AuthenticatedActor actor = ActorContext.requireActor();
        long wardKey = ConfigChecks.requiredId(wardId, "病区编号");
        String floor = ConfigChecks.optional(floorCode);
        if (floor != null && floor.length() > 16) {
            throw new DomainExceptions.ValidationException("楼层编码不能超过 16 个字符");
        }
        WardEntity ward = requireWard(wardKey);
        assertWardRead(actor, ward);
        flush();
        LambdaQueryWrapper<WardFloorLayoutEntity> query = new LambdaQueryWrapper<WardFloorLayoutEntity>()
                .eq(WardFloorLayoutEntity::getWardId, wardKey)
                .orderByAsc(WardFloorLayoutEntity::getFloorCode)
                .orderByDesc(WardFloorLayoutEntity::getLayoutVersion)
                .orderByDesc(WardFloorLayoutEntity::getId);
        if (floor != null) {
            query.eq(WardFloorLayoutEntity::getFloorCode, floor);
        }
        return layoutMapper.selectList(query).stream().map(this::toLayoutView).toList();
    }

    public WardFloorLayoutView saveFloorLayout(
            String wardId,
            String floorCode,
            String idempotencyKey,
            WardFloorLayoutRequest command
    ) {
        AuthenticatedActor actor = ActorContext.requireRole(RoleCode.ADMIN, RoleCode.HEAD_NURSE);
        long wardKey = ConfigChecks.requiredId(wardId, "病区编号");
        String floor = ConfigChecks.required(floorCode, "楼层编码");
        if (floor.length() > 16) {
            throw new DomainExceptions.ValidationException("楼层编码不能超过 16 个字符");
        }
        validateFloorLayout(command);
        WardEntity ward = requireWard(wardKey);
        requireWardWriter(actor, ward);
        return idempotencyGuard.execute(
                actor.userId(),
                "I-17:" + wardKey + ":" + floor,
                idempotencyKey,
                ConfigChecks.canonical(objectMapper, command),
                () -> write(() -> saveFloorLayoutInTx(actor, wardKey, floor, command))
        );
    }

    public List<NurseZoneView> listNurseZones(String wardId) {
        AuthenticatedActor actor = ActorContext.requireActor();
        long wardKey = ConfigChecks.requiredId(wardId, "病区编号");
        WardEntity ward = requireWard(wardKey);
        assertWardRead(actor, ward);
        flush();
        List<NurseZoneEntity> zones = zoneMapper.selectList(new LambdaQueryWrapper<NurseZoneEntity>()
                .eq(NurseZoneEntity::getWardId, wardKey)
                .orderByAsc(NurseZoneEntity::getZoneCode)
                .orderByAsc(NurseZoneEntity::getId));
        if (zones.isEmpty()) {
            return List.of();
        }
        List<Long> zoneIds = zones.stream().map(NurseZoneEntity::getId).toList();
        Map<Long, List<NurseZoneRoomView>> rooms = new HashMap<>();
        for (NurseZoneRoomEntity row : zoneRoomMapper.selectList(new LambdaQueryWrapper<NurseZoneRoomEntity>()
                .in(NurseZoneRoomEntity::getZoneId, zoneIds)
                .orderByAsc(NurseZoneRoomEntity::getRoomNo)
                .orderByAsc(NurseZoneRoomEntity::getId))) {
            rooms.computeIfAbsent(row.getZoneId(), ignored -> new ArrayList<>())
                    .add(new NurseZoneRoomView(ConfigChecks.idText(row.getRoomId()), row.getRoomNo()));
        }
        return zones.stream()
                .map(zone -> toZoneView(zone, rooms.getOrDefault(zone.getId(), List.of())))
                .toList();
    }

    public NurseZoneView createNurseZone(String wardId, String idempotencyKey, NurseZoneRequest command) {
        AuthenticatedActor actor = ActorContext.requireRole(RoleCode.ADMIN, RoleCode.HEAD_NURSE);
        long wardKey = ConfigChecks.requiredId(wardId, "病区编号");
        WardEntity ward = requireWard(wardKey);
        requireWardWriter(actor, ward);
        ZoneSpec spec = validateZoneRequest(command);
        return idempotencyGuard.execute(
                actor.userId(),
                "I-19:" + wardKey,
                idempotencyKey,
                ConfigChecks.canonical(objectMapper, command),
                () -> {
                    PrimaryNurse nurse = resolvePrimaryNurse(spec.primaryNurseId());
                    return write(() -> createZoneInTx(actor, wardKey, spec, nurse));
                }
        );
    }

    public NurseZoneView updateNurseZone(String zoneId, String idempotencyKey, NurseZoneRequest command) {
        AuthenticatedActor actor = ActorContext.requireRole(RoleCode.ADMIN, RoleCode.HEAD_NURSE);
        long zoneKey = ConfigChecks.requiredId(zoneId, "分区编号");
        ZoneSpec spec = validateZoneRequest(command);
        NurseZoneEntity existing = zoneMapper.selectById(zoneKey);
        if (existing == null) {
            throw new DomainExceptions.ResourceNotFoundException("责任护士分区不存在");
        }
        if (existing.getWardId() == null) {
            throw new DomainExceptions.ResourceNotFoundException("病区不存在");
        }
        WardEntity ward = requireWard(existing.getWardId());
        requireWardWriter(actor, ward);
        return idempotencyGuard.execute(
                actor.userId(),
                "I-20:" + zoneKey,
                idempotencyKey,
                ConfigChecks.canonical(objectMapper, command),
                () -> {
                    PrimaryNurse nurse = resolvePrimaryNurse(spec.primaryNurseId());
                    return write(() -> updateZoneInTx(actor, zoneKey, spec, nurse));
                }
        );
    }

    private WardFloorLayoutView saveFloorLayoutInTx(
            AuthenticatedActor actor,
            long wardId,
            String floorCode,
            WardFloorLayoutRequest command
    ) {
        flush();
        WardEntity ward = lockWard(wardId);
        requireWardWriter(actor, ward);
        List<WardFloorLayoutEntity> latest = layoutMapper.selectList(new LambdaQueryWrapper<WardFloorLayoutEntity>()
                .eq(WardFloorLayoutEntity::getWardId, wardId)
                .eq(WardFloorLayoutEntity::getFloorCode, floorCode)
                .orderByDesc(WardFloorLayoutEntity::getLayoutVersion)
                .last("LIMIT 1"));
        int nextVersion = latest.isEmpty() || latest.get(0).getLayoutVersion() == null
                ? 1
                : latest.get(0).getLayoutVersion() + 1;
        LocalDateTime now = now();
        Long actorId = ConfigChecks.actorId(actor);
        boolean active = Boolean.TRUE.equals(command.active());
        if (active) {
            layoutMapper.update(null, new LambdaUpdateWrapper<WardFloorLayoutEntity>()
                    .eq(WardFloorLayoutEntity::getWardId, wardId)
                    .eq(WardFloorLayoutEntity::getFloorCode, floorCode)
                    .set(WardFloorLayoutEntity::getIsActive, 0)
                    .set(WardFloorLayoutEntity::getUpdatedBy, actorId)
                    .set(WardFloorLayoutEntity::getUpdatedAt, now));
        }
        WardFloorLayoutEntity row = new WardFloorLayoutEntity();
        row.setWardId(wardId);
        row.setFloorCode(floorCode);
        row.setLayoutVersion(nextVersion);
        row.setLayoutJson(ConfigJson.write(objectMapper, command.layout()));
        row.setIsActive(active ? 1 : 0);
        row.setUpdatedBy(actorId);
        row.setCreatedAt(now);
        row.setUpdatedAt(now);
        PersistenceFailures.insert(() -> layoutMapper.insert(row), "楼层布局版本冲突");
        return toLayoutView(row);
    }

    private NurseZoneView createZoneInTx(
            AuthenticatedActor actor,
            long wardId,
            ZoneSpec spec,
            PrimaryNurse nurse
    ) {
        flush();
        WardEntity ward = lockWard(wardId);
        requireWardWriter(actor, ward);
        Long duplicate = zoneMapper.selectCount(new LambdaQueryWrapper<NurseZoneEntity>()
                .eq(NurseZoneEntity::getWardId, wardId)
                .eq(NurseZoneEntity::getZoneCode, spec.zoneCode()));
        if (duplicate != null && duplicate > 0) {
            throw new DomainExceptions.StateConflictException("分区编码已存在");
        }
        List<RoomEntity> rooms = requireRoomsInWard(wardId, spec.roomIds());
        LocalDateTime now = now();
        NurseZoneEntity zone = new NurseZoneEntity();
        zone.setWardId(wardId);
        zone.setZoneCode(spec.zoneCode());
        zone.setZoneName(spec.zoneName());
        zone.setPrimaryNurseId(spec.primaryNurseId());
        zone.setPrimaryNurseName(nurse == null ? null : nurse.name());
        zone.setAllowSoloHighRisk(spec.allowSoloHighRisk() ? 1 : 0);
        zone.setStatus(spec.status());
        zone.setCreatedAt(now);
        zone.setUpdatedAt(now);
        PersistenceFailures.insert(() -> zoneMapper.insert(zone), "分区编码已存在");
        List<NurseZoneRoomView> roomViews = replaceZoneRooms(zone.getId(), rooms);
        return toZoneView(zone, roomViews);
    }

    private NurseZoneView updateZoneInTx(
            AuthenticatedActor actor,
            long zoneId,
            ZoneSpec spec,
            PrimaryNurse nurse
    ) {
        flush();
        NurseZoneEntity peek = zoneMapper.selectById(zoneId);
        if (peek == null) {
            throw new DomainExceptions.ResourceNotFoundException("责任护士分区不存在");
        }
        if (peek.getWardId() == null) {
            throw new DomainExceptions.ResourceNotFoundException("病区不存在");
        }
        WardEntity ward = lockWard(peek.getWardId());
        requireWardWriter(actor, ward);
        NurseZoneEntity zone = zoneMapper.selectOne(new LambdaQueryWrapper<NurseZoneEntity>()
                .eq(NurseZoneEntity::getId, zoneId)
                .last("FOR UPDATE"));
        if (zone == null) {
            throw new DomainExceptions.ResourceNotFoundException("责任护士分区不存在");
        }
        Long duplicate = zoneMapper.selectCount(new LambdaQueryWrapper<NurseZoneEntity>()
                .eq(NurseZoneEntity::getWardId, zone.getWardId())
                .eq(NurseZoneEntity::getZoneCode, spec.zoneCode())
                .ne(NurseZoneEntity::getId, zoneId));
        if (duplicate != null && duplicate > 0) {
            throw new DomainExceptions.StateConflictException("分区编码已存在");
        }
        List<RoomEntity> rooms = requireRoomsInWard(zone.getWardId(), spec.roomIds());
        LocalDateTime now = now();
        String nurseName = nurse == null ? null : nurse.name();
        PersistenceFailures.update(() -> zoneMapper.update(null, new LambdaUpdateWrapper<NurseZoneEntity>()
                .eq(NurseZoneEntity::getId, zoneId)
                .set(NurseZoneEntity::getZoneCode, spec.zoneCode())
                .set(NurseZoneEntity::getZoneName, spec.zoneName())
                .set(NurseZoneEntity::getPrimaryNurseId, spec.primaryNurseId())
                .set(NurseZoneEntity::getPrimaryNurseName, nurseName)
                .set(NurseZoneEntity::getAllowSoloHighRisk, spec.allowSoloHighRisk() ? 1 : 0)
                .set(NurseZoneEntity::getStatus, spec.status())
                .set(NurseZoneEntity::getUpdatedAt, now)), "分区编码已存在");
        zone.setZoneCode(spec.zoneCode());
        zone.setZoneName(spec.zoneName());
        zone.setPrimaryNurseId(spec.primaryNurseId());
        zone.setPrimaryNurseName(nurseName);
        zone.setAllowSoloHighRisk(spec.allowSoloHighRisk() ? 1 : 0);
        zone.setStatus(spec.status());
        zone.setUpdatedAt(now);
        List<NurseZoneRoomView> roomViews = replaceZoneRooms(zoneId, rooms);
        return toZoneView(zone, roomViews);
    }

    private List<NurseZoneRoomView> replaceZoneRooms(long zoneId, List<RoomEntity> rooms) {
        zoneRoomMapper.delete(new LambdaQueryWrapper<NurseZoneRoomEntity>()
                .eq(NurseZoneRoomEntity::getZoneId, zoneId));
        List<NurseZoneRoomView> views = new ArrayList<>();
        for (RoomEntity room : rooms) {
            NurseZoneRoomEntity row = new NurseZoneRoomEntity();
            row.setZoneId(zoneId);
            row.setRoomId(room.getId());
            row.setRoomNo(room.getRoomNo());
            PersistenceFailures.insert(() -> zoneRoomMapper.insert(row), "分区病房关联已存在");
            views.add(new NurseZoneRoomView(ConfigChecks.idText(room.getId()), room.getRoomNo()));
        }
        return List.copyOf(views);
    }

    private List<RoomEntity> requireRoomsInWard(long wardId, List<Long> roomIds) {
        if (roomIds.isEmpty()) {
            return List.of();
        }
        Map<Long, RoomEntity> found = new HashMap<>();
        for (RoomEntity room : roomMapper.selectList(new LambdaQueryWrapper<RoomEntity>()
                .in(RoomEntity::getId, roomIds))) {
            found.put(room.getId(), room);
        }
        List<RoomEntity> result = new ArrayList<>();
        for (Long roomId : roomIds) {
            RoomEntity room = found.get(roomId);
            if (room == null || !Long.valueOf(wardId).equals(room.getWardId())) {
                throw new DomainExceptions.ValidationException("所辖病房不存在或不属于当前病区");
            }
            result.add(room);
        }
        result.sort(Comparator.comparing(RoomEntity::getRoomNo, Comparator.nullsLast(String::compareTo))
                .thenComparing(RoomEntity::getId, Comparator.nullsLast(Long::compareTo)));
        return List.copyOf(result);
    }

    private PrimaryNurse resolvePrimaryNurse(Long nurseId) {
        if (nurseId == null) {
            return null;
        }
        StaffPort.NurseBrief nurse;
        try {
            nurse = staffPort.getNurse(Long.toString(nurseId));
        } catch (InpatientException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            throw new DomainExceptions.ExternalServiceException("医护目录服务不可用", ex);
        }
        if (nurse == null) {
            throw new DomainExceptions.ResourceNotFoundException("责任护士不存在");
        }
        if (!"ACTIVE".equals(nurse.status())) {
            throw new DomainExceptions.StateConflictException("责任护士未启用");
        }
        if (!INPATIENT_NURSE_TYPES.contains(nurse.nurseType())) {
            throw new DomainExceptions.StateConflictException("门诊护士不能担任住院责任护士分区责任人");
        }
        return new PrimaryNurse(nurseId, nurse.nurseName());
    }

    private void validateFloorLayout(WardFloorLayoutRequest command) {
        if (command == null) {
            throw new DomainExceptions.ValidationException("楼层布局不能为空");
        }
        JsonNode layout = command.layout();
        if (layout == null || layout.isNull() || !layout.isObject() || layout.size() == 0) {
            throw new DomainExceptions.ValidationException("布局必须是非空 JSON 对象");
        }
        if (command.active() == null) {
            throw new DomainExceptions.ValidationException("是否生效不能为空");
        }
    }

    private ZoneSpec validateZoneRequest(NurseZoneRequest command) {
        if (command == null) {
            throw new DomainExceptions.ValidationException("责任护士分区不能为空");
        }
        String zoneCode = ConfigChecks.required(command.zoneCode(), "分区编码");
        if (zoneCode.length() > 16) {
            throw new DomainExceptions.ValidationException("分区编码不能超过 16 个字符");
        }
        String zoneName = ConfigChecks.required(command.zoneName(), "分区名称");
        if (zoneName.length() > 32) {
            throw new DomainExceptions.ValidationException("分区名称不能超过 32 个字符");
        }
        Long primaryNurseId = null;
        String rawNurse = ConfigChecks.optional(command.primaryNurseId());
        if (rawNurse != null) {
            primaryNurseId = positiveId(rawNurse, "责任护士编号");
        }
        String status = ConfigChecks.optional(command.status());
        if (status == null) {
            status = "ACTIVE";
        } else if (!ZONE_STATUS.contains(status)) {
            throw new DomainExceptions.ValidationException("分区状态不在允许范围内");
        }
        if (command.roomIds() == null) {
            throw new DomainExceptions.ValidationException("所辖病房列表不能为空");
        }
        Set<Long> roomIds = new LinkedHashSet<>();
        for (String rawRoomId : command.roomIds()) {
            if (rawRoomId == null || rawRoomId.isBlank()) {
                throw new DomainExceptions.ValidationException("病房编号不能为空");
            }
            roomIds.add(positiveId(rawRoomId, "病房编号"));
        }
        return new ZoneSpec(
                zoneCode,
                zoneName,
                primaryNurseId,
                Boolean.TRUE.equals(command.allowSoloHighRisk()),
                status,
                List.copyOf(roomIds)
        );
    }

    private long positiveId(String raw, String label) {
        long value;
        try {
            value = Long.parseLong(raw.trim());
        } catch (NumberFormatException ex) {
            throw new DomainExceptions.ValidationException(label + "格式错误");
        }
        if (value <= 0) {
            throw new DomainExceptions.ValidationException(label + "必须为正整数");
        }
        return value;
    }

    private WardEntity requireWard(long wardId) {
        WardEntity ward = wardMapper.selectById(wardId);
        if (ward == null) {
            throw new DomainExceptions.ResourceNotFoundException("病区不存在");
        }
        return ward;
    }

    private WardEntity lockWard(long wardId) {
        WardEntity ward = wardMapper.selectOne(new LambdaQueryWrapper<WardEntity>()
                .eq(WardEntity::getId, wardId)
                .last("FOR UPDATE"));
        if (ward == null) {
            throw new DomainExceptions.ResourceNotFoundException("病区不存在");
        }
        return ward;
    }

    private static void assertWardRead(AuthenticatedActor actor, WardEntity ward) {
        String id = ConfigChecks.idText(ward.getId());
        if (!actor.canAccessWard(id) && !actor.canAccessWard(ward.getWardCode())) {
            throw new DomainExceptions.AccessDeniedForResourceException("无权访问该病区");
        }
    }

    private static void requireWardWriter(AuthenticatedActor actor, WardEntity ward) {
        if (actor.hasRole(RoleCode.ADMIN)) {
            return;
        }
        String id = ConfigChecks.idText(ward.getId());
        if (!actor.hasRole(RoleCode.HEAD_NURSE)
                || (!actor.canAccessWard(id) && !actor.canAccessWard(ward.getWardCode()))) {
            throw new DomainExceptions.AccessDeniedForResourceException("无权修改该病区高级配置");
        }
    }

    private WardFloorLayoutView toLayoutView(WardFloorLayoutEntity row) {
        return new WardFloorLayoutView(
                ConfigChecks.idText(row.getId()),
                ConfigChecks.idText(row.getWardId()),
                row.getFloorCode(),
                row.getLayoutVersion() == null ? 0 : row.getLayoutVersion(),
                ConfigJson.read(objectMapper, row.getLayoutJson()),
                row.getIsActive() != null && row.getIsActive() != 0,
                ConfigChecks.idText(row.getUpdatedBy()),
                ConfigChecks.utc(row.getCreatedAt()),
                ConfigChecks.utc(row.getUpdatedAt())
        );
    }

    private NurseZoneView toZoneView(NurseZoneEntity zone, List<NurseZoneRoomView> rooms) {
        return new NurseZoneView(
                ConfigChecks.idText(zone.getId()),
                ConfigChecks.idText(zone.getWardId()),
                zone.getZoneCode(),
                zone.getZoneName(),
                ConfigChecks.idText(zone.getPrimaryNurseId()),
                zone.getPrimaryNurseName(),
                zone.getAllowSoloHighRisk() != null && zone.getAllowSoloHighRisk() != 0,
                zone.getStatus(),
                rooms,
                ConfigChecks.utc(zone.getCreatedAt()),
                ConfigChecks.utc(zone.getUpdatedAt())
        );
    }

    private LocalDateTime now() {
        return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC).truncatedTo(ChronoUnit.MILLIS);
    }

    private <T> T write(Supplier<T> action) {
        T result = transactionTemplate.execute(status -> action.get());
        if (result == null) {
            throw new IllegalStateException("写入事务没有返回结果");
        }
        return result;
    }

    private void flush() {
        sqlSession.flushStatements();
        sqlSession.clearCache();
    }

    private record ZoneSpec(
            String zoneCode,
            String zoneName,
            Long primaryNurseId,
            boolean allowSoloHighRisk,
            String status,
            List<Long> roomIds
    ) {
    }

    private record PrimaryNurse(Long nurseId, String name) {
    }
}
