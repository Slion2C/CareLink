package com.carelink.inpatient.infrastructure.persistence.repository;

import com.carelink.inpatient.application.port.WardRepository;
import com.carelink.inpatient.infrastructure.persistence.entity.WardEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.WardMapper;
import org.springframework.stereotype.Component;

/** 病区 Repository 门面的 MyBatis 实现，委托 {@link WardMapper}。 */
@Component
public class MyBatisWardRepository extends MyBatisCrudRepository<WardEntity> implements WardRepository {

    public MyBatisWardRepository(WardMapper wardMapper) {
        super(wardMapper);
    }
}
