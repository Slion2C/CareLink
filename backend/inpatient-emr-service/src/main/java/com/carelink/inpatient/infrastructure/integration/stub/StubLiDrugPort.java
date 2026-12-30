package com.carelink.inpatient.infrastructure.integration.stub;

import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.application.port.LiDrugPort;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 李组药品与用药安全本地桩（local-stub）。库存预检只读不扣减；知识不足显式 unchecked=true。
 */
@Component
@ConditionalOnProperty(name = "carelink.integration.mode", havingValue = "local-stub", matchIfMissing = true)
public class StubLiDrugPort implements LiDrugPort {

    private static final String EXTERNAL_FAILURE_DRUG_ID = "999";

    private final Object lock = new Object();
    private final Map<String, DrugState> catalog = new LinkedHashMap<>();

    public StubLiDrugPort() {
        resetCatalog();
    }

    /**
     * 测试辅助：恢复内置默认药品目录与库存。
     */
    public void resetCatalog() {
        synchronized (lock) {
            catalog.clear();
            put(new DrugState("5", "阿莫西林胶囊", "0.25g*24粒", new BigDecimal("18.00"),
                    new BigDecimal("100"), "BETA_LACTAM", true));
            put(new DrugState("6", "布洛芬缓释胶囊", "0.3g*20粒", new BigDecimal("24.50"),
                    new BigDecimal("50"), "NSAID", true));
            put(new DrugState("7", "华法林钠片", "2.5mg*60片", new BigDecimal("15.00"),
                    new BigDecimal("30"), "ANTICOAGULANT", true));
            put(new DrugState("8", "阿司匹林肠溶片", "100mg*30片", new BigDecimal("12.00"),
                    new BigDecimal("30"), "ANTIPLATELET", true));
            put(new DrugState("9", "奥司他韦胶囊", "75mg*10粒", new BigDecimal("88.00"),
                    new BigDecimal("1"), "ANTIVIRAL", true));
            put(new DrugState("99", "已停用历史药", "10mg*10片", new BigDecimal("5.00"),
                    new BigDecimal("20"), "LEGACY", false));
        }
    }

    /**
     * 测试辅助：调整指定药品库存（不改变启停状态与其他药品）。
     */
    public void setStock(String drugId, BigDecimal stock) {
        String id = required(drugId, "药品编号");
        if (stock == null || stock.signum() < 0) {
            throw new DomainExceptions.ValidationException("库存数量不能为空且不能为负");
        }
        synchronized (lock) {
            if (EXTERNAL_FAILURE_DRUG_ID.equals(id)) {
                throw new DomainExceptions.ExternalServiceException("药品服务暂不可用");
            }
            DrugState state = catalog.get(id);
            if (state == null) {
                throw new DomainExceptions.ResourceNotFoundException("药品不存在: " + id);
            }
            state.stock = stock;
        }
    }

    /**
     * 测试辅助：读取当前库存快照。
     */
    public BigDecimal stockOf(String drugId) {
        String id = required(drugId, "药品编号");
        synchronized (lock) {
            if (EXTERNAL_FAILURE_DRUG_ID.equals(id)) {
                throw new DomainExceptions.ExternalServiceException("药品服务暂不可用");
            }
            DrugState state = catalog.get(id);
            if (state == null) {
                throw new DomainExceptions.ResourceNotFoundException("药品不存在: " + id);
            }
            return state.stock;
        }
    }

    @Override
    public List<LiDrugItem> listDrugs(String keyword) {
        String kw = keyword == null || keyword.isBlank() ? null : keyword.trim().toLowerCase(Locale.ROOT);
        synchronized (lock) {
            List<LiDrugItem> result = new ArrayList<>();
            for (DrugState state : catalog.values()) {
                if (!state.enabled) {
                    continue;
                }
                if (kw != null
                        && !state.name.toLowerCase(Locale.ROOT).contains(kw)
                        && !state.id.toLowerCase(Locale.ROOT).contains(kw)
                        && !state.substituteGroup.toLowerCase(Locale.ROOT).contains(kw)) {
                    continue;
                }
                result.add(state.view());
            }
            return List.copyOf(result);
        }
    }

    @Override
    public LiDrugItem getDrug(String drugId) {
        String id = required(drugId, "药品编号");
        synchronized (lock) {
            if (EXTERNAL_FAILURE_DRUG_ID.equals(id)) {
                throw new DomainExceptions.ExternalServiceException("药品服务暂不可用");
            }
            DrugState state = catalog.get(id);
            if (state == null) {
                throw new DomainExceptions.ResourceNotFoundException("药品不存在: " + id);
            }
            return state.view();
        }
    }

    @Override
    public StockCheckResult checkStock(List<StockCheckItem> items) {
        if (items == null || items.isEmpty()) {
            throw new DomainExceptions.ValidationException("库存预检明细不能为空");
        }
        Map<String, BigDecimal> totals = new LinkedHashMap<>();
        for (StockCheckItem item : items) {
            if (item == null) {
                throw new DomainExceptions.ValidationException("库存预检明细不能包含空行");
            }
            String drugId = required(item.drugId(), "药品编号");
            if (item.drugNumber() == null || item.drugNumber().signum() <= 0) {
                throw new DomainExceptions.ValidationException("库存预检数量必须大于 0");
            }
            totals.merge(drugId, item.drugNumber(), BigDecimal::add);
        }
        synchronized (lock) {
            List<ShortageItem> shortages = new ArrayList<>();
            for (Map.Entry<String, BigDecimal> entry : totals.entrySet()) {
                String drugId = entry.getKey();
                BigDecimal demand = entry.getValue();
                if (EXTERNAL_FAILURE_DRUG_ID.equals(drugId)) {
                    throw new DomainExceptions.ExternalServiceException("药品服务暂不可用");
                }
                DrugState state = catalog.get(drugId);
                if (state == null) {
                    throw new DomainExceptions.ResourceNotFoundException("药品不存在: " + drugId);
                }
                if (!state.enabled) {
                    shortages.add(new ShortageItem(drugId, state.name, demand, BigDecimal.ZERO));
                    continue;
                }
                if (state.stock.compareTo(demand) < 0) {
                    shortages.add(new ShortageItem(drugId, state.name, demand, state.stock));
                }
            }
            // 绝不修改 catalog 中任何库存数值。
            return new StockCheckResult(shortages.isEmpty(), shortages);
        }
    }

    @Override
    public InteractionCheckResult checkInteractions(List<InteractionCheckItem> items) {
        if (items == null || items.isEmpty()) {
            throw new DomainExceptions.ValidationException("相互作用检查明细不能为空");
        }
        Set<String> drugIds = new LinkedHashSet<>();
        for (InteractionCheckItem item : items) {
            if (item == null) {
                throw new DomainExceptions.ValidationException("相互作用检查明细不能包含空行");
            }
            drugIds.add(required(item.drugId(), "药品编号"));
        }
        synchronized (lock) {
            if (drugIds.contains(EXTERNAL_FAILURE_DRUG_ID)) {
                throw new DomainExceptions.ExternalServiceException("药品服务暂不可用");
            }
            List<InteractionWarning> unknownWarnings = new ArrayList<>();
            for (String drugId : drugIds) {
                if (!catalog.containsKey(drugId)) {
                    unknownWarnings.add(new InteractionWarning(
                            drugId,
                            null,
                            "UNKNOWN",
                            "知识库未收录该药品，相互作用风险未知"
                    ));
                }
            }
            if (!unknownWarnings.isEmpty()) {
                return new InteractionCheckResult(true, false, unknownWarnings);
            }
            if (drugIds.contains("7") && drugIds.contains("8")) {
                return new InteractionCheckResult(false, true, List.of(new InteractionWarning(
                        "7",
                        "8",
                        "HIGH",
                        "华法林钠与阿司匹林联用显著增加严重出血风险，禁止联用"
                )));
            }
            return new InteractionCheckResult(false, false, List.of());
        }
    }

    @Override
    public PrescriptionAdviceResult prescriptionAdvice(PrescriptionAdviceRequest request,
            String idempotencyKey) {
        if (request == null || request.items() == null || request.items().isEmpty()) {
            return PrescriptionAdviceResult.unchecked("拟开药品为空，未能获取审核建议，请人工复核。");
        }
        String names;
        synchronized (lock) {
            names = request.items().stream()
                    .filter(java.util.Objects::nonNull)
                    .map(item -> {
                        DrugState state = catalog.get(item.drugId());
                        return state == null ? item.drugId() : state.name;
                    })
                    .collect(java.util.stream.Collectors.joining("、"));
        }
        // 本地演示桩不冒充真实审方：UNCHECKED + 明确标注演示。
        return new PrescriptionAdviceResult(null, "UNCHECKED",
                "本地演示审核建议：已收到拟开药品（" + names + "），"
                        + "请结合过敏史与患者情况确认，最终审方以药师决定为准。",
                List.of(), null, false, true, null, List.of());
    }

    private void put(DrugState state) {
        catalog.put(state.id, state);
    }

    private static String required(String raw, String label) {
        if (raw == null || raw.isBlank()) {
            throw new DomainExceptions.ValidationException(label + "不能为空");
        }
        return raw.trim();
    }

    private static final class DrugState {
        private final String id;
        private final String name;
        private final String format;
        private final BigDecimal price;
        private BigDecimal stock;
        private final String substituteGroup;
        private final boolean enabled;

        private DrugState(
                String id,
                String name,
                String format,
                BigDecimal price,
                BigDecimal stock,
                String substituteGroup,
                boolean enabled
        ) {
            this.id = id;
            this.name = name;
            this.format = format;
            this.price = price;
            this.stock = stock;
            this.substituteGroup = substituteGroup;
            this.enabled = enabled;
        }

        private LiDrugItem view() {
            // enabled 显式返回启停；joint 下李组缺失该字段时按启用处理（LiDrugItem.isEnabled）。

            return new LiDrugItem(id, name, format, price, stock, substituteGroup, enabled);
        }
    }
}
