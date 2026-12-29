package com.carelink.inpatient.infrastructure.config;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.carelink.inpatient.infrastructure.persistence.entity.BedEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.CareLevelEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.ClinicalPathwayEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrTemplateEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.PathwayItemEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.RoomEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.RoomTypeEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.WardEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.BedMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.CareLevelMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.ClinicalPathwayMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrTemplateMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.PathwayItemMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.RoomMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.RoomTypeMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.WardMapper;
import com.carelink.inpatient.infrastructure.persistence.type.JsonDocumentTypeHandler;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.sql.PreparedStatement;
import java.time.LocalDate;
import java.util.List;

/**
 * 演示基础数据。Bean 始终存在，供测试直接调用 {@link #seed()}。
 * 进程启动只在 carelink.seed.enabled=true 时写入，默认关闭。
 */
@Component
public class DemoSeedRunner implements ApplicationRunner {

    private final boolean enabled;
    private final RoomTypeMapper roomTypeMapper;
    private final CareLevelMapper careLevelMapper;
    private final WardMapper wardMapper;
    private final RoomMapper roomMapper;
    private final BedMapper bedMapper;
    private final EmrTemplateMapper emrTemplateMapper;
    private final ClinicalPathwayMapper pathwayMapper;
    private final PathwayItemMapper pathwayItemMapper;
    private final ObjectMapper objectMapper;
    private final JdbcTemplate jdbcTemplate;
    private final ObjectProvider<DemoSeedRunner> self;

    public DemoSeedRunner(
            @Value("${carelink.seed.enabled:false}") boolean enabled,
            RoomTypeMapper roomTypeMapper,
            CareLevelMapper careLevelMapper,
            WardMapper wardMapper,
            RoomMapper roomMapper,
            BedMapper bedMapper,
            EmrTemplateMapper emrTemplateMapper,
            ClinicalPathwayMapper pathwayMapper,
            PathwayItemMapper pathwayItemMapper,
            ObjectMapper objectMapper,
            JdbcTemplate jdbcTemplate,
            ObjectProvider<DemoSeedRunner> self
    ) {
        this.enabled = enabled;
        this.roomTypeMapper = roomTypeMapper;
        this.careLevelMapper = careLevelMapper;
        this.wardMapper = wardMapper;
        this.roomMapper = roomMapper;
        this.bedMapper = bedMapper;
        this.emrTemplateMapper = emrTemplateMapper;
        this.pathwayMapper = pathwayMapper;
        this.pathwayItemMapper = pathwayItemMapper;
        this.objectMapper = objectMapper;
        this.jdbcTemplate = jdbcTemplate;
        this.self = self;
    }

    @Override
    public void run(ApplicationArguments args) {
        if (enabled) {
            self.getObject().seed();
        }
    }

    @Transactional
    public void seed() {
        RoomTypeEntity single = roomType("SINGLE", "单人间", 1, "200.00", 1);
        RoomTypeEntity twin = roomType("DOUBLE", "双人间", 2, "120.00", 2);
        roomType("TRIPLE", "三人间", 3, "80.00", 3);

        careLevel("SPECIAL", "特级护理", 1, "180.00", 1);
        careLevel("LEVEL_1", "一级护理", 2, "80.00", 2);
        careLevel("LEVEL_2", "二级护理", 3, "40.00", 3);
        careLevel("LEVEL_3", "三级护理", 4, "20.00", 4);

        WardEntity cardio = ward("W01", "心内科一病区", 1001L, "住院部5楼东");
        WardEntity respiratory = ward("W02", "呼吸内科一病区", 1002L, "住院部3楼西");
        if (cardio != null && twin != null) {
            roomWithBeds(cardio, twin, "501", "5F", List.of("501-01", "501-02"));
        }
        if (cardio != null && single != null) {
            roomWithBeds(cardio, single, "502", "5F", List.of("502-01"));
        }
        if (respiratory != null && single != null) {
            roomWithBeds(respiratory, single, "301", "3F", List.of("301-01"));
        }

        template("TPL_ADMISSION", "ADMISSION", "标准入院记录");
        template("TPL_FIRST_COURSE", "FIRST_COURSE", "首次病程记录");
        template("TPL_DAILY_COURSE", "DAILY_COURSE", "日常病程记录");
        template("TPL_DISCHARGE", "DISCHARGE", "出院小结");
        outpatientTemplate("TPL_OUTPATIENT_INITIAL", "OUTPATIENT_INITIAL", "门诊初诊病历");
        outpatientTemplate("TPL_OUTPATIENT_FOLLOWUP", "OUTPATIENT_FOLLOWUP", "门诊复诊病历");

        pathway("CP_CAP", "社区获得性肺炎路径", 1002L, "J18.9", "社区获得性肺炎", List.of(
                item("LAB", "血常规与CRP", 0, 6, true, 1),
                item("EXAM", "胸部影像", 24, 48, false, 2)
        ));
        pathway("CP_ACS", "急性冠脉综合征路径", 1001L, "I24.9", "急性冠脉综合征", List.of(
                item("ORDER", "心电监护", 0, 1, true, 1),
                item("MONITORING", "心肌标志物复查", 6, 12, true, 2)
        ));
    }

    private RoomTypeEntity roomType(String code, String name, int bedCount, String fee, int sortNo) {
        RoomTypeEntity existing = roomTypeMapper.selectOne(new LambdaQueryWrapper<RoomTypeEntity>()
                .eq(RoomTypeEntity::getTypeCode, code));
        if (existing != null) {
            return existing;
        }
        RoomTypeEntity entity = new RoomTypeEntity();
        entity.setVersion(0);
        entity.setTypeCode(code);
        entity.setTypeName(name);
        entity.setBedCount(bedCount);
        entity.setDailyFee(new BigDecimal(fee));
        entity.setStatus("ACTIVE");
        entity.setSortNo(sortNo);
        roomTypeMapper.insert(entity);
        return entity;
    }

    private void careLevel(String code, String name, int order, String fee, int sortNo) {
        CareLevelEntity existing = careLevelMapper.selectOne(new LambdaQueryWrapper<CareLevelEntity>()
                .eq(CareLevelEntity::getLevelCode, code));
        if (existing != null) {
            return;
        }
        CareLevelEntity entity = new CareLevelEntity();
        entity.setVersion(0);
        entity.setLevelCode(code);
        entity.setLevelName(name);
        entity.setLevelOrder(order);
        entity.setDailyFee(new BigDecimal(fee));
        entity.setStatus("ACTIVE");
        entity.setSortNo(sortNo);
        careLevelMapper.insert(entity);
    }

    private WardEntity ward(String code, String name, long departmentId, String location) {
        WardEntity existing = wardMapper.selectOne(new LambdaQueryWrapper<WardEntity>().eq(WardEntity::getWardCode, code));
        if (existing != null) {
            return existing;
        }
        WardEntity entity = new WardEntity();
        entity.setVersion(0);
        entity.setWardCode(code);
        entity.setWardName(name);
        entity.setDepartmentId(departmentId);
        entity.setLocation(location);
        entity.setGenderPolicy("MIXED");
        entity.setIsolationSupported(1);
        entity.setStatus("ACTIVE");
        entity.setSortNo(0);
        wardMapper.insert(entity);
        return entity;
    }

    private void roomWithBeds(WardEntity ward, RoomTypeEntity roomType, String roomNo, String floor, List<String> bedCodes) {
        RoomEntity room = roomMapper.selectOne(new LambdaQueryWrapper<RoomEntity>()
                .eq(RoomEntity::getWardId, ward.getId())
                .eq(RoomEntity::getRoomNo, roomNo));
        if (room == null) {
            room = new RoomEntity();
            room.setVersion(0);
            room.setWardId(ward.getId());
            room.setRoomNo(roomNo);
            room.setRoomTypeId(roomType.getId());
            room.setFloorNo(floor);
            room.setGenderRestriction("MIXED");
            room.setIsolationLevel("NONE");
            room.setStatus("ACTIVE");
            roomMapper.insert(room);
        }
        for (String bedCode : bedCodes) {
            BedEntity existing = bedMapper.selectOne(new LambdaQueryWrapper<BedEntity>()
                    .eq(BedEntity::getRoomId, room.getId())
                    .eq(BedEntity::getBedNo, bedCode));
            if (existing != null) {
                continue;
            }
            BedEntity bed = new BedEntity();
            bed.setVersion(0);
            bed.setWardId(ward.getId());
            bed.setRoomId(room.getId());
            bed.setBedNo(bedCode);
            bed.setBedNoSortKey(com.carelink.inpatient.domain.service.NaturalOrderKey.sortKey(bedCode));
            bed.setBedType("STANDARD");
            bed.setStatus("AVAILABLE");
            bed.setAddedBed(0);
            bed.setLocked(0);
            bedMapper.insert(bed);
        }
    }

    private record TemplateSection(String code, String title, boolean required) {
    }

    private List<TemplateSection> inpatientTemplateSections(String recordType) {
        String type = recordType == null ? "" : recordType.trim().toUpperCase(java.util.Locale.ROOT);
        return switch (type) {
            case "FIRST_COURSE", "DAILY_COURSE" -> List.of(
                    new TemplateSection("chiefComplaint", "病情变化", true),
                    new TemplateSection("presentIllness", "病情变化经过", false),
                    new TemplateSection("physicalExam", "体格检查", false),
                    new TemplateSection("diagnosis", "目前诊断", false),
                    new TemplateSection("treatmentPlan", "处理计划", false)
            );
            case "DISCHARGE" -> List.of(
                    new TemplateSection("chiefComplaint", "入院情况", true),
                    new TemplateSection("presentIllness", "诊疗经过", false),
                    new TemplateSection("diagnosis", "出院诊断", false),
                    new TemplateSection("treatmentPlan", "出院医嘱与随访", false)
            );
            default -> List.of(
                    new TemplateSection("chiefComplaint", "主诉", true),
                    new TemplateSection("presentIllness", "现病史", false),
                    new TemplateSection("pastHistory", "既往史", false),
                    new TemplateSection("physicalExam", "体格检查", false),
                    new TemplateSection("diagnosis", "初步诊断", false),
                    new TemplateSection("treatmentPlan", "处理计划", false)
            );
        };
    }

    private List<TemplateSection> outpatientTemplateSections() {
        return List.of(
                new TemplateSection("chiefComplaint", "主诉", true),
                new TemplateSection("presentIllness", "现病史", true),
                new TemplateSection("pastHistory", "既往史", false),
                new TemplateSection("physicalExam", "体格检查", false),
                new TemplateSection("auxiliaryExam", "辅助检查", false),
                new TemplateSection("diagnosis", "初步诊断", true),
                new TemplateSection("treatmentPlan", "处理计划", false)
        );
    }

    private String sectionSchemaJson(List<TemplateSection> sections) {
        ObjectNode schema = objectMapper.createObjectNode();
        var array = schema.putArray("sections");
        for (TemplateSection section : sections) {
            array.addObject()
                    .put("code", section.code())
                    .put("title", section.title())
                    .put("required", section.required());
        }
        return schema.toString();
    }

    private String defaultContentJson(List<TemplateSection> sections) {
        ObjectNode content = objectMapper.createObjectNode();
        var array = content.putArray("sections");
        for (TemplateSection section : sections) {
            ObjectNode node = array.addObject();
            node.put("code", section.code());
            node.put("title", section.title());
            node.put("content", "");
            node.putObject("fields");
        }
        return content.toString();
    }

    private boolean schemaNeedsChineseTitleRepair(String raw) {
        try {
            JsonNode root = objectMapper.readTree(raw == null ? "" : raw);
            JsonNode sections = root == null ? null : root.get("sections");
            if (sections == null || !sections.isArray() || sections.isEmpty()) {
                return true;
            }
            for (JsonNode node : sections) {
                String sectionCode = node.path("code").asText("");
                String title = node.path("title").asText("").trim();
                if (title.isEmpty() || title.equals(sectionCode) || !title.matches(".*[\\u4e00-\\u9fa5].*")) {
                    return true;
                }
            }
            return false;
        } catch (Exception ex) {
            return true;
        }
    }

    private boolean defaultContentEmpty(String raw) {
        if (raw == null) {
            return true;
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty() || "{}".equals(trimmed)) {
            return true;
        }
        try {
            JsonNode root = objectMapper.readTree(trimmed);
            JsonNode sections = root == null ? null : root.get("sections");
            return sections == null || !sections.isArray() || sections.isEmpty();
        } catch (Exception ex) {
            return true;
        }
    }

    private void writeTemplateJson(long templateId, String schemaJson, String defaultJson) {
        jdbcTemplate.update(connection -> {
            PreparedStatement ps = connection.prepareStatement(
                    "UPDATE emr_template SET section_schema_json = ?, default_content_json = ? WHERE id = ?");
            JsonDocumentTypeHandler handler = new JsonDocumentTypeHandler();
            handler.setNonNullParameter(ps, 1, schemaJson, null);
            handler.setNonNullParameter(ps, 2, defaultJson, null);
            ps.setLong(3, templateId);
            return ps;
        });
    }

    private void template(String code, String recordType, String name) {
        List<TemplateSection> sections = inpatientTemplateSections(recordType);
        String schemaJson = sectionSchemaJson(sections);
        String defaultJson = defaultContentJson(sections);
        EmrTemplateEntity existing = emrTemplateMapper.selectOne(new LambdaQueryWrapper<EmrTemplateEntity>()
                .eq(EmrTemplateEntity::getCode, code)
                .eq(EmrTemplateEntity::getTemplateVersion, "1.0"));
        if (existing != null) {
            boolean schemaChanged = schemaNeedsChineseTitleRepair(existing.getSectionSchemaJson());
            boolean defaultChanged = defaultContentEmpty(existing.getDefaultContentJson());
            if (schemaChanged || defaultChanged) {
                writeTemplateJson(
                        existing.getId(),
                        schemaChanged ? schemaJson : existing.getSectionSchemaJson(),
                        defaultChanged ? defaultJson : existing.getDefaultContentJson()
                );
            }
            return;
        }
        EmrTemplateEntity entity = new EmrTemplateEntity();
        entity.setVersion(0);
        entity.setCode(code);
        entity.setRecordType(recordType);
        entity.setName(name);
        entity.setTemplateVersion("1.0");
        entity.setSectionSchemaJson(schemaJson);
        entity.setDefaultContentJson(defaultJson);
        entity.setStatus("ACTIVE");
        entity.setEffectiveFrom(LocalDate.of(2026, 12, 20));
        emrTemplateMapper.insert(entity);
        writeTemplateJson(entity.getId(), schemaJson, defaultJson);
    }

    private void outpatientTemplate(String code, String recordType, String name) {
        List<TemplateSection> sections = outpatientTemplateSections();
        String schemaJson = sectionSchemaJson(sections);
        String defaultJson = defaultContentJson(sections);
        EmrTemplateEntity existing = emrTemplateMapper.selectOne(new LambdaQueryWrapper<EmrTemplateEntity>()
                .eq(EmrTemplateEntity::getCode, code)
                .eq(EmrTemplateEntity::getTemplateVersion, "1.0"));
        if (existing != null) {
            boolean schemaChanged = schemaNeedsChineseTitleRepair(existing.getSectionSchemaJson());
            boolean defaultChanged = defaultContentEmpty(existing.getDefaultContentJson());
            if (schemaChanged || defaultChanged) {
                writeTemplateJson(
                        existing.getId(),
                        schemaChanged ? schemaJson : existing.getSectionSchemaJson(),
                        defaultChanged ? defaultJson : existing.getDefaultContentJson()
                );
            }
            return;
        }
        EmrTemplateEntity entity = new EmrTemplateEntity();
        entity.setVersion(0);
        entity.setCode(code);
        entity.setRecordType(recordType);
        entity.setName(name);
        entity.setTemplateVersion("1.0");
        entity.setSectionSchemaJson(schemaJson);
        entity.setDefaultContentJson(defaultJson);
        entity.setStatus("ACTIVE");
        entity.setEffectiveFrom(LocalDate.of(2026, 12, 20));
        emrTemplateMapper.insert(entity);
        writeTemplateJson(entity.getId(), schemaJson, defaultJson);
    }

    private void pathway(String code, String name, long departmentId, String diagnosisCode, String diagnosisName, List<PathwayItemEntity> items) {
        ClinicalPathwayEntity existing = pathwayMapper.selectOne(new LambdaQueryWrapper<ClinicalPathwayEntity>()
                .in(ClinicalPathwayEntity::getCode, code, "CP_CAP".equals(code) ? "CP_DEMO_CAP" : code)
                .eq(ClinicalPathwayEntity::getPathwayVersion, "1.0")
                .last("LIMIT 1"));
        if (existing != null) {
            // 旧编码行迁移为真实编码，不重复建路径
            if (!code.equals(existing.getCode())) {
                existing.setCode(code);
                pathwayMapper.updateById(existing);
            }
            return;
        }
        ClinicalPathwayEntity entity = new ClinicalPathwayEntity();
        entity.setVersion(0);
        entity.setCode(code);
        entity.setName(name);
        entity.setDepartmentId(departmentId);
        entity.setDiagnosisCode(diagnosisCode);
        entity.setDiagnosisName(diagnosisName);
        entity.setPathwayVersion("1.0");
        entity.setStatus("ACTIVE");
        entity.setEffectiveFrom(LocalDate.of(2026, 12, 20));
        pathwayMapper.insert(entity);
        for (PathwayItemEntity item : items) {
            item.setVersion(0);
            item.setPathwayId(entity.getId());
            pathwayItemMapper.insert(item);
        }
    }

    private static PathwayItemEntity item(String category, String title, int offsetHours, int dueOffsetHours, boolean required, int sortNo) {
        PathwayItemEntity entity = new PathwayItemEntity();
        entity.setCategory(category);
        entity.setTitle(title);
        entity.setOffsetHours(offsetHours);
        entity.setDueOffsetHours(dueOffsetHours);
        entity.setRequiredFlag(required ? 1 : 0);
        entity.setSortNo(sortNo);
        return entity;
    }
}
