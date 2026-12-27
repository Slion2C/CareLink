package com.carelink.inpatient.application.port;

import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;

import java.io.Serializable;
import java.util.Collection;
import java.util.List;

/**
 * 本地持久化 Repository 门面基接口（P2 架构收口）：application 层经门面访问
 * 热点 Mapper，不再直连 MyBatis Mapper 类型；实现位于
 * infrastructure.persistence.repository，逐方法委托对应 Mapper，行为与直连一致。
 *
 * <p>方法集只覆盖 application 实际用到的 BaseMapper 子集（按 id 查/批量查/
 * 条件查/计数/分页/插入/按 id 更新/条件更新），签名与 BaseMapper 保持一致，
 * 以便调用点机械迁移、既有单测 mock/stub 不变。新增方法前先确认确有调用方，
 * 不要把 BaseMapper 全量搬进来。实体类型仍为持久化 Entity（模块化单体现
 * 状），本门面收口的是 Mapper 直连，不承诺领域对象隔离。
 */
public interface CrudRepository<E> {

    E selectById(Serializable id);

    List<E> selectBatchIds(Collection<? extends Serializable> idList);

    List<E> selectList(Wrapper<E> queryWrapper);

    /** 多行命中时与 BaseMapper 一致抛 TooManyResultsException，不做兜底吞没。 */
    E selectOne(Wrapper<E> queryWrapper);

    Long selectCount(Wrapper<E> queryWrapper);

    <P extends IPage<E>> P selectPage(P page, Wrapper<E> queryWrapper);

    int insert(E entity);

    int updateById(E entity);

    int update(E entity, Wrapper<E> updateWrapper);
}
