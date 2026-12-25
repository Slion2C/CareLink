package com.carelink.inpatient.unit;

import com.carelink.inpatient.application.discharge.ChargeCatalog;
import com.carelink.inpatient.application.discharge.ChargeCatalog.Category;
import com.carelink.inpatient.application.discharge.ChargeService;
import com.carelink.inpatient.application.discharge.ChargeVoidPolicy;
import com.carelink.inpatient.application.discharge.DischargeService;
import com.carelink.inpatient.application.discharge.InsuranceSplitService;
import com.carelink.inpatient.application.discharge.InsuranceSplitService.Split;
import com.carelink.inpatient.application.discharge.InsuranceSplitService.Summary;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientChargeItemEntity;
import com.carelink.inpatient.interfaces.rest.DischargeChargeController;
import org.junit.jupiter.api.Test;
import org.springframework.web.bind.annotation.DeleteMapping;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Phase 3（issue #22）费用目录与医保/自费拆分单元测试。
 * PAY-C02 实付复核（患者错配/实付不足拒出院）已有契约覆盖：
 * contract/DischargeAndChargeContractTest，不在此重复。
 */
class ChargeCatalogInsuranceSplitTest {

    private final InsuranceSplitService splits = InsuranceSplitService.withDefaults();

    private static BigDecimal money(String value) {
        return new BigDecimal(value);
    }

    private static InpatientChargeItemEntity row(String sourceType, String itemCode,
                                                  String amount, String status, LocalDate date) {
        InpatientChargeItemEntity row = new InpatientChargeItemEntity();
        row.setSourceType(sourceType);
        row.setItemCode(itemCode);
        row.setAmount(money(amount));
        row.setStatus(status);
        row.setChargeDate(date);
        row.setSelfPayFlag(0);
        row.setReimbursableFlag(1);
        return row;
    }

    @Test
    void catalogMapsSourceItemTypeAndCodePrefixToCategories() {
        assertThat(ChargeCatalog.classify("BED_DAILY", "BED", null).category()).isEqualTo(Category.BED);
        assertThat(ChargeCatalog.classify("CARE_DAILY", "CARE", null).category()).isEqualTo(Category.CARE);
        assertThat(ChargeCatalog.classify("ORDER_ITEM", "X1", "EXAM").category()).isEqualTo(Category.EXAM);
        assertThat(ChargeCatalog.classify("ORDER_ITEM", "X2", "LAB").category()).isEqualTo(Category.LAB);
        assertThat(ChargeCatalog.classify("ORDER_ITEM", "X3", "DRUG").category()).isEqualTo(Category.DRUG);
        assertThat(ChargeCatalog.classify("ORDER_ITEM", "X4", "TREATMENT").category()).isEqualTo(Category.TREATMENT);
        assertThat(ChargeCatalog.classify("ORDER_ITEM", "X5", "NURSING").category()).isEqualTo(Category.NURSING_SERVICE);
        assertThat(ChargeCatalog.classify("ORDER_ITEM", "X6", "CONSULT").category()).isEqualTo(Category.CONSULT);
        assertThat(ChargeCatalog.classify("ORDER_ITEM", "X7", "BED").category()).isEqualTo(Category.BED);
        assertThat(ChargeCatalog.classify("PROCEDURE", "X8", null).category()).isEqualTo(Category.PROCEDURE);
        assertThat(ChargeCatalog.classify("EXECUTION", "X9", null).category()).isEqualTo(Category.PROCEDURE);
        // 存量 ORDER_ITEM 无 itemType，靠编码前缀
        assertThat(ChargeCatalog.classify("ORDER_ITEM", "LAB-CBC-CRP", null).category()).isEqualTo(Category.LAB);
        assertThat(ChargeCatalog.classify("ORDER_ITEM", "EXAM-CT-CHEST", null).category()).isEqualTo(Category.EXAM);
        assertThat(ChargeCatalog.classify("OTHER", "MISC-1", null).category()).isEqualTo(Category.OTHER);
        assertThat(ChargeCatalog.classify(null, null, null).category()).isEqualTo(Category.OTHER);
        // itemType 优先于编码前缀
        assertThat(ChargeCatalog.classify("ORDER_ITEM", "LAB-X", "DRUG").category()).isEqualTo(Category.DRUG);
    }

    @Test
    void catalogDefaultReimbursableAndLabelsAndPriceSources() {
        for (Category category : List.of(Category.BED, Category.CARE, Category.EXAM, Category.LAB,
                Category.PROCEDURE, Category.TREATMENT, Category.DRUG, Category.NURSING_SERVICE)) {
            assertThat(category.reimbursableByDefault()).as(category.name()).isTrue();
        }
        assertThat(Category.CONSULT.reimbursableByDefault()).isFalse();
        assertThat(Category.OTHER.reimbursableByDefault()).isFalse();
        assertThat(Category.BED.label()).isEqualTo("床位");
        assertThat(Category.NURSING_SERVICE.label()).isEqualTo("护理服务");
        assertThat(ChargeCatalog.labelOf("LAB")).isEqualTo("检验");
        assertThat(ChargeCatalog.classify("BED_DAILY", "BED", null).priceSource())
                .isEqualTo(ChargeCatalog.PRICE_ROOM_TYPE_DAILY_FEE);
        assertThat(ChargeCatalog.classify("CARE_DAILY", "CARE", null).priceSource())
                .isEqualTo(ChargeCatalog.PRICE_CARE_LEVEL_DAILY_FEE);
        assertThat(ChargeCatalog.classify("ORDER_ITEM", "LAB-X", "LAB").priceSource())
                .isEqualTo(ChargeCatalog.PRICE_ORDER_ITEM_SNAPSHOT);
    }

    @Test
    void employeeResidentAndSelfPaySplitsReconcile() {
        Split employee = splits.split(money("100.00"), "EMPLOYEE_MI", true);
        assertThat(employee.selfPayAmount()).isEqualByComparingTo("20.00");
        assertThat(employee.reimbursableAmount()).isEqualByComparingTo("80.00");
        assertThat(employee.splitStatus()).isEqualTo(InsuranceSplitService.SPLIT_CONFIRMED);
        assertThat(employee.splitRuleSource()).isEqualTo("EMPLOYEE_MI:0.8");
        assertThat(employee.selfPayFlag()).isFalse();
        assertThat(employee.reimbursableFlag()).isTrue();

        Split resident = splits.split(money("100.00"), "RESIDENT_MI", true);
        assertThat(resident.selfPayAmount()).isEqualByComparingTo("40.00");
        assertThat(resident.reimbursableAmount()).isEqualByComparingTo("60.00");

        Split selfPay = splits.split(money("100.00"), "SELF_PAY", true);
        assertThat(selfPay.selfPayAmount()).isEqualByComparingTo("100.00");
        assertThat(selfPay.reimbursableAmount()).isEqualByComparingTo("0.00");
        assertThat(selfPay.selfPayFlag()).isTrue();
        assertThat(selfPay.reimbursableFlag()).isFalse();

        // 四舍五入到分且自付+报销=金额
        Split rounded = splits.split(money("33.33"), "EMPLOYEE_MI", true);
        assertThat(rounded.reimbursableAmount()).isEqualByComparingTo("26.66");
        assertThat(rounded.selfPayAmount()).isEqualByComparingTo("6.67");
        assertThat(rounded.selfPayAmount().add(rounded.reimbursableAmount()))
                .isEqualByComparingTo("33.33");
    }

    @Test
    void nonReimbursableItemIsFullySelfPaid() {
        Split consult = splits.split(money("300.00"), "EMPLOYEE_MI", false);
        assertThat(consult.selfPayAmount()).isEqualByComparingTo("300.00");
        assertThat(consult.reimbursableAmount()).isEqualByComparingTo("0.00");
        assertThat(consult.splitRuleSource()).isEqualTo("NON_REIMBURSABLE");
        assertThat(consult.selfPayFlag()).isTrue();
        assertThat(consult.reimbursableFlag()).isFalse();
        // 不可报销与医保类型无关：医保待确认时也不进待拆分
        Split unknownInsurance = splits.split(money("300.00"), null, false);
        assertThat(unknownInsurance.pending()).isFalse();
        assertThat(unknownInsurance.selfPayAmount()).isEqualByComparingTo("300.00");
    }

    @Test
    void commercialCrossProvinceAndUnknownStayPendingNotSelfPay() {
        for (String type : List.of("COMMERCIAL", "CROSS_PROVINCE", "SOMETHING_ELSE")) {
            Split split = splits.split(money("100.00"), type, true);
            assertThat(split.pending()).as(type).isTrue();
            assertThat(split.splitStatus()).isEqualTo("PENDING_INSURANCE");
            assertThat(split.selfPayAmount()).isNull();
            assertThat(split.reimbursableAmount()).isNull();
            assertThat(split.selfPayFlag()).isFalse();
            assertThat(split.reimbursableFlag()).isTrue();
        }
        Split unknown = splits.split(money("100.00"), null, true);
        assertThat(unknown.pending()).isTrue();
        assertThat(unknown.splitRuleSource()).isEqualTo("PENDING_INSURANCE:UNKNOWN");
    }

    @Test
    void ratesAreConfigurableAndValidated() {
        InsuranceSplitService custom = new InsuranceSplitService(money("0.50"), money("0.30"));
        assertThat(custom.split(money("100.00"), "EMPLOYEE_MI", true).reimbursableAmount())
                .isEqualByComparingTo("50.00");
        assertThat(custom.split(money("100.00"), "RESIDENT_MI", true).reimbursableAmount())
                .isEqualByComparingTo("30.00");
        assertThatThrownBy(() -> new InsuranceSplitService(money("1.20"), money("0.60")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new InsuranceSplitService(money("0.80"), money("-0.10")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void applyWritesCategorySplitAndFlagsAndAdjustRecalculates() {
        InpatientChargeItemEntity row = row("ORDER_ITEM", "LAB-CBC", "80.00", "UNBILLED",
                LocalDate.of(2026, 12, 24));
        splits.apply(row, "EMPLOYEE_MI", ChargeCatalog.classify("ORDER_ITEM", "LAB-CBC", "LAB"));
        assertThat(row.getCategory()).isEqualTo("LAB");
        assertThat(row.getSelfPayAmount()).isEqualByComparingTo("16.00");
        assertThat(row.getReimbursableAmount()).isEqualByComparingTo("64.00");
        assertThat(row.getSplitStatus()).isEqualTo("CONFIRMED");
        assertThat(row.getSelfPayFlag()).isZero();
        assertThat(row.getReimbursableFlag()).isEqualTo(1);

        // 调整金额后重算（ChargeService.adjust 走 applyForRow）
        row.setAmount(money("50.00"));
        splits.applyForRow(row, "RESIDENT_MI");
        assertThat(row.getCategory()).isEqualTo("LAB");
        assertThat(row.getSelfPayAmount()).isEqualByComparingTo("20.00");
        assertThat(row.getReimbursableAmount()).isEqualByComparingTo("30.00");

        // 医保变待确认时拆分金额清为空
        splits.applyForRow(row, "COMMERCIAL");
        assertThat(row.getSplitStatus()).isEqualTo("PENDING_INSURANCE");
        assertThat(row.getSelfPayAmount()).isNull();
        assertThat(row.getReimbursableAmount()).isNull();
    }

    @Test
    void legacyRowWithoutSplitColumnsIsResolvedOnTheFly() {
        InpatientChargeItemEntity legacy = row("BED_DAILY", "BED", "120.00", "UNBILLED",
                LocalDate.of(2026, 12, 24));
        InsuranceSplitService.Resolved resolved = splits.resolve(legacy, "EMPLOYEE_MI");
        assertThat(resolved.category()).isEqualTo(Category.BED);
        assertThat(resolved.split().selfPayAmount()).isEqualByComparingTo("24.00");
        assertThat(resolved.split().reimbursableAmount()).isEqualByComparingTo("96.00");
        // 即时补算不写回实体
        assertThat(legacy.getCategory()).isNull();
        assertThat(legacy.getSelfPayAmount()).isNull();

        // 已落库确认拆分优先，比例配置变化不改写历史
        InpatientChargeItemEntity stored = row("BED_DAILY", "BED", "120.00", "SETTLED",
                LocalDate.of(2026, 12, 24));
        stored.setCategory("BED");
        stored.setSelfPayAmount(money("24.00"));
        stored.setReimbursableAmount(money("96.00"));
        stored.setSplitStatus("CONFIRMED");
        stored.setSplitRuleSource("EMPLOYEE_MI:0.8");
        InsuranceSplitService changedRates = new InsuranceSplitService(money("0.50"), money("0.50"));
        assertThat(changedRates.resolve(stored, "EMPLOYEE_MI").split().reimbursableAmount())
                .isEqualByComparingTo("96.00");

        // 落库拆分与金额勾稽不一致时按当前规则重算
        stored.setAmount(money("100.00"));
        assertThat(splits.resolve(stored, "EMPLOYEE_MI").split().reimbursableAmount())
                .isEqualByComparingTo("80.00");
    }

    @Test
    void summaryExcludesVoidAndBucketsByCategoryAndDay() {
        LocalDate day1 = LocalDate.of(2026, 12, 23);
        LocalDate day2 = LocalDate.of(2026, 12, 24);
        InpatientChargeItemEntity bed = row("BED_DAILY", "BED", "120.00", "SETTLED", day1);
        InpatientChargeItemEntity lab = row("ORDER_ITEM", "LAB-CBC", "80.00", "UNBILLED", day2);
        InpatientChargeItemEntity consult = row("ORDER_ITEM", "CONSULT-X", "300.00", "UNBILLED", day2);
        consult.setCategory("CONSULT");
        InpatientChargeItemEntity voided = row("ORDER_ITEM", "EXAM-CT", "280.00", "VOID", day2);

        Summary summary = splits.summarize(List.of(bed, lab, consult, voided), "EMPLOYEE_MI");
        assertThat(summary.occurredAmount()).isEqualByComparingTo("500.00");
        assertThat(summary.settledAmount()).isEqualByComparingTo("120.00");
        // 床位 24/96 + 检验 16/64 + 会诊全额自付 300/0
        assertThat(summary.selfPayAmount()).isEqualByComparingTo("340.00");
        assertThat(summary.reimbursableAmount()).isEqualByComparingTo("160.00");
        assertThat(summary.pendingSplitAmount()).isEqualByComparingTo("0.00");
        assertThat(summary.categories()).extracting(c -> c.category())
                .containsExactly("BED", "LAB", "CONSULT");
        assertThat(summary.categories().get(0).categoryLabel()).isEqualTo("床位");
        assertThat(summary.categories().get(0).count()).isEqualTo(1);
        assertThat(summary.daily()).hasSize(2);
        assertThat(summary.daily().get(0).chargeDate()).isEqualTo(day1);
        assertThat(summary.daily().get(1).amount()).isEqualByComparingTo("380.00");
        assertThat(summary.daily().get(1).selfPayAmount()).isEqualByComparingTo("316.00");
    }

    @Test
    void summaryPendingInsuranceKeepsReconciliation() {
        LocalDate day = LocalDate.of(2026, 12, 24);
        InpatientChargeItemEntity bed = row("BED_DAILY", "BED", "120.00", "UNBILLED", day);
        InpatientChargeItemEntity consult = row("ORDER_ITEM", "CONSULT-X", "300.00", "UNBILLED", day);
        consult.setCategory("CONSULT");

        Summary summary = splits.summarize(List.of(bed, consult), "COMMERCIAL");
        assertThat(summary.occurredAmount()).isEqualByComparingTo("420.00");
        // 可报销床位费待确认；不可报销会诊全额自付已确认
        assertThat(summary.pendingSplitAmount()).isEqualByComparingTo("120.00");
        assertThat(summary.selfPayAmount()).isEqualByComparingTo("300.00");
        assertThat(summary.reimbursableAmount()).isEqualByComparingTo("0.00");
        assertThat(summary.selfPayAmount().add(summary.reimbursableAmount())
                .add(summary.pendingSplitAmount())).isEqualByComparingTo(summary.occurredAmount());
    }

    @Test
    void voidChargeSplitIsClearedAndStaleVoidRowsResolveToZero() {
        LocalDate day = LocalDate.of(2026, 12, 24);
        // 作废入口（ChargeService.voidCharge 走 applyForRow）：不按原金额重算，清零标 VOID
        InpatientChargeItemEntity row = row("ORDER_ITEM", "LAB-CBC", "80.00", "UNBILLED", day);
        splits.applyForRow(row, "EMPLOYEE_MI");
        assertThat(row.getSelfPayAmount()).isEqualByComparingTo("16.00");
        row.setStatus("VOID");
        splits.applyForRow(row, "EMPLOYEE_MI");
        assertThat(row.getSelfPayAmount()).isEqualByComparingTo("0.00");
        assertThat(row.getReimbursableAmount()).isEqualByComparingTo("0.00");
        assertThat(row.getSplitStatus()).isEqualTo(InsuranceSplitService.SPLIT_VOID);
        assertThat(row.getSplitRuleSource()).isEqualTo("VOID");
        assertThat(row.getSelfPayFlag()).isZero();
        assertThat(row.getReimbursableFlag()).isZero();
        assertThat(row.getCategory()).isEqualTo("LAB");

        // 未执行退费作废（ChargeVoidPolicy，医嘱/护理任务路径）同样清零
        InpatientChargeItemEntity skipped = row("ORDER_ITEM", "LAB-CBC", "80.00", "UNBILLED", day);
        splits.applyForRow(skipped, "EMPLOYEE_MI");
        assertThat(ChargeVoidPolicy.apply(skipped, "跳过未执行", 7L))
                .isEqualTo(ChargeVoidPolicy.Outcome.VOIDED);
        assertThat(skipped.getSelfPayAmount()).isEqualByComparingTo("0.00");
        assertThat(skipped.getReimbursableAmount()).isEqualByComparingTo("0.00");
        assertThat(skipped.getSplitStatus()).isEqualTo("VOID");
        assertThat(skipped.getSelfPayFlag()).isZero();
        assertThat(skipped.getReimbursableFlag()).isZero();

        // 存量 VOID 行残留作废前拆分：展示 resolve 归零标注，不补算
        InpatientChargeItemEntity stale = row("ORDER_ITEM", "EXAM-CT", "280.00", "VOID", day);
        stale.setCategory("EXAM");
        stale.setSelfPayAmount(money("56.00"));
        stale.setReimbursableAmount(money("224.00"));
        stale.setSplitStatus("CONFIRMED");
        stale.setSplitRuleSource("EMPLOYEE_MI:0.8");
        InsuranceSplitService.Resolved resolved = splits.resolve(stale, "EMPLOYEE_MI");
        assertThat(resolved.split().selfPayAmount()).isEqualByComparingTo("0.00");
        assertThat(resolved.split().reimbursableAmount()).isEqualByComparingTo("0.00");
        assertThat(resolved.split().splitStatus()).isEqualTo("VOID");
        assertThat(resolved.split().selfPayFlag()).isFalse();
        assertThat(resolved.split().reimbursableFlag()).isFalse();

        // 汇总不含作废行拆分：仅计未作废床位费 120（自付 24/报销 96）
        InpatientChargeItemEntity bed = row("BED_DAILY", "BED", "120.00", "UNBILLED", day);
        Summary summary = splits.summarize(List.of(bed, stale, row, skipped), "EMPLOYEE_MI");
        assertThat(summary.occurredAmount()).isEqualByComparingTo("120.00");
        assertThat(summary.selfPayAmount()).isEqualByComparingTo("24.00");
        assertThat(summary.reimbursableAmount()).isEqualByComparingTo("96.00");
        assertThat(summary.pendingSplitAmount()).isEqualByComparingTo("0.00");
        assertThat(summary.categories()).extracting(c -> c.category()).containsExactly("BED");
        assertThat(summary.daily()).hasSize(1);
        assertThat(summary.daily().get(0).amount()).isEqualByComparingTo("120.00");
    }

    @Test
    void recordedChargesHaveNoPhysicalDeletePath() {
        // 已记账费用只能作废（VOID）/红冲，严禁物理 DELETE：
        // 控制器无 DELETE 端点，费用/出院服务无 delete 方法。
        boolean deleteEndpoint = Arrays.stream(DischargeChargeController.class.getDeclaredMethods())
                .anyMatch(method -> method.isAnnotationPresent(DeleteMapping.class));
        assertThat(deleteEndpoint).isFalse();
        for (Class<?> service : List.of(ChargeService.class, DischargeService.class)) {
            boolean deleteMethod = Arrays.stream(service.getDeclaredMethods())
                    .anyMatch(method -> method.getName().toLowerCase().contains("delete"));
            assertThat(deleteMethod).as(service.getSimpleName()).isFalse();
        }
    }
}
