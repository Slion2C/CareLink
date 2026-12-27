package com.carelink.inpatient.infrastructure.persistence.repository;

import com.carelink.inpatient.application.port.EmrRecordRepository;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrRecordEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrRecordMapper;
import org.springframework.stereotype.Component;

/** 病历记录 Repository 门面的 MyBatis 实现，委托 {@link EmrRecordMapper}。 */
@Component
public class MyBatisEmrRecordRepository
        extends MyBatisCrudRepository<EmrRecordEntity> implements EmrRecordRepository {

    public MyBatisEmrRecordRepository(EmrRecordMapper emrRecordMapper) {
        super(emrRecordMapper);
    }
}
