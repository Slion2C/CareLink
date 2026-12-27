package com.carelink.inpatient.infrastructure.persistence.repository;

import com.carelink.inpatient.application.port.BedRepository;
import com.carelink.inpatient.infrastructure.persistence.entity.BedEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.BedMapper;
import org.springframework.stereotype.Component;

/** 床位 Repository 门面的 MyBatis 实现，委托 {@link BedMapper}。 */
@Component
public class MyBatisBedRepository extends MyBatisCrudRepository<BedEntity> implements BedRepository {

    public MyBatisBedRepository(BedMapper bedMapper) {
        super(bedMapper);
    }
}
