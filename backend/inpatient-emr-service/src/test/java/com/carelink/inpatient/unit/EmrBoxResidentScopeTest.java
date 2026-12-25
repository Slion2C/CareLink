package com.carelink.inpatient.unit;

import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.carelink.inpatient.application.admission.AdmissionApplicationService;
import com.carelink.inpatient.application.admission.AdmissionModels.AcceptApplicationCommand;
import com.carelink.inpatient.application.admission.AdmissionModels.PlacementRecommendation;
import com.carelink.inpatient.application.admission.AdmissionModels.PlacementRecommendationRequest;
import com.carelink.inpatient.application.admission.AdmissionPlacementService;
import com.carelink.inpatient.application.emr.EmrCommandService;
import com.carelink.inpatient.application.emr.EmrModels.EmrRecordCreateRequest;
import com.carelink.inpatient.application.emr.EmrQueryService;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.security.ActorAuthenticationToken;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 高危2/中5 回归：接收分床同时指派住院医师（显式选择与本科室默认）、
 * 病历盒子/时间轴/新建病历按「管辖 ∪ 本科室在院」放行、跨科室非管辖仍拒绝。
 * 助手患者范围复用 myPatients()，故盒子口径即助手口径。
 */
@SpringBootTest
@ActiveProfiles("test")
class EmrBoxResidentScopeTest {

    @Autowired private AdmissionApplicationService admissions;
    @Autowired private AdmissionPlacementService placements;
    @Autowired private EmrQueryService emrQueries;
    @Autowired private EmrCommandService emrCommands;
    @Autowired private JdbcTemplate jdbcTemplate;

    private final List<Long> appIds = new ArrayList<>();
    private final List<Long> encounterIds = new ArrayList<>();
    private final List<Long> wardIds = new ArrayList<>();
    private final List<Long> roomIds = new ArrayList<>();
    private final List<Long> bedIds = new ArrayList<>();
    private final List<Long> templateIds = new ArrayList<>();
    private final List<Long> roomTypeIds = new ArrayList<>();

    @AfterEach
    void cleanup() {
        SecurityContextHolder.clearContext();
        for (Long encounterId : encounterIds) {
            jdbcTemplate.update("DELETE FROM emr_record_version WHERE record_id IN "
                    + "(SELECT id FROM emr_record WHERE encounter_id = ?)", encounterId);
            jdbcTemplate.update("DELETE FROM emr_record WHERE encounter_id = ?", encounterId);
            jdbcTemplate.update("DELETE FROM doctor_assignment WHERE encounter_id = ?", encounterId);
            jdbcTemplate.update("DELETE FROM bed_assignment WHERE encounter_id = ?", encounterId);
            jdbcTemplate.update("DELETE FROM ai_recommendation WHERE encounter_id = ?", encounterId);
            jdbcTemplate.update("DELETE FROM inpatient_encounter WHERE id = ?", encounterId);
        }
        for (Long appId : appIds) {
            jdbcTemplate.update("DELETE FROM ai_recommendation WHERE application_id = ?", appId);
            jdbcTemplate.update("DELETE FROM inpatient_encounter WHERE application_id = ?", appId);
            jdbcTemplate.update("DELETE FROM inpatient_application WHERE id = ?", appId);
        }
        for (Long bedId : bedIds) {
            jdbcTemplate.update("DELETE FROM bed WHERE id = ?", bedId);
        }
        for (Long roomId : roomIds) {
            jdbcTemplate.update("DELETE FROM room WHERE id = ?", roomId);
        }
        for (Long wardId : wardIds) {
            jdbcTemplate.update("DELETE FROM ward WHERE id = ?", wardId);
        }
        for (Long roomTypeId : roomTypeIds) {
            jdbcTemplate.update("DELETE FROM room_type WHERE id = ?", roomTypeId);
        }
        for (Long templateId : templateIds) {
            jdbcTemplate.update("DELETE FROM emr_template WHERE id = ?", templateId);
        }
        appIds.clear();
        encounterIds.clear();
        wardIds.clear();
        roomIds.clear();
        bedIds.clear();
        templateIds.clear();
        roomTypeIds.clear();
    }

    private void login(String userId, RoleCode role, String departmentId) {
        AuthenticatedActor actor = new AuthenticatedActor(
                userId, "user_" + userId, Set.of(role), Set.of("W01"), departmentId, "JWT");
        SecurityContextHolder.getContext().setAuthentication(new ActorAuthenticationToken(actor));
    }

    private long submittedApplication(String tag) {
        long appId = IdWorker.getId();
        jdbcTemplate.update("""
                INSERT INTO inpatient_application
                    (id, apply_no, patient_id, source_type, applicant_doctor_id, applicant_department_id,
                     target_department_id, preliminary_diagnosis_name, admission_reason, status, severity,
                     created_at, updated_at, version)
                VALUES (?, ?, 10001, 'EMERGENCY', 3003, 1001, 1001, '社区获得性肺炎', ?, 'SUBMITTED', 'SERIOUS',
                        CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, 0)
                """, appId, "RB" + tag, "住院医师指派回归" + tag);
        appIds.add(appId);
        return appId;
    }

    private long availableBed(String tag) {
        long wardId = IdWorker.getId();
        jdbcTemplate.update("""
                INSERT INTO ward (id, ward_code, ward_name, department_id, gender_policy,
                                  isolation_supported, status, sort_no, created_at, updated_at, version)
                VALUES (?, ?, '心内病区', 1001, 'MIXED', 0, 'ACTIVE', 0, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, 0)
                """, wardId, "W-RB-" + tag);
        wardIds.add(wardId);
        long roomTypeId = IdWorker.getId();
        jdbcTemplate.update("""
                INSERT INTO room_type (id, type_code, type_name, bed_count, daily_fee, status, sort_no,
                                       created_at, updated_at, version)
                VALUES (?, ?, '标准间', 2, 0, 'ACTIVE', 0, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, 0)
                """, roomTypeId, "RT-RB-" + tag);
        roomTypeIds.add(roomTypeId);
        long roomId = IdWorker.getId();
        jdbcTemplate.update("""
                INSERT INTO room (id, ward_id, room_no, room_type_id, gender_restriction, isolation_level,
                                  status, created_at, updated_at, version)
                VALUES (?, ?, '701', ?, 'MIXED', 'NONE', 'ACTIVE', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, 0)
                """, roomId, wardId, roomTypeId);
        roomIds.add(roomId);
        long bedId = IdWorker.getId();
        jdbcTemplate.update("""
                INSERT INTO bed (id, ward_id, room_id, bed_no, bed_type, status, is_added_bed, is_locked,
                                 created_at, updated_at, version)
                VALUES (?, ?, ?, '701-01', 'STANDARD', 'AVAILABLE', 0, 0,
                        CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, 0)
                """, bedId, wardId, roomId);
        bedIds.add(bedId);
        return bedId;
    }

    @Test
    @DisplayName("安置推荐含本科室住院医师候选，接收分床同时指派主治与所选住院医师")
    void placementRecommendationAndAcceptAssignResident() {
        String tag = Long.toString(System.nanoTime(), 36);
        long appId = submittedApplication(tag);
        long bedId = availableBed(tag);
        login("2010", RoleCode.HEAD_NURSE, "1001");

        PlacementRecommendation recommendation = placements.recommend(
                Long.toString(appId), "rb-rec-" + tag,
                new PlacementRecommendationRequest(null, null, true, null));
        assertThat(recommendation.residentDoctorCandidates())
                .anyMatch(candidate -> "3001".equals(candidate.doctorId()));
        assertThat(recommendation.residentDoctorRecommendationId()).isNotBlank()
                .isNotEqualTo(recommendation.doctorRecommendationId());

        var result = admissions.accept(Long.toString(appId), "rb-acc-" + tag,
                new AcceptApplicationCommand(
                        null, Long.toString(bedId), null, true, "3003",
                        recommendation.bedRecommendationId(), recommendation.doctorRecommendationId(),
                        "3001", recommendation.residentDoctorRecommendationId()));
        encounterIds.add(Long.parseLong(result.encounterId()));
        assertThat(result.attendingDoctorId()).isEqualTo("3003");
        assertThat(result.residentDoctorId()).isEqualTo("3001");
        assertThat(result.residentAssignmentId()).isNotBlank();
        assertThat(jdbcTemplate.queryForObject(
                "SELECT resident_doctor_id FROM inpatient_encounter WHERE id = ?",
                Long.class, Long.parseLong(result.encounterId()))).isEqualTo(3001L);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM doctor_assignment WHERE encounter_id = ? AND role = 'RESIDENT' "
                        + "AND doctor_id = 3001 AND status = 'ACTIVE'",
                Long.class, Long.parseLong(result.encounterId()))).isEqualTo(1L);
    }

    @Test
    @DisplayName("接收未显式选住院医师时默认本科室住院医师，主治与住院医师同人被拒绝")
    void acceptDefaultsResidentAndRejectsSameDoctor() {
        String tag = Long.toString(System.nanoTime(), 36);
        login("2010", RoleCode.HEAD_NURSE, "1001");

        long sameDoctorApp = submittedApplication(tag + "S");
        assertThatThrownBy(() -> admissions.accept(Long.toString(sameDoctorApp), "rb-same-" + tag,
                new AcceptApplicationCommand(null, null, null, null, "3001", null, null, "3001", null)))
                .isInstanceOf(DomainExceptions.ValidationException.class);

        long appId = submittedApplication(tag + "D");
        var result = admissions.accept(Long.toString(appId), "rb-def-" + tag,
                new AcceptApplicationCommand(null, null, null, null, "3003", null, null));
        encounterIds.add(Long.parseLong(result.encounterId()));
        assertThat(result.residentDoctorId()).isEqualTo("3001");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT resident_doctor_id FROM inpatient_encounter WHERE id = ?",
                Long.class, Long.parseLong(result.encounterId()))).isEqualTo(3001L);
    }

    private long inHospitalEncounter(String tag, long patientId, long departmentId,
                                     Long attendingDoctorId, Long residentDoctorId) {
        long appId = IdWorker.getId();
        jdbcTemplate.update("""
                INSERT INTO inpatient_application
                    (id, apply_no, patient_id, source_type, applicant_doctor_id, applicant_department_id,
                     target_department_id, preliminary_diagnosis_name, admission_reason, status, severity,
                     created_at, updated_at, version)
                VALUES (?, ?, ?, 'INTERNAL', 3003, ?, ?, '社区获得性肺炎', '盒子范围回归', 'ADMITTED', 'SERIOUS',
                        CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, 0)
                """, appId, "BX" + tag, patientId, departmentId, departmentId);
        appIds.add(appId);
        long encounterId = IdWorker.getId();
        jdbcTemplate.update("""
                INSERT INTO inpatient_encounter
                    (id, inpatient_no, application_id, patient_id, admitting_department_id,
                     attending_doctor_id, resident_doctor_id, admission_diagnosis_name, status,
                     admission_time, severity, insurance_type, created_at, updated_at, version)
                VALUES (?, ?, ?, ?, ?, ?, ?, '社区获得性肺炎', 'IN_HOSPITAL', CURRENT_TIMESTAMP, 'SERIOUS',
                        'EMPLOYEE_MI', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, 0)
                """, encounterId, "IPBX" + tag, appId, patientId, departmentId,
                attendingDoctorId, residentDoctorId);
        encounterIds.add(encounterId);
        return encounterId;
    }

    @Test
    @DisplayName("盒子含本科室在院患者（主治为他人）且不含跨科室患者，时间轴同口径")
    void boxIncludesSameDepartmentAndExcludesOtherDepartment() {
        String tag = Long.toString(System.nanoTime(), 36);
        long sameDept = inHospitalEncounter(tag + "A", 10001, 1001, 3003L, null);
        long otherDept = inHospitalEncounter(tag + "B", 10002, 1002, 3002L, null);
        // 住院医师 3001（本科室心内 1001），对两位患者均非管辖
        login("2001", RoleCode.RESIDENT, "1001");

        var boxes = emrQueries.myPatients();
        assertThat(boxes).anyMatch(box -> Long.toString(sameDept).equals(box.encounterId()));
        assertThat(boxes).noneMatch(box -> Long.toString(otherDept).equals(box.encounterId()));

        assertThat(emrQueries.patientTimeline("10001").patientId()).isEqualTo("10001");
        assertThatThrownBy(() -> emrQueries.patientTimeline("10002"))
                .isInstanceOf(DomainExceptions.AccessDeniedForResourceException.class);
    }

    @Test
    @DisplayName("新建病历可为本科室在院患者书写，跨科室非管辖患者被权限校验拒绝")
    void createInpatientAllowsSameDepartmentAndRejectsOtherDepartment() {
        String tag = Long.toString(System.nanoTime(), 36);
        long sameDept = inHospitalEncounter(tag + "C", 10001, 1001, 3003L, null);
        long otherDept = inHospitalEncounter(tag + "D", 10002, 1002, 3002L, null);
        long templateId = IdWorker.getId();
        jdbcTemplate.update("""
                INSERT INTO emr_template
                    (id, code, record_type, name, template_version, section_schema_json, status,
                     created_at, updated_at, version)
                VALUES (?, ?, 'ADMISSION', '入院记录', '1', '[]', 'ACTIVE',
                        CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, 0)
                """, templateId, "RB-TPL-" + tag);
        templateIds.add(templateId);
        login("2001", RoleCode.RESIDENT, "1001");

        var created = emrCommands.createInpatient(Long.toString(sameDept), "rb-emr-" + tag,
                new EmrRecordCreateRequest(Long.toString(templateId), "ADMISSION",
                        "入院记录", LocalDate.now(), 1, "MANUAL"));
        assertThat(created.encounterId()).isEqualTo(Long.toString(sameDept));

        assertThatThrownBy(() -> emrCommands.createInpatient(Long.toString(otherDept), "rb-emr-x-" + tag,
                new EmrRecordCreateRequest(Long.toString(templateId), "ADMISSION",
                        "入院记录", LocalDate.now(), 1, "MANUAL")))
                .isInstanceOf(DomainExceptions.AccessDeniedForResourceException.class);
    }
}
