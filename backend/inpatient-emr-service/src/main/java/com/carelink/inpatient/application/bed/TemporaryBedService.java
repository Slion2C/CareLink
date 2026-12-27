package com.carelink.inpatient.application.bed;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.carelink.inpatient.application.bed.BedModels.TemporaryBedRequest;
import com.carelink.inpatient.application.common.NaturalOrder;
import com.carelink.inpatient.application.common.WardAccessGuard;
import com.carelink.inpatient.application.config.BedApprovalMarks;
import com.carelink.inpatient.application.config.ConfigModels.BedView;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.config.BedProperties;
import com.carelink.inpatient.infrastructure.idempotency.IdempotencyGuard;
import com.carelink.inpatient.infrastructure.persistence.entity.BedEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.RoomEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.WardEntity;
import com.carelink.inpatient.application.port.BedRepository;
import com.carelink.inpatient.infrastructure.persistence.mapper.RoomMapper;
import com.carelink.inpatient.application.port.WardRepository;
import com.carelink.inpatient.infrastructure.security.ActorContext;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import org.apache.ibatis.session.SqlSession;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.Objects;

@Service
public class TemporaryBedService {

    private final BedDomainSupport support;
    private final IdempotencyGuard idempotencyGuard;
    private final BedRepository bedRepository;
    private final RoomMapper roomMapper;
    private final WardRepository wardRepository;
    private final BedProperties bedProperties;
    private final SqlSession sqlSession;

    public TemporaryBedService(BedDomainSupport support, IdempotencyGuard idempotencyGuard) {
        this.support = support;
        this.idempotencyGuard = idempotencyGuard;
        this.bedRepository = support.bedRepository;
        this.roomMapper = support.roomMapper;
        this.wardRepository = support.wardRepository;
        this.bedProperties = support.bedProperties;
        this.sqlSession = support.sqlSession;
    }

    public BedView createTemporaryBed(String wardId, String idempotencyKey, TemporaryBedRequest command) {
        AuthenticatedActor actor = ActorContext.requireRole(RoleCode.HEAD_NURSE, RoleCode.CHIEF);
        long id = BedDomainSupport.requiredId(wardId, "病区编号");
        if (command == null) {
            throw new DomainExceptions.ValidationException("请求体不能为空");
        }
        long roomId = BedDomainSupport.requiredId(command.roomId(), "病房编号");
        String bedCode = BedDomainSupport.required(command.bedCode(), "床位号");
        if (bedCode.length() > 16) {
            throw new DomainExceptions.ValidationException("床位号不能超过 16 字");
        }
        String reason = BedDomainSupport.requiredReason(command.reason());
        parseOptionalDate(command.expectedReleaseDate());
        // 临时床日费（问题 5）：此前只校验不落库，计费只能取房型标准价。
        // 为空表示未单独定价，计费回退所在病房房型标准床日费（见 BedModels.TemporaryBedFee）。
        BigDecimal dailyFee = optionalMoney(command.dailyFee(), "日费用");
        boolean chief = actor.hasRole(RoleCode.CHIEF);
        return idempotencyGuard.execute(actor.userId(), "C-07:" + id, idempotencyKey, support.canonical(command), () -> {
            WardEntity ward = requireActiveWard(id);
            support.assertNurseWardScope(actor, ward.getId());
            RoomEntity room = requireRoomOfWard(roomId, ward);
            int limit = tempBedLimit();
            if (tempBedCount(id) >= limit && !chief) {
                throw new DomainExceptions.AccessDeniedForResourceException("已达病区临时加床上限，只有主任医师可以继续加床");
            }
            Long actorId = BedDomainSupport.requireActorId(actor);
            return support.write(() -> createTemporaryInTransaction(
                    ward.getId(), room, bedCode, reason, dailyFee, chief, actorId, limit));
        });
    }

    private BedView createTemporaryInTransaction(
            long wardId,
            RoomEntity room,
            String bedCode,
            String reason,
            BigDecimal dailyFee,
            boolean chief,
            Long actorId,
            int limit
    ) {
        sqlSession.clearCache();
        WardEntity ward = wardRepository.selectById(wardId);
        if (ward == null) {
            throw new DomainExceptions.ResourceNotFoundException("病区不存在");
        }
        if (!"ACTIVE".equals(ward.getStatus())) {
            throw new DomainExceptions.StateConflictException("病区未启用");
        }
        ward.setUpdatedBy(actorId);
        int locked = wardRepository.updateById(ward);
        if (locked != 1) {
            throw DomainExceptions.ConcurrencyConflictException.versionConflict("病区已被并发修改，请刷新后重试");
        }
        sqlSession.clearCache();
        WardEntity lockedWard = wardRepository.selectById(wardId);
        if (lockedWard == null) {
            throw new DomainExceptions.ResourceNotFoundException("病区不存在");
        }
        if (!"ACTIVE".equals(lockedWard.getStatus())) {
            throw new DomainExceptions.StateConflictException("病区未启用");
        }
        RoomEntity currentRoom = room.getId() == null ? null : roomMapper.selectById(room.getId());
        if (currentRoom == null) {
            throw new DomainExceptions.ResourceNotFoundException("病房不存在");
        }
        if (!Objects.equals(currentRoom.getWardId(), wardId)) {
            throw new DomainExceptions.StateConflictException("病房不属于该病区");
        }
        if (!"ACTIVE".equals(currentRoom.getStatus())) {
            throw new DomainExceptions.StateConflictException("病房未启用");
        }
        int count = tempBedCount(wardId);
        if (count >= limit && !chief) {
            throw new DomainExceptions.AccessDeniedForResourceException("已达病区临时加床上限，只有主任医师可以继续加床");
        }
        boolean overflow = count >= limit;
        BedEntity bed = new BedEntity();
        bed.setVersion(0);
        bed.setWardId(wardId);
        bed.setRoomId(room.getId());
        bed.setBedNo(bedCode);
            bed.setBedNoSortKey(NaturalOrder.sortKey(bedCode));
        bed.setBedType("TEMPORARY");
        bed.setStatus("AVAILABLE");
        bed.setAddedBed(1);
        bed.setLocked(0);
        // 日费标记拼在原因头部再叠加超上限审批前缀，计费/展示按标记取价；
        // dailyFee 为空不写标记，取价回退房型标准价。
        bed.setRemark(BedApprovalMarks.store(
                BedModels.TemporaryBedFee.remarkWithFee(reason, dailyFee), overflow));
        bed.setCreatedBy(actorId);
        bed.setUpdatedBy(actorId);
        try {
            bedRepository.insert(bed);
        } catch (RuntimeException ex) {
            if (BedDomainSupport.isDuplicate(ex)) {
                throw new DomainExceptions.StateConflictException("同一病房床位号已存在");
            }
            throw ex;
        }
        sqlSession.clearCache();
        BedEntity stored = bedRepository.selectById(bed.getId());
        return support.toBed(stored == null ? bed : stored);
    }

    boolean overflowBed(BedEntity bed) {
        if (!BedDomainSupport.flag(bed.getAddedBed())) {
            return false;
        }
        return BedApprovalMarks.marked(bed.getRemark()) || tempBedCount(bed.getWardId()) > tempBedLimit();
    }

    int tempBedCount(long wardId) {
        Long count = bedRepository.selectCount(new LambdaQueryWrapper<BedEntity>()
                .eq(BedEntity::getWardId, wardId)
                .eq(BedEntity::getAddedBed, 1)
                .ne(BedEntity::getStatus, "DISABLED")
                .isNull(BedEntity::getArchivedAt));
        return count == null ? 0 : count.intValue();
    }

    int tempBedLimit() {
        int configured = bedProperties == null ? 2 : bedProperties.getWardTempBedLimit();
        return Math.max(configured, 0);
    }

    private WardEntity requireActiveWard(long id) {
        WardEntity ward = WardAccessGuard.requireWard(wardRepository, id);
        if (!"ACTIVE".equals(ward.getStatus())) {
            throw new DomainExceptions.StateConflictException("病区未启用");
        }
        return ward;
    }

    private RoomEntity requireRoom(Long id) {
        if (id == null) {
            throw new DomainExceptions.ResourceNotFoundException("病房不存在");
        }
        RoomEntity room = roomMapper.selectById(id);
        if (room == null) {
            throw new DomainExceptions.ResourceNotFoundException("病房不存在");
        }
        return room;
    }

    private RoomEntity requireRoomOfWard(long roomId, WardEntity ward) {
        RoomEntity room = requireRoom(roomId);
        if (!Objects.equals(room.getWardId(), ward.getId())) {
            throw new DomainExceptions.StateConflictException("病房不属于该病区");
        }
        if (!"ACTIVE".equals(room.getStatus())) {
            throw new DomainExceptions.StateConflictException("病房未启用");
        }
        return room;
    }

    private static void parseOptionalDate(String raw) {
        if (raw == null || raw.isBlank()) {
            return;
        }
        try {
            LocalDate.parse(raw.trim());
        } catch (DateTimeParseException ex) {
            throw new DomainExceptions.ValidationException("预计释放日期格式错误");
        }
    }

    private static BigDecimal optionalMoney(BigDecimal value, String label) {
        if (value == null) {
            return null;
        }
        if (value.compareTo(BigDecimal.ZERO) < 0) {
            throw new DomainExceptions.ValidationException(label + "不能为负");
        }
        return value.setScale(2, RoundingMode.HALF_UP);
    }
}
