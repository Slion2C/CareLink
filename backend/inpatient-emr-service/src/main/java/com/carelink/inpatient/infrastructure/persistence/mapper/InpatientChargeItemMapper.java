package com.carelink.inpatient.infrastructure.persistence.mapper;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientChargeItemEntity;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Param;

import java.util.List;

public interface InpatientChargeItemMapper extends BaseMapper<InpatientChargeItemEntity> {

    /** 医嘱物化批量插入（多值 INSERT，同事务）；调用方预分配 ID 并填审计时间。 */
    @Insert("""
            <script>
            INSERT INTO inpatient_charge_item
              (id, charge_key, encounter_id, source_type, source_id, item_code, item_name,
               quantity, unit, unit_price, amount, charge_date, status,
               self_pay_flag, reimbursable_flag, category, self_pay_amount, reimbursable_amount,
               split_status, split_rule_source,
               created_by, created_at, updated_by, updated_at, version)
            VALUES
            <foreach collection="rows" item="row" separator=",">
              (#{row.id}, #{row.chargeKey}, #{row.encounterId}, #{row.sourceType}, #{row.sourceId},
               #{row.itemCode}, #{row.itemName}, #{row.quantity}, #{row.unit}, #{row.unitPrice},
               #{row.amount}, #{row.chargeDate}, #{row.status},
               #{row.selfPayFlag}, #{row.reimbursableFlag}, #{row.category}, #{row.selfPayAmount},
               #{row.reimbursableAmount}, #{row.splitStatus}, #{row.splitRuleSource},
               #{row.createdBy}, #{row.createdAt}, #{row.updatedBy}, #{row.updatedAt}, #{row.version})
            </foreach>
            </script>
            """)
    int insertBatch(@Param("rows") List<InpatientChargeItemEntity> rows);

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
