package com.carelink.inpatient.application.order;

import com.carelink.inpatient.application.order.OrderModels.Order;
import com.carelink.inpatient.infrastructure.security.ActorAuthenticationToken;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.carelink.inpatient.application.common.PageResult;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 医嘱队列排序回归：待校对 STAT 不得排在长期医嘱（含已取消/草稿）之后，
 * 且分页截断时待处理医嘱必须留在第一页。
 */
@SpringBootTest
@ActiveProfiles("test")
class OrderQueueSortingTest {

    @Autowired private OrderQueryService queries;
    @Autowired private JdbcTemplate jdbcTemplate;

    private long encounterId;
    private long nextOrderId;

    @BeforeEach
    void setUp() {
        long base = System.nanoTime() % 1_000_000_000_000L;
        encounterId = base;
        nextOrderId = base + 1_000_000L;
        jdbcTemplate.update(
                "INSERT INTO inpatient_encounter (id, inpatient_no, application_id, patient_id,"
                        + " admitting_department_id, status, version) VALUES (?, ?, ?, 10001, 1001, 'IN_HOSPITAL', 0)",
                encounterId, "IPQ" + base, base + 500_000L);
        AuthenticatedActor nurse = new AuthenticatedActor(
                "4011", "nurse", Set.of(RoleCode.NURSE), Set.of("W01"), "1001", "JWT");
        SecurityContextHolder.getContext().setAuthentication(new ActorAuthenticationToken(nurse));
    }

    @AfterEach
    void cleanup() {
        SecurityContextHolder.clearContext();
        jdbcTemplate.update("DELETE FROM inpatient_order WHERE encounter_id = ?", encounterId);
        jdbcTemplate.update("DELETE FROM inpatient_encounter WHERE id = ?", encounterId);
    }

    private long insertOrder(String orderType, String status, LocalDateTime createdAt) {
        long orderId = nextOrderId++;
        jdbcTemplate.update(
                "INSERT INTO inpatient_order (id, order_no, encounter_id, doctor_id, order_type, status,"
                        + " source, created_at, updated_at, version) VALUES (?, ?, ?, 2001, ?, ?, 'MANUAL', ?, ?, 0)",
                orderId, "ORDQ" + orderId, encounterId, orderType, status,
                Timestamp.valueOf(createdAt), Timestamp.valueOf(createdAt));
        return orderId;
    }

    @Test
    @DisplayName("待校对 STAT 排最前，已取消/草稿沉底，同级按开立时间倒序")
    void pendingStatFirstAndTerminalLast() {
        LocalDateTime base = LocalDateTime.of(2026, 12, 25, 1, 0);
        long cancelledLong = insertOrder("LONG", "CANCELLED", base.plusHours(9));
        long draftLong = insertOrder("LONG", "DRAFT", base.plusHours(8));
        long activeLong = insertOrder("LONG", "ACTIVE", base.plusHours(7));
        long pendingLong = insertOrder("LONG", "PENDING_VERIFY", base.plusHours(6));
        long pendingStatOld = insertOrder("STAT", "PENDING_VERIFY", base.plusHours(1));
        long pendingStatNew = insertOrder("STAT", "PENDING_VERIFY", base.plusHours(2));
        long cancelledStat = insertOrder("STAT", "CANCELLED", base.plusHours(10));
        long pendingPrn = insertOrder("PRN", "PENDING_VERIFY", base.plusHours(5));
        long returnedLong = insertOrder("LONG", "RETURNED", base.plusHours(4));

        PageResult<Order> page = queries.list(String.valueOf(encounterId), null, null, 1, 50);

        assertThat(page.items()).extracting(Order::orderId).containsExactly(
                String.valueOf(pendingStatNew),
                String.valueOf(pendingStatOld),
                String.valueOf(pendingLong),
                String.valueOf(pendingPrn),
                String.valueOf(returnedLong),
                String.valueOf(activeLong),
                String.valueOf(draftLong),
                String.valueOf(cancelledStat),
                String.valueOf(cancelledLong));
        assertThat(page.total()).isEqualTo(9L);
    }

    @Test
    @DisplayName("超 50 条分页时待校对医嘱仍在第一页，total 为全量计数")
    void pendingOrdersSurvivePaginationAndTotalIsFullCount() {
        LocalDateTime base = LocalDateTime.of(2026, 12, 25, 1, 0);
        // 55 条较新的已取消长期医嘱 + 1 条最早的待校对 STAT：
        // 旧排序（仅开立时间倒序）下 STAT 会被截出前 50 条。
        for (int i = 0; i < 55; i++) {
            insertOrder("LONG", "CANCELLED", base.plusMinutes(i + 10L));
        }
        long pendingStat = insertOrder("STAT", "PENDING_VERIFY", base);
        long pendingLong = insertOrder("LONG", "PENDING_VERIFY", base.plusMinutes(1));
        for (int i = 0; i < 3; i++) {
            insertOrder("LONG", "ACTIVE", base.plusMinutes(100L + i));
        }

        PageResult<Order> first = queries.list(String.valueOf(encounterId), null, null, 1, 50);
        assertThat(first.total()).isEqualTo(60L);
        assertThat(first.items()).hasSize(50);
        assertThat(first.items().get(0).orderId()).isEqualTo(String.valueOf(pendingStat));
        assertThat(first.items().get(1).orderId()).isEqualTo(String.valueOf(pendingLong));

        // 出院门禁计数复用的按状态查询：total 必须是全量而非本页条数。
        PageResult<Order> pending = queries.list(String.valueOf(encounterId), "PENDING_VERIFY", null, 1, 1);
        PageResult<Order> active = queries.list(String.valueOf(encounterId), "ACTIVE", null, 1, 1);
        assertThat(pending.total()).isEqualTo(2L);
        assertThat(active.total()).isEqualTo(3L);
        assertThat(pending.total() + active.total()).isEqualTo(5L);

        List<String> secondPageIds = queries.list(String.valueOf(encounterId), null, null, 2, 50)
                .items().stream().map(Order::orderId).toList();
        assertThat(secondPageIds).hasSize(10).doesNotContain(String.valueOf(pendingStat));
    }
}
