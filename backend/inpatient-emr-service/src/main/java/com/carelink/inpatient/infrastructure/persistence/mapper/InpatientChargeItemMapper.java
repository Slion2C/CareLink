package com.carelink.inpatient.infrastructure.persistence.mapper;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientChargeItemEntity;

import java.util.List;

public interface InpatientChargeItemMapper extends BaseMapper<InpatientChargeItemEntity> {

    default List<InpatientChargeItemEntity> selectByEncounterForUpdate(Long encounterId) {
        return selectList(new LambdaQueryWrapper<InpatientChargeItemEntity>()
                .eq(InpatientChargeItemEntity::getEncounterId, encounterId)
                .orderByAsc(InpatientChargeItemEntity::getId)
                .last("FOR UPDATE"));
    }

    default InpatientChargeItemEntity selectByChargeKeyForUpdate(String chargeKey) {
        return selectOne(new LambdaQueryWrapper<InpatientChargeItemEntity>()
                .eq(InpatientChargeItemEntity::getChargeKey, chargeKey)
                .last("FOR UPDATE"));
    }

    default InpatientChargeItemEntity selectByIdForUpdate(Long chargeId) {
        return selectOne(new LambdaQueryWrapper<InpatientChargeItemEntity>()
                .eq(InpatientChargeItemEntity::getId, chargeId)
                .last("FOR UPDATE"));
    }
}
