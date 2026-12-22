package com.carelink.inpatient.infrastructure.persistence.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.carelink.inpatient.infrastructure.persistence.entity.PrescriptionEntity;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

public interface PrescriptionMapper extends BaseMapper<PrescriptionEntity> {

    @Select("SELECT * FROM prescription WHERE id = #{id} FOR UPDATE")
    PrescriptionEntity selectByIdForUpdate(@Param("id") Long id);

    @Select("SELECT * FROM prescription WHERE prescription_no = #{prescriptionNo} FOR UPDATE")
    PrescriptionEntity selectByPrescriptionNoForUpdate(@Param("prescriptionNo") String prescriptionNo);
}
