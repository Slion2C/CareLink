package com.carelink.inpatient.application.bed;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.carelink.inpatient.application.common.WardAccessGuard;
import com.carelink.inpatient.application.config.BedApprovalMarks;
import com.carelink.inpatient.application.common.ConfigJson;
import com.carelink.inpatient.application.config.ConfigModels.BedView;
import com.carelink.inpatient.application.emr.ClinicalAccess;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.config.BedProperties;
import com.carelink.inpatient.application.port.PatientPort;
import com.carelink.inpatient.infrastructure.persistence.entity.AiRecommendationEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.BedAssignmentEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.BedEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.CareLevelEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientApplicationEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientEncounterEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.RoomEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.RoomTypeEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.WardEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.AiRecommendationMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.BedAssignmentMapper;
import com.carelink.inpatient.application.port.BedRepository;
import com.carelink.inpatient.infrastructure.persistence.mapper.CareLevelMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientApplicationMapper;
import com.carelink.inpatient.application.port.InpatientEncounterRepository;
import com.carelink.inpatient.infrastructure.persistence.mapper.RoomMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.RoomTypeMapper;
import com.carelink.inpatient.application.port.WardRepository;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.ibatis.session.SqlSession;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Supplier;

@Component
public class BedDomainSupport {

    static final String TYPE_BED = "BED_ASSIGNMENT";
    static final Set<String> OPEN_ENCOUNTER = Set.of("PRE_ADMISSION", "IN_HOSPITAL");
    static final Set<String> OCCUPANT_STATUS = Set.of("PRE_ADMISSION", "IN_HOSPITAL", "PENDING_DISCHARGE");
    static final Set<String> HELD_ASSIGNMENT = Set.of("RESERVED", "ACTIVE");
    static final Set<String> ASSIGNMENT_TYPES = Set.of("ADMISSION", "TRANSFER", "ADD_BED");
    static final Set<String> ISOLATION_LEVELS = Set.of("NONE", "CONTACT", "DROPLET", "AIRBORNE");
    static final Set<String> UNAVAILABLE = Set.of("DISABLED", "MAINTENANCE", "CLEANING");

    final BedRepository bedRepository;
    final RoomMapper roomMapper;
    final WardRepository wardRepository;
    final RoomTypeMapper roomTypeMapper;
    final CareLevelMapper careLevelMapper;
    final InpatientEncounterRepository encounterRepository;
    final BedAssignmentMapper assignmentMapper;
    final AiRecommendationMapper recommendationMapper;
    final PatientPort patientPort;
    final ObjectMapper objectMapper;
    final SqlSession sqlSession;
    final Clock clock;
    final TransactionTemplate transactionTemplate;
    final BedProperties bedProperties;
    final InpatientApplicationMapper applicationMapper;

    public BedDomainSupport(
            BedRepository bedRepository,
            RoomMapper roomMapper,
            WardRepository wardRepository,
            RoomTypeMapper roomTypeMapper,
            CareLevelMapper careLevelMapper,
            InpatientEncounterRepository encounterRepository,
            BedAssignmentMapper assignmentMapper,
            AiRecommendationMapper recommendationMapper,
            PatientPort patientPort,
            ObjectMapper objectMapper,
            SqlSession sqlSession,
            Clock clock,
            PlatformTransactionManager transactionManager,
            BedProperties bedProperties,
            InpatientApplicationMapper applicationMapper
    ) {
        this.bedRepository = bedRepository;
        this.roomMapper = roomMapper;
        this.wardRepository = wardRepository;
        this.roomTypeMapper = roomTypeMapper;
        this.careLevelMapper = careLevelMapper;
        this.encounterRepository = encounterRepository;
        this.assignmentMapper = assignmentMapper;
        this.recommendationMapper = recommendationMapper;
        this.patientPort = patientPort;
        this.objectMapper = objectMapper;
        this.sqlSession = sqlSession;
        this.clock = clock;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.bedProperties = bedProperties;
        this.applicationMapper = applicationMapper;
    }

    String json(Object value) {
        JsonNode node = value == null ? objectMapper.createObjectNode() : objectMapper.valueToTree(value);
        String raw = ConfigJson.write(objectMapper, node);
        return raw == null || raw.isBlank() ? "{}" : raw;
    }

    <T> T write(Supplier<T> action) {
        try {
            T result = transactionTemplate.execute(status -> action.get());
            if (result == null) {
                throw new IllegalStateException("写事务没有返回结果");
            }
            return result;
        } catch (RuntimeException ex) {
            if (isDuplicate(ex) && !(ex instanceof DomainExceptions.DomainException) && !(ex instanceof DomainExceptions.ResourceNotFoundException)
                    && !(ex instanceof DomainExceptions.AccessDeniedForResourceException)) {
                throw DomainExceptions.ConcurrencyConflictException.bedConflict("床位已被占用");
            }
            throw ex;
        }
    }

    static boolean isDuplicate(Throwable ex) {
        Throwable current = ex;
        while (current != null) {
            if (current instanceof DuplicateKeyException) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    String canonical(Object body) {
        try {
            return objectMapper.writeValueAsString(body);
        } catch (JsonProcessingException ex) {
            throw new DomainExceptions.ValidationException("请求体无法序列化");
        }
    }

    LocalDateTime utcNow() {
        return LocalDateTime.ofInstant(clock.instant().truncatedTo(ChronoUnit.MILLIS), ZoneOffset.UTC);
    }

    static OffsetDateTime utc(LocalDateTime time) {
        return time == null ? null : time.atOffset(ZoneOffset.UTC);
    }

    static String text(Long id) {
        return id == null ? null : Long.toString(id);
    }

    static boolean flag(Integer value) {
        return value != null && value != 0;
    }

    static String required(String value, String label) {
        if (value == null || value.isBlank()) {
            throw new DomainExceptions.ValidationException(label + "不能为空");
        }
        return value.trim();
    }

    static String optional(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return value.trim();
    }

    static String oneOf(String value, Set<String> allowed, String label) {
        String text = required(value, label);
        if (!allowed.contains(text)) {
            throw new DomainExceptions.ValidationException(label + "不在允许范围内");
        }
        return text;
    }

    static long requiredId(String raw, String label) {
        String text = required(raw, label);
        try {
            return Long.parseLong(text);
        } catch (NumberFormatException ex) {
            throw new DomainExceptions.ValidationException(label + "格式错误");
        }
    }

    static Long optionalId(String raw, String label) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return requiredId(raw, label);
    }

    static void optionalVersion(Long version) {
        if (version != null && version < 0) {
            throw new DomainExceptions.ValidationException("version 不能为负");
        }
    }

    static void requireOptionalVersion(Integer current, Long requested) {
        if (requested == null) {
            return;
        }
        Long actual = current == null ? null : current.longValue();
        if (!Objects.equals(actual, requested)) {
            throw DomainExceptions.ConcurrencyConflictException.versionConflict("资源已被并发修改，请刷新后重试");
        }
    }

    static String requiredReason(String raw) {
        String text = required(raw, "原因");
        if (text.length() > 500) {
            throw new DomainExceptions.ValidationException("原因不能超过 500 字");
        }
        return text;
    }

    static Long actorId(AuthenticatedActor actor) {
        if (actor == null || actor.userId() == null) {
            return null;
        }
        try {
            return Long.valueOf(actor.userId());
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    static Long requireActorId(AuthenticatedActor actor) {
        Long id = actorId(actor);
        if (id == null) {
            throw new DomainExceptions.ValidationException("当前账号不能作为分配人");
        }
        return id;
    }

    /**
     * D-02 床位写：护士长操作授权病区床位；wardIds 未下发时管理本地 ACTIVE 病区
     * （分床/释放/预留/加床），wardIds 非空仍只认授权病区/科室（主任不受限）。
     */
    void assertNurseWardScope(AuthenticatedActor actor, Long wardId) {
        String wardCode = null;
        Long wardDepartmentId = null;
        boolean localActiveWard = false;
        if (wardId != null) {
            WardEntity ward = wardRepository.selectById(wardId);
            if (ward != null) {
                wardCode = ward.getWardCode();
                wardDepartmentId = ward.getDepartmentId();
                localActiveWard = "ACTIVE".equals(ward.getStatus());
            }
        }
        ClinicalAccess.assertNurseWardScope(actor, wardId, wardCode, wardDepartmentId,
                localActiveWard);
    }

    void lockWardThenEncounter(Collection<Long> wardIds, long encounterId) {
        // 并发转床由随后的 encounter 行锁串行化兜底，持有该锁后不再补锁 ward。
        lockWards(wardIds);
        InpatientEncounterEntity encounter = encounterRepository.selectOne(new LambdaQueryWrapper<InpatientEncounterEntity>()
                .eq(InpatientEncounterEntity::getId, encounterId)
                .last("FOR UPDATE"));
        if (encounter == null) {
            throw new DomainExceptions.ResourceNotFoundException("住院记录不存在");
        }
    }

    void lockWards(Collection<Long> wardIds) {
        for (Long wardId : new TreeSet<>(wardIds)) {
            WardEntity ward = wardRepository.selectOne(new LambdaQueryWrapper<WardEntity>()
                    .eq(WardEntity::getId, wardId)
                    .last("FOR UPDATE"));
            if (ward == null) {
                throw new DomainExceptions.ResourceNotFoundException("病区不存在");
            }
        }
    }

    Set<Long> wardIds(InpatientEncounterEntity encounter, BedEntity bed, List<BedAssignmentEntity> assignments) {
        Set<Long> ids = new TreeSet<>();
        if (encounter != null && encounter.getWardId() != null) {
            ids.add(encounter.getWardId());
        }
        if (bed != null && bed.getWardId() != null) {
            ids.add(bed.getWardId());
        }
        if (assignments == null) {
            return ids;
        }
        for (BedAssignmentEntity assignment : assignments) {
            if (assignment.getWardId() != null) {
                ids.add(assignment.getWardId());
            }
            if (assignment.getBedId() == null) {
                continue;
            }
            BedEntity assignedBed = bedRepository.selectById(assignment.getBedId());
            if (assignedBed != null && assignedBed.getWardId() != null) {
                ids.add(assignedBed.getWardId());
            }
        }
        return ids;
    }

    InpatientEncounterEntity requireOpenEncounter(long id) {
        InpatientEncounterEntity encounter = requireEncounter(id);
        if (!OPEN_ENCOUNTER.contains(encounter.getStatus())) {
            throw new DomainExceptions.StateConflictException("只有待入院或在院记录可以分配床位");
        }
        return encounter;
    }

    InpatientEncounterEntity requireEncounter(long id) {
        sqlSession.clearCache();
        InpatientEncounterEntity encounter = encounterRepository.selectById(id);
        if (encounter == null) {
            throw new DomainExceptions.ResourceNotFoundException("住院记录不存在");
        }
        return encounter;
    }

    BedView toBed(BedEntity bed) {
        RoomEntity room = bed.getRoomId() == null ? null : roomMapper.selectById(bed.getRoomId());
        RoomTypeEntity type = room == null || room.getRoomTypeId() == null ? null : roomTypeMapper.selectById(room.getRoomTypeId());
        return new BedView(
                text(bed.getId()),
                text(bed.getWardId()),
                text(bed.getRoomId()),
                room == null ? null : room.getRoomNo(),
                bed.getBedNo(),
                bed.getBedType(),
                bed.getStatus(),
                flag(bed.getAddedBed()),
                flag(bed.getLocked()),
                bed.getLockReason(),
                text(bed.getCurrentEncounterId()),
                utc(bed.getCleaningUntil()),
                utc(bed.getArchivedAt()),
                // 临时床展示其定价日费，无标记回退房型标准价（与计费取价一致）。
                BedModels.TemporaryBedFee.resolveDailyFee(
                        flag(bed.getAddedBed()), bed.getRemark(),
                        type == null ? null : type.getDailyFee()),
                unavailableReason(bed)
        );
    }

    private String unavailableReason(BedEntity bed) {
        if (bed.getStatus() == null || !UNAVAILABLE.contains(bed.getStatus())) {
            return null;
        }
        String remark = BedModels.TemporaryBedFee.stripMarker(
                BedApprovalMarks.visible(bed.getRemark()));
        if (remark != null && !remark.isBlank()) {
            return remark;
        }
        return bed.getStatus();
    }

    void acceptApplicationRecommendation(
            long recommendationId,
            long applicationId,
            String type,
            long resultId,
            Long actorId,
            LocalDateTime now
    ) {
        sqlSession.clearCache();
        AiRecommendationEntity recommendation = requireUsableApplicationRecommendation(recommendationId, applicationId, type);
        recommendation.setStatus("ACCEPTED");
        recommendation.setAcceptedResultId(resultId);
        recommendation.setAcceptedBy(actorId);
        recommendation.setAcceptedAt(now);
        recommendation.setUpdatedBy(actorId);
        int rows = recommendationMapper.updateById(recommendation);
        if (rows != 1) {
            throw DomainExceptions.ConcurrencyConflictException.versionConflict("推荐已被并发修改，请刷新后重试");
        }
    }


    AiRecommendationEntity requireUsableApplicationRecommendation(long id, long applicationId, String type) {
        sqlSession.clearCache();
        AiRecommendationEntity entity = recommendationMapper.selectById(id);
        if (entity == null) {
            throw new DomainExceptions.ResourceNotFoundException("推荐不存在");
        }
        if (entity.getEncounterId() != null
                || !Objects.equals(entity.getApplicationId(), applicationId)
                || !type.equals(entity.getRecommendationType())) {
            throw new DomainExceptions.StateConflictException("推荐不属于当前申请");
        }
        if (!"GENERATED".equals(entity.getStatus())) {
            throw new DomainExceptions.StateConflictException("推荐不可采纳");
        }
        if (entity.getExpiresAt() != null && !entity.getExpiresAt().isAfter(utcNow())) {
            throw new DomainExceptions.StateConflictException("推荐已过期");
        }
        return entity;
    }


    void acceptRecommendation(
            long recommendationId,
            long encounterId,
            String type,
            long resultId,
            Long actorId,
            LocalDateTime now
    ) {
        sqlSession.clearCache();
        AiRecommendationEntity recommendation = requireUsableRecommendation(recommendationId, encounterId, type);
        recommendation.setStatus("ACCEPTED");
        recommendation.setAcceptedResultId(resultId);
        recommendation.setAcceptedBy(actorId);
        recommendation.setAcceptedAt(now);
        recommendation.setUpdatedBy(actorId);
        int rows = recommendationMapper.updateById(recommendation);
        if (rows != 1) {
            throw DomainExceptions.ConcurrencyConflictException.versionConflict("推荐已被并发修改，请刷新后重试");
        }
    }


    AiRecommendationEntity requireUsableRecommendation(long id, long encounterId, String type) {
        AiRecommendationEntity entity = recommendationMapper.selectById(id);
        if (entity == null) {
            throw new DomainExceptions.ResourceNotFoundException("推荐不存在");
        }
        if (!Objects.equals(entity.getEncounterId(), encounterId) || !type.equals(entity.getRecommendationType())) {
            throw new DomainExceptions.StateConflictException("推荐不属于当前住院记录");
        }
        if (!"GENERATED".equals(entity.getStatus())) {
            throw new DomainExceptions.StateConflictException("推荐不可采纳");
        }
        if (entity.getExpiresAt() != null && !entity.getExpiresAt().isAfter(utcNow())) {
            throw new DomainExceptions.StateConflictException("推荐已过期");
        }
        return entity;
    }

}
