package com.carelink.inpatient.application.bed;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.carelink.inpatient.application.bed.BedModels.BedAssignment;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.persistence.entity.BedAssignmentEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.BedEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientApplicationEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientEncounterEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.RoomEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.WardEntity;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;

/**
 * 床位分配持久化下沉：分配行构造/插入/释放、床位占用与 encounter 床位回填/清除、
 * 持有分配查询与视图转换。从 BedAllocationService 抽出，编排层只负责锁序、
 * 性别/隔离/超限复核与事务边界；本类方法均在调用方事务内执行。
 */
final class BedAssignmentStore {

    private static final String APPROVAL_LEVEL_SECONDARY = "SECONDARY_REVIEW";

    private final BedDomainSupport support;

    BedAssignmentStore(BedDomainSupport support) {
        this.support = support;
    }

    BedAssignmentEntity newAssignment(
            InpatientEncounterEntity encounter,
            BedEntity bed,
            String assignmentType,
            String reason,
            Long recommendationId,
            Long actorId,
            String status,
            LocalDateTime now,
            boolean overflow
    ) {
        BedAssignmentEntity assignment = new BedAssignmentEntity();
        assignment.setVersion(0);
        assignment.setEncounterId(encounter.getId());
        assignment.setBedId(bed.getId());
        assignment.setWardId(bed.getWardId());
        assignment.setRoomId(bed.getRoomId());
        assignment.setAssignmentType(assignmentType);
        assignment.setReason(reason);
        assignment.setRecommendationId(recommendationId);
        assignment.setAssignedBy(actorId);
        assignment.setCreatedBy(actorId);
        assignment.setUpdatedBy(actorId);
        assignment.setStatus(status);
        if ("ACTIVE".equals(status)) {
            assignment.setStartedAt(now);
        } else {
            assignment.setReservedAt(now);
        }
        if (overflow) {
            assignment.setApprovalLevel(APPROVAL_LEVEL_SECONDARY);
            assignment.setSecondaryApprovedBy(actorId);
            assignment.setSecondaryApprovedAt(now);
        } else {
            assignment.setApprovalLevel("HEAD_NURSE");
        }
        return assignment;
    }

    /** D-11 待床位申请分到床后 WAIT_BED → ACCEPTED（待正式入院，入院时写 ADMITTED）。 */
    void markApplicationBedReady(InpatientEncounterEntity encounter, Long actorId, LocalDateTime now) {
        if (support.applicationMapper == null || encounter.getApplicationId() == null
                || !"PRE_ADMISSION".equals(encounter.getStatus())) {
            return;
        }
        support.sqlSession.clearCache();
        InpatientApplicationEntity application = support.applicationMapper.selectById(encounter.getApplicationId());
        if (application == null || !"WAIT_BED".equals(application.getStatus())) {
            return;
        }
        application.setStatus("ACCEPTED");
        application.setUpdatedBy(actorId);
        application.setUpdatedAt(now);
        if (support.applicationMapper.updateById(application) != 1) {
            throw DomainExceptions.ConcurrencyConflictException.versionConflict("住院申请已被并发修改，请刷新后重试");
        }
    }

    void releaseHeldBed(BedAssignmentEntity assignment, Long actorId, LocalDateTime now, String reason) {
        BedEntity bed = assignment.getBedId() == null ? null : support.bedRepository.selectById(assignment.getBedId());
        assignment.setStatus("RELEASED");
        assignment.setEndedAt(now);
        assignment.setEndedBy(actorId);
        assignment.setReason(reason);
        assignment.setUpdatedBy(actorId);
        int rows = support.assignmentMapper.updateById(assignment);
        if (rows != 1) {
            throw DomainExceptions.ConcurrencyConflictException.versionConflict("床位分配已被并发修改，请刷新后重试");
        }
        if (bed != null) {
            String next;
            LocalDateTime cleaningUntil = null;
            if ("OCCUPIED".equals(bed.getStatus())) {
                next = "CLEANING";
                cleaningUntil = now.plusMinutes(30);
            } else if ("RESERVED".equals(bed.getStatus())) {
                next = "AVAILABLE";
            } else {
                next = bed.getStatus();
            }
            clearBedOccupant(bed, next, cleaningUntil, actorId, now);
        }
        support.sqlSession.clearCache();
        InpatientEncounterEntity encounter = support.encounterRepository.selectById(assignment.getEncounterId());
        if (encounter != null && Objects.equals(encounter.getBedId(), assignment.getBedId())) {
            clearEncounterBed(encounter, actorId, now);
        }
    }

    boolean holdsBed(long encounterId) {
        Long count = support.assignmentMapper.selectCount(new LambdaQueryWrapper<BedAssignmentEntity>()
                .eq(BedAssignmentEntity::getEncounterId, encounterId)
                .in(BedAssignmentEntity::getStatus, BedDomainSupport.HELD_ASSIGNMENT));
        return count != null && count > 0;
    }

    List<BedAssignmentEntity> heldAssignments(long encounterId) {
        return support.assignmentMapper.selectList(new LambdaQueryWrapper<BedAssignmentEntity>()
                .eq(BedAssignmentEntity::getEncounterId, encounterId)
                .in(BedAssignmentEntity::getStatus, BedDomainSupport.HELD_ASSIGNMENT)
                .orderByDesc(BedAssignmentEntity::getId));
    }

    boolean bedFree(BedEntity bed) {
        return bed != null
                && "AVAILABLE".equals(bed.getStatus())
                && !BedDomainSupport.flag(bed.getLocked())
                && bed.getArchivedAt() == null;
    }

    void occupyBed(BedEntity bed) {
        int rows;
        try {
            rows = support.bedRepository.updateById(bed);
        } catch (RuntimeException ex) {
            if (BedDomainSupport.isDuplicate(ex)) {
                throw DomainExceptions.ConcurrencyConflictException.bedConflict("床位已被占用");
            }
            throw ex;
        }
        if (rows != 1) {
            throw DomainExceptions.ConcurrencyConflictException.bedConflict("床位已被占用");
        }
    }

    void insertAssignment(BedAssignmentEntity assignment) {
        try {
            support.assignmentMapper.insert(assignment);
        } catch (RuntimeException ex) {
            if (BedDomainSupport.isDuplicate(ex)) {
                throw DomainExceptions.ConcurrencyConflictException.bedConflict("床位已被占用");
            }
            throw ex;
        }
    }

    void replaceEncounterBed(
            InpatientEncounterEntity encounter,
            Long wardId,
            Long roomId,
            Long bedId,
            Long actorId,
            LocalDateTime now
    ) {
        // 以目标床为准同步病区/病房/床位与科室，避免跨病区转床后 encounter 科室仍停留在原病区。
        WardEntity ward = wardId == null ? null : support.wardRepository.selectById(wardId);
        LambdaUpdateWrapper<InpatientEncounterEntity> update = new LambdaUpdateWrapper<InpatientEncounterEntity>()
                .eq(InpatientEncounterEntity::getId, encounter.getId())
                .eq(InpatientEncounterEntity::getVersion, encounter.getVersion())
                .set(InpatientEncounterEntity::getWardId, wardId)
                .set(InpatientEncounterEntity::getRoomId, roomId)
                .set(InpatientEncounterEntity::getBedId, bedId)
                .set(InpatientEncounterEntity::getUpdatedBy, actorId)
                .set(InpatientEncounterEntity::getUpdatedAt, now)
                .set(InpatientEncounterEntity::getVersion, encounter.getVersion() + 1);
        if (ward != null && ward.getDepartmentId() != null) {
            update.set(InpatientEncounterEntity::getAdmittingDepartmentId, ward.getDepartmentId());
        }
        int rows = support.encounterRepository.update(null, update);
        if (rows != 1) {
            throw DomainExceptions.ConcurrencyConflictException.versionConflict("住院记录已被并发修改，请刷新后重试");
        }
    }

    void clearEncounterBed(InpatientEncounterEntity encounter, Long actorId, LocalDateTime now) {
        int rows = support.encounterRepository.update(null, new LambdaUpdateWrapper<InpatientEncounterEntity>()
                .eq(InpatientEncounterEntity::getId, encounter.getId())
                .eq(InpatientEncounterEntity::getVersion, encounter.getVersion())
                .set(InpatientEncounterEntity::getUpdatedBy, actorId)
                .set(InpatientEncounterEntity::getUpdatedAt, now)
                .set(InpatientEncounterEntity::getVersion, encounter.getVersion() + 1)
                .setSql("bed_id = NULL")
                .setSql("room_id = NULL"));
        if (rows != 1) {
            throw DomainExceptions.ConcurrencyConflictException.versionConflict("住院记录已被并发修改，请刷新后重试");
        }
    }

    void clearBedOccupant(BedEntity bed, String status, LocalDateTime cleaningUntil, Long actorId, LocalDateTime now) {
        LambdaUpdateWrapper<BedEntity> update = new LambdaUpdateWrapper<BedEntity>()
                .eq(BedEntity::getId, bed.getId())
                .eq(BedEntity::getVersion, bed.getVersion())
                .set(BedEntity::getStatus, status)
                .set(BedEntity::getUpdatedBy, actorId)
                .set(BedEntity::getUpdatedAt, now)
                .set(BedEntity::getVersion, bed.getVersion() + 1)
                .setSql("current_encounter_id = NULL");
        if (cleaningUntil == null) {
            update.setSql("cleaning_until = NULL");
        } else {
            update.set(BedEntity::getCleaningUntil, cleaningUntil);
        }
        int rows = support.bedRepository.update(null, update);
        if (rows != 1) {
            throw DomainExceptions.ConcurrencyConflictException.bedConflict("床位已被并发修改，请刷新后重试");
        }
    }

    BedEntity requireBed(long id) {
        support.sqlSession.clearCache();
        BedEntity bed = support.bedRepository.selectById(id);
        if (bed == null) {
            throw new DomainExceptions.ResourceNotFoundException("床位不存在");
        }
        return bed;
    }

    RoomEntity requireRoom(Long id) {
        if (id == null) {
            throw new DomainExceptions.ResourceNotFoundException("病房不存在");
        }
        RoomEntity room = support.roomMapper.selectById(id);
        if (room == null) {
            throw new DomainExceptions.ResourceNotFoundException("病房不存在");
        }
        return room;
    }

    BedAssignmentEntity requireAssignment(long id) {
        support.sqlSession.clearCache();
        BedAssignmentEntity assignment = support.assignmentMapper.selectById(id);
        if (assignment == null) {
            throw new DomainExceptions.ResourceNotFoundException("床位分配不存在");
        }
        return assignment;
    }

    BedAssignment toAssignment(BedAssignmentEntity entity) {
        return new BedAssignment(
                BedDomainSupport.text(entity.getId()),
                BedDomainSupport.text(entity.getEncounterId()),
                BedDomainSupport.text(entity.getBedId()),
                BedDomainSupport.text(entity.getWardId()),
                BedDomainSupport.text(entity.getRoomId()),
                entity.getAssignmentType(),
                entity.getStatus(),
                BedDomainSupport.text(entity.getRecommendationId()),
                entity.getApprovalLevel(),
                BedDomainSupport.text(entity.getSecondaryApprovedBy()),
                BedDomainSupport.utc(entity.getSecondaryApprovedAt()),
                entity.getReason(),
                BedDomainSupport.text(entity.getAssignedBy()),
                BedDomainSupport.utc(entity.getReservedAt()),
                BedDomainSupport.utc(entity.getStartedAt()),
                BedDomainSupport.utc(entity.getEndedAt())
        );
    }

    static String optionalReason(String raw) {
        String text = BedDomainSupport.optional(raw);
        if (text != null && text.length() > 500) {
            throw new DomainExceptions.ValidationException("原因不能超过 500 字");
        }
        return text;
    }

}
