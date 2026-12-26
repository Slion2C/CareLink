package com.carelink.inpatient.infrastructure.config;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
class DemoOrderAndChargeSeeder {
    private final DemoSeedSqlSupport support;
    DemoOrderAndChargeSeeder(DemoSeedSqlSupport support) {
        this.support = support;
    }
    void seedOrders(LocalDate today, LocalDateTime now) {
        Long e1 = support.seedEncounterId(1, "IP-DEMO-001");
        Long e2 = support.seedEncounterId(2, "IP-DEMO-002");
        Long wardId = support.queryId("SELECT id FROM ward WHERE ward_code = ?", "W01");
        if (e1 == null || e2 == null || wardId == null) {
            return;
        }
        BigDecimal nsPrice = new BigDecimal("5.00");
        BigDecimal croPrice = new BigDecimal("38.50");

        long activeOrder = upsertOrder(
                1, "ORD-DEMO-001-ACTIVE", e1, "LONG", "ACTIVE",
                now.minusHours(2), now.minusHours(2), null, null, null,
                now.minusHours(1), DemoSeedSqlSupport.DEMO_NURSE_ID, null, null, null, null, null, now
        );
        long nsItem = upsertOrderItem(activeOrder, "DRUG-NS250", "DRUG", "0.9%氯化钠注射液 250ml",
                BigDecimal.ONE, "袋", nsPrice, "250ml", "ml", "QD", "IVGTT", 3, 0, 0, null, "ACTIVE", null, now);
        long croItem = upsertOrderItem(activeOrder, "DRUG-CRO2G", "DRUG", "注射用头孢曲松钠 2g",
                BigDecimal.ONE, "瓶", croPrice, "2g", "g", "QD", "IVGTT", 3, 1, 0, null, "ACTIVE", null, now);
        // 执行计划与护理任务同锚：待执行头孢计划顺延到 now 之后今日剩余时段，输液计划对齐执行中任务
        upsertPlan(activeOrder, croItem, today,
                DemoSeedTimes.futureToday(DemoSeedSqlSupport.shanghaiAt(today, 10, 0), now, 45, 50),
                1, "DAILY", BigDecimal.ONE, "TASK_CREATED", now);
        upsertPlan(activeOrder, nsItem, today,
                DemoSeedTimes.inProgressStartedAt(DemoSeedSqlSupport.shanghaiAt(today, 9, 2), now).minusMinutes(2),
                1, "DAILY", BigDecimal.ONE, "TASK_CREATED", now);

        long draftOrder = upsertOrder(
                2, "ORD-DEMO-001-DRAFT", e1, "LONG", "DRAFT",
                null, DemoSeedTimes.futureToday(DemoSeedSqlSupport.shanghaiAt(today, 8, 0), now, 120, 15), null, null, null,
                null, null, null, null, null, null, null, now
        );
        upsertOrderItem(draftOrder, "DRUG-ATORVA20", "DRUG", "阿托伐他汀钙片 20mg",
                BigDecimal.ONE, "盒", new BigDecimal("12.00"), "20mg", "mg", "QN", "PO", 7, 0, 0, null, "ACTIVE", null, now);

        long pendingOrder = upsertOrder(
                3, "ORD-DEMO-001-PENDING", e1, "STAT", "PENDING_VERIFY",
                now.minusMinutes(30), now.minusMinutes(30), null, null, null,
                null, null, null, null, null, null, null, now
        );
        upsertOrderItem(pendingOrder, "LAB-CBC-CRP", "LAB", "血常规+CRP",
                BigDecimal.ONE, "次", new BigDecimal("80.00"), null, null, null, null, null, 0, 0, null, "ACTIVE", null, now);

        long returnedOrder = upsertOrder(
                4, "ORD-DEMO-001-RETURNED", e1, "LONG", "RETURNED",
                now.minusHours(2), now.minusHours(2), null, null, null,
                null, null, now.minusHours(1), DemoSeedSqlSupport.DEMO_NURSE_ID, "剂量与说明书不符，请核对后重开", null, null, now
        );
        upsertOrderItem(returnedOrder, "TRT-NEB", "TREATMENT", "雾化吸入治疗",
                BigDecimal.ONE, "次", new BigDecimal("30.00"), null, null, "BID", "INHALE", 3, 0, 0, null, "ACTIVE", null, now);

        long stoppedOrder = upsertOrder(
                5, "ORD-DEMO-001-STOPPED", e1, "LONG", "STOPPED",
                now.minusDays(2), now.minusDays(2), now.minusHours(3), DemoSeedSqlSupport.DEMO_DOCTOR_ID, "症状好转，按计划停用",
                now.minusDays(2).plusMinutes(30), DemoSeedSqlSupport.DEMO_NURSE_ID, null, null, null, null, null, now
        );
        upsertOrderItem(stoppedOrder, "EXAM-CT-CHEST", "EXAM", "胸部CT平扫",
                BigDecimal.ONE, "次", new BigDecimal("280.00"), null, null, null, null, null, 0, 0, null, "ACTIVE", null, now);

        long completedOrder = upsertOrder(
                6, "ORD-DEMO-001-COMPLETED", e1, "STAT", "COMPLETED",
                now.minusDays(1), now.minusDays(1), now.minusDays(1).plusHours(2), null, null,
                now.minusDays(1).plusMinutes(30), DemoSeedSqlSupport.DEMO_NURSE_ID, null, null, null, null, null, now
        );
        upsertOrderItem(completedOrder, "LAB-MYO", "LAB", "心肌酶谱",
                BigDecimal.ONE, "次", new BigDecimal("120.00"), null, null, null, null, null, 0, 0, null, "ACTIVE", null, now);

        long cancelledOrder = upsertOrder(
                7, "ORD-DEMO-001-CANCELLED", e1, "PRN", "CANCELLED",
                null, null, null, null, null,
                null, null, null, null, null, now.minusHours(4), "患者拒绝用药，取消临时医嘱", now
        );
        upsertOrderItem(cancelledOrder, "DRUG-IBUPROFEN", "DRUG", "布洛芬缓释胶囊 0.3g",
                BigDecimal.ONE, "盒", new BigDecimal("8.50"), "0.3g", "g", "PRN", "PO", 1, 0, 0, null, "CANCELLED", "医嘱取消", now);

        long consultOrder = upsertOrder(
                8, "ORD-DEMO-001-CONSULT", e1, "LONG", "ACTIVE",
                now.minusHours(6), now.minusHours(6), null, null, null,
                now.minusHours(5), DemoSeedSqlSupport.DEMO_NURSE_ID, null, null, null, null, null, now
        );
        upsertOrderItem(consultOrder, "CONSULT-CARDIO", "CONSULT", "心内科会诊",
                BigDecimal.ONE, "次", new BigDecimal("50.00"), null, null, null, null, null, 0, 0, null, "ACTIVE", null, now);
        long nursingCareItem = upsertOrderItem(consultOrder, "NURSING-CARE-1", "NURSING", "一级护理常规",
                BigDecimal.ONE, "日", new BigDecimal("80.00"), null, null, "QD", null, 3, 0, 0, null, "ACTIVE", null, now);
        LocalDateTime carePlannedAt = DemoSeedTimes.futureToday(DemoSeedSqlSupport.shanghaiAt(today, 9, 0), now, 30, 40);
        long carePlan = upsertPlan(consultOrder, nursingCareItem, today, carePlannedAt,
                1, "QD", BigDecimal.ONE, "TASK_CREATED", now);
        support.upsertNursingTask(carePlan, e1, wardId, "NURSING_CARE", "一级护理常规",
                "按医嘱执行一级护理常规", 4012L, "DAY", carePlannedAt, "ASSIGNED",
                null, null, null, null, 0, new BigDecimal("1.00"), now);

        // 周过敏（住院号序号 2，青霉素过敏）：待校对阿莫西林 + 安全用药 ACTIVE 医嘱
        // 过敏单必须带 startTime：为空时校对先报「开始时间不能为空」，掩盖过敏拦截演示。
        long allergyOrder = upsertOrder(
                9, "ORD-DEMO-002-ALLERGY", e2, "LONG", "PENDING_VERIFY",
                now.minusMinutes(20), now.minusMinutes(20), null, null, null,
                null, null, null, null, null, null, null, now
        );
        upsertOrderItem(allergyOrder, "DRUG-AMOX-025", "DRUG", "阿莫西林胶囊 0.25g",
                new BigDecimal("2"), "盒", new BigDecimal("18.00"), "0.25g", "g", "TID", "PO", 5, 0, 0, null, "ACTIVE", null, now);

        long safeOrder = upsertOrder(
                10, "ORD-DEMO-002-SAFE", e2, "LONG", "ACTIVE",
                now.minusDays(1), now.minusDays(1), null, null, null,
                now.minusDays(1).plusMinutes(30), DemoSeedSqlSupport.DEMO_NURSE_ID, null, null, null, null, null, now
        );
        long ipraItem = upsertOrderItem(safeOrder, "DRUG-IPRA-2ML", "DRUG", "吸入用异丙托溴铵溶液 2ml",
                BigDecimal.ONE, "支", new BigDecimal("15.00"), "2ml", "ml", "TID", "INHALE", 3, 0, 0, null, "ACTIVE", null, now);
        LocalDateTime ipraFirstPlannedAt = DemoSeedTimes.pastToday(DemoSeedSqlSupport.shanghaiAt(today, 8, 0), now, 120, 5);
        LocalDateTime ipraSecondPlannedAt = DemoSeedTimes.futureToday(DemoSeedSqlSupport.shanghaiAt(today, 12, 30), now, 20, 30);
        LocalDateTime ipraThirdPlannedAt = DemoSeedTimes.futureToday(DemoSeedSqlSupport.shanghaiAt(today, 18, 0), now, 45, 15);
        long ipraPlan1 = upsertPlan(safeOrder, ipraItem, today, ipraFirstPlannedAt,
                1, "TID", BigDecimal.ONE, "EXECUTED", now);
        long ipraPlan2 = upsertPlan(safeOrder, ipraItem, today, ipraSecondPlannedAt,
                2, "TID", BigDecimal.ONE, "TASK_CREATED", now);
        long ipraPlan3 = upsertPlan(safeOrder, ipraItem, today, ipraThirdPlannedAt,
                3, "TID", BigDecimal.ONE, "TASK_CREATED", now);
        support.upsertNursingTask(ipraPlan1, e2, wardId, "MEDICATION", "雾化吸入给药：吸入用异丙托溴铵溶液 2ml",
                "按医嘱雾化吸入给药", 4012L, "DAY", ipraFirstPlannedAt, "COMPLETED",
                DemoSeedTimes.earlier(ipraFirstPlannedAt.plusMinutes(5), now),
                DemoSeedTimes.earlier(ipraFirstPlannedAt.plusMinutes(15), now),
                "已完成雾化吸入给药", null, 0, new BigDecimal("1.20"), now);
        support.upsertNursingTask(ipraPlan2, e2, wardId, "MEDICATION", "雾化吸入给药：吸入用异丙托溴铵溶液 2ml",
                "按医嘱雾化吸入给药", 4012L, "DAY", ipraSecondPlannedAt, "ASSIGNED",
                null, null, null, null, 0, new BigDecimal("1.20"), now);
        support.upsertNursingTask(ipraPlan3, e2, wardId, "MEDICATION", "雾化吸入给药：吸入用异丙托溴铵溶液 2ml",
                "按医嘱雾化吸入给药", null, "DAY", ipraThirdPlannedAt, "PENDING",
                null, null, null, null, 0, new BigDecimal("1.20"), now);
    }

    private long upsertOrder(
            int seedIndex,
            String legacyOrderNo,
            long encounterId,
            String orderType,
            String status,
            LocalDateTime submittedAt,
            LocalDateTime startTime,
            LocalDateTime stopTime,
            Long stoppedBy,
            String stopReason,
            LocalDateTime verifiedAt,
            Long verifiedBy,
            LocalDateTime rejectedAt,
            Long rejectedBy,
            String rejectReason,
            LocalDateTime cancelledAt,
            String cancelReason,
            LocalDateTime now
    ) {
        LocalDateTime createdAt = DemoSeedSqlSupport.earliest(submittedAt, startTime, cancelledAt, rejectedAt, verifiedAt);
        createdAt = createdAt == null ? now.minusHours(1) : createdAt.minusMinutes(10);
        if (createdAt.isAfter(now)) {
            createdAt = now.minusMinutes(5);
        }
        Map<String, Object> values = DemoSeedSqlSupport.row(
                "order_no", DemoSeedNumbers.orderNo(seedIndex),
                "encounter_id", encounterId,
                "doctor_id", DemoSeedSqlSupport.DEMO_DOCTOR_ID,
                "order_type", orderType,
                "status", status,
                "source", "MANUAL",
                "related_intent_id", null,
                "start_time", startTime,
                "stop_time", stopTime,
                "stopped_by", stoppedBy,
                "stop_reason", stopReason,
                "submitted_at", submittedAt,
                "cancelled_at", cancelledAt,
                "cancel_reason", cancelReason,
                "verified_by", verifiedBy,
                "verified_at", verifiedAt,
                "rejected_by", rejectedBy,
                "rejected_at", rejectedAt,
                "reject_reason", rejectReason,
                "debt_bypass_flag", 0,
                "is_verbal", 0,
                "created_by", 90003L,
                "created_at", createdAt,
                "updated_by", 90003L,
                "updated_at", now,
                "version", 0
        );
        return support.upsertBySeedNumber("inpatient_order", "order_no", "YZ", 1000 + seedIndex, legacyOrderNo, values);
    }

    private long upsertOrderItem(
            long orderId,
            String itemCode,
            String itemType,
            String itemName,
            BigDecimal quantity,
            String unit,
            BigDecimal unitPrice,
            String dosage,
            String dosageUnit,
            String frequencyCode,
            String routeCode,
            Integer durationDays,
            int highRisk,
            int skinTestRequired,
            String skinTestResult,
            String status,
            String cancelReason,
            LocalDateTime now
    ) {
        BigDecimal amount = DemoSeedSqlSupport.money(quantity, unitPrice);
        LocalDateTime createdAt = support.queryTime(
                "SELECT created_at FROM inpatient_order WHERE id = ?", orderId);
        Map<String, Object> values = DemoSeedSqlSupport.row(
                "order_id", orderId,
                "item_type", itemType,
                "item_code", itemCode,
                "item_name", itemName,
                "external_item_id", null,
                "specification", null,
                "quantity", quantity,
                "unit", unit,
                "unit_price", unitPrice,
                "amount", amount,
                "dosage", dosage,
                "dosage_unit", dosageUnit,
                "frequency_code", frequencyCode,
                "route_code", routeCode,
                "duration_days", durationDays,
                "detail_json", null,
                "status", status,
                "cancel_reason", cancelReason,
                "high_risk", highRisk,
                "skin_test_required", skinTestRequired,
                "skin_test_result", skinTestResult,
                "created_by", 90003L,
                "created_at", createdAt == null ? now : createdAt,
                "updated_by", 90003L,
                "updated_at", now,
                "version", 0
        );
        return support.upsert("order_item",
                "order_id = ? AND item_code = ?",
                new Object[]{orderId, itemCode}, values);
    }

    private long upsertPlan(
            long orderId,
            long orderItemId,
            LocalDate planDate,
            LocalDateTime plannedTime,
            int sequenceNo,
            String cycleCode,
            BigDecimal plannedQuantity,
            String status,
            LocalDateTime now
    ) {
        LocalDateTime createdAt = plannedTime.minusHours(1);
        if (createdAt.isAfter(now)) {
            createdAt = now.minusMinutes(5);
        }
        Map<String, Object> values = DemoSeedSqlSupport.row(
                "order_id", orderId,
                "order_item_id", orderItemId,
                "plan_date", planDate,
                "planned_time", plannedTime,
                "sequence_no", sequenceNo,
                "cycle_code", cycleCode,
                "planned_quantity", plannedQuantity,
                "status", status,
                "created_by", 90003L,
                "created_at", createdAt,
                "updated_by", 90003L,
                "updated_at", now,
                "version", 0
        );
        return support.upsert("order_execution_plan",
                "order_item_id = ? AND plan_date = ? AND sequence_no = ?",
                new Object[]{orderItemId, planDate, sequenceNo}, values);
    }

    void seedCriticalValues(LocalDateTime now) {
        Long e1 = support.seedEncounterId(1, "IP-DEMO-001");
        Long e2 = support.seedEncounterId(2, "IP-DEMO-002");
        Long e3 = support.seedEncounterId(3, "IP-DEMO-003");
        if (e1 == null || e2 == null || e3 == null) {
            return;
        }
        // 所有危急值时间均相对当前时间生成，确保任意时刻启动/重置后基线语义一致
        upsertCriticalValue(
                1, "CVA-DEMO-001", e1, DemoSeedNumbers.inpatientNo(1), "501-01", "PACS",
                "胸部CT示肺栓塞", "肺动脉主干充盈缺损", "无",
                now.minusHours(3), now.minusHours(2), "UNACKED", 1,
                null, null, null, now
        );
        upsertCriticalValue(
                2, "CVA-DEMO-002", e2, DemoSeedNumbers.inpatientNo(2), "502-01", "LIS",
                "血钾（K+）", "6.8 mmol/L", "3.5-5.3 mmol/L",
                now.minusMinutes(10), now.plusMinutes(30), "UNACKED", 0,
                null, null, null, now
        );
        upsertCriticalValue(
                3, "CVA-DEMO-003", e1, DemoSeedNumbers.inpatientNo(1), "501-01", "LIS",
                "肌钙蛋白I", "0.85 ng/mL", "0-0.04 ng/mL",
                now.minusHours(5), now.minusHours(4).plusMinutes(30), "ACKED", 0,
                "已立即复查心电图并请心内科会诊，准备抗凝治疗", DemoSeedSqlSupport.DEMO_DOCTOR_ID, now.minusHours(4), now
        );
        upsertCriticalValue(
                4, "CVA-DEMO-004", e3, DemoSeedNumbers.inpatientNo(3), "502-02", "PACS",
                "头颅CT", "未见颅内出血", "正常",
                now.minusDays(2), now.minusDays(2).plusMinutes(30), "CLOSED", 0,
                "已复核心电图及心肌酶，按 NSTEMI 处理", DemoSeedSqlSupport.DEMO_DOCTOR_ID, now.minusDays(2).plusMinutes(20), now
        );
    }

    private void upsertCriticalValue(
            int seedIndex,
            String legacyAlertNo,
            long encounterId,
            String inpatientNo,
            String bedNo,
            String sourceType,
            String itemName,
            String valueText,
            String refRange,
            LocalDateTime reportedAt,
            LocalDateTime deadlineAt,
            String status,
            int escalated,
            String actionNote,
            Long handledBy,
            LocalDateTime handledAt,
            LocalDateTime now
    ) {
        Map<String, Object> values = DemoSeedSqlSupport.row(
                "alert_no", DemoSeedNumbers.criticalAlertNo(seedIndex),
                "encounter_id", encounterId,
                "inpatient_no", inpatientNo,
                "bed_no", bedNo,
                "source_type", sourceType,
                "item_name", itemName,
                "value_text", valueText,
                "ref_range", refRange,
                "reported_at", reportedAt,
                "deadline_at", deadlineAt,
                "status", status,
                "escalated", escalated,
                "action_note", actionNote,
                "handled_by", handledBy,
                "handled_at", handledAt,
                "linked_emr_record_id", null,
                "created_at", reportedAt,
                "updated_at", now,
                "version", 0
        );
        support.upsertBySeedNumber("critical_value_alert", "alert_no", "CVA", 1000 + seedIndex, legacyAlertNo, values);
    }

    void seedDischargeAndCharges(LocalDate today, LocalDateTime now) {
        Long e1 = support.seedEncounterId(1, "IP-DEMO-001");
        Long e2 = support.seedEncounterId(2, "IP-DEMO-002");
        Long e3 = support.seedEncounterId(3, "IP-DEMO-003");
        if (e1 == null || e3 == null) {
            return;
        }
        upsertDischarge(e3, today.plusDays(1), now);

        // 床位/护理费逐日补齐入院日到今日，不再只停在入院日
        seedDailyBedCareCharges(e1, today.minusDays(2), today, now);
        if (e2 != null) {
            seedDailyBedCareCharges(e2, today.minusDays(1), today, now);
        }
        seedDailyBedCareCharges(e3, today.minusDays(4), today, now);

        // 医嘱费用必须晚于医嘱校对：已提交费用挂已校对的头孢医嘱（now-2h 提交、now-1h 校对），
        // 不再挂未校对的待校对检验医嘱先计费；charge_key 沿用旧键，旧库重种直接覆盖倒挂行。
        upsertCharge("ORDER:" + e1 + ":SUBMITTED-LAB", e1, "ORDER_ITEM", null,
                "DRUG-CRO2G", "注射用头孢曲松钠 2g", BigDecimal.ONE, "瓶", new BigDecimal("38.50"), today,
                "SUBMITTED", DemoSeedNumbers.no("EXT", today, 1001), DemoSeedNumbers.no("SETTLE", today, 1001), null,
                now.minusMinutes(30), null, null, now.minusMinutes(45), now);
        // 已结算检验费用：医嘱 now-1d 提交、+30m 校对，费用 +1h 生成、+2h 提交、+3h 结算
        upsertCharge("ORDER:" + e1 + ":SETTLED-LAB", e1, "ORDER_ITEM", null,
                "LAB-MYO", "心肌酶谱", BigDecimal.ONE, "次", new BigDecimal("120.00"),
                DemoSeedTimes.shanghaiDate(now.minusDays(1)),
                "SETTLED", DemoSeedNumbers.no("EXT", today.minusDays(1), 1002),
                DemoSeedNumbers.no("SETTLE", today.minusDays(1), 1002), DemoSeedNumbers.no("PAY", today.minusDays(1), 1001),
                now.minusDays(1).plusHours(2), now.minusDays(1).plusHours(3), null,
                now.minusDays(1).plusHours(1), now);
        // 作废检查费用：医嘱 now-2d 提交、+30m 校对，费用 +2h 生成后作废
        upsertCharge("ORDER:" + e1 + ":VOID-EXAM", e1, "ORDER_ITEM", null,
                "EXAM-CT-CHEST", "胸部CT平扫", BigDecimal.ONE, "次", new BigDecimal("280.00"),
                DemoSeedTimes.shanghaiDate(now.minusDays(2)),
                "VOID", null, null, null, null, null, "重复计费，作废重开",
                now.minusDays(2).plusHours(2), now);
    }

    private void seedDailyBedCareCharges(long encounterId, LocalDate admissionDate, LocalDate today, LocalDateTime now) {
        for (LocalDate day = admissionDate; !day.isAfter(today); day = day.plusDays(1)) {
            LocalDateTime createdAt = DemoSeedTimes.earlier(DemoSeedSqlSupport.shanghaiAt(day, 10, 0), now.minusMinutes(5));
            upsertCharge("BED:" + encounterId + ":" + day, encounterId, "BED_DAILY", null,
                    "BED-DAILY", "床位费", BigDecimal.ONE, "日", new BigDecimal("120.00"), day,
                    "UNBILLED", null, null, null, null, null, null, createdAt, now);
            upsertCharge("CARE:" + encounterId + ":" + day, encounterId, "CARE_DAILY", null,
                    "CARE-DAILY", "护理费", BigDecimal.ONE, "日", new BigDecimal("80.00"), day,
                    "UNBILLED", null, null, null, null, null, null, createdAt.plusMinutes(5), now);
        }
    }

    private void upsertDischarge(long encounterId, LocalDate plannedDate, LocalDateTime now) {
        String dischargeNo = DemoSeedNumbers.no("CY", DemoSeedSqlSupport.today(), 1001);
        Map<String, Object> values = DemoSeedSqlSupport.row(
                "discharge_no", dischargeNo,
                "encounter_id", encounterId,
                "status", "SUMMARY_PENDING", // D-11 已发起出院进入小结准备态
                "planned_discharge_date", plannedDate,
                "initiated_by", DemoSeedSqlSupport.DEMO_DOCTOR_ID,
                "initiated_at", now.minusHours(1),
                "completed_by", null,
                "completed_at", null,
                "discharge_summary_record_id", null,
                "journey_summary_record_id", null,
                "settlement_no", null,
                "pay_order_no", null,
                "payer_user_id", null,
                "settlement_amount", null,
                "settlement_status", "UNSETTLED",
                "settled_at", null,
                "cancel_reason", null,
                "discharge_type", "IMPROVED",
                "debt_warning", 0,
                "drg_hint", null,
                "follow_up_owner", null,
                "follow_up_phone", null,
                "consent_doc_ref", null,
                "created_by", DemoSeedSqlSupport.DEMO_DOCTOR_ID,
                "created_at", now.minusHours(1),
                "updated_by", DemoSeedSqlSupport.DEMO_DOCTOR_ID,
                "updated_at", now,
                "version", 0
        );
        support.upsertBySeedNumber("inpatient_discharge", "discharge_no", "CY", 1001, "DC-DEMO-10004-1", values);
    }

    private void upsertCharge(
            String chargeKey,
            long encounterId,
            String sourceType,
            Long sourceId,
            String itemCode,
            String itemName,
            BigDecimal quantity,
            String unit,
            BigDecimal unitPrice,
            LocalDate chargeDate,
            String status,
            String externalBatchNo,
            String settlementNo,
            String payOrderNo,
            LocalDateTime submittedAt,
            LocalDateTime settledAt,
            String voidReason,
            LocalDateTime createdAt,
            LocalDateTime now
    ) {
        // createdAt 由调用方按业务顺序锚定（医嘱费用晚于校对、逐日费用不晚于 now），此处只兜底封顶
        if (createdAt == null || createdAt.isAfter(now)) {
            createdAt = now.minusMinutes(5);
        }
        BigDecimal amount = DemoSeedSqlSupport.money(quantity, unitPrice);
        Map<String, Object> values = DemoSeedSqlSupport.row(
                "charge_key", chargeKey,
                "encounter_id", encounterId,
                "source_type", sourceType,
                "source_id", sourceId,
                "item_code", itemCode,
                "item_name", itemName,
                "quantity", quantity,
                "unit", unit,
                "unit_price", unitPrice,
                "amount", amount,
                "charge_date", chargeDate,
                "status", status,
                "external_batch_no", externalBatchNo,
                "settlement_no", settlementNo,
                "pay_order_no", payOrderNo,
                "submitted_at", submittedAt,
                "settled_at", settledAt,
                "void_reason", voidReason,
                "self_pay_flag", 0,
                "reimbursable_flag", 1,
                "created_by", DemoSeedSqlSupport.DEMO_DOCTOR_ID,
                "created_at", createdAt,
                "updated_by", DemoSeedSqlSupport.DEMO_DOCTOR_ID,
                "updated_at", now,
                "version", 0
        );
        support.upsert("inpatient_charge_item", "charge_key = ?", new Object[]{chargeKey}, values);
    }

    void seedExtraNursingTasks(LocalDate today, LocalDateTime now) {
        Long wardId = support.queryId("SELECT id FROM ward WHERE ward_code = ?", "W01");
        Long e2 = support.seedEncounterId(2, "IP-DEMO-002");
        Long e3 = support.seedEncounterId(3, "IP-DEMO-003");
        if (wardId == null || e2 == null || e3 == null) {
            return;
        }
        // 与 991xxxx 同锚：已完成封顶、待执行顺延到 now 之后今日剩余时段
        support.upsertNursingTask(9920001L, e2, wardId, "MONITORING", "慢阻肺患者血氧饱和度监测",
                null, 4012L, "DAY", DemoSeedTimes.futureToday(DemoSeedSqlSupport.shanghaiAt(today, 9, 10), now, 30, 55), "ASSIGNED",
                null, null, null, null, 0, new BigDecimal("1.00"), now);
        LocalDateTime educationPlanned = DemoSeedTimes.pastToday(DemoSeedSqlSupport.shanghaiAt(today, 9, 30), now, 120, 8);
        support.upsertNursingTask(9920002L, e2, wardId, "EDUCATION", "吸入装置使用宣教",
                "指导患者正确掌握吸入装置使用方法", 4012L, "DAY", educationPlanned, "COMPLETED",
                DemoSeedTimes.earlier(educationPlanned.plusMinutes(5), now),
                DemoSeedTimes.earlier(educationPlanned.plusMinutes(15), now),
                "已演示并确认患者掌握吸入装置使用方法", null, 0, new BigDecimal("0.80"), now);
        support.upsertNursingTask(9920003L, e3, wardId, "MEDICATION", "抗血小板药物给药核对",
                "高危药品双人核对后给药", 4012L, "DAY",
                DemoSeedTimes.futureToday(DemoSeedSqlSupport.shanghaiAt(today, 10, 30), now, 60, 35), "ASSIGNED",
                null, null, null, null, 1, new BigDecimal("1.50"), now);
        support.upsertNursingTask(9920004L, e3, wardId, "NURSING_CARE", "待分派：心电监护护理",
                "待护士长派工", null, "DAY",
                DemoSeedTimes.futureToday(DemoSeedSqlSupport.shanghaiAt(today, 15, 30), now, 90, 25), "PENDING",
                null, null, null, null, 0, new BigDecimal("1.20"), now);
    }
}
