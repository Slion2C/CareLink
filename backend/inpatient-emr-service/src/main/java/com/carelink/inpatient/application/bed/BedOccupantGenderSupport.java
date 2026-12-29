package com.carelink.inpatient.application.bed;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.carelink.inpatient.application.port.PatientPort;
import com.carelink.inpatient.application.port.PatientPort.PatientAccessContext;
import com.carelink.inpatient.infrastructure.persistence.entity.BedEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientEncounterEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.RoomEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.WardEntity;
import com.carelink.inpatient.application.port.BedRepository;
import com.carelink.inpatient.application.port.InpatientEncounterRepository;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 同房占用性别与性别/隔离硬约束判定：批量取占用患者性别（避免逐床 N+1），
 * 供床位推荐评分与占床校验共用。从 BedRecommendationQueryService 抽出。
 */
final class BedOccupantGenderSupport {

    private final BedRepository bedRepository;
    private final InpatientEncounterRepository encounterRepository;
    private final PatientPort patientPort;

    BedOccupantGenderSupport(BedRepository bedRepository, InpatientEncounterRepository encounterRepository,
            PatientPort patientPort) {
        this.bedRepository = bedRepository;
        this.encounterRepository = encounterRepository;
        this.patientPort = patientPort;
    }

    Map<Long, String> occupantGenderByRoom(Long currentEncounterId) {
        List<BedEntity> occupied = bedRepository.selectList(new LambdaQueryWrapper<BedEntity>()
                .isNotNull(BedEntity::getCurrentEncounterId)
                .ne(currentEncounterId != null, BedEntity::getCurrentEncounterId, currentEncounterId));
        if (occupied.isEmpty()) {
            return Map.of();
        }
        // 批量取占用住院记录与患者性别，避免逐床查 encounter、逐患者 Feign 的 N+1。
        List<Long> encounterIds = occupied.stream()
                .map(BedEntity::getCurrentEncounterId)
                .filter(Objects::nonNull)
                .distinct()
                .toList();
        Map<Long, InpatientEncounterEntity> encounterById = new HashMap<>();
        for (InpatientEncounterEntity encounter : encounterRepository.selectBatchIds(encounterIds)) {
            if (encounter.getId() != null) {
                encounterById.put(encounter.getId(), encounter);
            }
        }
        List<InpatientEncounterEntity> occupants = new ArrayList<>();
        for (BedEntity bed : occupied) {
            InpatientEncounterEntity encounter = encounterById.get(bed.getCurrentEncounterId());
            if (encounter != null && BedDomainSupport.OCCUPANT_STATUS.contains(encounter.getStatus())
                    && bed.getRoomId() != null && encounter.getPatientId() != null) {
                occupants.add(encounter);
            }
        }
        Map<Long, String> genderByPatient = batchPatientGenders(occupants);
        Map<Long, String> genders = new HashMap<>();
        for (BedEntity bed : occupied) {
            InpatientEncounterEntity encounter = encounterById.get(bed.getCurrentEncounterId());
            if (encounter == null || bed.getRoomId() == null) {
                continue;
            }
            String gender = genderByPatient.get(encounter.getPatientId());
            if (gender != null) {
                genders.putIfAbsent(bed.getRoomId(), gender);
            }
        }
        return genders;
    }

    /** 批量查占用患者性别（COM-04）；整批失败时逐个重试，保留原单查的异常语义。 */
    private Map<Long, String> batchPatientGenders(List<InpatientEncounterEntity> occupants) {
        Map<Long, String> genders = new HashMap<>();
        Map<Long, InpatientEncounterEntity> firstByPatient = new java.util.LinkedHashMap<>();
        for (InpatientEncounterEntity encounter : occupants) {
            firstByPatient.putIfAbsent(encounter.getPatientId(), encounter);
        }
        if (firstByPatient.isEmpty()) {
            return genders;
        }
        List<PatientPort.PatientBatchItem> items = firstByPatient.values().stream()
                .map(encounter -> new PatientPort.PatientBatchItem(
                        BedDomainSupport.text(encounter.getPatientId()), null,
                        BedDomainSupport.text(encounter.getId()), null))
                .toList();
        try {
            List<PatientPort.PatientBasic> basics = patientPort.batchGetBasic(
                    PatientAccessContext.PURPOSE_INPATIENT_RECORD, items);
            if (basics != null) {
                for (PatientPort.PatientBasic basic : basics) {
                    if (basic != null && basic.patientId() != null) {
                        try {
                            genders.put(Long.valueOf(basic.patientId().trim()), basic.gender());
                        } catch (NumberFormatException ignored) {
                            // 非数字患者编号不入表。
                        }
                    }
                }
            }
            if (genders.keySet().containsAll(firstByPatient.keySet())) {
                return genders;
            }
        } catch (RuntimeException ignored) {
            // 落到逐个查询，异常按原单查语义抛出。
        }
        for (InpatientEncounterEntity encounter : firstByPatient.values()) {
            if (genders.containsKey(encounter.getPatientId())) {
                continue;
            }
            try {
                PatientPort.PatientBasic basic = patientPort.getPatientBasic(
                        BedDomainSupport.text(encounter.getPatientId()),
                        new PatientAccessContext(PatientAccessContext.PURPOSE_INPATIENT_RECORD, null,
                                BedDomainSupport.text(encounter.getId()), null));
                genders.put(encounter.getPatientId(), basic == null ? null : basic.gender());
            } catch (com.carelink.inpatient.domain.exception.DomainExceptions.AccessDeniedForResourceException
                     | com.carelink.inpatient.domain.exception.DomainExceptions.ResourceNotFoundException ignored) {
                // 跨病区调配推荐检查他区同房占用者性别时，无权读取他区患者按性别未知处理，不误伤本区推荐。
                genders.put(encounter.getPatientId(), null);
            }
        }
        return genders;
    }


    static boolean genderAllows(String patientGender, RoomEntity room, Map<Long, String> occupantGender) {
        String restriction = room.getGenderRestriction();
        if ("M".equals(patientGender) && "FEMALE".equals(restriction)) {
            return false;
        }
        if ("F".equals(patientGender) && "MALE".equals(restriction)) {
            return false;
        }
        if (restriction != null && !"MIXED".equals(restriction)) {
            String occupant = occupantGender.get(room.getId());
            if (occupant != null && patientGender != null && !patientGender.equals(occupant)
                    && ("M".equals(patientGender) || "F".equals(patientGender))
                    && ("M".equals(occupant) || "F".equals(occupant))) {
                return false;
            }
        }
        return true;
    }


    static boolean isolationRoom(WardEntity ward, RoomEntity room, String isolationType) {
        if (ward == null || ward.getIsolationSupported() == null || ward.getIsolationSupported() == 0) {
            return false;
        }
        if (room.getIsolationLevel() == null || "NONE".equals(room.getIsolationLevel())) {
            return false;
        }
        return isolationType == null || isolationType.isBlank() || isolationType.equals(room.getIsolationLevel());
    }
}
