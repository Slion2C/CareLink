package com.carelink.inpatient.unit;

import com.carelink.inpatient.application.ai.AiGenerationService;
import com.carelink.inpatient.application.common.NaturalOrder;
import com.carelink.inpatient.application.discharge.ChargeSettlementSubmitService;
import com.carelink.inpatient.application.emr.TreatmentPlanSyncService;
import com.carelink.inpatient.application.encounter.EncounterModels.Encounter;
import com.carelink.inpatient.application.encounter.EncounterQueryService;
import com.carelink.inpatient.infrastructure.persistence.entity.ExecutionTaskEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientChargeItemEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.OrderExecutionPlanEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.ExecutionTaskMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientChargeItemMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.OrderExecutionPlanMapper;
import com.carelink.inpatient.infrastructure.security.ActorAuthenticationToken;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.carelink.inpatient.application.common.PageResult;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 幂等/并发/补偿批次 DB 集成测试（H2 + Flyway V17）：
 * 在院唯一键、住院列表 DB 分页自然序、医嘱物化批量插入、
 * 处理计划 outbox、AI 队列恢复标记、结算 SETTLING 恢复。
 */
@SpringBootTest
@ActiveProfiles("test")
@Transactional
class IdempotencyConcurrencyCompensationDbTest {

    @Autowired private JdbcTemplate jdbc;
    @Autowired private EncounterQueryService encounterQueryService;
    @Autowired private OrderExecutionPlanMapper planMapper;
    @Autowired private ExecutionTaskMapper taskMapper;
    @Autowired private InpatientChargeItemMapper chargeMapper;
    @Autowired private TreatmentPlanSyncService treatmentPlanSync;
    @Autowired private AiGenerationService aiGeneration;
    @Autowired private ChargeSettlementSubmitService settlementSubmit;

    @AfterEach
    void clearActor() {
        SecurityContextHolder.clearContext();
    }

    @Test
    @DisplayName("V17 在院唯一键：同患者第二条未出院记录被 DB 拒绝，已出院可再入院")
    void activePatientUniqueKey() {
        insertEncounter(970101L, 970201L, 970001L, "IP-V17-001", "IN_HOSPITAL", null, null, null);
        assertThatThrownBy(() ->
                insertEncounter(970102L, 970202L, 970001L, "IP-V17-002", "PRE_ADMISSION", null, null, null))
                .isInstanceOf(DataIntegrityViolationException.class);
        // 已出院记录不占唯一键
        insertEncounter(970103L, 970203L, 970002L, "IP-V17-003", "DISCHARGED", null, null, null);
        insertEncounter(970104L, 970204L, 970002L, "IP-V17-004", "IN_HOSPITAL", null, null, null);
        // 原在院记录出院后可再次收住院
        jdbc.update("UPDATE inpatient_encounter SET status = 'DISCHARGED' WHERE id = 970101");
        insertEncounter(970105L, 970205L, 970001L, "IP-V17-005", "PRE_ADMISSION", null, null, null);
    }

    @Test
    @DisplayName("住院列表 DB 分页：床号自然序（2床<10床、501-2<501-10），无床沉底，total 正确")
    void encounterListDbPaginationNaturalOrder() {
        long wardId = 971001L;
        jdbc.update("""
                INSERT INTO ward (id, ward_code, ward_name, department_id, gender_policy,
                                  isolation_supported, status, sort_no, version)
                VALUES (?, 'W-V17', 'V17病区', 1001, 'MIXED', 0, 'ACTIVE', 0, 0)
                """, wardId);
        insertBed(971101L, wardId, "10床");
        insertBed(971102L, wardId, "2床");
        insertBed(971103L, wardId, "501-10");
        insertBed(971104L, wardId, "501-2");
        LocalDateTime base = LocalDateTime.of(2026, 12, 20, 0, 0);
        insertEncounter(971201L, 971301L, 971401L, "IP-V17-L01", "IN_HOSPITAL", wardId, 971101L, base.plusDays(4));
        insertEncounter(971202L, 971302L, 971402L, "IP-V17-L02", "IN_HOSPITAL", wardId, 971102L, base);
        insertEncounter(971203L, 971303L, 971403L, "IP-V17-L03", "IN_HOSPITAL", wardId, 971103L, base.plusDays(3));
        insertEncounter(971204L, 971304L, 971404L, "IP-V17-L04", "IN_HOSPITAL", wardId, 971104L, base.plusDays(2));
        insertEncounter(971205L, 971305L, 971405L, "IP-V17-L05", "IN_HOSPITAL", wardId, null, base.plusDays(1));
        insertEncounter(971206L, 971306L, 971406L, "IP-V17-L06", "IN_HOSPITAL", wardId, null, base.plusDays(5));

        AuthenticatedActor admin = new AuthenticatedActor(
                "1", "admin", Set.of(RoleCode.ADMIN), Set.of(), null, "test", Set.of());
        SecurityContextHolder.getContext().setAuthentication(new ActorAuthenticationToken(admin));

        PageResult<Encounter> first = encounterQueryService.list(
                "IN_HOSPITAL", Long.toString(wardId), null, null, null, 1, 2);
        assertThat(first.total()).isEqualTo(6);
        assertThat(first.items()).extracting(Encounter::encounterId)
                .containsExactly("971202", "971201");
        PageResult<Encounter> second = encounterQueryService.list(
                "IN_HOSPITAL", Long.toString(wardId), null, null, null, 2, 2);
        assertThat(second.items()).extracting(Encounter::encounterId)
                .containsExactly("971204", "971203");
        PageResult<Encounter> third = encounterQueryService.list(
                "IN_HOSPITAL", Long.toString(wardId), null, null, null, 3, 2);
        assertThat(third.items()).extracting(Encounter::encounterId)
                .containsExactly("971205", "971206");
    }

    @Test
    @DisplayName("医嘱物化批量插入：计划/任务/费用多值 INSERT 落库")
    void materializationBatchInsert() {
        LocalDateTime now = LocalDateTime.of(2026, 12, 27, 0, 0);
        List<OrderExecutionPlanEntity> plans = new ArrayList<>();
        List<ExecutionTaskEntity> tasks = new ArrayList<>();
        List<InpatientChargeItemEntity> charges = new ArrayList<>();
        for (int i = 0; i < 250; i++) {
            OrderExecutionPlanEntity plan = new OrderExecutionPlanEntity();
            plan.setId(972000L + i);
            plan.setOrderId(972900L);
            plan.setOrderItemId(972800L + i);
            plan.setPlanDate(LocalDate.of(2026, 12, 27));
            plan.setPlannedTime(now.plusHours(1));
            plan.setSequenceNo(1);
            plan.setCycleCode("ONCE");
            plan.setPlannedQuantity(BigDecimal.ONE);
            plan.setStatus("TASK_CREATED");
            plan.setCreatedBy(1L);
            plan.setCreatedAt(now);
            plan.setUpdatedBy(1L);
            plan.setUpdatedAt(now);
            plan.setVersion(0);
            plans.add(plan);

            ExecutionTaskEntity task = new ExecutionTaskEntity();
            task.setId(973000L + i);
            task.setPlanId(plan.getId());
            task.setEncounterId(972700L);
            task.setWardId(972600L);
            task.setTaskType("NURSING_CARE");
            task.setTitle("批量任务" + i);
            task.setPlannedAt(now.plusHours(1));
            task.setStatus("PENDING");
            task.setHighRisk(0);
            task.setPoints(BigDecimal.ONE);
            task.setCreatedBy(1L);
            task.setCreatedAt(now);
            task.setUpdatedBy(1L);
            task.setUpdatedAt(now);
            task.setVersion(0);
            tasks.add(task);

            InpatientChargeItemEntity charge = new InpatientChargeItemEntity();
            charge.setId(974000L + i);
            charge.setChargeKey("ORD-PLAN-" + plan.getId());
            charge.setEncounterId(972700L);
            charge.setSourceType("ORDER_ITEM");
            charge.setSourceId(plan.getId());
            charge.setItemCode("ITEM-" + i);
            charge.setItemName("批量费用" + i);
            charge.setQuantity(BigDecimal.ONE);
            charge.setUnitPrice(new BigDecimal("10.00"));
            charge.setAmount(new BigDecimal("10.00"));
            charge.setChargeDate(LocalDate.of(2026, 12, 27));
            charge.setStatus("UNBILLED");
            charge.setSelfPayFlag(0);
            charge.setReimbursableFlag(1);
            charge.setCreatedBy(1L);
            charge.setCreatedAt(now);
            charge.setUpdatedBy(1L);
            charge.setUpdatedAt(now);
            charge.setVersion(0);
            charges.add(charge);
        }
        assertThat(planMapper.insertBatch(plans)).isEqualTo(250);
        assertThat(taskMapper.insertBatch(tasks)).isEqualTo(250);
        assertThat(chargeMapper.insertBatch(charges)).isEqualTo(250);
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM order_execution_plan WHERE order_id = 972900", Long.class))
                .isEqualTo(250L);
    }

    @Test
    @DisplayName("处理计划 outbox：重复 enqueue 不重复落单，无草稿同步完成标 DONE")
    void treatmentPlanOutboxDedupe() {
        treatmentPlanSync.enqueue("EXAM:975001", 975101L, "检查检验：血常规；", 2001L);
        treatmentPlanSync.enqueue("EXAM:975001", 975101L, "检查检验：血常规；", 2001L);
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM treatment_plan_sync_task WHERE dedupe_key = 'EXAM:975001'",
                Long.class)).isEqualTo(1L);
        assertThat(treatmentPlanSync.attempt("EXAM:975001")).isTrue();
        assertThat(jdbc.queryForObject(
                "SELECT status FROM treatment_plan_sync_task WHERE dedupe_key = 'EXAM:975001'",
                String.class)).isEqualTo("DONE");
        // 重试已完成任务不重复同步
        assertThat(treatmentPlanSync.retryPending(10)).isZero();
    }

    @Test
    @DisplayName("AI 队列恢复：超时 QUEUED 缺重排入参标记 FAILED，不再卡死")
    void aiRecoveryMarksStaleQueuedFailed() {
        jdbc.update("""
                INSERT INTO emr_ai_generation
                  (id, generation_no, encounter_id, template_id, record_type, instruction,
                   requested_by, status, progress_stage, progress_percent, version, created_at, updated_at)
                VALUES (976001, 'G-V17-STALE', 976101, 976201, 'ADMISSION', '生成入院记录',
                        2001, 'QUEUED', 'CONTEXT', 10, 0, '2026-12-20 00:00:00', '2026-12-20 00:00:00')
                """);
        int redispatched = aiGeneration.recoverStaleGenerations(
                Duration.ofMinutes(5), Duration.ofMinutes(15), 50);
        assertThat(redispatched).isZero();
        assertThat(jdbc.queryForObject(
                "SELECT status FROM emr_ai_generation WHERE id = 976001", String.class))
                .isEqualTo("FAILED");
        assertThat(jdbc.queryForObject(
                "SELECT error_code FROM emr_ai_generation WHERE id = 976001", String.class))
                .isEqualTo("RECOVERY_FAILED");
    }

    @Test
    @DisplayName("结算 SETTLING 卡死恢复：原批次号重放建单并回填缴费单号")
    void settlingRecoveryBackfillsPayOrder() {
        long encounterId = 977101L;
        insertEncounter(encounterId, 977201L, 977301L, "IP-V17-S01", "PENDING_DISCHARGE", null, null, null);
        jdbc.update("""
                INSERT INTO inpatient_discharge
                  (id, discharge_no, encounter_id, status, initiated_by, settlement_no, settlement_amount,
                   settlement_status, payer_user_id, version, created_at, updated_at)
                VALUES (977401, 'DC-V17-S01', ?, 'SETTLEMENT_PENDING', 2001, 'SET-V17-S01', 100.00,
                        'SETTLING', 977501, 0, '2026-12-20 00:00:00', '2026-12-20 00:00:00')
                """, encounterId);
        jdbc.update("""
                INSERT INTO inpatient_charge_item
                  (id, charge_key, encounter_id, source_type, item_code, item_name, quantity,
                   unit_price, amount, charge_date, status, settlement_no, submitted_at,
                   self_pay_flag, reimbursable_flag, version)
                VALUES (977601, 'V17-S01-CHARGE', ?, 'ORDER_ITEM', 'ITEM-S01', '结算恢复费用', 1,
                        100.00, 100.00, '2026-12-20', 'SUBMITTED', 'SET-V17-S01',
                        '2026-12-20 00:00:00', 0, 1, 0)
                """, encounterId);

        int recovered = settlementSubmit.recoverStaleSettling(Duration.ofMinutes(10), 50);
        assertThat(recovered).isEqualTo(1);
        String payOrderNo = jdbc.queryForObject(
                "SELECT pay_order_no FROM inpatient_discharge WHERE id = 977401", String.class);
        assertThat(payOrderNo).isNotBlank();
        assertThat(jdbc.queryForObject(
                "SELECT pay_order_no FROM inpatient_charge_item WHERE id = 977601", String.class))
                .isEqualTo(payOrderNo);
        // 已回填后再次扫描不重复恢复
        assertThat(settlementSubmit.recoverStaleSettling(Duration.ofMinutes(10), 50)).isZero();
    }

    private void insertBed(long id, long wardId, String bedNo) {
        jdbc.update("""
                INSERT INTO bed (id, ward_id, room_id, bed_no, bed_no_sort_key, bed_type, status,
                                 is_added_bed, is_locked, version)
                VALUES (?, ?, ?, ?, ?, 'STANDARD', 'OCCUPIED', 0, 0, 0)
                """, id, wardId, wardId + 100, bedNo, NaturalOrder.sortKey(bedNo));
    }

    private void insertEncounter(long id, long applicationId, long patientId, String inpatientNo,
                                 String status, Long wardId, Long bedId, LocalDateTime admissionTime) {
        jdbc.update("""
                INSERT INTO inpatient_encounter
                  (id, inpatient_no, application_id, patient_id, admitting_department_id,
                   ward_id, bed_id, status, admission_time, version, created_at, updated_at)
                VALUES (?, ?, ?, ?, 1001, ?, ?, ?, ?, 0,
                        COALESCE(?, CURRENT_TIMESTAMP), COALESCE(?, CURRENT_TIMESTAMP))
                """, id, inpatientNo, applicationId, patientId, wardId, bedId, status,
                admissionTime, admissionTime, admissionTime);
    }
}
