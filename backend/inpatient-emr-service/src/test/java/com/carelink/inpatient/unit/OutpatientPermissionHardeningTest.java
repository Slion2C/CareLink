package com.carelink.inpatient.unit;

import com.carelink.inpatient.application.allergy.AllergyService;
import com.carelink.inpatient.application.emr.ClinicalAccess;
import com.carelink.inpatient.application.emr.EmrArchiveTokenAndExportService;
import com.carelink.inpatient.application.emr.EmrQueryService;
import com.carelink.inpatient.application.emr.EmrReviewSignService;
import com.carelink.inpatient.application.outpatient.OutpatientCallService;
import com.carelink.inpatient.application.port.InpatientEncounterRepository;
import com.carelink.inpatient.application.port.OutpatientPort;
import com.carelink.inpatient.application.port.PatientPort;
import com.carelink.inpatient.application.port.StaffPort;
import com.carelink.inpatient.application.port.WardRepository;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.idempotency.IdempotencyGuard;
import com.carelink.inpatient.infrastructure.persistence.entity.AllergyProfileEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrRecordEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.AllergyEventMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.AllergyProfileMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientApplicationMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.PatientAllergyMapper;
import com.carelink.inpatient.infrastructure.security.ActorAuthenticationToken;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.carelink.inpatient.infrastructure.security.WorkstationIsolationFilter;
import com.carelink.inpatient.infrastructure.security.WorkstationMode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.PlatformTransactionManager;

import java.time.Clock;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 门诊医生权限与越权边界回归测试：
 * 1. 纯 DOCTOR 门诊病历校验/导出/归档读口径不误杀；
 * 2. 门诊过敏史校验挂号归属（跨医生与护士拒绝，接诊医生本人历史挂号放行）；
 * 3. OUTPATIENT 工作站过滤器阻止非门诊医生角色穿透门诊业务接口；
 * 4. by-patient 先鉴权再查远端，拒绝 EXAM_DOCTOR / PHARMACIST / NURSE；
 * 5. emr-patients 拒绝纯 EXAM_DOCTOR / PHARMACIST。
 */
class OutpatientPermissionHardeningTest {

    @AfterEach
    void clearSecurity() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void pureDoctorCanValidateArchiveAndExportOwnOutpatientEmr() {
        AuthenticatedActor pureDoctor = new AuthenticatedActor(
                "1003", "林知夏", Set.of(RoleCode.DOCTOR), Set.of(), "201",
                "YU_JWT", Set.of(), WorkstationMode.OUTPATIENT);
        setActor(pureDoctor);

        assertThatCode(EmrReviewSignService::requireClinicalOrQc).doesNotThrowAnyException();
        assertThatCode(EmrArchiveTokenAndExportService::requireReader).doesNotThrowAnyException();

        StaffPort staffPort = mock(StaffPort.class);
        OutpatientPort outpatientPort = mock(OutpatientPort.class);
        when(staffPort.requireActiveDoctorByUser("1003")).thenReturn(new StaffPort.DoctorBrief(
                "3001", "林知夏", "主治医师", "ACTIVE",
                List.of(new StaffPort.DoctorDepartment("201", "普通内科", true, true))));
        when(outpatientPort.getRegistrationSummary("2137505542427840514", "2001"))
                .thenReturn(new OutpatientPort.RegistrationSummary(
                        "2137505542427840514", "2001", "3001", "201",
                        LocalDate.of(2026, 12, 29), null, null, "CHECKED_IN"));

        EmrRecordEntity record = new EmrRecordEntity();
        record.setId(9001L);
        record.setEmrCategory("OUTPATIENT");
        record.setPatientId(2001L);
        record.setRegistrationId(2137505542427840514L);
        record.setDepartmentId(201L);
        record.setAuthorDoctorId(3001L);

        assertThatCode(() -> ClinicalAccess.assertOutpatientRead(pureDoctor, record, staffPort, outpatientPort))
                .doesNotThrowAnyException();
    }

    @Test
    void outpatientAllergyBlocksCrossDoctorAndNurseAndAllowsOwnDoctorOnVisitedRegistration() {
        AllergyProfileMapper profileMapper = mock(AllergyProfileMapper.class);
        PatientAllergyMapper allergyMapper = mock(PatientAllergyMapper.class);
        AllergyEventMapper eventMapper = mock(AllergyEventMapper.class);
        InpatientEncounterRepository encounterRepo = mock(InpatientEncounterRepository.class);
        InpatientApplicationMapper applicationMapper = mock(InpatientApplicationMapper.class);
        WardRepository wardRepo = mock(WardRepository.class);
        PatientPort patientPort = mock(PatientPort.class);
        StaffPort staffPort = mock(StaffPort.class);
        OutpatientPort outpatientPort = mock(OutpatientPort.class);

        AllergyService service = new AllergyService(
                profileMapper, allergyMapper, eventMapper, encounterRepo, applicationMapper, wardRepo,
                patientPort, staffPort, outpatientPort, mock(IdempotencyGuard.class),
                new ObjectMapper(), Clock.systemUTC(), mock(PlatformTransactionManager.class));

        OutpatientPort.RegistrationSummary regOf3001 = new OutpatientPort.RegistrationSummary(
                "2137505542427840514", "2001", "3001", "201",
                LocalDate.of(2026, 12, 29), null, null, "CHECKED_IN");
        when(outpatientPort.getRegistrationSummary("2137505542427840514", "2001")).thenReturn(regOf3001);
        when(staffPort.getDoctorByUser("1004")).thenReturn(new StaffPort.DoctorIdentity("3002", "ACTIVE"));
        when(staffPort.getDoctorByUser("1003")).thenReturn(new StaffPort.DoctorIdentity("3001", "ACTIVE"));

        // 1. 跨科室医生 1004/3002 访问 3001 的挂号患者过敏史：即使余组 verifyAccess 返回 allowed=true，本地仍必须 403
        when(patientPort.verifyAccess(eq("2001"), any()))
                .thenReturn(new PatientPort.AccessCheckResult(true, "2001", "OK"));
        setActor(new AuthenticatedActor(
                "1004", "宋怀川", Set.of(RoleCode.DOCTOR), Set.of(), "202",
                "YU_JWT", Set.of(), WorkstationMode.OUTPATIENT));
        assertThatThrownBy(() -> service.getProfile("2001", "OUTPATIENT", null, "2137505542427840514", null))
                .isInstanceOf(DomainExceptions.AccessDeniedForResourceException.class);

        // 2. 护士携带 purpose=OUTPATIENT：必须 403
        setActor(new AuthenticatedActor(
                "1007", "演示护士", Set.of(RoleCode.NURSE), Set.of(), "201",
                "YU_JWT", Set.of(), null));
        assertThatThrownBy(() -> service.getProfile("2001", "OUTPATIENT", null, "2137505542427840514", null))
                .isInstanceOf(DomainExceptions.AccessDeniedForResourceException.class);

        // 3. 接诊医生本人 1003/3001 查自己历史/已结诊挂号：即使余组 verifyAccess 返回 allowed=false，本地归属已确立仍放行
        OutpatientPort.RegistrationSummary visitedReg = new OutpatientPort.RegistrationSummary(
                "2137800883052281858", "2001", "3001", "201",
                LocalDate.of(2026, 12, 29), null, null, "VISITED");
        when(outpatientPort.getRegistrationSummary("2137800883052281858", "2001")).thenReturn(visitedReg);
        when(patientPort.verifyAccess(eq("2001"), any()))
                .thenReturn(new PatientPort.AccessCheckResult(false, "2001", "VISITED"));
        AllergyProfileEntity profile = new AllergyProfileEntity();
        profile.setPatientId(2001L);
        profile.setAllergyStatus("NONE_KNOWN");
        profile.setVersion(1);
        when(profileMapper.selectById(2001L)).thenReturn(profile);
        when(allergyMapper.selectList(any())).thenReturn(List.of());

        setActor(new AuthenticatedActor(
                "1003", "林知夏", Set.of(RoleCode.DOCTOR), Set.of(), "201",
                "YU_JWT", Set.of(), WorkstationMode.OUTPATIENT));
        assertThat(service.getProfile("2001", "OUTPATIENT", null, "2137800883052281858", null).allergyStatus())
                .isEqualTo("NONE_KNOWN");
    }

    @Test
    void workstationFilterBlocksNonOutpatientDoctorRolesInOutpatientWorkspace() throws Exception {
        WorkstationIsolationFilter filter = new WorkstationIsolationFilter(new ObjectMapper());
        for (RoleCode forbidden : List.of(RoleCode.NURSE, RoleCode.HEAD_NURSE, RoleCode.ADMIN,
                RoleCode.QC_OFFICER, RoleCode.EXAM_DOCTOR, RoleCode.PHARMACIST)) {
            setActor(new AuthenticatedActor(
                    "9999", "non-doc", Set.of(forbidden), Set.of(), "201",
                    "YU_JWT", Set.of(), WorkstationMode.OUTPATIENT));
            MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/inpatient/v1/outpatient-visits/1/exam-orders");
            MockHttpServletResponse resp = new MockHttpServletResponse();
            AtomicBoolean passed = new AtomicBoolean(false);
            FilterChain chain = (r, s) -> passed.set(true);

            filter.doFilter(req, resp, chain);

            assertThat(passed.get()).as("Role %s should be blocked in OUTPATIENT workspace", forbidden).isFalse();
            assertThat(resp.getStatus()).isEqualTo(403);
        }

        // 纯 DOCTOR 在 OUTPATIENT 工作站放行门诊路径
        setActor(new AuthenticatedActor(
                "1003", "林知夏", Set.of(RoleCode.DOCTOR), Set.of(), "201",
                "YU_JWT", Set.of(), WorkstationMode.OUTPATIENT));
        MockHttpServletRequest okReq = new MockHttpServletRequest("GET", "/api/inpatient/v1/outpatient-visits/1/exam-orders");
        MockHttpServletResponse okResp = new MockHttpServletResponse();
        AtomicBoolean passed = new AtomicBoolean(false);
        filter.doFilter(okReq, okResp, (r, s) -> passed.set(true));
        assertThat(passed.get()).isTrue();
    }

    @Test
    void byPatientChecksRoleBeforeQueryingOutpatientPort() {
        OutpatientPort outpatientPort = mock(OutpatientPort.class);
        StaffPort staffPort = mock(StaffPort.class);
        OutpatientCallService callService = new OutpatientCallService(
                outpatientPort, staffPort,
                mock(IdempotencyGuard.class), Clock.systemUTC());

        for (RoleCode denied : List.of(RoleCode.EXAM_DOCTOR, RoleCode.PHARMACIST, RoleCode.NURSE)) {
            setActor(new AuthenticatedActor(
                    "1005", "denied", Set.of(denied), Set.of(), "204",
                    "YU_JWT", Set.of(), null));
            assertThatThrownBy(() -> callService.findTodayRegistrationByPatient("2001"))
                    .isInstanceOf(DomainExceptions.AccessDeniedForResourceException.class);
            verifyNoInteractions(outpatientPort);
        }
    }

    @Test
    void emrMyPatientsRejectsPureExamDoctorAndPharmacist() {
        EmrQueryService queryService = new EmrQueryService(
                null, null, null, null, null, null, null, null, null, null, null, null, null);
        for (RoleCode denied : List.of(RoleCode.EXAM_DOCTOR, RoleCode.PHARMACIST)) {
            setActor(new AuthenticatedActor(
                    "1005", "denied", Set.of(denied), Set.of(), "204",
                    "YU_JWT", Set.of(), null));
            assertThatThrownBy(queryService::myPatients)
                    .isInstanceOf(DomainExceptions.AccessDeniedForResourceException.class);
        }
    }

    private static void setActor(AuthenticatedActor actor) {
        SecurityContextHolder.getContext().setAuthentication(new ActorAuthenticationToken(actor));
    }
}
