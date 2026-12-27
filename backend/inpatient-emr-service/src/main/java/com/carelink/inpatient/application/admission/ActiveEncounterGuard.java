package com.carelink.inpatient.application.admission;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.persistence.entity.BedEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientEncounterEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.WardEntity;
import com.carelink.inpatient.application.port.BedRepository;
import com.carelink.inpatient.application.port.InpatientEncounterRepository;
import com.carelink.inpatient.application.port.WardRepository;

import java.util.Comparator;
import java.util.List;
import java.util.Objects;

/**
 * 重复住院拦截（高危1）：患者已有未出院住院记录时，禁止再次收住院。
 *
 * <p>未出院 = 预住院（已接收待正式入院）/ 在院 / 待出院（未结算出院）；
 * 已出院（DISCHARGED）与已取消（CANCELLED）不拦截，再次入院不受影响。
 * 新建入院申请、提交申请、接收申请（含安置推荐）、正式入院办理共用本校验，
 * 门诊收住院与助手预填最终都走新建/提交，同样被覆盖。</p>
 */
public final class ActiveEncounterGuard {

    public static final List<String> OPEN_STATUSES =
            List.of("PRE_ADMISSION", "IN_HOSPITAL", "PENDING_DISCHARGE");

    private ActiveEncounterGuard() {
    }

    /**
     * 患者存在未出院住院记录则抛状态冲突，提示含住院号与病区/床位。
     *
     * @param excludeEncounterId 正式入院办理时排除自身预住院记录；其余入口传 null
     */
    public static void requireNoActiveEncounter(
            InpatientEncounterRepository encounterRepository,
            WardRepository wardRepository,
            BedRepository bedRepository,
            Long patientId,
            Long excludeEncounterId
    ) {
        if (patientId == null) {
            return;
        }
        List<InpatientEncounterEntity> open = encounterRepository.selectList(
                new LambdaQueryWrapper<InpatientEncounterEntity>()
                        .eq(InpatientEncounterEntity::getPatientId, patientId)
                        .in(InpatientEncounterEntity::getStatus, OPEN_STATUSES));
        if (open == null || open.isEmpty()) {
            return;
        }
        InpatientEncounterEntity blocking = open.stream()
                .filter(row -> !Objects.equals(row.getId(), excludeEncounterId))
                .min(Comparator
                        .comparingInt((InpatientEncounterEntity row) -> statusPriority(row.getStatus()))
                        .thenComparing(row -> row.getId() == null ? Long.MAX_VALUE : row.getId()))
                .orElse(null);
        if (blocking == null) {
            return;
        }
        throw new DomainExceptions.StateConflictException(message(blocking, wardRepository, bedRepository));
    }

    private static int statusPriority(String status) {
        // 历史重复数据并存时优先报告真正在院的那条，其次待出院、预住院。
        return switch (status == null ? "" : status) {
            case "IN_HOSPITAL" -> 0;
            case "PENDING_DISCHARGE" -> 1;
            default -> 2;
        };
    }

    private static String message(
            InpatientEncounterEntity encounter, WardRepository wardRepository, BedRepository bedRepository) {
        String inpatientNo = encounter.getInpatientNo() == null || encounter.getInpatientNo().isBlank()
                ? "待确认" : encounter.getInpatientNo().trim();
        String place = wardLabel(encounter, wardRepository) + " / " + bedLabel(encounter, bedRepository);
        return switch (encounter.getStatus() == null ? "" : encounter.getStatus()) {
            case "PENDING_DISCHARGE" -> "患者已在院且待出院结算（住院号 " + inpatientNo + "，" + place
                    + "），未完成出院前不能重复收住院";
            case "PRE_ADMISSION" -> "患者已有未出院住院记录（预住院，住院号 " + inpatientNo + "，" + place
                    + "），不能重复收住院";
            default -> "患者已在院（住院号 " + inpatientNo + "，" + place + "），不能重复收住院";
        };
    }

    private static String wardLabel(InpatientEncounterEntity encounter, WardRepository wardRepository) {
        if (encounter.getWardId() == null) {
            return "病区待分配";
        }
        try {
            WardEntity ward = wardRepository.selectById(encounter.getWardId());
            if (ward != null && ward.getWardName() != null && !ward.getWardName().isBlank()) {
                return ward.getWardName().trim();
            }
        } catch (RuntimeException ignored) {
            // 病区名称解析失败不掩盖重复住院冲突本身。
        }
        return "病区待确认";
    }

    private static String bedLabel(InpatientEncounterEntity encounter, BedRepository bedRepository) {
        if (encounter.getBedId() == null) {
            return "床位待分配";
        }
        try {
            BedEntity bed = bedRepository.selectById(encounter.getBedId());
            if (bed != null && bed.getBedNo() != null && !bed.getBedNo().isBlank()) {
                String bedNo = bed.getBedNo().trim();
                return bedNo.endsWith("床") ? bedNo : bedNo + "床";
            }
        } catch (RuntimeException ignored) {
            // 床位号解析失败不掩盖重复住院冲突本身。
        }
        return "床位待确认";
    }
}
