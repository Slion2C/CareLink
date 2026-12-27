package com.carelink.inpatient.application.port;

import com.carelink.inpatient.infrastructure.persistence.entity.BedEntity;

/**
 * 床位 Repository 门面：application 访问床位表的唯一入口（原直连 BedMapper，
 * 热点第三：21 个 application 类引用）。实现见
 * infrastructure.persistence.repository.MyBatisBedRepository。
 */
public interface BedRepository extends CrudRepository<BedEntity> {
}
