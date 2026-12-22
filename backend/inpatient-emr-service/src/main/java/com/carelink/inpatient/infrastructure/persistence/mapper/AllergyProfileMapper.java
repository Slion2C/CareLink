package com.carelink.inpatient.infrastructure.persistence.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.carelink.inpatient.infrastructure.persistence.entity.AllergyProfileEntity;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

public interface AllergyProfileMapper extends BaseMapper<AllergyProfileEntity> {

    @Select("SELECT patient_id, allergy_status, reviewed_by, reviewed_at, version, updated_at "
            + "FROM allergy_profile WHERE patient_id = #{patientId} FOR UPDATE")
    AllergyProfileEntity selectForUpdate(@Param("patientId") Long patientId);
}
