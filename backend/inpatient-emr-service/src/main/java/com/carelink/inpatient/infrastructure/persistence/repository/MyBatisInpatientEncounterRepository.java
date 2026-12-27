package com.carelink.inpatient.infrastructure.persistence.repository;

import com.carelink.inpatient.application.port.InpatientEncounterRepository;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientEncounterEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientEncounterMapper;
import org.springframework.stereotype.Component;

/** 住院记录 Repository 门面的 MyBatis 实现，委托 {@link InpatientEncounterMapper}。 */
@Component
public class MyBatisInpatientEncounterRepository
        extends MyBatisCrudRepository<InpatientEncounterEntity> implements InpatientEncounterRepository {

    public MyBatisInpatientEncounterRepository(InpatientEncounterMapper encounterMapper) {
        super(encounterMapper);
    }
}
