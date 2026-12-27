package com.carelink.inpatient.application.config;

import com.carelink.inpatient.application.common.PersistenceFailures;

import com.carelink.inpatient.application.common.ConfigJson;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.carelink.inpatient.application.config.ConfigModels.CareLevelCommand;
import com.carelink.inpatient.application.config.ConfigModels.CareLevelView;
import com.carelink.inpatient.application.config.ConfigModels.ClinicalPathwayCommand;
import com.carelink.inpatient.application.config.ConfigModels.ClinicalPathwayView;
import com.carelink.inpatient.application.config.ConfigModels.EmrTemplateCommand;
import com.carelink.inpatient.application.config.ConfigModels.EmrTemplateView;
import com.carelink.inpatient.application.config.ConfigModels.PathwayItemCommand;
import com.carelink.inpatient.application.config.ConfigModels.PathwayItemView;
import com.carelink.inpatient.application.config.ConfigModels.RoomTypeCommand;
import com.carelink.inpatient.application.config.ConfigModels.RoomTypeView;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.idempotency.IdempotencyGuard;
import com.carelink.inpatient.application.port.StaffPort;
import com.carelink.inpatient.infrastructure.persistence.entity.CareLevelEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.ClinicalPathwayEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrTemplateEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.PathwayItemEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.RoomTypeEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.CareLevelMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.ClinicalPathwayMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrTemplateMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.PathwayItemMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.RoomTypeMapper;
import com.carelink.inpatient.infrastructure.security.ActorContext;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Collectors;

@Service
public class DictionaryConfigService {

    static final Set<String> ACTIVE_STATUS = Set.of("ACTIVE", "INACTIVE");
    static final Set<String> TEMPLATE_STATUS = Set.of("DRAFT", "ACTIVE", "DISABLED");
    static final Set<String> RECORD_TYPES = Set.of(
            "ADMISSION", "FIRST_COURSE", "WARD_ROUND", "DAILY_COURSE", "RESCUE", "DISCHARGE", "SUMMARY",
            "OUTPATIENT_INITIAL", "OUTPATIENT_FOLLOWUP", "EMERGENCY_NOTE");
    static final Set<String> PATHWAY_STATUS = Set.of("DRAFT", "ACTIVE", "INACTIVE");
    static final Set<String> ITEM_CATEGORIES = Set.of(
            "ORDER", "LAB", "EXAM", "NURSING", "MONITORING", "EDUCATION", "DISCHARGE_CRITERIA");

    private final RoomTypeMapper roomTypeMapper;
    private final CareLevelMapper careLevelMapper;
    private final EmrTemplateMapper emrTemplateMapper;
    private final ClinicalPathwayMapper pathwayMapper;
    private final PathwayItemMapper pathwayItemMapper;
    private final StaffPort staffPort;
    private final IdempotencyGuard idempotencyGuard;
    private final ObjectMapper objectMapper;
    private final TransactionTemplate transactionTemplate;

    public DictionaryConfigService(
            RoomTypeMapper roomTypeMapper,
            CareLevelMapper careLevelMapper,
            EmrTemplateMapper emrTemplateMapper,
            ClinicalPathwayMapper pathwayMapper,
            PathwayItemMapper pathwayItemMapper,
            StaffPort staffPort,
            IdempotencyGuard idempotencyGuard,
            ObjectMapper objectMapper,
            PlatformTransactionManager transactionManager
    ) {
        this.roomTypeMapper = roomTypeMapper;
        this.careLevelMapper = careLevelMapper;
        this.emrTemplateMapper = emrTemplateMapper;
        this.pathwayMapper = pathwayMapper;
        this.pathwayItemMapper = pathwayItemMapper;
        this.staffPort = staffPort;
        this.idempotencyGuard = idempotencyGuard;
        this.objectMapper = objectMapper;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
    }

    public List<RoomTypeView> listRoomTypes() {
        ActorContext.requireStaff();
        return roomTypeMapper.selectList(new LambdaQueryWrapper<RoomTypeEntity>()
                        .orderByAsc(RoomTypeEntity::getSortNo)
                        .orderByAsc(RoomTypeEntity::getId))
                .stream()
                .map(this::toRoomType)
                .toList();
    }

    public RoomTypeView createRoomType(String idempotencyKey, RoomTypeCommand command) {
        AuthenticatedActor actor = ActorContext.requireRole(RoleCode.ADMIN);
        validateRoomType(command);
        return idempotencyGuard.execute(actor.userId(), "I-08:" + command.typeCode(), idempotencyKey, ConfigChecks.canonical(objectMapper, command),
                () -> {
                    ensureRoomTypeCode(command.typeCode(), null);
                    return write(() -> insertRoomType(actor, command));
                });
    }

    public RoomTypeView updateRoomType(String roomTypeId, String idempotencyKey, RoomTypeCommand command) {
        AuthenticatedActor actor = ActorContext.requireRole(RoleCode.ADMIN);
        long id = ConfigChecks.requiredId(roomTypeId, "房型编号");
        validateRoomType(command);
        return idempotencyGuard.execute(actor.userId(), "I-09:" + id, idempotencyKey, ConfigChecks.canonical(objectMapper, command),
                () -> {
                    RoomTypeEntity entity = requireRoomType(id);
                    ensureRoomTypeCode(command.typeCode(), id);
                    return write(() -> updateRoomType(actor, entity, command));
                });
    }

    public List<CareLevelView> listCareLevels() {
        ActorContext.requireStaff();
        return careLevelMapper.selectList(new LambdaQueryWrapper<CareLevelEntity>()
                        .orderByAsc(CareLevelEntity::getLevelOrder)
                        .orderByAsc(CareLevelEntity::getSortNo)
                        .orderByAsc(CareLevelEntity::getId))
                .stream()
                .map(this::toCareLevel)
                .toList();
    }

    public CareLevelView createCareLevel(String idempotencyKey, CareLevelCommand command) {
        AuthenticatedActor actor = ActorContext.requireRole(RoleCode.ADMIN);
        validateCareLevel(command);
        return idempotencyGuard.execute(actor.userId(), "I-11:" + command.levelCode(), idempotencyKey, ConfigChecks.canonical(objectMapper, command),
                () -> {
                    ensureCareLevelCode(command.levelCode(), null);
                    return write(() -> insertCareLevel(actor, command));
                });
    }

    public CareLevelView updateCareLevel(String careLevelId, String idempotencyKey, CareLevelCommand command) {
        AuthenticatedActor actor = ActorContext.requireRole(RoleCode.ADMIN);
        long id = ConfigChecks.requiredId(careLevelId, "护理级别编号");
        validateCareLevel(command);
        return idempotencyGuard.execute(actor.userId(), "I-12:" + id, idempotencyKey, ConfigChecks.canonical(objectMapper, command),
                () -> {
                    CareLevelEntity entity = requireCareLevel(id);
                    ensureCareLevelCode(command.levelCode(), id);
                    return write(() -> updateCareLevel(actor, entity, command));
                });
    }

    public List<EmrTemplateView> listTemplates(String recordType, String status) {
        ActorContext.requireStaff();
        LambdaQueryWrapper<EmrTemplateEntity> query = new LambdaQueryWrapper<EmrTemplateEntity>()
                .orderByAsc(EmrTemplateEntity::getCode)
                .orderByAsc(EmrTemplateEntity::getId);
        if (recordType != null && !recordType.isBlank()) {
            query.eq(EmrTemplateEntity::getRecordType, recordType.trim());
        }
        if (status != null && !status.isBlank()) {
            query.eq(EmrTemplateEntity::getStatus, status.trim());
        }
        return emrTemplateMapper.selectList(query).stream().map(this::toTemplate).toList();
    }

    public EmrTemplateView createTemplate(String idempotencyKey, EmrTemplateCommand command) {
        AuthenticatedActor actor = ActorContext.requireRole(RoleCode.ADMIN);
        validateTemplate(command);
        return idempotencyGuard.execute(actor.userId(), "I-02:" + command.code() + ":" + command.templateVersion(), idempotencyKey, ConfigChecks.canonical(objectMapper, command),
                () -> {
                    ensureTemplateCode(command.code(), command.templateVersion(), null);
                    return write(() -> insertTemplate(actor, command));
                });
    }

    public EmrTemplateView updateTemplate(String templateId, String idempotencyKey, EmrTemplateCommand command) {
        AuthenticatedActor actor = ActorContext.requireRole(RoleCode.ADMIN);
        long id = ConfigChecks.requiredId(templateId, "模板编号");
        validateTemplate(command);
        return idempotencyGuard.execute(actor.userId(), "I-03:" + id, idempotencyKey, ConfigChecks.canonical(objectMapper, command),
                () -> {
                    EmrTemplateEntity entity = requireTemplate(id);
                    ensureTemplateCode(command.code(), command.templateVersion(), id);
                    return write(() -> updateTemplate(actor, entity, command));
                });
    }

    public List<ClinicalPathwayView> listPathways(String diagnosisCode, String status) {
        ActorContext.requireStaff();
        LambdaQueryWrapper<ClinicalPathwayEntity> query = new LambdaQueryWrapper<ClinicalPathwayEntity>()
                .orderByAsc(ClinicalPathwayEntity::getCode)
                .orderByAsc(ClinicalPathwayEntity::getId);
        if (diagnosisCode != null && !diagnosisCode.isBlank()) {
            query.eq(ClinicalPathwayEntity::getDiagnosisCode, diagnosisCode.trim());
        }
        if (status != null && !status.isBlank()) {
            query.eq(ClinicalPathwayEntity::getStatus, status.trim());
        }
        List<ClinicalPathwayEntity> rows = pathwayMapper.selectList(query);
        Map<Long, List<PathwayItemEntity>> items = loadItems(rows);
        return rows.stream().map(row -> toPathway(row, items.getOrDefault(row.getId(), List.of()))).toList();
    }

    public ClinicalPathwayView createPathway(String idempotencyKey, ClinicalPathwayCommand command) {
        AuthenticatedActor actor = ActorContext.requireRole(RoleCode.ADMIN);
        validatePathway(command);
        return idempotencyGuard.execute(actor.userId(), "I-05:" + command.code() + ":" + command.pathwayVersion(), idempotencyKey, ConfigChecks.canonical(objectMapper, command),
                () -> {
                    requirePathwayDepartment(command);
                    ensurePathwayCode(command.code(), command.pathwayVersion(), null);
                    return write(() -> insertPathway(actor, command));
                });
    }

    public ClinicalPathwayView updatePathway(String pathwayId, String idempotencyKey, ClinicalPathwayCommand command) {
        AuthenticatedActor actor = ActorContext.requireRole(RoleCode.ADMIN);
        long id = ConfigChecks.requiredId(pathwayId, "路径编号");
        validatePathway(command);
        return idempotencyGuard.execute(actor.userId(), "I-06:" + id, idempotencyKey, ConfigChecks.canonical(objectMapper, command),
                () -> {
                    requirePathwayDepartment(command);
                    ClinicalPathwayEntity entity = requirePathway(id);
                    ensurePathwayCode(command.code(), command.pathwayVersion(), id);
                    return write(() -> updatePathway(actor, entity, command));
                });
    }

    private RoomTypeView insertRoomType(AuthenticatedActor actor, RoomTypeCommand command) {
        RoomTypeEntity entity = new RoomTypeEntity();
        entity.setVersion(0);
        entity.setCreatedBy(ConfigChecks.actorId(actor));
        copyRoomType(entity, actor, command);
        PersistenceFailures.insert(() -> roomTypeMapper.insert(entity), "房型编码已存在");
        return toRoomType(entity);
    }

    private RoomTypeView updateRoomType(AuthenticatedActor actor, RoomTypeEntity entity, RoomTypeCommand command) {
        copyRoomType(entity, actor, command);
        PersistenceFailures.update(() -> roomTypeMapper.updateById(entity), "房型编码已存在");
        return toRoomType(roomTypeMapper.selectById(entity.getId()));
    }

    private void copyRoomType(RoomTypeEntity entity, AuthenticatedActor actor, RoomTypeCommand command) {
        entity.setTypeCode(command.typeCode().trim());
        entity.setTypeName(command.typeName().trim());
        entity.setBedCount(command.bedCount());
        entity.setDailyFee(ConfigChecks.money(command.dailyFee(), "床位日费用"));
        entity.setDescription(ConfigChecks.optional(command.description()));
        entity.setStatus(command.status().trim());
        entity.setSortNo(ConfigChecks.sortNo(command.sortNo()));
        entity.setUpdatedBy(ConfigChecks.actorId(actor));
    }

    private CareLevelView insertCareLevel(AuthenticatedActor actor, CareLevelCommand command) {
        CareLevelEntity entity = new CareLevelEntity();
        entity.setVersion(0);
        entity.setCreatedBy(ConfigChecks.actorId(actor));
        copyCareLevel(entity, actor, command);
        PersistenceFailures.insert(() -> careLevelMapper.insert(entity), "护理级别编码已存在");
        return toCareLevel(entity);
    }

    private CareLevelView updateCareLevel(AuthenticatedActor actor, CareLevelEntity entity, CareLevelCommand command) {
        copyCareLevel(entity, actor, command);
        PersistenceFailures.update(() -> careLevelMapper.updateById(entity), "护理级别编码已存在");
        return toCareLevel(careLevelMapper.selectById(entity.getId()));
    }

    private void copyCareLevel(CareLevelEntity entity, AuthenticatedActor actor, CareLevelCommand command) {
        entity.setLevelCode(command.levelCode().trim());
        entity.setLevelName(command.levelName().trim());
        entity.setLevelOrder(command.levelOrder());
        entity.setDailyFee(ConfigChecks.money(command.dailyFee(), "护理日费用"));
        entity.setDescription(ConfigChecks.optional(command.description()));
        entity.setStatus(command.status().trim());
        entity.setSortNo(ConfigChecks.sortNo(command.sortNo()));
        entity.setUpdatedBy(ConfigChecks.actorId(actor));
    }

    private EmrTemplateView insertTemplate(AuthenticatedActor actor, EmrTemplateCommand command) {
        EmrTemplateEntity entity = new EmrTemplateEntity();
        entity.setVersion(0);
        entity.setCreatedBy(ConfigChecks.actorId(actor));
        copyTemplate(entity, actor, command);
        PersistenceFailures.insert(() -> emrTemplateMapper.insert(entity), "模板编码与版本已存在");
        return toTemplate(emrTemplateMapper.selectById(entity.getId()));
    }

    private EmrTemplateView updateTemplate(AuthenticatedActor actor, EmrTemplateEntity entity, EmrTemplateCommand command) {
        copyTemplate(entity, actor, command);
        PersistenceFailures.update(() -> emrTemplateMapper.updateById(entity), "模板编码与版本已存在");
        return toTemplate(emrTemplateMapper.selectById(entity.getId()));
    }

    private void copyTemplate(EmrTemplateEntity entity, AuthenticatedActor actor, EmrTemplateCommand command) {
        entity.setCode(command.code().trim());
        entity.setRecordType(command.recordType().trim());
        entity.setName(command.name().trim());
        entity.setTemplateVersion(command.templateVersion().trim());
        entity.setSectionSchemaJson(ConfigJson.write(objectMapper, command.sectionSchema()));
        entity.setPromptCode(ConfigChecks.optional(command.promptCode()));
        entity.setDefaultContentJson(ConfigJson.write(objectMapper, command.defaultContent()));
        entity.setStatus(command.status().trim());
        entity.setEffectiveFrom(command.effectiveFrom());
        entity.setDescription(ConfigChecks.optional(command.description()));
        entity.setUpdatedBy(ConfigChecks.actorId(actor));
    }

    private ClinicalPathwayView insertPathway(AuthenticatedActor actor, ClinicalPathwayCommand command) {
        ClinicalPathwayEntity entity = new ClinicalPathwayEntity();
        entity.setVersion(0);
        entity.setCreatedBy(ConfigChecks.actorId(actor));
        copyPathway(entity, actor, command);
        PersistenceFailures.insert(() -> pathwayMapper.insert(entity), "路径编码与版本已存在");
        replaceItems(actor, entity.getId(), command.items());
        return toPathway(pathwayMapper.selectById(entity.getId()), itemsOf(entity.getId()));
    }

    private ClinicalPathwayView updatePathway(AuthenticatedActor actor, ClinicalPathwayEntity entity, ClinicalPathwayCommand command) {
        copyPathway(entity, actor, command);
        PersistenceFailures.update(() -> pathwayMapper.updateById(entity), "路径编码与版本已存在");
        pathwayItemMapper.delete(new LambdaQueryWrapper<PathwayItemEntity>().eq(PathwayItemEntity::getPathwayId, entity.getId()));
        replaceItems(actor, entity.getId(), command.items());
        return toPathway(pathwayMapper.selectById(entity.getId()), itemsOf(entity.getId()));
    }

    private void copyPathway(ClinicalPathwayEntity entity, AuthenticatedActor actor, ClinicalPathwayCommand command) {
        entity.setCode(command.code().trim());
        entity.setName(command.name().trim());
        entity.setDepartmentId(ConfigChecks.optionalLongId(command.departmentId(), "科室编号"));
        entity.setDiagnosisCode(command.diagnosisCode().trim());
        entity.setDiagnosisName(ConfigChecks.optional(command.diagnosisName()));
        entity.setPathwayVersion(command.pathwayVersion().trim());
        entity.setStatus(command.status().trim());
        entity.setDescription(ConfigChecks.optional(command.description()));
        entity.setEffectiveFrom(command.effectiveFrom());
        entity.setEffectiveTo(command.effectiveTo());
        entity.setUpdatedBy(ConfigChecks.actorId(actor));
    }

    private void replaceItems(AuthenticatedActor actor, Long pathwayId, List<PathwayItemCommand> items) {
        for (PathwayItemCommand item : items) {
            PathwayItemEntity entity = new PathwayItemEntity();
            entity.setVersion(0);
            entity.setCreatedBy(ConfigChecks.actorId(actor));
            entity.setUpdatedBy(ConfigChecks.actorId(actor));
            entity.setPathwayId(pathwayId);
            entity.setCategory(item.category().trim());
            entity.setTitle(item.title().trim());
            entity.setDescription(ConfigChecks.optional(item.description()));
            entity.setOffsetHours(item.offsetHours());
            entity.setDueOffsetHours(item.dueOffsetHours());
            entity.setRequiredFlag(Boolean.TRUE.equals(item.required()) ? 1 : 0);
            entity.setConditionJson(ConfigJson.write(objectMapper, item.condition()));
            entity.setActionJson(ConfigJson.write(objectMapper, item.action()));
            entity.setSortNo(ConfigChecks.sortNo(item.sortNo()));
            PersistenceFailures.insert(() -> pathwayItemMapper.insert(entity), "路径项目保存冲突");
        }
    }

    private void validateRoomType(RoomTypeCommand command) {
        if (command == null) {
            throw new DomainExceptions.ValidationException("房型不能为空");
        }
        ConfigChecks.required(command.typeCode(), "房型编码");
        ConfigChecks.required(command.typeName(), "房型名称");
        ConfigChecks.atLeastOne(command.bedCount(), "床位数");
        ConfigChecks.money(command.dailyFee(), "床位日费用");
        ConfigChecks.oneOf(command.status(), ACTIVE_STATUS, "房型状态");
        ConfigChecks.sortNo(command.sortNo());
    }

    private void validateCareLevel(CareLevelCommand command) {
        if (command == null) {
            throw new DomainExceptions.ValidationException("护理级别不能为空");
        }
        ConfigChecks.required(command.levelCode(), "级别编码");
        ConfigChecks.required(command.levelName(), "级别名称");
        ConfigChecks.atLeastOne(command.levelOrder(), "级别顺序");
        ConfigChecks.money(command.dailyFee(), "护理日费用");
        ConfigChecks.oneOf(command.status(), ACTIVE_STATUS, "护理级别状态");
        ConfigChecks.sortNo(command.sortNo());
    }

    private void validateTemplate(EmrTemplateCommand command) {
        if (command == null) {
            throw new DomainExceptions.ValidationException("病历模板不能为空");
        }
        ConfigChecks.required(command.code(), "模板编码");
        ConfigChecks.oneOf(command.recordType(), RECORD_TYPES, "文书类型");
        ConfigChecks.required(command.name(), "模板名称");
        ConfigChecks.required(command.templateVersion(), "模板版本");
        if (command.sectionSchema() == null || !command.sectionSchema().isObject()) {
            throw new DomainExceptions.ValidationException("章节结构必须是 JSON 对象");
        }
        if (command.defaultContent() != null && !command.defaultContent().isObject() && !command.defaultContent().isNull()) {
            throw new DomainExceptions.ValidationException("默认内容必须是 JSON 对象");
        }
        ConfigChecks.oneOf(command.status(), TEMPLATE_STATUS, "模板状态");
    }

    private void validatePathway(ClinicalPathwayCommand command) {
        if (command == null) {
            throw new DomainExceptions.ValidationException("临床路径不能为空");
        }
        ConfigChecks.required(command.code(), "路径编码");
        ConfigChecks.required(command.name(), "路径名称");
        ConfigChecks.required(command.diagnosisCode(), "诊断编码");
        ConfigChecks.required(command.pathwayVersion(), "路径版本");
        ConfigChecks.oneOf(command.status(), PATHWAY_STATUS, "路径状态");
        if (command.departmentId() != null && !command.departmentId().isBlank()) {
            ConfigChecks.optionalLongId(command.departmentId(), "科室编号");
        }
        if (command.items() == null) {
            throw new DomainExceptions.ValidationException("路径项目不能为空");
        }
        for (PathwayItemCommand item : command.items()) {
            if (item == null) {
                throw new DomainExceptions.ValidationException("路径项目不能包含空行");
            }
            ConfigChecks.oneOf(item.category(), ITEM_CATEGORIES, "路径项目分类");
            ConfigChecks.required(item.title(), "路径项目标题");
            ConfigChecks.atLeastZero(item.offsetHours(), "偏移小时");
            if (item.dueOffsetHours() != null && item.dueOffsetHours() < 0) {
                throw new DomainExceptions.ValidationException("完成时限不能为负");
            }
            if (item.required() == null) {
                throw new DomainExceptions.ValidationException("路径项目必须标明是否必做");
            }
            ConfigChecks.sortNo(item.sortNo());
        }
    }

    private void requirePathwayDepartment(ClinicalPathwayCommand command) {
        if (command.departmentId() != null && !command.departmentId().isBlank()) {
            staffPort.getDepartment(command.departmentId().trim());
        }
    }

    private void ensureRoomTypeCode(String code, Long excludeId) {
        RoomTypeEntity existing = roomTypeMapper.selectOne(new LambdaQueryWrapper<RoomTypeEntity>()
                .eq(RoomTypeEntity::getTypeCode, code.trim()));
        if (existing != null && (excludeId == null || !existing.getId().equals(excludeId))) {
            throw new DomainExceptions.StateConflictException("房型编码已存在");
        }
    }

    private void ensureCareLevelCode(String code, Long excludeId) {
        CareLevelEntity existing = careLevelMapper.selectOne(new LambdaQueryWrapper<CareLevelEntity>()
                .eq(CareLevelEntity::getLevelCode, code.trim()));
        if (existing != null && (excludeId == null || !existing.getId().equals(excludeId))) {
            throw new DomainExceptions.StateConflictException("护理级别编码已存在");
        }
    }

    private void ensureTemplateCode(String code, String version, Long excludeId) {
        EmrTemplateEntity existing = emrTemplateMapper.selectOne(new LambdaQueryWrapper<EmrTemplateEntity>()
                .eq(EmrTemplateEntity::getCode, code.trim())
                .eq(EmrTemplateEntity::getTemplateVersion, version.trim()));
        if (existing != null && (excludeId == null || !existing.getId().equals(excludeId))) {
            throw new DomainExceptions.StateConflictException("模板编码与版本已存在");
        }
    }

    private void ensurePathwayCode(String code, String version, Long excludeId) {
        ClinicalPathwayEntity existing = pathwayMapper.selectOne(new LambdaQueryWrapper<ClinicalPathwayEntity>()
                .eq(ClinicalPathwayEntity::getCode, code.trim())
                .eq(ClinicalPathwayEntity::getPathwayVersion, version.trim()));
        if (existing != null && (excludeId == null || !existing.getId().equals(excludeId))) {
            throw new DomainExceptions.StateConflictException("路径编码与版本已存在");
        }
    }

    private RoomTypeEntity requireRoomType(long id) {
        RoomTypeEntity entity = roomTypeMapper.selectById(id);
        if (entity == null) {
            throw new DomainExceptions.ResourceNotFoundException("房型不存在");
        }
        return entity;
    }

    private CareLevelEntity requireCareLevel(long id) {
        CareLevelEntity entity = careLevelMapper.selectById(id);
        if (entity == null) {
            throw new DomainExceptions.ResourceNotFoundException("护理级别不存在");
        }
        return entity;
    }

    private EmrTemplateEntity requireTemplate(long id) {
        EmrTemplateEntity entity = emrTemplateMapper.selectById(id);
        if (entity == null) {
            throw new DomainExceptions.ResourceNotFoundException("病历模板不存在");
        }
        return entity;
    }

    private ClinicalPathwayEntity requirePathway(long id) {
        ClinicalPathwayEntity entity = pathwayMapper.selectById(id);
        if (entity == null) {
            throw new DomainExceptions.ResourceNotFoundException("临床路径不存在");
        }
        return entity;
    }

    private <T> T write(Supplier<T> action) {
        T result = transactionTemplate.execute(status -> action.get());
        if (result == null) {
            throw new IllegalStateException("写入事务没有返回结果");
        }
        return result;
    }

    private Map<Long, List<PathwayItemEntity>> loadItems(List<ClinicalPathwayEntity> rows) {
        if (rows.isEmpty()) {
            return Map.of();
        }
        List<Long> ids = rows.stream().map(ClinicalPathwayEntity::getId).toList();
        return pathwayItemMapper.selectList(new LambdaQueryWrapper<PathwayItemEntity>()
                        .in(PathwayItemEntity::getPathwayId, ids))
                .stream()
                .collect(Collectors.groupingBy(PathwayItemEntity::getPathwayId));
    }

    private List<PathwayItemEntity> itemsOf(Long pathwayId) {
        return pathwayItemMapper.selectList(new LambdaQueryWrapper<PathwayItemEntity>()
                .eq(PathwayItemEntity::getPathwayId, pathwayId));
    }

    private RoomTypeView toRoomType(RoomTypeEntity entity) {
        return new RoomTypeView(
                ConfigChecks.idText(entity.getId()),
                entity.getTypeCode(),
                entity.getTypeName(),
                entity.getBedCount() == null ? 0 : entity.getBedCount(),
                ConfigChecks.moneyView(entity.getDailyFee()),
                entity.getDescription(),
                entity.getStatus(),
                entity.getSortNo() == null ? 0 : entity.getSortNo()
        );
    }

    private CareLevelView toCareLevel(CareLevelEntity entity) {
        return new CareLevelView(
                ConfigChecks.idText(entity.getId()),
                entity.getLevelCode(),
                entity.getLevelName(),
                entity.getLevelOrder() == null ? 0 : entity.getLevelOrder(),
                ConfigChecks.moneyView(entity.getDailyFee()),
                entity.getDescription(),
                entity.getStatus(),
                entity.getSortNo() == null ? 0 : entity.getSortNo()
        );
    }

    private EmrTemplateView toTemplate(EmrTemplateEntity entity) {
        return new EmrTemplateView(
                ConfigChecks.idText(entity.getId()),
                entity.getCode(),
                entity.getRecordType(),
                entity.getName(),
                entity.getTemplateVersion(),
                ConfigJson.read(objectMapper, entity.getSectionSchemaJson()),
                entity.getPromptCode(),
                ConfigJson.read(objectMapper, entity.getDefaultContentJson()),
                entity.getStatus(),
                entity.getEffectiveFrom(),
                entity.getDescription(),
                ConfigChecks.utc(entity.getCreatedAt()),
                ConfigChecks.utc(entity.getUpdatedAt())
        );
    }

    private ClinicalPathwayView toPathway(ClinicalPathwayEntity entity, List<PathwayItemEntity> items) {
        List<PathwayItemView> views = new ArrayList<>();
        items.stream()
                .sorted(Comparator.comparing((PathwayItemEntity item) -> item.getSortNo() == null ? 0 : item.getSortNo())
                        .thenComparing(item -> item.getId() == null ? 0L : item.getId()))
                .forEach(item -> views.add(toItem(item)));
        return new ClinicalPathwayView(
                ConfigChecks.idText(entity.getId()),
                entity.getCode(),
                entity.getName(),
                ConfigChecks.idText(entity.getDepartmentId()),
                entity.getDiagnosisCode(),
                entity.getDiagnosisName(),
                entity.getPathwayVersion(),
                entity.getStatus(),
                entity.getDescription(),
                entity.getEffectiveFrom(),
                entity.getEffectiveTo(),
                List.copyOf(views)
        );
    }

    private PathwayItemView toItem(PathwayItemEntity entity) {
        JsonNode condition = ConfigJson.read(objectMapper, entity.getConditionJson());
        JsonNode action = ConfigJson.read(objectMapper, entity.getActionJson());
        return new PathwayItemView(
                ConfigChecks.idText(entity.getId()),
                entity.getCategory(),
                entity.getTitle(),
                entity.getDescription(),
                entity.getOffsetHours() == null ? 0 : entity.getOffsetHours(),
                entity.getDueOffsetHours(),
                ConfigChecks.flag(entity.getRequiredFlag()),
                condition,
                action,
                entity.getSortNo() == null ? 0 : entity.getSortNo()
        );
    }
}
