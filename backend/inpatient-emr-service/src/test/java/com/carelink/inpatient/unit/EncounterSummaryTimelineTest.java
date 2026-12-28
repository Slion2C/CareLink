package com.carelink.inpatient.unit;

import com.carelink.inpatient.application.common.PageResult;
import com.carelink.inpatient.application.encounter.EncounterModels.InpatientSummary;
import com.carelink.inpatient.application.encounter.EncounterModels.TimelineEvent;
import com.carelink.inpatient.application.encounter.EncounterQueryService;
import com.carelink.inpatient.application.order.OrderModels.Order;
import com.carelink.inpatient.application.order.OrderQueryService;
import com.carelink.inpatient.application.port.BedRepository;
import com.carelink.inpatient.application.port.InpatientEncounterRepository;
import com.carelink.inpatient.application.port.StaffPort;
import com.carelink.inpatient.application.port.WardRepository;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrArchiveEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrRecordEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrRecordVersionEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientChargeItemEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientDischargeEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientEncounterEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientOrderEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.OrderItemEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.BedAssignmentMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.DoctorAssignmentMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrArchiveMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrRecordMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrRecordVersionMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientApplicationMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientChargeItemMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientDischargeMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientOrderMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.OrderItemMapper;
import com.carelink.inpatient.infrastructure.security.ActorAuthenticationToken;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.core.context.SecurityContextHolder;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 住院 summary 汇总与时间线临床/财务事件回归：
 * summary 的医嘱/病历/出院诊断/来源清单不得恒空，
 * 时间线须含 ORDER/LAB/EXAM/EMR/SIGN/ARCHIVE/CHARGE/DISCHARGE（契约 TimelineEvent）。
 */
class EncounterSummaryTimelineTest {

    private static final LocalDateTime T0 = LocalDateTime.of(2026, 12, 20, 8, 0);

    private EncounterQueryService service;

    @BeforeEach
    void setUp() {
        InpatientEncounterEntity encounter = new InpatientEncounterEntity();
        encounter.setId(7001L);
        encounter.setInpatientNo("IP-TEST-001");
        encounter.setPatientId(10001L);
        encounter.setStatus("DISCHARGED");
        encounter.setAdmittingDepartmentId(1001L);
        encounter.setWardId(11L);
        encounter.setAttendingDoctorId(3001L);
        encounter.setAdmissionType("ELECTIVE");
        encounter.setAdmissionDiagnosisName("社区获得性肺炎");
        encounter.setAdmissionTime(T0);
        encounter.setDischargeTime(T0.plusDays(5));
        encounter.setCreatedAt(T0.minusHours(1));
        encounter.setUpdatedAt(T0.plusDays(5));
        encounter.setVersion(3);

        InpatientEncounterRepository encounterRepository = mock(InpatientEncounterRepository.class);
        when(encounterRepository.selectById(7001L)).thenReturn(encounter);
        BedAssignmentMapper bedMapper = mock(BedAssignmentMapper.class);
        when(bedMapper.selectList(any())).thenReturn(List.of());
        DoctorAssignmentMapper doctorMapper = mock(DoctorAssignmentMapper.class);
        when(doctorMapper.selectList(any())).thenReturn(List.of());

        InpatientOrderEntity order = new InpatientOrderEntity();
        order.setId(9001L);
        order.setOrderNo("ORD-001");
        order.setEncounterId(7001L);
        order.setDoctorId(3001L);
        order.setOrderType("LONG");
        order.setStatus("ACTIVE");
        order.setCreatedAt(T0.plusHours(1));
        order.setSubmittedAt(T0.plusHours(1));
        order.setVerifiedBy(4001L);
        order.setVerifiedAt(T0.plusHours(2));
        InpatientOrderMapper orderMapper = mock(InpatientOrderMapper.class);
        when(orderMapper.selectList(any())).thenReturn(List.of(order));

        OrderItemEntity lab = new OrderItemEntity();
        lab.setId(9101L);
        lab.setOrderId(9001L);
        lab.setItemType("LAB");
        lab.setItemName("血常规");
        lab.setCreatedAt(T0.plusHours(1));
        OrderItemEntity exam = new OrderItemEntity();
        exam.setId(9102L);
        exam.setOrderId(9001L);
        exam.setItemType("EXAM");
        exam.setItemName("胸部CT");
        exam.setCreatedAt(T0.plusHours(1));
        OrderItemMapper itemMapper = mock(OrderItemMapper.class);
        when(itemMapper.selectList(any())).thenReturn(List.of(lab, exam));

        EmrRecordEntity dischargeRecord = new EmrRecordEntity();
        dischargeRecord.setId(8001L);
        dischargeRecord.setRecordNo("EMR-001");
        dischargeRecord.setEncounterId(7001L);
        dischargeRecord.setPatientId(10001L);
        dischargeRecord.setEmrCategory("INPATIENT");
        dischargeRecord.setRecordType("DISCHARGE");
        dischargeRecord.setTitle("出院小结");
        dischargeRecord.setAuthorDoctorId(3001L);
        dischargeRecord.setStatus("ARCHIVED");
        dischargeRecord.setCurrentVersionId(8002L);
        dischargeRecord.setSignedAt(T0.plusDays(5).minusHours(2));
        dischargeRecord.setSignedBy(3001L);
        dischargeRecord.setArchivedAt(T0.plusDays(5).minusHours(1));
        dischargeRecord.setCreatedAt(T0.plusDays(4));
        EmrRecordMapper emrMapper = mock(EmrRecordMapper.class);
        when(emrMapper.selectList(any())).thenReturn(List.of(dischargeRecord));

        EmrRecordVersionEntity version = new EmrRecordVersionEntity();
        version.setId(8002L);
        version.setRecordId(8001L);
        version.setContentJson("{\"sections\":[{\"code\":\"dischargeDiagnosis\","
                + "\"title\":\"出院诊断\",\"content\":\"社区获得性肺炎；高血压3级\"}]}");
        EmrRecordVersionMapper versionMapper = mock(EmrRecordVersionMapper.class);
        when(versionMapper.selectById(8002L)).thenReturn(version);

        EmrArchiveEntity archive = new EmrArchiveEntity();
        archive.setId(8201L);
        archive.setRecordId(8001L);
        archive.setVersionId(8002L);
        archive.setStatus("ACTIVE");
        archive.setQcRevisionNotice(1);
        archive.setArchivedBy(3001L);
        archive.setArchivedAt(T0.plusDays(5).minusHours(1));
        EmrArchiveMapper archiveMapper = mock(EmrArchiveMapper.class);
        when(archiveMapper.selectList(any())).thenReturn(List.of(archive));

        InpatientChargeItemEntity charge = new InpatientChargeItemEntity();
        charge.setId(6001L);
        charge.setEncounterId(7001L);
        charge.setItemName("床位费");
        charge.setAmount(new BigDecimal("120.00"));
        charge.setStatus("SETTLED");
        charge.setCategory("BED");
        charge.setCreatedAt(T0.plusDays(1));
        charge.setSubmittedAt(T0.plusDays(4));
        charge.setSettledAt(T0.plusDays(5));
        InpatientChargeItemMapper chargeMapper = mock(InpatientChargeItemMapper.class);
        when(chargeMapper.selectList(any())).thenReturn(List.of(charge));

        InpatientDischargeEntity discharge = new InpatientDischargeEntity();
        discharge.setId(5001L);
        discharge.setEncounterId(7001L);
        discharge.setStatus("COMPLETED");
        discharge.setInitiatedBy(3001L);
        discharge.setInitiatedAt(T0.plusDays(4).plusHours(3));
        discharge.setCompletedBy(3001L);
        discharge.setCompletedAt(T0.plusDays(5));
        discharge.setSettlementNo("SET-001");
        discharge.setSettlementAmount(new BigDecimal("120.00"));
        discharge.setSettledAt(T0.plusDays(5).minusMinutes(30));
        InpatientDischargeMapper dischargeMapper = mock(InpatientDischargeMapper.class);
        when(dischargeMapper.selectList(any())).thenReturn(List.of(discharge));

        OrderQueryService orderQueryService = mock(OrderQueryService.class);
        Order orderView = new Order("9001", "ORD-001", "7001", "3001", "LONG", "ACTIVE",
                "MANUAL", null, false, false, null, null, null, null, "4001", null,
                null, null, null, List.of(), List.of(), 0, 0, 1);
        when(orderQueryService.list(eq("7001"), isNull(), isNull(), eq(1), eq(100)))
                .thenReturn(PageResult.of(List.of(orderView), 1, 100, 1));

        service = new EncounterQueryService(
                encounterRepository, mock(InpatientApplicationMapper.class), bedMapper, doctorMapper,
                mock(BedRepository.class), null, mock(WardRepository.class), mock(StaffPort.class),
                orderQueryService, orderMapper, itemMapper, emrMapper, versionMapper, archiveMapper,
                chargeMapper, dischargeMapper, new ObjectMapper());

        AuthenticatedActor admin = new AuthenticatedActor(
                "1", "admin", Set.of(RoleCode.ADMIN), Set.of(), null, "JWT");
        SecurityContextHolder.getContext().setAuthentication(new ActorAuthenticationToken(admin));
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void summaryAggregatesOrdersEmrDischargeDiagnosisAndManifest() {
        InpatientSummary summary = service.summary("7001");

        assertThat(summary.currentDiagnosis()).containsExactly("社区获得性肺炎");
        assertThat(summary.dischargeDiagnosis()).containsExactly("社区获得性肺炎", "高血压3级");
        assertThat(summary.orders()).hasSize(1);
        assertThat(summary.emrRecords()).hasSize(1);
        assertThat(summary.qcRevisionNotice()).isTrue();
        assertThat(summary.timeline()).isNotEmpty();
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> manifest = (List<Map<String, Object>>) (List<?>) summary.sourceManifest();
        assertThat(manifest).extracting(row -> row.get("domain"))
                .contains("ENCOUNTER", "ORDER", "EMR", "CHARGE", "DISCHARGE");
    }

    @Test
    void timelineIncludesClinicalAndFinancialEvents() {
        List<TimelineEvent> events = service.timeline("7001", null, null, null, 1, 100).items();

        assertThat(events).extracting(TimelineEvent::eventType)
                .contains("ADMISSION", "ORDER", "LAB", "EXAM", "EMR", "SIGN", "ARCHIVE",
                        "CHARGE", "DISCHARGE");
        // eventType 过滤对新增临床/财务事件同样生效
        assertThat(service.timeline("7001", null, null, "CHARGE", 1, 100).items())
                .isNotEmpty()
                .allMatch(event -> "CHARGE".equals(event.eventType()));
    }
}
