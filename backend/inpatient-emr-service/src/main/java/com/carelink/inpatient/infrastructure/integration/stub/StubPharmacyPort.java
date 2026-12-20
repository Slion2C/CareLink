package com.carelink.inpatient.infrastructure.integration.stub;

import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.integration.port.PharmacyPort;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 药品知识尚未接入李组。任何结果都必须标明原型来源且 verified=false。
 */
@Component
public class StubPharmacyPort implements PharmacyPort {

    public static final String SOURCE_LABEL = "PROTOTYPE_SAMPLE";

    @Override
    public DrugInfo getDrug(String drugId) {
        if (drugId == null || drugId.isBlank()) {
            throw new DomainExceptions.ValidationException("药品编号不能为空");
        }
        return new DrugInfo(drugId, "未校验药品", SOURCE_LABEL, false);
    }

    @Override
    public InteractionCheckResult checkInteractions(List<DrugCheckItem> items) {
        if (items == null) {
            throw new DomainExceptions.ValidationException("相互作用检查缺少药品");
        }
        return new InteractionCheckResult(SOURCE_LABEL, false, List.of());
    }
}
