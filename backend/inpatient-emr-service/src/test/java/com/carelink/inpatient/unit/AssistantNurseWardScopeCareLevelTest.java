package com.carelink.inpatient.unit;

import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.carelink.inpatient.application.ai.AssistantChatService;
import com.carelink.inpatient.application.emr.EmrQueryService;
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

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 护士/护士长助手患者范围回归：演示登录授权 wardIds 为病区编码（如 W01）而非数字 wardId，
 * EmrQueryService.myPatients() 必须按病区 ID 或编码命中本病区患者，跨病区仍拒绝；
 * 护士长按姓名解析本病区患者后，护理级别问题只答护理级别/分期/生效日期/评估人。
 */
@SpringBootTest
@ActiveProfiles("test")
class AssistantNurseWardScopeCareLevelTest {

    @Autowired private EmrQueryService emrQueries;
    @Autowired private AssistantChatService assistant;
    @Autowired private JdbcTemplate jdbcTemplate;

    private final List<Long> encounterIds = new ArrayList<>();
    private final List<Long> appIds = new ArrayList<>();
    private final List<Long> wardIds = new ArrayList<>();

    @AfterEach
    void cleanup() {
        SecurityContextHolder.clearContext();
        for (Long encounterId : encounterIds) {
            jdbcTemplate.update("DELETE FROM care_level_assessment WHERE encounter_id = ?", encounterId);
            jdbcTemplate.update("DELETE FROM inpatient_encounter WHERE id = ?", encounterId);
        }
        for (Long appId : appIds) {
            jdbcTemplate.update("DELETE FROM inpatient_application WHERE id = ?", appId);
        }
        for (Long wardId : wardIds) {
            jdbcTemplate.update("DELETE FROM ward WHERE id = ?", wardId);
        }
        encounterIds.clear();
        appIds.clear();
        wardIds.clear();
    }

    private record Fixture(String wardCode, long sameWardEncounterId, long otherWardEncounterId) {
    }

    /** 本病区患者张心内（10001，有一级护理/进展期评估）+ 跨病区患者李未知（10002）。 */
    private Fixture fixture() {
        String tag = Long.toString(System.nanoTime(), 36);
        long wardId = insertWard("W-NS-" + tag, "护士范围病区" + tag);
        long otherWardId = insertWard("W-NSX-" + tag, "他病区" + tag);
        long level1 = careLevelId("LEVEL_1");
        long sameWardEncounterId = insertEncounter(tag + "A", 10001, wardId, level1);
        long otherWardEncounterId = insertEncounter(tag + "B", 10002, otherWardId, level1);
        jdbcTemplate.update("""
                INSERT INTO care_level_assessment
                    (id, encounter_id, care_level_id, stage, basis, effective_date, assessor_id,
                     assessed_at, created_by, created_at, updated_by, updated_at, version)
                VALUES (?, ?, ?, 'PROGRESSIVE', '病情评估依据', ?, 2010,
                        CURRENT_TIMESTAMP, 2010, CURRENT_TIMESTAMP, 2010, CURRENT_TIMESTAMP, 0)
                """, IdWorker.getId(), sameWardEncounterId, level1, LocalDate.of(2026, 12, 24));
        return new Fixture("W-NS-" + tag, sameWardEncounterId, otherWardEncounterId);
    }

    private long insertWard(String wardCode, String wardName) {
        long wardId = IdWorker.getId();
        jdbcTemplate.update("""
                INSERT INTO ward (id, ward_code, ward_name, department_id, gender_policy,
                                  isolation_supported, status, sort_no, created_at, updated_at, version)
                VALUES (?, ?, ?, 1001, 'MIXED', 0, 'ACTIVE', 0, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, 0)
                """, wardId, wardCode, wardName);
        wardIds.add(wardId);
        return wardId;
    }

    private long insertEncounter(String tag, long patientId, long wardId, long careLevelId) {
        long appId = IdWorker.getId();
        jdbcTemplate.update("""
                INSERT INTO inpatient_application
                    (id, apply_no, patient_id, source_type, applicant_doctor_id, applicant_department_id,
                     target_department_id, preliminary_diagnosis_name, admission_reason, status, severity,
                     created_at, updated_at, version)
                VALUES (?, ?, ?, 'INTERNAL', 2001, 1001, 1001, '社区获得性肺炎', '发热咳嗽',
                        'ADMITTED', 'SERIOUS', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, 0)
                """, appId, "NS" + tag, patientId);
        appIds.add(appId);
        long encounterId = IdWorker.getId();
        jdbcTemplate.update("""
                INSERT INTO inpatient_encounter
                    (id, inpatient_no, application_id, patient_id, admitting_department_id, ward_id,
                     care_level_id, admission_diagnosis_name, status, admission_time, severity,
                     insurance_type, created_at, updated_at, version)
                VALUES (?, ?, ?, ?, 1001, ?, ?, '社区获得性肺炎', 'IN_HOSPITAL', CURRENT_TIMESTAMP, 'SERIOUS',
                        'EMPLOYEE_MI', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, 0)
                """, encounterId, "IPNS" + tag, appId, patientId, wardId, careLevelId);
        encounterIds.add(encounterId);
        return encounterId;
    }

    /** 护理级别字典：存在则复用，不存在则按演示种子口径插入。 */
    private long careLevelId(String code) {
        List<Long> existing = jdbcTemplate.queryForList(
                "SELECT id FROM care_level WHERE level_code = ?", Long.class, code);
        if (!existing.isEmpty()) {
            return existing.get(0);
        }
        long id = IdWorker.getId();
        jdbcTemplate.update("""
                INSERT INTO care_level (id, level_code, level_name, level_order, daily_fee, status, sort_no,
                                        created_at, updated_at, version)
                VALUES (?, ?, '一级护理', 2, ?, 'ACTIVE', 2, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, 0)
                """, id, code, new BigDecimal("80.00"));
        return id;
    }

    /** 与演示登录一致：wardIds 为病区编码；科室置为无关值，隔离验证病区范围本身。 */
    private void loginAs(RoleCode role, String userId, String wardCode) {
        AuthenticatedActor actor = new AuthenticatedActor(
                userId, "nurse_" + userId, Set.of(role), Set.of(wardCode), "9999", "JWT");
        SecurityContextHolder.getContext().setAuthentication(new ActorAuthenticationToken(actor));
    }

    @Test
    @DisplayName("护士/护士长按病区编码授权可见本病区患者，跨病区患者不在列表内")
    void nurseAndHeadNurseSeeSameWardPatientsByWardCodeOnly() {
        Fixture f = fixture();

        for (RoleCode role : List.of(RoleCode.NURSE, RoleCode.HEAD_NURSE)) {
            loginAs(role, role == RoleCode.HEAD_NURSE ? "2010" : "2011", f.wardCode());
            var boxes = emrQueries.myPatients();
            assertThat(boxes).as("role=%s", role)
                    .anyMatch(box -> Long.toString(f.sameWardEncounterId()).equals(box.encounterId())
                            && "张心内".equals(box.patientName()));
            assertThat(boxes).as("role=%s", role)
                    .noneMatch(box -> Long.toString(f.otherWardEncounterId()).equals(box.encounterId())
                            || "10002".equals(box.patientId()));
        }
    }

    @Test
    @DisplayName("护士长按姓名解析本病区患者并答护理级别；跨病区患者姓名解析拒绝")
    void headNurseResolvesSameWardPatientByNameAndAnswersCareLevelOnly() {
        Fixture f = fixture();
        loginAs(RoleCode.HEAD_NURSE, "2010", f.wardCode());

        AssistantChatService.ChatReply reply = assistant.chat(
                new AssistantChatService.ChatRequest("张心内护理级别是什么", null, null, null));

        assertThat(reply.toolUsed()).isEqualTo("patient_info");
        assertThat(reply.reply())
                .contains("一级护理").contains("分期：进展期")
                .contains("生效日期：2026-12-24").contains("评估人：吴秀英")
                .doesNotContain("入院诊断").doesNotContain("过敏状态")
                .doesNotContain("请先在 AI 助手顶部选择患者");
        assertThat(reply.encounterId()).isEqualTo(Long.toString(f.sameWardEncounterId()));

        AssistantChatService.ChatReply crossWard = assistant.chat(
                new AssistantChatService.ChatRequest("李未知护理级别是什么", null, null, null));

        assertThat(crossWard.reply())
                .contains("请先在 AI 助手顶部选择患者")
                .doesNotContain("一级护理").doesNotContain("进展期");
    }

    @Test
    @DisplayName("未来护理评估只标注待生效，助手当前级别仍为已生效最新评估")
    void futureCareLevelAssessmentIsPendingNotCurrent() {
        Fixture f = fixture();
        long level2 = careLevelIdNamed("LEVEL_2", "二级护理");
        LocalDate future = LocalDate.now(ZoneId.of("Asia/Shanghai")).plusDays(7);
        jdbcTemplate.update("""
                INSERT INTO care_level_assessment
                    (id, encounter_id, care_level_id, stage, basis, effective_date, assessor_id,
                     assessed_at, created_by, created_at, updated_by, updated_at, version)
                VALUES (?, ?, ?, 'LATE', '下周降级评估', ?, 2010,
                        CURRENT_TIMESTAMP, 2010, CURRENT_TIMESTAMP, 2010, CURRENT_TIMESTAMP, 0)
                """, IdWorker.getId(), f.sameWardEncounterId(), level2, future);
        loginAs(RoleCode.HEAD_NURSE, "2010", f.wardCode());

        AssistantChatService.ChatReply reply = assistant.chat(
                new AssistantChatService.ChatRequest("张心内护理级别是什么", null, null, null));

        assertThat(reply.reply())
                .contains("一级护理").contains("分期：进展期").contains("生效日期：2026-12-24")
                .contains("另有待生效评估：二级护理")
                .contains("生效日期：" + future)
                .contains("尚未变更当前护理级别");
        // 当前级别段（待生效标注之前）不得出现未来级别
        assertThat(reply.reply().split("另有待生效评估")[0]).doesNotContain("二级护理");
    }

    /** 按编码取护理级别，缺失时以指定名称插入（careLevelId 的插入名称固定为一级护理）。 */
    private long careLevelIdNamed(String code, String name) {
        List<Long> existing = jdbcTemplate.queryForList(
                "SELECT id FROM care_level WHERE level_code = ?", Long.class, code);
        if (!existing.isEmpty()) {
            return existing.get(0);
        }
        long id = IdWorker.getId();
        jdbcTemplate.update("""
                INSERT INTO care_level (id, level_code, level_name, level_order, daily_fee, status, sort_no,
                                        created_at, updated_at, version)
                VALUES (?, ?, ?, 3, ?, 'ACTIVE', 3, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, 0)
                """, id, code, name, new BigDecimal("40.00"));
        return id;
    }
}
