package com.carelink.inpatient.application.order;

import com.carelink.inpatient.application.allergy.AllergyCrossCheck;
import com.carelink.inpatient.application.allergy.AllergyStatusText;
import com.carelink.inpatient.application.allergy.LocalAllergyLookup;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.application.port.PatientPort;
import com.carelink.inpatient.application.port.PatientPort.AllergyItem;
import com.carelink.inpatient.application.port.PatientPort.AllergyProfile;
import com.carelink.inpatient.application.port.PatientPort.PatientAccessContext;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientEncounterEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientOrderEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.OrderItemEntity;

import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Supplier;

/**
 * 医嘱过敏门禁：事务外远程预检、事务内本地档案复检与交叉过敏判定
 * （重度硬拦截，中/轻警告须确认理由）。从 OrderValidationGuard 抽出，
 * 门禁编排（欠费/口头/预住院）仍在 Guard。
 */
final class OrderAllergyChecker {

    private static final Set<String> IGNORED_ALLERGEN_STATUSES = Set.of(
            "EXCLUDED", "REFUTED", "INACTIVE", "REVOKED");

    private final PatientPort patientPort;
    /** 延迟取本地过敏档案：字段注入发生在 Guard 构造之后，手工构造时为空回退预检结论。 */
    private final Supplier<LocalAllergyLookup> localAllergies;

    OrderAllergyChecker(PatientPort patientPort, Supplier<LocalAllergyLookup> localAllergies) {
        this.patientPort = patientPort;
        this.localAllergies = localAllergies;
    }

    /** 事务外远程预检，返回过敏档案（无药品明细返回 null）供事务内本地复检回退使用。 */
    AllergyProfile assertAllergy(
            InpatientEncounterEntity encounter,
            InpatientOrderEntity order,
            List<OrderItemEntity> items,
            String confirmationReason
    ) {
        if (!hasDrug(items)) {
            return null;
        }
        AllergyProfile profile = patientPort.getAllergies(
                OrderRules.text(encounter.getPatientId()),
                new PatientAccessContext(
                        PatientAccessContext.PURPOSE_INPATIENT_RECORD,
                        null,
                        OrderRules.text(encounter.getId()),
                        null
                )
        );
        if (profile == null) {
            throw new DomainExceptions.ExternalServiceException("过敏查询返回空响应");
        }
        assertAllergyProfile(encounter, order, items, confirmationReason, profile);
        return profile;
    }

    /** 事务内本地复检：本地档案最新事实优先，无档案回退预检结论（不在事务内调远程 Port）。 */
    void assertAllergyLocal(
            InpatientEncounterEntity encounter,
            InpatientOrderEntity order,
            List<OrderItemEntity> items,
            String confirmationReason,
            AllergyProfile prechecked
    ) {
        if (!hasDrug(items)) {
            return;
        }
        LocalAllergyLookup local = localAllergies.get();
        AllergyProfile profile = local == null
                ? prechecked
                : local.recheck(OrderRules.text(encounter.getPatientId()), prechecked);
        if (profile == null) {
            throw new DomainExceptions.ExternalServiceException("过敏查询返回空响应");
        }
        assertAllergyProfile(encounter, order, items, confirmationReason, profile);
    }

    static boolean hasDrug(List<OrderItemEntity> items) {
        for (OrderItemEntity item : items) {
            if ("DRUG".equals(item.getItemType())) {
                return true;
            }
        }
        return false;
    }

    void assertAllergyProfile(
            InpatientEncounterEntity encounter,
            InpatientOrderEntity order,
            List<OrderItemEntity> items,
            String confirmationReason,
            AllergyProfile profile
    ) {
        // D-01/D-06：过敏结论以条目事实为准（AllergyStatusText.conclude）——
        // 状态非 HAS_ALLERGY 但有确诊条目仍拦截；状态异常/未知/仅待核按 UNKNOWN 拦截；
        // UNKNOWN 永不因欠费绕过（debtBypassFlag 与过敏门禁解耦）放行。
        AllergyStatusText.Conclusion conclusion = AllergyStatusText.conclude(
                profile.allergyStatus(),
                profile.items() == null ? List.of() : profile.items().stream()
                        .filter(java.util.Objects::nonNull)
                        .map(item -> new AllergyStatusText.Item(item.allergenName(), item.status()))
                        .toList());
        if (conclusion.state() == AllergyStatusText.ConclusionState.UNKNOWN_PENDING) {
            throw new DomainExceptions.StateConflictException("过敏史未核实，禁止发药");
        }
        if (conclusion.state() == AllergyStatusText.ConclusionState.VERIFIED_NO_ALLERGY) {
            return;
        }
        // 与 AI 预审共用过敏交叉规则（β-内酰胺交叉）：预审 HOLD 的医嘱校对同样拦截。
        // 重度+交叉硬拦截不可校对通过；中/轻/未分级警告，须传确认理由（comment）才放行。
        String warning = null;
        for (OrderItemEntity item : items) {
            if (!"DRUG".equals(item.getItemType()) || item.getItemName() == null) {
                continue;
            }
            for (AllergyItem allergen : profile.items()) {
                if (!blockingAllergen(allergen)) {
                    continue;
                }
                AllergyCrossCheck.Kind kind = AllergyCrossCheck.check(
                        item.getItemName(), allergen.allergenName());
                if (kind == AllergyCrossCheck.Kind.NONE
                        && item.getItemCode() != null) {
                    kind = AllergyCrossCheck.check(item.getItemCode(), allergen.allergenName());
                }
                if (kind == AllergyCrossCheck.Kind.NONE) {
                    continue;
                }
                String detail = "患者" + AllergyCrossCheck.severityLabel(allergen.severity())
                        + "过敏原「" + allergen.allergenName() + "」与医嘱药品「" + item.getItemName() + "」"
                        + (kind == AllergyCrossCheck.Kind.BETA_LACTAM_CROSS
                                ? "存在β-内酰胺类交叉过敏风险" : "直接冲突");
                if (AllergyCrossCheck.isSevere(allergen.severity())) {
                    throw new DomainExceptions.StateConflictException(
                            "过敏硬拦截：" + detail + "，禁止校对通过，请驳回并更换药品");
                }
                if (warning == null) {
                    warning = detail;
                }
            }
        }
        if (warning != null && (confirmationReason == null || confirmationReason.isBlank())) {
            throw new DomainExceptions.StateConflictException(
                    "过敏交叉警告：存在中/轻度过敏交叉风险（" + warning + "），如确认继续，请填写确认理由后重试");
        }
    }

    static boolean blockingAllergen(AllergyItem item) {
        if (item == null || item.allergenName() == null || item.allergenName().isBlank()) {
            return false;
        }
        if (item.status() == null || item.status().isBlank()) {
            return true;
        }
        return !IGNORED_ALLERGEN_STATUSES.contains(item.status().trim().toUpperCase(Locale.ROOT));
    }

}
