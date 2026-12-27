package com.carelink.inpatient.application.discharge;

import com.carelink.inpatient.application.bed.BedModels;
import com.carelink.inpatient.infrastructure.persistence.entity.BedAssignmentEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.BedEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.CareLevelAssessmentEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.CareLevelEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.RoomEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.RoomTypeEntity;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;

/**
 * 日费取价：按日解析床位费（占床区间/临时加床定价/房型标准价）与护理费
 * （当日生效评估级别/回退当前级别）。从 ChargeDailyGenerationService 抽出，
 * 生成编排只负责锁/幂等/逐日落账。
 */
final class ChargeDailyFeeResolver {

    private final ChargeDomainSupport support;

    ChargeDailyFeeResolver(ChargeDomainSupport support) {
        this.support = support;
    }

    BedFee bedFeeForDay(List<BedAssignmentEntity> assignments, LocalDate day) {
        LocalDateTime dayStart = day.atStartOfDay(DischargeRules.BUSINESS_ZONE).toInstant().atZone(ZoneOffset.UTC).toLocalDateTime();
        LocalDateTime dayEnd = day.plusDays(1).atStartOfDay(DischargeRules.BUSINESS_ZONE).toInstant().atZone(ZoneOffset.UTC).toLocalDateTime();
        BedAssignmentEntity chosen = null;
        for (BedAssignmentEntity assignment : assignments) {
            LocalDateTime start = assignment.getStartedAt() != null ? assignment.getStartedAt() : assignment.getCreatedAt();
            LocalDateTime end = assignment.getEndedAt();
            boolean overlaps = (start == null || start.isBefore(dayEnd)) && (end == null || end.isAfter(dayStart));
            if (!overlaps) {
                continue;
            }
            if (chosen == null || laterAssignment(assignment, chosen)) {
                chosen = assignment;
            }
        }
        if (chosen == null || chosen.getBedId() == null) {
            return null;
        }
        BedEntity bed = support.bedRepository.selectById(chosen.getBedId());
        if (bed == null) {
            return null;
        }
        // 床位费取价（问题 5）：临时加床优先按创建时定价 dailyFee 计费，
        // 不再一律取所在病房房型标准价（如单人间 ¥200/日）；dailyFee 为空
        // （无标记）或正式床回退房型标准价。口径见 BedModels.TemporaryBedFee。
        boolean addedBed = bed.getAddedBed() != null && bed.getAddedBed() != 0;
        BigDecimal temporaryFee = addedBed
                ? BedModels.TemporaryBedFee.feeOf(bed.getRemark()) : null;
        if (temporaryFee != null) {
            return new BedFee(bed.getId(), temporaryFee);
        }
        if (bed.getRoomId() == null) {
            return null;
        }
        RoomEntity room = support.roomMapper.selectById(bed.getRoomId());
        if (room == null || room.getRoomTypeId() == null) {
            return null;
        }
        RoomTypeEntity roomType = support.roomTypeMapper.selectById(room.getRoomTypeId());
        if (roomType == null || roomType.getDailyFee() == null) {
            return null;
        }
        return new BedFee(bed.getId(), roomType.getDailyFee());
    }

    private static boolean laterAssignment(BedAssignmentEntity candidate, BedAssignmentEntity current) {
        LocalDateTime candidateStart = candidate.getStartedAt() != null ? candidate.getStartedAt() : candidate.getCreatedAt();
        LocalDateTime currentStart = current.getStartedAt() != null ? current.getStartedAt() : current.getCreatedAt();
        if (candidateStart == null) {
            return false;
        }
        if (currentStart == null || candidateStart.isAfter(currentStart)) {
            return true;
        }
        if (candidateStart.isBefore(currentStart)) {
            return false;
        }
        return candidate.getId() != null && current.getId() != null && candidate.getId() > current.getId();
    }

    /** 当日生效护理级别：评估按 effectiveDate/assessedAt/id 升序，取 effectiveDate <= day 的最后一条。 */
    Long careLevelForDay(
            List<CareLevelAssessmentEntity> assessments,
            LocalDate day,
            Long fallbackCareLevelId
    ) {
        Long chosen = null;
        for (CareLevelAssessmentEntity assessment : assessments) {
            if (assessment.getEffectiveDate() != null && !assessment.getEffectiveDate().isAfter(day)) {
                chosen = assessment.getCareLevelId();
            } else {
                break;
            }
        }
        return chosen == null ? fallbackCareLevelId : chosen;
    }

    BigDecimal lookupCareFee(Long careLevelId) {
        if (careLevelId == null) {
            return null;
        }
        CareLevelEntity level = support.careLevelMapper.selectById(careLevelId);
        return level == null ? null : level.getDailyFee();
    }

    record BedFee(Long bedId, BigDecimal dailyFee) {
    }
}
