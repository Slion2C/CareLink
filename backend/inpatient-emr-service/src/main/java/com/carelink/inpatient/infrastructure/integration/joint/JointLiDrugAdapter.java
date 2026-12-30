package com.carelink.inpatient.infrastructure.integration.joint;

import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.domain.exception.InpatientException;
import com.carelink.inpatient.application.port.LiDrugPort;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

/**
 * 李组药品与用药安全 joint 适配器（LI-DRUG-01~04）。非法入参本地 400，外部故障 fail-closed 424。
 *
 * <p>主数据 ID：Port 边界恒为沈组药品 ID，出站经 {@link LiMasterDataIdMapping}
 * 翻译为李组目录 ID（头孢克肟沈组 10 → 李组 6、布洛芬沈组 6 → 李组 7），李组响应 ID 反查回沈组 ID；
 * joint 目录只展示李组已映射药品，未映射条目过滤；
 * 无对应药品（华法林/阿司匹林/奥司他韦等）下单时本地拦截，不发李组，防串药。</p>
 */
@Component
@ConditionalOnProperty(name = "carelink.integration.mode", havingValue = "joint")
public class JointLiDrugAdapter implements LiDrugPort {

    private final LiInternalFeignClient li;

    public JointLiDrugAdapter(LiInternalFeignClient li) {
        this.li = li;
    }

    @Override
    public List<LiDrugItem> listDrugs(String keyword) {
        String kw = trimToNull(keyword);
        List<LiDrugItem> result = externalCall(() -> {
            RemoteEnvelope<LiInternalFeignClient.DrugList> envelope = li.listDrugs(kw);
            LiInternalFeignClient.DrugList data =
                    JointErrorMapper.unwrap(envelope.code(), envelope.message(), envelope.data());
            // 李组真实返回 data:{items:[...]}，DrugList 已兼容旧 data:[...]
            return data == null ? null : data.items();
        }, "药品目录");
        return result == null ? List.of() : result.stream()
                .filter(java.util.Objects::nonNull)
                // joint 目录只展示李组有的已映射药品，未映射条目过滤不展示
                .filter(item -> LiMasterDataIdMapping.drugToShen(item.drugId()).isPresent())
                .map(JointLiDrugAdapter::toShenCatalogItem)
                .toList();
    }

    /**
     * 李组目录条目 → 沈组口径：已映射者 ID 反查回沈组
     * （李组 6 头孢克肟 → 沈组 10、李组 7 布洛芬 → 沈组 6）；
     * 目录列表已过滤未映射条目，详情响应若出现未映射 ID 仍标记 enabled=false 防串药。
     */
    private static LiDrugItem toShenCatalogItem(LiDrugItem item) {
        return LiMasterDataIdMapping.drugToShen(item.drugId())
                .map(shenId -> new LiDrugItem(shenId, item.drugName(), item.drugFormat(),
                        item.drugPrice(), item.stockQuantity(), item.substituteGroup(), item.enabled()))
                .orElseGet(() -> new LiDrugItem(item.drugId(), item.drugName(), item.drugFormat(),
                        item.drugPrice(), item.stockQuantity(), item.substituteGroup(), false));
    }

    /** 对李组开放的处方查询等入站响应：明细药品 ID 翻译为李组目录 ID，无对应明确失败防串药。 */
    @Override
    public String externalDrugId(String shenDrugId) {
        return LiMasterDataIdMapping.drugToLi(required(shenDrugId, "药品编号"));
    }

    /** 李组响应中的药品 ID 反查回沈组 ID；无对应时原样保留（宽容兼容，不丢信息）。 */
    private static String toShenDrugId(String liDrugId) {
        return LiMasterDataIdMapping.drugToShen(liDrugId).orElse(liDrugId);
    }

    // LI-DRUG-02：enabled 缺失（07 文档无此字段）时 LiDrugItem.enabled=null，按启用处理，
    // 仅明确 false 判停用，见 LiDrugItem.isEnabled()。
    @Override
    public LiDrugItem getDrug(String drugId) {
        String liId = LiMasterDataIdMapping.drugToLi(required(drugId, "药品编号"));
        LiDrugItem item = externalCall(() -> {
            RemoteEnvelope<LiDrugItem> envelope = li.getDrug(liId);
            return JointErrorMapper.unwrap(envelope.code(), envelope.message(), envelope.data());
        }, "药品详情");
        return item == null ? null : toShenCatalogItem(item);
    }

    @Override
    public StockCheckResult checkStock(List<StockCheckItem> items) {
        if (items == null || items.isEmpty()) {
            throw new DomainExceptions.ValidationException("库存预检明细不能为空");
        }
        List<StockCheckItem> validated = new ArrayList<>();
        for (StockCheckItem item : items) {
            if (item == null) {
                throw new DomainExceptions.ValidationException("库存预检明细不能包含空行");
            }
            String liDrugId = LiMasterDataIdMapping.drugToLi(required(item.drugId(), "药品编号"));
            if (item.drugNumber() == null || item.drugNumber().signum() <= 0) {
                throw new DomainExceptions.ValidationException("库存预检数量必须大于 0");
            }
            validated.add(new StockCheckItem(liDrugId, item.drugNumber()));
        }
        StockCheckRequest request = new StockCheckRequest(List.copyOf(validated));
        return externalCall(() -> {
            RemoteEnvelope<StockCheckResult> envelope = li.checkStock(request);
            StockCheckResult result = JointErrorMapper.unwrap(envelope.code(), envelope.message(), envelope.data());
            if (result == null) {
                throw new DomainExceptions.ExternalServiceException("库存预检返回为空");
            }
            // 缺货明细李组 ID 反查回沈组 ID，处方侧按沈组口径展示/核对。
            return new StockCheckResult(result.enough(), result.shortageItems().stream()
                    .map(shortage -> new ShortageItem(toShenDrugId(shortage.drugId()),
                            shortage.drugName(), shortage.drugNumber(), shortage.stockQuantity()))
                    .toList());
        }, "库存预检");
    }

    @Override
    public InteractionCheckResult checkInteractions(List<InteractionCheckItem> items) {
        if (items == null || items.isEmpty()) {
            throw new DomainExceptions.ValidationException("相互作用检查明细不能为空");
        }
        // 李组只认 {drugIds:[...]}（旧 {items:[...]} 400），去重保序只发编号
        List<String> drugIds = new ArrayList<>();
        for (InteractionCheckItem item : items) {
            if (item == null) {
                throw new DomainExceptions.ValidationException("相互作用检查明细不能包含空行");
            }
            String liDrugId = LiMasterDataIdMapping.drugToLi(required(item.drugId(), "药品编号"));
            if (!drugIds.contains(liDrugId)) {
                drugIds.add(liDrugId);
            }
        }
        LiInternalFeignClient.LiInteractionCheckRequest request =
                new LiInternalFeignClient.LiInteractionCheckRequest(List.copyOf(drugIds));
        return externalCall(() -> {
            RemoteEnvelope<InteractionCheckResult> envelope = li.checkInteractions(request);
            InteractionCheckResult result = JointErrorMapper.unwrap(envelope.code(), envelope.message(), envelope.data());
            if (result == null) {
                throw new DomainExceptions.ExternalServiceException("相互作用检查返回为空");
            }
            // LI-DRUG-04 宽容解析已在 InteractionCheckResult 紧凑构造器完成：
            // blocked 缺失按 HIGH 等阻断级警告推导、unchecked 缺失默认 true、未知 severity 不崩。
            // 警告中的李组 ID 反查回沈组 ID 后再上抛（落单/展示恒沈组口径）。
            return new InteractionCheckResult(result.unchecked(), result.blocked(),
                    result.warnings().stream()
                            .map(warning -> new InteractionWarning(
                                    toShenDrugId(warning.drugId()),
                                    toShenDrugId(warning.relatedDrugId()),
                                    warning.severity(), warning.message()))
                            .toList());
        }, "相互作用检查");
    }

    @Override
    public PrescriptionAdviceResult prescriptionAdvice(PrescriptionAdviceRequest request,
            String idempotencyKey) {
        if (request == null || request.items() == null || request.items().isEmpty()) {
            return PrescriptionAdviceResult.unchecked("拟开药品为空，未能获取审核建议，请人工复核。");
        }
        try {
            List<PrescriptionAdviceItem> mapped = request.items().stream()
                    .filter(java.util.Objects::nonNull)
                    .map(item -> new PrescriptionAdviceItem(
                            LiMasterDataIdMapping.drugToLi(required(item.drugId(), "药品编号")),
                            item.drugUsage(), item.drugNumber()))
                    .toList();
            String key = idempotencyKey == null || idempotencyKey.isBlank()
                    ? java.util.UUID.randomUUID().toString() : idempotencyKey.trim();
            RemoteEnvelope<PrescriptionAdviceResult> envelope = li.prescriptionAdvice(key,
                    new PrescriptionAdviceRequest(request.registrationId(), request.patientId(),
                            request.doctorId(), request.diagnosis(),
                            request.previousPrescriptionNo(), mapped));
            PrescriptionAdviceResult data =
                    JointErrorMapper.unwrap(envelope.code(), envelope.message(), envelope.data());
            return data == null
                    ? PrescriptionAdviceResult.unchecked("审核建议返回为空，请结合过敏史人工复核。")
                    : data;
        } catch (RuntimeException ex) {
            // 建议仅供参考：李组接口未上线/故障时降级 UNCHECKED，不阻断医生保存，也不冒充通过。
            return PrescriptionAdviceResult.unchecked("审核建议暂不可用，请结合过敏史人工复核。");
        }
    }

    private static String required(String raw, String label) {
        if (raw == null || raw.isBlank()) {
            throw new DomainExceptions.ValidationException(label + "不能为空");
        }
        return raw.trim();
    }

    private static String trimToNull(String raw) {
        return raw == null || raw.isBlank() ? null : raw.trim();
    }

    private static <T> T externalCall(Supplier<T> action, String label) {
        try {
            return action.get();
        } catch (InpatientException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            throw new DomainExceptions.ExternalServiceException(label + "调用失败", ex);
        }
    }
}
