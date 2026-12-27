package com.carelink.inpatient.application.port;

import com.carelink.inpatient.infrastructure.persistence.entity.EmrRecordEntity;

/**
 * 病历记录 Repository 门面：application 访问病历记录表的唯一入口
 * （原直连 EmrRecordMapper，热点第四：18 个 application 类引用）。
 * 实现见 infrastructure.persistence.repository.MyBatisEmrRecordRepository。
 */
public interface EmrRecordRepository extends CrudRepository<EmrRecordEntity> {
}
