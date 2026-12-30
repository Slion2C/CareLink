package com.carelink.inpatient.application.prescription;

import com.carelink.inpatient.application.allergy.AllergyStatusText;
import com.carelink.inpatient.application.allergy.LocalAllergyLookup;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.domain.exception.InpatientException;
import com.carelink.inpatient.application.port.LiDrugPort;
import com.carelink.inpatient.application.port.LiDrugPort.InteractionWarning;
import com.carelink.inpatient.application.port.PatientPort;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Supplier;

/**
 * 处方药品定价与过敏安全检查：药品目录/库存/相互作用预检（事务外远程调用）、
 * 过敏远程预检与事务内本地档案复检。从 PrescriptionService 抽出，
 * 开方编排只负责挂号归属、锁与事务落单。
 */
final class PrescriptionDrugSafetyChecker {

    private final LiDrugPort liDrugPort;
    private final PatientPort patientPort;
    /** 延迟取本地过敏档案：字段注入发生在服务构造之后，手工构造时为空回退预检结论。 */
    private final Supplier<LocalAllergyLookup> localAllergies;

    PrescriptionDrugSafetyChecker(LiDrugPort liDrugPort, PatientPort patientPort,
            Supplier<LocalAllergyLookup> localAllergies) {
        this.liDrugPort = liDrugPort;
        this.patientPort = patientPort;
        this.localAllergies = localAllergies;
    }

    PricedResult priceAndCheckDrugs(List<ValidatedItem> items) {
        List<PricedItem> priced = new ArrayList<>();
        BigDecimal total = BigDecimal.ZERO.setScale(2);
        List<LiDrugPort.StockCheckItem> stockItems = new ArrayList<>();
        List<LiDrugPort.InteractionCheckItem> interactionItems = new ArrayList<>();
        for (ValidatedItem item : items) {
            LiDrugPort.LiDrugItem drug;
            try {
                drug = liDrugPort.getDrug(item.drugId());
            } catch (InpatientException ex) {
                throw ex;
            } catch (RuntimeException ex) {
                throw new DomainExceptions.ExternalServiceException("药品服务暂不可用", ex);
            }
            if (drug == null) {
                throw new DomainExceptions.ExternalServiceException("药品目录返回为空");
            }
            // LI-DRUG-02 enabled 缺失（07 文档无此字段）按启用，仅明确 false 拒绝开方。
            if (!drug.isEnabled()) {
                throw new DomainExceptions.StateConflictException("药品已停用");
            }
            if (drug.drugName() == null || drug.drugName().isBlank()) {
                throw new DomainExceptions.ValidationException("药品名称缺失");
            }
            if (drug.drugPrice() == null || drug.drugPrice().signum() < 0) {
                throw new DomainExceptions.ValidationException("药品价格异常");
            }
            BigDecimal unitPrice = drug.drugPrice().setScale(2, RoundingMode.HALF_UP);
            BigDecimal amount = unitPrice.multiply(item.drugNumber()).setScale(2, RoundingMode.HALF_UP);
            total = total.add(amount);
            priced.add(new PricedItem(
                    item.drugId(),
                    drug.drugName().trim(),
                    drug.substituteGroup(),
                    item.drugUsage(),
                    item.drugNumber(),
                    unitPrice,
                    amount
            ));
            stockItems.add(new LiDrugPort.StockCheckItem(item.drugId(), item.drugNumber()));
            interactionItems.add(new LiDrugPort.InteractionCheckItem(item.drugId(), drug.drugName().trim()));
        }
        LiDrugPort.StockCheckResult stock;
        try {
            stock = liDrugPort.checkStock(stockItems);
        } catch (InpatientException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            throw new DomainExceptions.ExternalServiceException("库存预检失败", ex);
        }
        if (stock == null) {
            throw new DomainExceptions.ExternalServiceException("库存预检返回为空");
        }
        if (!stock.enough()) {
            throw new DomainExceptions.StateConflictException("药品库存不足，不能开立处方");
        }
        LiDrugPort.InteractionCheckResult interactions;
        try {
            interactions = liDrugPort.checkInteractions(interactionItems);
        } catch (InpatientException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            throw new DomainExceptions.ExternalServiceException("相互作用检查失败", ex);
        }
        if (interactions == null) {
            throw new DomainExceptions.ExternalServiceException("相互作用检查返回为空");
        }
        // blocked 缺失已按 HIGH 等阻断级警告推导；unchecked 缺失默认 true 透传标记。
        if (interactions.isBlocked()) {
            throw new DomainExceptions.StateConflictException("存在禁忌药物相互作用，禁止开方");
        }
        // 处方助手与相互作用检查一并调用；助手意见仅供参考，不可用不阻断开方。
        String assistantMessage = null;
        try {
            assistantMessage = liDrugPort.prescriptionAssistantAdvice(priced.stream()
                    .map(item -> new LiDrugPort.AssistantItem(
                            item.drugId(), item.drugName(), item.drugUsage(), item.drugNumber()))
                    .toList());
        } catch (RuntimeException ignored) {
            assistantMessage = null;
        }
        return new PricedResult(
                List.copyOf(priced),
                total,
                interactions.isUnchecked(),
                interactions.warnings(),
                assistantMessage
        );
    }

    /** 事务外远程预检，返回过敏档案供事务内本地复检回退使用。 */
    PatientPort.AllergyProfile checkAllergySafety(String patientId, String registrationId, List<PricedItem> pricedItems) {
        PatientPort.AllergyProfile profile;
        try {
            profile = patientPort.getAllergies(
                    patientId,
                    new PatientPort.PatientAccessContext(
                            PatientPort.PatientAccessContext.PURPOSE_OUTPATIENT,
                            null,
                            null,
                            registrationId
                    )
            );
        } catch (DomainExceptions.ExternalServiceException ex) {
            throw ex;
        } catch (DomainExceptions.AccessDeniedForResourceException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            throw new DomainExceptions.ExternalServiceException("患者过敏史查询失败", ex);
        }
        assertAllergyProfileSafe(profile, pricedItems);
        return profile;
    }

    /** 事务内本地复检：本地档案最新事实优先，无档案回退预检结论（不调远程）。 */
    void checkAllergySafetyLocal(String patientId, PatientPort.AllergyProfile prechecked,
            List<PricedItem> pricedItems) {
        LocalAllergyLookup local = localAllergies.get();
        PatientPort.AllergyProfile profile = local == null
                ? prechecked : local.recheck(patientId, prechecked);
        assertAllergyProfileSafe(profile, pricedItems);
    }

    void assertAllergyProfileSafe(PatientPort.AllergyProfile profile, List<PricedItem> pricedItems) {
        // D-06 条目事实优先：状态非 HAS_ALLERGY 但有确诊条目也拦截；
        // 状态异常/未知/仅待核条目按 UNKNOWN 拦截，绝不因状态码异常放行。
        AllergyStatusText.Conclusion conclusion = AllergyStatusText.conclude(
                profile == null ? null : profile.allergyStatus(),
                profile == null || profile.items() == null ? List.of() : profile.items().stream()
                        .filter(java.util.Objects::nonNull)
                        .map(item -> new AllergyStatusText.Item(item.allergenName(), item.status()))
                        .toList());
        if (conclusion.state() == AllergyStatusText.ConclusionState.UNKNOWN_PENDING) {
            throw new DomainExceptions.StateConflictException("患者过敏史未知，禁止开立处方");
        }
        if (conclusion.state() == AllergyStatusText.ConclusionState.VERIFIED_NO_ALLERGY) {
            return;
        }
        for (PatientPort.AllergyItem allergy : profile.items()) {
            if (allergy == null || allergy.allergenName() == null || allergy.allergenName().isBlank()) {
                continue;
            }
            String itemStatus = allergy.status();
            if (itemStatus == null
                    || (!"CONFIRMED".equalsIgnoreCase(itemStatus) && !"ACTIVE".equalsIgnoreCase(itemStatus))) {
                continue;
            }
            for (PricedItem drug : pricedItems) {
                if (allergenConflicts(allergy.allergenName(), drug)) {
                    throw new DomainExceptions.StateConflictException(
                            "患者过敏史命中禁用药: " + allergy.allergenName());
                }
            }
        }
    }

    static boolean allergenConflicts(String allergenName, PricedItem drug) {
        String allergen = allergenName.trim().toLowerCase(Locale.ROOT);
        String name = drug.drugName().trim().toLowerCase(Locale.ROOT);
        String group = drug.substituteGroup() == null
                ? ""
                : drug.substituteGroup().trim().toLowerCase(Locale.ROOT);
        if (name.contains(allergen) || allergen.contains(name)) {
            return true;
        }
        boolean penicillinAllergen = allergen.contains("青霉素")
                || allergen.contains("penicillin")
                || allergen.contains("阿莫西林");
        if (penicillinAllergen) {
            if ("beta_lactam".equals(group)
                    || name.contains("阿莫西林")
                    || name.contains("青霉素")
                    || name.contains("氨苄西林")) {
                return true;
            }
        }
        boolean nsaidAllergen = allergen.contains("阿司匹林")
                || allergen.contains("布洛芬")
                || allergen.contains("nsaid");
        return nsaidAllergen && "nsaid".equals(group);
    }

    record ValidatedItem(String drugId, String drugUsage, BigDecimal drugNumber) {
    }

    record PricedItem(String drugId, String drugName, String substituteGroup, String drugUsage,
            BigDecimal drugNumber, BigDecimal drugPrice, BigDecimal amount) {
    }

    record PricedResult(List<PricedItem> items, BigDecimal totalAmount,
            boolean interactionUnchecked, List<InteractionWarning> warnings,
            String assistantMessage) {
    }

}
