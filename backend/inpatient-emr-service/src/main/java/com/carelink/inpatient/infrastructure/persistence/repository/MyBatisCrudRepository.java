package com.carelink.inpatient.infrastructure.persistence.repository;

import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.carelink.inpatient.application.port.CrudRepository;

import java.io.Serializable;
import java.util.Collection;
import java.util.List;

/**
 * {@link CrudRepository} 的 MyBatis-Plus 委托实现基类：逐方法原样转发 Mapper，
 * 不加缓存、不改异常、不做结果转换，保证与 application 原直连 Mapper 行为一致。
 * 事务仍由调用方（application 服务的 TransactionTemplate）边界决定。
 */
abstract class MyBatisCrudRepository<E> implements CrudRepository<E> {

    private final BaseMapper<E> mapper;

    protected MyBatisCrudRepository(BaseMapper<E> mapper) {
        this.mapper = mapper;
    }

    @Override
    public E selectById(Serializable id) {
        return mapper.selectById(id);
    }

    @Override
    public List<E> selectBatchIds(Collection<? extends Serializable> idList) {
        return mapper.selectBatchIds(idList);
    }

    @Override
    public List<E> selectList(Wrapper<E> queryWrapper) {
        return mapper.selectList(queryWrapper);
    }

    @Override
    public E selectOne(Wrapper<E> queryWrapper) {
        return mapper.selectOne(queryWrapper);
    }

    @Override
    public Long selectCount(Wrapper<E> queryWrapper) {
        return mapper.selectCount(queryWrapper);
    }

    @Override
    public <P extends IPage<E>> P selectPage(P page, Wrapper<E> queryWrapper) {
        return mapper.selectPage(page, queryWrapper);
    }

    @Override
    public int insert(E entity) {
        return mapper.insert(entity);
    }

    @Override
    public int updateById(E entity) {
        return mapper.updateById(entity);
    }

    @Override
    public int update(E entity, Wrapper<E> updateWrapper) {
        return mapper.update(entity, updateWrapper);
    }
}
