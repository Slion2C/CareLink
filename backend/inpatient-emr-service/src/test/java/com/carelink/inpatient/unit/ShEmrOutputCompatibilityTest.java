package com.carelink.inpatient.unit;

import com.carelink.inpatient.application.allergy.AllergyModels.InternalAllergyView;
import com.carelink.inpatient.application.allergy.AllergyService;
import com.carelink.inpatient.application.emr.InternalEmrShareModels.PatientEmrHistoryItem;
import com.carelink.inpatient.application.emr.InternalEmrShareService;
import com.carelink.inpatient.infrastructure.persistence.entity.AllergyProfileEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrRecordEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrRecordVersionEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.PatientAllergyEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.AllergyEventMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.AllergyProfileMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.ConsultationRecordMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrArchiveMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrRecordMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrRecordVersionMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientApplicationMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientEncounterMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.PatientAllergyMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.WardMapper;
import com.carelink.inpatient.infrastructure.security.ActorAuthenticationToken;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.ibatis.session.SqlSession;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.PlatformTransactionManager;

import java.time.Clock;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * SH-EMR-01/03 输出补齐（向后兼容）：过敏史顶层 version + items[].sourceType；
 * 历史病历 diagnosisSummary/medicationSummary 别名字段，既有字段保留。
 */
class ShEmrOutputCompatibilityTest {

    @BeforeEach
    void setActor() {
        AuthenticatedActor actor = new AuthenticatedActor(
                "8801", "li-service", Set.of(RoleCode.ADMIN), Set.of(), "1001", "JWT",
                Set.of("shen.emr:read"));
        SecurityContextHolder.getContext().setAuthentication(new ActorAuthenticationToken(actor));
    }

    @AfterEach
    void clearActor() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void shEmr01ExposesProfileVersionAndItemSourceType() {
        AllergyProfileMapper profileMapper = mock(AllergyProfileMapper.class);
        PatientAllergyMapper allergyMapper = mock(PatientAllergyMapper.class);
        AllergyProfileEntity profile = new AllergyProfileEntity();
        profile.setPatientId(10001L);
        profile.setAllergyStatus("HAS_ALLERGY");
        profile.setVersion(7);
        when(profileMapper.selectById(10001L)).thenReturn(profile);
        PatientAllergyEntity item = new PatientAllergyEntity();
        item.setId(501L);
        item.setPatientId(10001L);
        item.setAllergyType("DRUG");
        item.setAllergenName("阿莫西林");
        item.setReaction("荨麻疹");
        item.setSeverity("MODERATE");
        item.setSourceType("STAFF_RECORDED");
        item.setStatus("CONFIRMED");
        when(allergyMapper.selectList(any())).thenReturn(List.of(item));

        AllergyService service = new AllergyService(
                profileMapper, allergyMapper, mock(AllergyEventMapper.class),
                mock(InpatientEncounterMapper.class), mock(InpatientApplicationMapper.class),
                mock(WardMapper.class), mock(com.carelink.inpatient.infrastructure.integration.port.PatientPort.class),
                mock(com.carelink.inpatient.infrastructure.integration.port.StaffPort.class),
                mock(com.carelink.inpatient.infrastructure.idempotency.IdempotencyGuard.class),
                new ObjectMapper(), Clock.systemUTC(), mock(PlatformTransactionManager.class));

        InternalAllergyView view = service.internalGet("10001", "PHARMACY_REVIEW", "60001");
        assertThat(view.patientId()).isEqualTo("10001");
        assertThat(view.allergyStatus()).isEqualTo("HAS_ALLERGY");
        assertThat(view.version()).isEqualTo(7);
        assertThat(view.items()).hasSize(1);
        assertThat(view.items().get(0).sourceType()).isEqualTo("STAFF_RECORDED");
        assertThat(view.items().get(0).status()).isEqualTo("CONFIRMED");
    }

    @Test
    void shEmr01WithoutProfileReturnsVersionZeroAndUnknown() {
        AllergyProfileMapper profileMapper = mock(AllergyProfileMapper.class);
        PatientAllergyMapper allergyMapper = mock(PatientAllergyMapper.class);
        when(profileMapper.selectById(10002L)).thenReturn(null);
        when(allergyMapper.selectList(any())).thenReturn(List.of());
        AllergyService service = new AllergyService(
                profileMapper, allergyMapper, mock(AllergyEventMapper.class),
                mock(InpatientEncounterMapper.class), mock(InpatientApplicationMapper.class),
                mock(WardMapper.class), mock(com.carelink.inpatient.infrastructure.integration.port.PatientPort.class),
                mock(com.carelink.inpatient.infrastructure.integration.port.StaffPort.class),
                mock(com.carelink.inpatient.infrastructure.idempotency.IdempotencyGuard.class),
                new ObjectMapper(), Clock.systemUTC(), mock(PlatformTransactionManager.class));

        InternalAllergyView view = service.internalGet("10002", "EXAM_DIAGNOSIS", "60001");
        assertThat(view.allergyStatus()).isEqualTo("UNKNOWN");
        assertThat(view.version()).isZero();
        assertThat(view.items()).isEmpty();
    }

    @Test
    void shEmr03ExposesDiagnosisAndMedicationSummaryAliases() {
        EmrRecordMapper recordMapper = mock(EmrRecordMapper.class);
        EmrRecordVersionMapper versionMapper = mock(EmrRecordVersionMapper.class);
        EmrArchiveMapper archiveMapper = mock(EmrArchiveMapper.class);
        EmrRecordEntity record = new EmrRecordEntity();
        record.setId(7001L);
        record.setPatientId(10001L);
        record.setEmrCategory("OUTPATIENT");
        record.setRecordType("OUTPATIENT_NOTE");
        record.setRecordDate(LocalDate.of(2026, 12, 18));
        record.setTitle("门诊初诊记录");
        record.setStatus("SIGNED");
        record.setCurrentVersionId(9001L);
        EmrRecordVersionEntity version = new EmrRecordVersionEntity();
        version.setId(9001L);
        version.setRecordId(7001L);
        version.setContentJson("""
                {"sections":[
                  {"code":"diagnosis","title":"初步诊断","content":"急性支气管炎"},
                  {"code":"treatment","title":"处理计划","content":"阿莫西林口服三日"}
                ]}""");
        version.setPlainText("主诉咳嗽3天；初步诊断：急性支气管炎；处理计划：阿莫西林口服三日");
        when(recordMapper.selectList(any())).thenReturn(List.of(record));
        when(archiveMapper.selectList(any())).thenReturn(List.of());
        when(versionMapper.selectList(any())).thenReturn(List.of(version));

        InternalEmrShareService service = new InternalEmrShareService(
                mock(ConsultationRecordMapper.class), recordMapper, versionMapper, archiveMapper,
                new ObjectMapper(), mock(SqlSession.class));

        List<PatientEmrHistoryItem> items = service.patientHistory("10001", "EXAM_DIAGNOSIS", "60001", "5");
        assertThat(items).hasSize(1);
        PatientEmrHistoryItem item = items.get(0);
        // 既有字段保留
        assertThat(item.initialDiagnosis()).isEqualTo("急性支气管炎");
        assertThat(item.summary()).contains("急性支气管炎");
        // 07 文档别名字段
        assertThat(item.diagnosisSummary()).isEqualTo(item.initialDiagnosis());
        assertThat(item.medicationSummary()).isEqualTo("阿莫西林口服三日");
    }
}
