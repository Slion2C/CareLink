package com.carelink.inpatient.unit;

import com.carelink.inpatient.application.safety.ClinicalSafetyModels.CriticalValueAlert;
import com.carelink.inpatient.application.safety.CriticalValueService;
import com.carelink.inpatient.infrastructure.idempotency.IdempotencyGuard;
import com.carelink.inpatient.infrastructure.integration.port.NotificationPort;
import com.carelink.inpatient.infrastructure.integration.port.StaffPort;
import com.carelink.inpatient.infrastructure.persistence.entity.BedEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.CriticalValueAlertEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientEncounterEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.WardEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.BedMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.CriticalValueAlertMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrRecordMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrRecordVersionMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrTemplateMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientEncounterMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.WardMapper;
import com.carelink.inpatient.infrastructure.security.ActorAuthenticationToken;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.ibatis.session.SqlSession;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 低危急值床号存量串扰修复单测：展示床号取患者当前床位而非告警行快照，
 * 转床后不串到旧床；当前无床位时回退快照保留历史定位。
 */
class CriticalValueCurrentBedTest {

    private CriticalValueAlertMapper alertMapper;
    private InpatientEncounterMapper encounterMapper;
    private BedMapper bedMapper;
    private CriticalValueService service;
    private InpatientEncounterEntity encounter;
    private CriticalValueAlertEntity alert;

    @BeforeEach
    void setUp() {
        alertMapper = mock(CriticalValueAlertMapper.class);
        WardMapper wardMapper = mock(WardMapper.class);
        encounterMapper = mock(InpatientEncounterMapper.class);
        bedMapper = mock(BedMapper.class);
        PlatformTransactionManager txManager = mock(PlatformTransactionManager.class);
        when(txManager.getTransaction(any())).thenReturn(mock(TransactionStatus.class));
        service = new CriticalValueService(
                alertMapper,
                wardMapper,
                encounterMapper,
                bedMapper,
                mock(EmrRecordMapper.class),
                mock(EmrRecordVersionMapper.class),
                mock(EmrTemplateMapper.class),
                mock(StaffPort.class),
                mock(NotificationPort.class),
                mock(IdempotencyGuard.class),
                new ObjectMapper().findAndRegisterModules(),
                mock(SqlSession.class),
                Clock.fixed(Instant.parse("2026-12-25T00:00:00Z"), ZoneOffset.UTC),
                txManager);

        WardEntity ward = new WardEntity();
        ward.setId(1L);
        ward.setWardCode("W1");
        when(wardMapper.selectById(1L)).thenReturn(ward);

        encounter = new InpatientEncounterEntity();
        encounter.setId(1L);
        encounter.setWardId(1L);
        encounter.setBedId(22L);
        when(encounterMapper.selectList(any())).thenReturn(List.of(encounter));

        alert = new CriticalValueAlertEntity();
        alert.setId(9L);
        alert.setAlertNo("CVA-1");
        alert.setEncounterId(1L);
        alert.setInpatientNo("INP-1");
        // 存量快照是转床前的旧床号，与当前床位不一致即串扰来源。
        alert.setBedNo("501-01");
        alert.setSourceType("LIS");
        alert.setItemName("血钾");
        alert.setValueText("6.8 mmol/L");
        alert.setReportedAt(LocalDateTime.of(2026, 12, 25, 1, 0));
        alert.setDeadlineAt(LocalDateTime.of(2026, 12, 25, 2, 0));
        alert.setStatus("UNACKED");
        alert.setEscalated(0);
        alert.setVersion(0);
        when(alertMapper.selectList(any())).thenReturn(List.of(alert));

        AuthenticatedActor actor = new AuthenticatedActor(
                "3001", "nurse", Set.of(RoleCode.NURSE), Set.of("1"), null, "test", Set.of());
        SecurityContextHolder.getContext().setAuthentication(new ActorAuthenticationToken(actor));
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    @Test
    @DisplayName("转床后危急值列表显示当前床号，不显示存量快照旧床号")
    void listShowsCurrentBedNotSnapshot() {
        BedEntity currentBed = new BedEntity();
        currentBed.setId(22L);
        currentBed.setBedNo("502-02");
        when(bedMapper.selectBatchIds(anyCollection())).thenReturn(List.of(currentBed));

        List<CriticalValueAlert> alerts = service.list("1", null, null, null);

        assertThat(alerts).hasSize(1);
        assertThat(alerts.get(0).bedCode()).isEqualTo("502-02");
    }

    @Test
    @DisplayName("当前无床位时回退告警快照床号")
    void listFallsBackToSnapshotWithoutCurrentBed() {
        encounter.setBedId(null);

        List<CriticalValueAlert> alerts = service.list("1", null, null, null);

        assertThat(alerts).hasSize(1);
        assertThat(alerts.get(0).bedCode()).isEqualTo("501-01");
    }
}
