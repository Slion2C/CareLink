package com.carelink.inpatient.unit;

import com.carelink.inpatient.application.safety.ClinicalSafetyModels.CriticalValueAlert;
import com.carelink.inpatient.application.safety.CriticalValueService;
import com.carelink.inpatient.infrastructure.idempotency.IdempotencyGuard;
import com.carelink.inpatient.infrastructure.integration.port.NotificationPort;
import com.carelink.inpatient.infrastructure.integration.port.StaffPort;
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
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 危急值队列统一排序：已升级/超时未签收优先 → 截止升序 → 上报升序，
 * 已签收沉底；与前端紧急播报同一规则，不再按上报倒序把超时告警沉底。
 */
class CriticalValueQueueOrderingTest {

    private static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 25, 0, 0);

    private CriticalValueAlertMapper alertMapper;
    private CriticalValueService service;

    @BeforeEach
    void setUp() {
        alertMapper = mock(CriticalValueAlertMapper.class);
        WardMapper wardMapper = mock(WardMapper.class);
        InpatientEncounterMapper encounterMapper = mock(InpatientEncounterMapper.class);
        PlatformTransactionManager txManager = mock(PlatformTransactionManager.class);
        when(txManager.getTransaction(any())).thenReturn(mock(TransactionStatus.class));
        service = new CriticalValueService(
                alertMapper,
                wardMapper,
                encounterMapper,
                mock(BedMapper.class),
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

        InpatientEncounterEntity encounter = new InpatientEncounterEntity();
        encounter.setId(1L);
        encounter.setWardId(1L);
        when(encounterMapper.selectList(any())).thenReturn(List.of(encounter));

        AuthenticatedActor actor = new AuthenticatedActor(
                "3001", "nurse", Set.of(RoleCode.NURSE), Set.of("1"), null, "test", Set.of());
        SecurityContextHolder.getContext().setAuthentication(new ActorAuthenticationToken(actor));
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    private CriticalValueAlertEntity alert(
            long id, String status, int escalated, LocalDateTime reportedAt, LocalDateTime deadlineAt) {
        CriticalValueAlertEntity row = new CriticalValueAlertEntity();
        row.setId(id);
        row.setAlertNo("CVA-" + id);
        row.setEncounterId(1L);
        row.setInpatientNo("INP-1");
        row.setSourceType("LIS");
        row.setItemName("血钾");
        row.setValueText("6.8 mmol/L");
        row.setReportedAt(reportedAt);
        row.setDeadlineAt(deadlineAt);
        row.setStatus(status);
        row.setEscalated(escalated);
        row.setVersion(0);
        return row;
    }

    @Test
    @DisplayName("升级/超时未签收置顶，其余未签收按截止升序，已签收沉底")
    void listOrdersEscalatedAndOverdueFirst() {
        // 故意乱序返回（含最新上报的普通告警），排序必须由服务端规则决定。
        when(alertMapper.selectList(any())).thenReturn(List.of(
                alert(1, "UNACKED", 0, NOW.minusMinutes(10), NOW.plusHours(2)),
                alert(4, "ACKED", 1, NOW.minusHours(4), NOW.minusHours(3)),
                alert(5, "UNACKED", 0, NOW.minusMinutes(5), NOW.plusHours(1)),
                alert(3, "UNACKED", 0, NOW.minusHours(1), NOW.minusMinutes(10)),
                alert(6, "UNACKED", 0, NOW.minusMinutes(20), NOW.plusHours(1)),
                alert(2, "UNACKED", 1, NOW.minusHours(2), NOW.minusMinutes(30))));

        List<CriticalValueAlert> alerts = service.list("1", null, null, null);

        // 2 已升级(截止-30m) → 3 超时未升级(截止-10m) → 6/5 同截止按上报升序
        // → 1 截止最晚的未签收 → 4 已签收（即使曾升级也沉底）
        assertThat(alerts).extracting(CriticalValueAlert::alertId)
                .containsExactly("2", "3", "6", "5", "1", "4");
    }
}
