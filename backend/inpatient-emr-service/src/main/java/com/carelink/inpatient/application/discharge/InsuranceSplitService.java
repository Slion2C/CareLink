package com.carelink.inpatient.application.discharge;

import com.carelink.inpatient.application.discharge.ChargeCatalog.Category;
import com.carelink.inpatient.application.discharge.ChargeCatalog.Entry;
import com.carelink.inpatient.application.discharge.DischargeModels.CategorySummary;
import com.carelink.inpatient.application.discharge.DischargeModels.DailySummary;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientChargeItemEntity;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 医保/自费拆分（Phase 3 / issue #22，用户确认规则）：
 * 职工医保报销 {@code employee-rate}（默认 80%）、居民医保报销 {@code resident-rate}
 * （默认 60%）、自费 0%；不可报销项目全额自付；比例可由配置/环境变量调整。
 *
 * <p>商业保险（COMMERCIAL）、异地医保（CROSS_PROVINCE）、未知/NULL 医保类型不默认自费：
 * 拆分金额留空、{@code splitStatus=PENDING_INSURANCE}，待医保确认后再拆分。
 * 例外：不可报销项目与医保类型无关、全额自付是确定结果，即使医保待确认也直接拆分，
 * 不计入待拆分金额。</p>
 *
 * <p>金额两位小数：{@code reimbursable = amount × rate} 四舍五入到分，
 * {@code selfPay = amount − reimbursable}，保证自付+报销=金额勾稽。</p>
 *
 * <p>存量行（拆分列为空）不写库、展示与汇总时按当前规则即时补算（{@link #resolve}）；
 * 已落库且勾稽一致的确认拆分优先使用，配置比例事后调整不改写历史拆分。</p>
 *
 * <p>作废（VOID）行拆分一律清零并标 {@code splitStatus=VOID}：作废时落库清零，
 * 存量 VOID 行残留的旧拆分在展示（{@link #resolve}）时同样归零，汇总不含作废行拆分。</p>
 */
@Service
public class InsuranceSplitService {

    public static final String EMPLOYEE_MI = "EMPLOYEE_MI";
    public static final String RESIDENT_MI = "RESIDENT_MI";
    public static final String SELF_PAY = "SELF_PAY";

    public static final String SPLIT_CONFIRMED = "CONFIRMED";
    public static final String SPLIT_PENDING_INSURANCE = "PENDING_INSURANCE";
    /** 作废行拆分状态：自付/报销清零，不计入任何拆分汇总。 */
    public static final String SPLIT_VOID = "VOID";

    private static final BigDecimal DEFAULT_EMPLOYEE_RATE = new BigDecimal("0.80");
    private static final BigDecimal DEFAULT_RESIDENT_RATE = new BigDecimal("0.60");

    private final BigDecimal employeeRate;
    private final BigDecimal residentRate;

    public InsuranceSplitService(
            @Value("${carelink.insurance.reimbursement.employee-rate:0.80}") BigDecimal employeeRate,
            @Value("${carelink.insurance.reimbursement.resident-rate:0.60}") BigDecimal residentRate
    ) {
        this.employeeRate = requireRate(employeeRate, DEFAULT_EMPLOYEE_RATE, "employee-rate");
        this.residentRate = requireRate(residentRate, DEFAULT_RESIDENT_RATE, "resident-rate");
    }

    /** 默认比例实例，供单元测试与无 Spring 场景使用。 */
    public static InsuranceSplitService withDefaults() {
        return new InsuranceSplitService(DEFAULT_EMPLOYEE_RATE, DEFAULT_RESIDENT_RATE);
    }

    private static BigDecimal requireRate(BigDecimal rate, BigDecimal fallback, String name) {
        BigDecimal value = rate == null ? fallback : rate;
        if (value.signum() < 0 || value.compareTo(BigDecimal.ONE) > 0) {
            throw new IllegalArgumentException(
                    "carelink.insurance.reimbursement." + name + " 必须在 0 与 1 之间: " + value);
        }
        return value;
    }

    /**
     * 一次拆分结果。待确认时 selfPayAmount/reimbursableAmount 为 null，
     * 两 flag 按项目可报销标记（可报销 0/1、不可报销 1/0）；
     * 已确认时 selfPayFlag=是否全额自付、reimbursableFlag=报销金额是否大于 0。
     */
    public record Split(
            BigDecimal selfPayAmount,
            BigDecimal reimbursableAmount,
            String splitStatus,
            String splitRuleSource,
            boolean selfPayFlag,
            boolean reimbursableFlag
    ) {
        public boolean pending() {
            return SPLIT_PENDING_INSURANCE.equals(splitStatus);
        }
    }

    /** 费用行有效分类 + 有效拆分（落库值优先，存量即时补算）。 */
    public record Resolved(Category category, Split split) {
    }

    public record Summary(
            BigDecimal occurredAmount,
            BigDecimal settledAmount,
            BigDecimal selfPayAmount,
            BigDecimal reimbursableAmount,
            BigDecimal pendingSplitAmount,
            List<CategorySummary> categories,
            List<DailySummary> daily
    ) {
    }

    public Split split(BigDecimal amount, String insuranceType, boolean reimbursableItem) {
        BigDecimal total = amount == null ? BigDecimal.ZERO.setScale(2) : DischargeRules.money(amount);
        if (!reimbursableItem) {
            return confirmed(total, total, BigDecimal.ZERO.setScale(2), "NON_REIMBURSABLE");
        }
        String type = insuranceType == null ? null : insuranceType.trim();
        if (SELF_PAY.equals(type)) {
            return confirmed(total, total, BigDecimal.ZERO.setScale(2), "SELF_PAY:0");
        }
        if (EMPLOYEE_MI.equals(type)) {
            return byRate(total, employeeRate, EMPLOYEE_MI);
        }
        if (RESIDENT_MI.equals(type)) {
            return byRate(total, residentRate, RESIDENT_MI);
        }
        // COMMERCIAL / CROSS_PROVINCE / 未知 / NULL：不默认自费，留空待医保确认。
        String pendingType = type == null || type.isEmpty() ? "UNKNOWN" : type;
        return new Split(null, null, SPLIT_PENDING_INSURANCE,
                SPLIT_PENDING_INSURANCE + ":" + pendingType, false, true);
    }

    private Split byRate(BigDecimal total, BigDecimal rate, String insuranceType) {
        BigDecimal reimbursable = total.multiply(rate).setScale(2, RoundingMode.HALF_UP);
        BigDecimal selfPay = total.subtract(reimbursable).setScale(2, RoundingMode.HALF_UP);
        return confirmed(total, selfPay, reimbursable,
                insuranceType + ":" + rate.stripTrailingZeros().toPlainString());
    }

    private Split confirmed(BigDecimal total, BigDecimal selfPay, BigDecimal reimbursable, String ruleSource) {
        boolean fullSelfPay = total.signum() > 0 && selfPay.compareTo(total) == 0;
        return new Split(selfPay, reimbursable, SPLIT_CONFIRMED, ruleSource,
                fullSelfPay, reimbursable.signum() > 0);
    }

    /** 把目录分类与拆分同步写回费用行（调用方负责落库）。 */
    public void apply(InpatientChargeItemEntity row, String insuranceType, Entry entry) {
        Split split = split(row.getAmount(), insuranceType, entry.reimbursable());
        row.setCategory(entry.category().name());
        row.setSelfPayAmount(split.selfPayAmount());
        row.setReimbursableAmount(split.reimbursableAmount());
        row.setSplitStatus(split.splitStatus());
        row.setSplitRuleSource(split.splitRuleSource());
        row.setSelfPayFlag(split.selfPayFlag() ? 1 : 0);
        row.setReimbursableFlag(split.reimbursableFlag() ? 1 : 0);
    }

    /** 作废行拆分清零结果：金额 0.00/0.00、双 flag 0、状态 VOID。 */
    public static Split voidSplit() {
        BigDecimal zero = BigDecimal.ZERO.setScale(2);
        return new Split(zero, zero, SPLIT_VOID, SPLIT_VOID, false, false);
    }

    /** 作废时把拆分列清零写回费用行（分类保留，调用方负责落库）。 */
    public void applyVoid(InpatientChargeItemEntity row) {
        Split split = voidSplit();
        row.setCategory(effectiveCategory(row).name());
        row.setSelfPayAmount(split.selfPayAmount());
        row.setReimbursableAmount(split.reimbursableAmount());
        row.setSplitStatus(split.splitStatus());
        row.setSplitRuleSource(split.splitRuleSource());
        row.setSelfPayFlag(0);
        row.setReimbursableFlag(0);
    }

    /**
     * 调整/作废等只有费用行本身的场景：分类取已落库值，缺失时按来源+编码重新分类；
     * 存量行若曾被显式标记全自费且不可报销（selfPayFlag=1 且 reimbursableFlag=0），
     * 保留其不可报销属性，不被分类默认值覆盖。VOID 行不按金额重算拆分，直接清零。
     */
    public void applyForRow(InpatientChargeItemEntity row, String insuranceType) {
        if (DischargeRules.VOID.equals(row.getStatus())) {
            applyVoid(row);
            return;
        }
        Category category = effectiveCategory(row);
        boolean reimbursable = category.reimbursableByDefault() && !explicitlyNonReimbursable(row);
        apply(row, insuranceType, new Entry(category, reimbursable,
                ChargeCatalog.classify(row.getSourceType(), row.getItemCode(), null).priceSource()));
    }

    /**
     * 有效拆分：已落库确认拆分且与金额勾稽一致时直接使用（历史不随配置变化）；
     * 否则（存量拆分列为空、待确认但医保已明确、勾稽不一致）按当前规则即时补算，不写库。
     */
    public Resolved resolve(InpatientChargeItemEntity row, String insuranceType) {
        Category category = effectiveCategory(row);
        if (DischargeRules.VOID.equals(row.getStatus())) {
            // 存量 VOID 行可能残留作废前拆分列：展示一律清零标注，不按金额补算。
            return new Resolved(category, voidSplit());
        }
        BigDecimal total = row.getAmount() == null
                ? BigDecimal.ZERO.setScale(2) : DischargeRules.money(row.getAmount());
        if (SPLIT_CONFIRMED.equals(row.getSplitStatus())
                && row.getSelfPayAmount() != null && row.getReimbursableAmount() != null
                && DischargeRules.money(row.getSelfPayAmount())
                        .add(DischargeRules.money(row.getReimbursableAmount())).compareTo(total) == 0) {
            BigDecimal selfPay = DischargeRules.money(row.getSelfPayAmount());
            BigDecimal reimbursable = DischargeRules.money(row.getReimbursableAmount());
            Split stored = new Split(selfPay, reimbursable, SPLIT_CONFIRMED, row.getSplitRuleSource(),
                    total.signum() > 0 && selfPay.compareTo(total) == 0,
                    reimbursable.signum() > 0);
            return new Resolved(category, stored);
        }
        boolean reimbursable = category.reimbursableByDefault() && !explicitlyNonReimbursable(row);
        return new Resolved(category, split(total, insuranceType, reimbursable));
    }

    public Category effectiveCategory(InpatientChargeItemEntity row) {
        Category stored = ChargeCatalog.fromCode(row.getCategory());
        if (stored != null) {
            return stored;
        }
        return ChargeCatalog.classify(row.getSourceType(), row.getItemCode(), null).category();
    }

    private boolean explicitlyNonReimbursable(InpatientChargeItemEntity row) {
        // 仅存量/人工标记同时满足两 flag 时才视为显式不可报销；
        // 新拆分写入的自费行带 CONFIRMED 状态，resolve 已优先走落库拆分，不会误判。
        return row.getSplitStatus() == null
                && row.getSelfPayFlag() != null && row.getSelfPayFlag() != 0
                && row.getReimbursableFlag() != null && row.getReimbursableFlag() == 0;
    }

    /**
     * 账户汇总：只计非 VOID 行。selfPay/reimbursable 只汇总已确认拆分，
     * 待确认金额单列 pendingSplitAmount，保证
     * occurred = selfPay + reimbursable + pendingSplit。
     * 分类/按日桶内 selfPay/reimbursable 为桶内已确认之和（无确认时 0.00），
     * 桶内待确认 = amount − selfPay − reimbursable。
     */
    public Summary summarize(List<InpatientChargeItemEntity> rows, String insuranceType) {
        BigDecimal occurred = BigDecimal.ZERO.setScale(2);
        BigDecimal settled = BigDecimal.ZERO.setScale(2);
        BigDecimal selfPayTotal = BigDecimal.ZERO.setScale(2);
        BigDecimal reimbursableTotal = BigDecimal.ZERO.setScale(2);
        BigDecimal pendingTotal = BigDecimal.ZERO.setScale(2);
        Map<Category, Bucket> byCategory = new EnumMap<>(Category.class);
        Map<LocalDate, Bucket> byDay = new TreeMap<>(Comparator.nullsLast(Comparator.naturalOrder()));
        if (rows != null) {
            for (InpatientChargeItemEntity row : rows) {
                if (row == null || row.getAmount() == null || DischargeRules.VOID.equals(row.getStatus())) {
                    continue;
                }
                BigDecimal amount = DischargeRules.money(row.getAmount());
                occurred = occurred.add(amount);
                if (DischargeRules.SETTLED.equals(row.getStatus())) {
                    settled = settled.add(amount);
                }
                Resolved resolved = resolve(row, insuranceType);
                Split split = resolved.split();
                BigDecimal selfPay = split.pending() ? BigDecimal.ZERO.setScale(2) : split.selfPayAmount();
                BigDecimal reimbursable = split.pending()
                        ? BigDecimal.ZERO.setScale(2) : split.reimbursableAmount();
                if (split.pending()) {
                    pendingTotal = pendingTotal.add(amount);
                } else {
                    selfPayTotal = selfPayTotal.add(selfPay);
                    reimbursableTotal = reimbursableTotal.add(reimbursable);
                }
                byCategory.computeIfAbsent(resolved.category(), key -> new Bucket())
                        .add(amount, selfPay, reimbursable);
                byDay.computeIfAbsent(row.getChargeDate(), key -> new Bucket())
                        .add(amount, selfPay, reimbursable);
            }
        }
        List<CategorySummary> categories = new ArrayList<>();
        for (Category category : Category.values()) {
            Bucket bucket = byCategory.get(category);
            if (bucket != null) {
                categories.add(new CategorySummary(category.name(), category.label(),
                        bucket.amount, bucket.selfPay, bucket.reimbursable, bucket.count));
            }
        }
        List<DailySummary> daily = new ArrayList<>();
        byDay.forEach((date, bucket) -> daily.add(
                new DailySummary(date, bucket.amount, bucket.selfPay, bucket.reimbursable)));
        return new Summary(occurred, settled, selfPayTotal, reimbursableTotal, pendingTotal,
                List.copyOf(categories), List.copyOf(daily));
    }

    private static final class Bucket {
        private BigDecimal amount = BigDecimal.ZERO.setScale(2);
        private BigDecimal selfPay = BigDecimal.ZERO.setScale(2);
        private BigDecimal reimbursable = BigDecimal.ZERO.setScale(2);
        private int count;

        private void add(BigDecimal amount, BigDecimal selfPay, BigDecimal reimbursable) {
            this.amount = this.amount.add(amount);
            this.selfPay = this.selfPay.add(selfPay);
            this.reimbursable = this.reimbursable.add(reimbursable);
            this.count++;
        }
    }
}
