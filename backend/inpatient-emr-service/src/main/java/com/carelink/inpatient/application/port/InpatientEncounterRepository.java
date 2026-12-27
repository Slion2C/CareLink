package com.carelink.inpatient.application.port;

import com.carelink.inpatient.infrastructure.persistence.entity.InpatientEncounterEntity;

/**
 * 住院记录 Repository 门面：application 访问住院记录表的唯一入口
 * （原直连 InpatientEncounterMapper，热点第二：34 个 application 类引用）。
 * 实现见 infrastructure.persistence.repository.MyBatisInpatientEncounterRepository。
 */
public interface InpatientEncounterRepository extends CrudRepository<InpatientEncounterEntity> {
}
