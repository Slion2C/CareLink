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
        return result == null ? List.of() : result.stream().filter(java.util.Objects::nonNull).toList();
    }

    // LI-DRUG-02：enabled 缺失（07 文档无此字段）时 LiDrugItem.enabled=null，按启用处理，
    // 仅明确 false 判停用，见 LiDrugItem.isEnabled()。
    @Override
    public LiDrugItem getDrug(String drugId) {
        String id = required(drugId, "药品编号");
        return externalCall(() -> {
            RemoteEnvelope<LiDrugItem> envelope = li.getDrug(id);
            return JointErrorMapper.unwrap(envelope.code(), envelope.message(), envelope.data());
        }, "药品详情");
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
            String drugId = required(item.drugId(), "药品编号");
            if (item.drugNumber() == null || item.drugNumber().signum() <= 0) {
                throw new DomainExceptions.ValidationException("库存预检数量必须大于 0");
            }
            validated.add(new StockCheckItem(drugId, item.drugNumber()));
        }
        StockCheckRequest request = new StockCheckRequest(List.copyOf(validated));
        return externalCall(() -> {
            RemoteEnvelope<StockCheckResult> envelope = li.checkStock(request);
            StockCheckResult result = JointErrorMapper.unwrap(envelope.code(), envelope.message(), envelope.data());
            if (result == null) {
                throw new DomainExceptions.ExternalServiceException("库存预检返回为空");
            }
            return result;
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
            String drugId = required(item.drugId(), "药品编号");
            if (!drugIds.contains(drugId)) {
                drugIds.add(drugId);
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
            return result;
        }, "相互作用检查");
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
