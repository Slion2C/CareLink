package com.carelink.inpatient.unit;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.carelink.inpatient.infrastructure.persistence.entity.BedEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrRecordEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientEncounterEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.WardEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.BedMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrRecordMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientEncounterMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.WardMapper;
import com.carelink.inpatient.infrastructure.persistence.repository.MyBatisBedRepository;
import com.carelink.inpatient.infrastructure.persistence.repository.MyBatisEmrRecordRepository;
import com.carelink.inpatient.infrastructure.persistence.repository.MyBatisInpatientEncounterRepository;
import com.carelink.inpatient.infrastructure.persistence.repository.MyBatisWardRepository;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * P2 四热点 Repository 门面：逐方法原样委托 Mapper（参数/返回值/异常不加工），
 * 保证 application 从直连 Mapper 迁移到门面后行为不变。
 */
class HotspotRepositoryFacadeTest {

    @Test
    void wardRepositoryDelegatesToMapper() {
        WardMapper mapper = mock(WardMapper.class);
        MyBatisWardRepository repository = new MyBatisWardRepository(mapper);
        WardEntity ward = new WardEntity();
        LambdaQueryWrapper<WardEntity> query = new LambdaQueryWrapper<>();
        when(mapper.selectById(7L)).thenReturn(ward);
        when(mapper.selectList(query)).thenReturn(List.of(ward));
        when(mapper.selectOne(query)).thenReturn(ward);
        when(mapper.selectCount(query)).thenReturn(3L);
        when(mapper.selectBatchIds(List.of(7L))).thenReturn(List.of(ward));
        when(mapper.insert(ward)).thenReturn(1);
        when(mapper.updateById(ward)).thenReturn(1);
        when(mapper.update(ward, query)).thenReturn(2);

        assertThat(repository.selectById(7L)).isSameAs(ward);
        assertThat(repository.selectList(query)).containsExactly(ward);
        assertThat(repository.selectOne(query)).isSameAs(ward);
        assertThat(repository.selectCount(query)).isEqualTo(3L);
        assertThat(repository.selectBatchIds(List.of(7L))).containsExactly(ward);
        assertThat(repository.insert(ward)).isEqualTo(1);
        assertThat(repository.updateById(ward)).isEqualTo(1);
        assertThat(repository.update(ward, query)).isEqualTo(2);

        Page<WardEntity> page = new Page<>(1, 10);
        when(mapper.selectPage(page, query)).thenReturn(page);
        assertThat(repository.selectPage(page, query)).isSameAs(page);
    }

    @Test
    void encounterBedAndEmrRepositoriesDelegateToMappers() {
        InpatientEncounterMapper encounterMapper = mock(InpatientEncounterMapper.class);
        InpatientEncounterEntity encounter = new InpatientEncounterEntity();
        when(encounterMapper.selectById(11L)).thenReturn(encounter);
        assertThat(new MyBatisInpatientEncounterRepository(encounterMapper).selectById(11L))
                .isSameAs(encounter);
        verify(encounterMapper).selectById(11L);

        BedMapper bedMapper = mock(BedMapper.class);
        BedEntity bed = new BedEntity();
        when(bedMapper.insert(bed)).thenReturn(1);
        assertThat(new MyBatisBedRepository(bedMapper).insert(bed)).isEqualTo(1);
        verify(bedMapper).insert(bed);

        EmrRecordMapper emrRecordMapper = mock(EmrRecordMapper.class);
        EmrRecordEntity record = new EmrRecordEntity();
        LambdaQueryWrapper<EmrRecordEntity> query = new LambdaQueryWrapper<>();
        when(emrRecordMapper.selectList(query)).thenReturn(List.of(record));
        assertThat(new MyBatisEmrRecordRepository(emrRecordMapper).selectList(query))
                .containsExactly(record);
        verify(emrRecordMapper).selectList(query);
    }
}
