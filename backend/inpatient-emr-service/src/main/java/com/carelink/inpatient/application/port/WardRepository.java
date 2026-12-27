package com.carelink.inpatient.application.port;

import com.carelink.inpatient.infrastructure.persistence.entity.WardEntity;

/**
 * 病区 Repository 门面：application 访问病区表的唯一入口（原直连 WardMapper，
 * 热点第一：40 个 application 类引用）。实现见
 * infrastructure.persistence.repository.MyBatisWardRepository。
 */
public interface WardRepository extends CrudRepository<WardEntity> {
}
