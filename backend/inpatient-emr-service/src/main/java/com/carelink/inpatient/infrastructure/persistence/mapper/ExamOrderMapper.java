package com.carelink.inpatient.infrastructure.persistence.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.carelink.inpatient.infrastructure.persistence.entity.ExamOrderEntity;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

public interface ExamOrderMapper extends BaseMapper<ExamOrderEntity> {

    @Select("SELECT id, exam_order_no, registration_id, patient_id, doctor_id, department_id, "
            + "clinical_diagnosis, pay_order_no, pay_status, payer_user_id, total_amount, item_count, "
            + "all_done, advice_status, created_at, updated_at, version, cancel_state "
            + "FROM exam_order WHERE id = #{id} FOR UPDATE")
    ExamOrderEntity selectForUpdate(@Param("id") Long id);
}
