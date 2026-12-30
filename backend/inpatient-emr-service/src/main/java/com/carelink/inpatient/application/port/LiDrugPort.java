package com.carelink.inpatient.application.port;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * 李组药品与用药安全防腐层，对接 /internal/li/v1 的 4 个接口：
 * LI-DRUG-01 目录、LI-DRUG-02 详情/权威定价、LI-DRUG-03 库存预检、LI-DRUG-04 相互作用检查。
 * 与既有住院域 PharmacyPort 完全隔离，零破坏。
 *
 * <p>宽容解析原则（沈组侧适配，李组零改动）：07 文档未定义的字段缺失时不崩、不误判——
 * {@code enabled} 缺失按启用、相互作用 {@code blocked/unchecked} 缺失按安全侧推导（见各记录注释）。
 * 未知字段一律忽略，李组新增字段不影响沈组反序列化。</p>
 */
public interface LiDrugPort {

    List<LiDrugItem> listDrugs(String keyword);

    LiDrugItem getDrug(String drugId);

    /**
     * LI-DRUG-03：只校验，绝不预扣或锁定库存。
     */
    StockCheckResult checkStock(List<StockCheckItem> items);

    /**
     * LI-DRUG-04：知识不足必须返回 unchecked=true，严禁冒充无相互作用。
     */
    InteractionCheckResult checkInteractions(List<InteractionCheckItem> items);

    /**
     * 李组开方前审核建议（内部接口 POST /internal/li/v1/prescription-advice，
     * X-Service-Token 鉴权）：门诊医生选好拟开药品、保存处方前调用，
     * 李组按拟开明细/诊断/过敏史（purpose=PHARMACY_REVIEW）/库存/相互作用返回建议。
     * 建议不是药师审方结论、不写处方/缴费/库存，医生看完仍自己保存处方；
     * 信息不足或 AI 失败一律 UNCHECKED，不得落成 PASS。不可用返回 null 或 UNCHECKED。
     */
    default PrescriptionAdviceResult prescriptionAdvice(PrescriptionAdviceRequest request,
            String idempotencyKey) {
        return null;
    }

    /**
     * 沈组药品 ID → 对李组开放接口（SH-RX-06 处方查询等）应返回的药品 ID。
     * joint 模式翻译为李组目录 ID（沈组 10 头孢克肟 → 李组 6、沈组 6 布洛芬 → 李组 7），
     * 绝不把沈组 ID 直接给李组（同号异物会串药）；无对应时抛状态冲突明确失败。
     * local-stub 无李组目录，恒等返回。
     */
    default String externalDrugId(String shenDrugId) {
        return shenDrugId;
    }

    record PrescriptionAdviceItem(String drugId, String drugUsage, BigDecimal drugNumber) {
    }

    /** 开方前尚无处方号：传挂号/患者/医生/诊断/拟开明细，重开时带原处方号。 */
    record PrescriptionAdviceRequest(
            String registrationId,
            String patientId,
            String doctorId,
            String diagnosis,
            String previousPrescriptionNo,
            List<PrescriptionAdviceItem> items
    ) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record PrescriptionAdviceResult(
            String adviceId,
            String aiSuggestion,
            String aiRemark,
            List<String> warnings,
            String allergyStatus,
            Boolean allergyFetched,
            Boolean interactionUnchecked,
            Boolean stockEnough,
            List<JsonNode> shortageItems
    ) {
        public PrescriptionAdviceResult {
            warnings = warnings == null ? List.of()
                    : warnings.stream().filter(w -> w != null && !w.isBlank()).toList();
            shortageItems = shortageItems == null ? List.of() : List.copyOf(shortageItems);
            // 安全侧：建议缺失/非法一律 UNCHECKED，不冒充 PASS。
            aiSuggestion = aiSuggestion == null ? "UNCHECKED" : aiSuggestion.trim().toUpperCase(Locale.ROOT);
            if (!aiSuggestion.equals("PASS") && !aiSuggestion.equals("REJECT")) {
                aiSuggestion = "UNCHECKED";
            }
        }

        public static PrescriptionAdviceResult unchecked(String remark) {
            return new PrescriptionAdviceResult(null, "UNCHECKED", remark, List.of(),
                    null, false, true, null, List.of());
        }
    }

    /**
     * LI-DRUG-01/02 药品条目。07 文档字段清单无 {@code enabled}，故改为可空 {@link Boolean}：
     * 缺失（null）按启用处理，仅明确 {@code false} 才判停用拒绝开方，避免李组按文档返回时
     * 全部药品被误判停用。判断启停请用 {@link #isEnabled()}，不要直接拆箱 {@code enabled()}。
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    record LiDrugItem(
            String drugId,
            String drugName,
            String drugFormat,
            BigDecimal drugPrice,
            BigDecimal stockQuantity,
            String substituteGroup,
            Boolean enabled
    ) {
        /** enabled 缺失按启用；仅明确 false 为停用。 */
        public boolean isEnabled() {
            return !Boolean.FALSE.equals(enabled);
        }
    }

    record StockCheckItem(String drugId, BigDecimal drugNumber) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record ShortageItem(
            String drugId,
            String drugName,
            BigDecimal drugNumber,
            BigDecimal stockQuantity
    ) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record StockCheckResult(boolean enough, List<ShortageItem> shortageItems) {
        public StockCheckResult {
            shortageItems = shortageItems == null
                    ? List.of()
                    : shortageItems.stream().filter(Objects::nonNull).toList();
        }
    }

    record InteractionCheckItem(String drugId, String drugName) {
    }

    /**
     * LI-DRUG-04 警告条目。severity 宽容规范化：缺失/空白归为 {@code UNKNOWN}（知识不足，
     * 不冒充安全），其余 trim 后大写透传，未知 severity 不崩、原样保留供前端展示。
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    record InteractionWarning(
            String drugId,
            String relatedDrugId,
            String severity,
            String message
    ) {
        public InteractionWarning {
            severity = severity == null || severity.isBlank()
                    ? "UNKNOWN"
                    : severity.trim().toUpperCase(Locale.ROOT);
        }

        /** 是否属阻断级严重程度（禁忌联用）：HIGH 及等价写法。 */
        public boolean isBlockingSeverity() {
            return "HIGH".equals(severity)
                    || "CRITICAL".equals(severity)
                    || "CONTRAINDICATED".equals(severity);
        }
    }

    /**
     * LI-DRUG-04 结果。07 文档几乎未定义结构，字段缺失时按安全侧推导（沈组选择，注明于此）：
     * <ul>
     *   <li>{@code blocked} 缺失：warnings 中存在阻断级 severity（HIGH/CRITICAL/CONTRAINDICATED）
     *       即推导为阻断（blocked=true，禁止开方）；无此类警告则 false。
     *       李组明确返回 blocked 时以其为准，不覆盖。</li>
     *   <li>{@code unchecked} 缺失：默认 true，透传为处方 interactionUnchecked 标记，
     *       不冒充「已核查无相互作用」；李组明确返回时以其为准。</li>
     *   <li>{@code warnings} 缺失/含 null 行：归为空表/过滤，不崩。</li>
     * </ul>
     * 规范化后 blocked/unchecked 恒非空；调用方仍建议用 {@link #isBlocked()}/{@link #isUnchecked()}。
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    record InteractionCheckResult(
            Boolean unchecked,
            Boolean blocked,
            List<InteractionWarning> warnings
    ) {
        public InteractionCheckResult {
            warnings = warnings == null
                    ? List.of()
                    : warnings.stream().filter(Objects::nonNull).toList();
            if (blocked == null) {
                blocked = warnings.stream().anyMatch(InteractionWarning::isBlockingSeverity);
            }
            if (unchecked == null) {
                unchecked = Boolean.TRUE;
            }
        }

        /**
         * 李组真实响应适配（2026-12-28 联调实测）：李组返回
         * {@code interactions[]} + {@code uncheckedPairs[]}，沈组旧契约是
         * {@code warnings[]} + {@code blocked/unchecked}，两种形状都解析：
         * interactions 逐条映射为 warnings（字段名宽容匹配），
         * uncheckedPairs 非空即 unchecked=true（未知组合不冒充安全，
         * 即便李组同时给了 unchecked=false 也以安全侧为准）；
         * interactions/uncheckedPairs 出现且无未检组合时 unchecked=false；
         * 两组字段全缺失时维持原安全推导（unchecked 默认 true）。
         */
        @JsonCreator
        public static InteractionCheckResult fromJson(JsonNode node) {
            if (node == null || node.isNull() || !node.isObject()) {
                return new InteractionCheckResult(null, null, List.of());
            }
            List<InteractionWarning> warnings = new ArrayList<>();
            collectWarnings(node.get("warnings"), warnings);
            collectWarnings(node.get("interactions"), warnings);
            JsonNode uncheckedPairs = node.get("uncheckedPairs");
            boolean hasUncheckedPairs = uncheckedPairs != null && uncheckedPairs.isArray()
                    && !uncheckedPairs.isEmpty();
            Boolean unchecked = boolField(node, "unchecked");
            if (hasUncheckedPairs) {
                unchecked = Boolean.TRUE;
            } else if (unchecked == null
                    && (node.has("interactions") || node.has("uncheckedPairs"))) {
                unchecked = Boolean.FALSE;
            }
            return new InteractionCheckResult(unchecked, boolField(node, "blocked"), warnings);
        }

        private static void collectWarnings(JsonNode array, List<InteractionWarning> warnings) {
            if (array == null || !array.isArray()) {
                return;
            }
            for (JsonNode entry : array) {
                if (entry == null || entry.isNull()) {
                    continue;
                }
                if (entry.isTextual()) {
                    warnings.add(new InteractionWarning(null, null, null, entry.asText()));
                    continue;
                }
                warnings.add(new InteractionWarning(
                        textField(entry, "drugId", "drugId1", "firstDrugId", "drugAId", "sourceDrugId"),
                        textField(entry, "relatedDrugId", "drugId2", "secondDrugId", "drugBId", "targetDrugId"),
                        textField(entry, "severity", "level", "riskLevel", "risk"),
                        textField(entry, "message", "description", "detail", "advice", "warning")));
            }
        }

        private static String textField(JsonNode node, String... names) {
            for (String name : names) {
                JsonNode value = node.get(name);
                if (value != null && !value.isNull() && !value.asText().isBlank()) {
                    return value.asText().trim();
                }
            }
            return null;
        }

        private static Boolean boolField(JsonNode node, String name) {
            JsonNode value = node.get(name);
            return value != null && value.isBoolean() ? value.booleanValue() : null;
        }

        public boolean isBlocked() {
            return Boolean.TRUE.equals(blocked);
        }

        public boolean isUnchecked() {
            return Boolean.TRUE.equals(unchecked);
        }
    }

    record StockCheckRequest(List<StockCheckItem> items) {
    }

    record InteractionCheckRequest(List<InteractionCheckItem> items) {
    }
}
