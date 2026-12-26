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
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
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
            bed.setBedType("STANDARD");
            bed.setStatus("AVAILABLE");
            bed.setAddedBed(0);
            bed.setLocked(0);
            bedMapper.insert(bed);
        }
    }

    private void template(String code, String recordType, String name) {
        EmrTemplateEntity existing = emrTemplateMapper.selectOne(new LambdaQueryWrapper<EmrTemplateEntity>()
                .eq(EmrTemplateEntity::getCode, code)
                .eq(EmrTemplateEntity::getTemplateVersion, "1.0"));
        if (existing != null) {
            return;
        }
        ObjectNode schema = objectMapper.createObjectNode();
        schema.putArray("sections").addObject().put("code", "chiefComplaint").put("required", true);
        EmrTemplateEntity entity = new EmrTemplateEntity();
        entity.setVersion(0);
        entity.setCode(code);
        entity.setRecordType(recordType);
        entity.setName(name);
        entity.setTemplateVersion("1.0");
        entity.setSectionSchemaJson(schema.toString());
        entity.setDefaultContentJson("{}");
        entity.setStatus("ACTIVE");
        entity.setEffectiveFrom(LocalDate.of(2026, 12, 20));
        emrTemplateMapper.insert(entity);
    }

    private void outpatientTemplate(String code, String recordType, String name) {
        EmrTemplateEntity existing = emrTemplateMapper.selectOne(new LambdaQueryWrapper<EmrTemplateEntity>()
                .eq(EmrTemplateEntity::getCode, code)
                .eq(EmrTemplateEntity::getTemplateVersion, "1.0"));
        if (existing != null) {
            return;
        }
        ObjectNode schema = objectMapper.createObjectNode();
        var sections = schema.putArray("sections");
        sections.addObject().put("code", "chiefComplaint").put("title", "主诉").put("required", true);
        sections.addObject().put("code", "presentIllness").put("title", "现病史").put("required", true);
        sections.addObject().put("code", "pastHistory").put("title", "既往史").put("required", false);
        sections.addObject().put("code", "physicalExam").put("title", "体格检查").put("required", false);
        sections.addObject().put("code", "diagnosis").put("title", "初步诊断").put("required", true);
        sections.addObject().put("code", "treatmentPlan").put("title", "处理计划").put("required", false);
        EmrTemplateEntity entity = new EmrTemplateEntity();
        entity.setVersion(0);
        entity.setCode(code);
        entity.setRecordType(recordType);
        entity.setName(name);
        entity.setTemplateVersion("1.0");
        entity.setSectionSchemaJson(schema.toString());
        entity.setDefaultContentJson("{}");
        entity.setStatus("ACTIVE");
        entity.setEffectiveFrom(LocalDate.of(2026, 12, 20));
        emrTemplateMapper.insert(entity);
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
