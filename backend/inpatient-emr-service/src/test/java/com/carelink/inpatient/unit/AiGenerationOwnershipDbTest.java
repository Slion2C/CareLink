package com.carelink.inpatient.unit;

import com.carelink.inpatient.application.ai.AiGenerationService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * AI 生成队列所有权令牌（V18）DB 测试：恢复 claim 写 owner_token + lease，
 * 双实例同扫只有一个派发；租约未过期不接管，过期可 CAS 接管换令牌。
 */
@SpringBootTest
@ActiveProfiles("test")
@Transactional
class AiGenerationOwnershipDbTest {

    @Autowired private JdbcTemplate jdbc;
    @Autowired private AiGenerationService aiGeneration;

    private LocalDateTime now() {
        return LocalDateTime.now(ZoneOffset.UTC);
    }

    private void insertEncounter(long id) {
        jdbc.update("""
                INSERT INTO inpatient_encounter
                  (id, inpatient_no, application_id, patient_id, admitting_department_id,
                   status, version, created_at, updated_at)
                VALUES (?, ?, ?, ?, 1001, 'IN_HOSPITAL', 0, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)
                """, id, "IP-OWN-" + id, id + 100, id + 200);
    }

    private void insertGeneration(long id, long encounterId, String status,
            LocalDateTime createdAt, LocalDateTime startedAt,
            String ownerToken, LocalDateTime leaseExpiresAt) {
        jdbc.update("""
                INSERT INTO emr_ai_generation
                  (id, generation_no, encounter_id, template_id, record_type, instruction,
                   requested_by, status, progress_stage, progress_percent, version,
                   record_date, started_at, owner_token, lease_expires_at, created_at, updated_at)
                VALUES (?, ?, ?, 976201, 'ADMISSION', '生成入院记录',
                        2001, ?, 'CONTEXT', 10, 0, CURRENT_DATE, ?, ?, ?, ?, ?)
                """, id, "G-OWN-" + id, encounterId, status,
                startedAt, ownerToken, leaseExpiresAt, createdAt, createdAt);
    }

    @Test
    @DisplayName("双实例同扫同一超时任务：只有一个 claim 派发，令牌与租约落库")
    void doubleScanDispatchesOnce() {
        insertEncounter(978101L);
        insertGeneration(978001L, 978101L, "QUEUED", now().minusHours(1), null, null, null);

        int first = aiGeneration.recoverStaleGenerations(
                Duration.ofMinutes(5), Duration.ofMinutes(15), 50);
        int second = aiGeneration.recoverStaleGenerations(
                Duration.ofMinutes(5), Duration.ofMinutes(15), 50);

        assertThat(first).isEqualTo(1);
        assertThat(second).isZero();
        assertThat(jdbc.queryForObject(
                "SELECT owner_token FROM emr_ai_generation WHERE id = 978001", String.class))
                .isNotBlank();
        assertThat(jdbc.queryForObject(
                "SELECT lease_expires_at FROM emr_ai_generation WHERE id = 978001", LocalDateTime.class))
                .isAfter(now());
        assertThat(jdbc.queryForObject(
                "SELECT status FROM emr_ai_generation WHERE id = 978001", String.class))
                .isEqualTo("QUEUED");
    }

    @Test
    @DisplayName("租约未过期的 RUNNING 任务不被恢复接管，令牌不变")
    void unexpiredLeaseNotTakenOver() {
        insertEncounter(978111L);
        insertGeneration(978011L, 978111L, "RUNNING", now().minusHours(2), now().minusHours(1),
                "owner-alive", now().plusMinutes(10));

        int redispatched = aiGeneration.recoverStaleGenerations(
                Duration.ofMinutes(5), Duration.ofMinutes(15), 50);

        assertThat(redispatched).isZero();
        assertThat(jdbc.queryForObject(
                "SELECT owner_token FROM emr_ai_generation WHERE id = 978011", String.class))
                .isEqualTo("owner-alive");
        assertThat(jdbc.queryForObject(
                "SELECT status FROM emr_ai_generation WHERE id = 978011", String.class))
                .isEqualTo("RUNNING");
    }

    @Test
    @DisplayName("租约过期的 RUNNING 任务可接管：换新令牌并重置 QUEUED")
    void expiredLeaseTakenOverWithNewToken() {
        insertEncounter(978121L);
        insertGeneration(978021L, 978121L, "RUNNING", now().minusHours(2), now().minusHours(1),
                "owner-dead", now().minusMinutes(1));

        int redispatched = aiGeneration.recoverStaleGenerations(
                Duration.ofMinutes(5), Duration.ofMinutes(15), 50);

        assertThat(redispatched).isEqualTo(1);
        String token = jdbc.queryForObject(
                "SELECT owner_token FROM emr_ai_generation WHERE id = 978021", String.class);
        assertThat(token).isNotBlank().isNotEqualTo("owner-dead");
        assertThat(jdbc.queryForObject(
                "SELECT status FROM emr_ai_generation WHERE id = 978021", String.class))
                .isEqualTo("QUEUED");
        assertThat(jdbc.queryForObject(
                "SELECT lease_expires_at FROM emr_ai_generation WHERE id = 978021", LocalDateTime.class))
                .isAfter(now());
    }
}
