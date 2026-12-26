package com.carelink.inpatient.unit;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.carelink.inpatient.application.ai.RagRanking;
import com.carelink.inpatient.application.ai.RagRanking.Doc;
import com.carelink.inpatient.application.ai.RagRanking.HistoryHit;
import com.carelink.inpatient.application.emr.EmrRecordOrdering;
import com.carelink.inpatient.application.safety.CriticalValueOrdering;
import com.carelink.inpatient.infrastructure.persistence.entity.CriticalValueAlertEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrRecordEntity;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 第四批：病历排序覆盖残留 + 危急值工具排序统一。
 * 病历统一序 recordDate DESC → 临床权重 DESC → recordSeq DESC → createdAt DESC → id DESC；
 * 危急值统一队列序 升级/超时未签收 → 未签收 → 已签收，同级截止升序。
 */
class EmrAndCriticalOrderingBatch4Test {

    private static EmrRecordEntity record(
            long id, String type, LocalDate date, int seq, LocalDateTime createdAt) {
        EmrRecordEntity row = new EmrRecordEntity();
        row.setId(id);
        row.setRecordType(type);
        row.setRecordDate(date);
        row.setRecordSeq(seq);
        row.setCreatedAt(createdAt);
        return row;
    }

    @Test
    @DisplayName("同日临床序：出院>抢救>日常>首次>入院>复诊>初诊，补记旧病历不跳最前")
    void emrComparatorOrdersClinicallyWithinDayAndBackfillStaysOld() {
        LocalDate day = LocalDate.of(2026, 12, 25);
        LocalDateTime t = LocalDateTime.of(2026, 12, 25, 9, 0);
        List<EmrRecordEntity> rows = new ArrayList<>(List.of(
                // 补记：recordDate 旧但 createdAt 最新（旧逻辑按创建时间会跳最前）
                record(99, "DAILY_COURSE", day.minusDays(3), 1, t.plusDays(2)),
                record(1, "ADMISSION", day, 5, t.plusHours(5)),
                record(2, "OUTPATIENT_INITIAL", day, 9, t.plusHours(6)),
                record(3, "DISCHARGE", day, 1, t),
                record(4, "RESCUE", day, 1, t.plusHours(1)),
                record(5, "WARD_ROUND", day, 2, t.plusHours(2)),
                record(6, "DAILY_COURSE", day, 1, t.plusHours(3)),
                record(7, "FIRST_COURSE", day, 1, t.plusHours(4)),
                record(8, "OUTPATIENT_FOLLOWUP", day, 1, t.plusHours(7)),
                // 无日期沉底
                record(100, "DISCHARGE", null, 1, t.plusDays(3))));
        EmrRecordOrdering.sort(rows);
        // 日常/查房同权重 50：seq 大者在前（5 seq2 > 6 seq1）
        assertThat(rows).extracting(EmrRecordEntity::getId)
                .containsExactly(3L, 4L, 5L, 6L, 7L, 1L, 8L, 2L, 99L, 100L);
    }

    @Test
    @DisplayName("SQL ORDER BY 片段含完整权重表且日期在权重之前（分页/LIMIT 前排序）")
    void applyOrderBuildsClinicalSql() {
        QueryWrapper<EmrRecordEntity> query = EmrRecordOrdering.applyOrder(
                new QueryWrapper<EmrRecordEntity>());
        String sql = query.getCustomSqlSegment();
        assertThat(sql).contains("record_date DESC");
        assertThat(sql).contains("WHEN 'DISCHARGE' THEN 70");
        assertThat(sql).contains("WHEN 'RESCUE' THEN 60");
        assertThat(sql).contains("WHEN 'ADMISSION' THEN 30");
        assertThat(sql).contains("WHEN 'OUTPATIENT_INITIAL' THEN 10");
        assertThat(sql.indexOf("record_date DESC")).isLessThan(sql.indexOf("CASE"));
        assertThat(sql.indexOf("CASE")).isLessThan(sql.indexOf("record_seq DESC"));
        assertThat(sql.indexOf("record_seq DESC")).isLessThan(sql.indexOf("created_at DESC"));
    }

    @Test
    @DisplayName("RAG 相关性为主序，同分按临床序兜底，无日期规范病史同分沉底")
    void ragKeepsRelevancePrimaryAndClinicalTieBreak() {
        LocalDate day = LocalDate.of(2026, 12, 25);
        List<HistoryHit> history = List.of(
                new HistoryHit("EMR_RECORD", "1", "入院记录", 1d, day, "ADMISSION", 1),
                new HistoryHit("EMR_RECORD", "2", "出院小结", 1d, day, "DISCHARGE", 1),
                new HistoryHit("EMR_RECORD", "3", "旧日常", 1d, day.minusDays(1), "DAILY_COURSE", 1));
        // 高相关规范病史（score 接近 1）不得压过同为 1.0 的患者病史；低分不进前列
        List<Doc> docs = List.of(
                new Doc("H1", "胸痛既往", "胸痛", "EMR_HISTORY", "1", 1d, List.of("胸痛")));
        RagRanking.Retrieval retrieval = RagRanking.rank("胸痛", docs, List.of(), history);
        assertThat(retrieval.history()).extracting(HistoryHit::ref)
                .containsExactly("2", "1", "3", "H1");
    }

    private static CriticalValueAlertEntity alert(
            long id, String status, int escalated, LocalDateTime reported, LocalDateTime deadline) {
        CriticalValueAlertEntity row = new CriticalValueAlertEntity();
        row.setId(id);
        row.setStatus(status);
        row.setEscalated(escalated);
        row.setReportedAt(reported);
        row.setDeadlineAt(deadline);
        return row;
    }

    @Test
    @DisplayName("助手/交接共用队列序：升级超时置顶、未签收截止升序、已签收沉底（非上报倒序）")
    void criticalQueueOrderingShared() {
        LocalDateTime now = LocalDateTime.of(2026, 12, 25, 12, 0);
        List<CriticalValueAlertEntity> rows = new ArrayList<>(List.of(
                alert(1, "UNACKED", 0, now.minusMinutes(5), now.plusHours(2)),
                alert(2, "ACKED", 1, now.minusHours(3), now.minusHours(2)),
                alert(3, "UNACKED", 0, now.minusHours(2), now.minusMinutes(30)),
                alert(4, "UNACKED", 1, now.minusHours(1), now.minusMinutes(10)),
                alert(5, "UNACKED", 0, now.minusMinutes(20), now.plusHours(1))));
        CriticalValueOrdering.sortQueue(rows, now);
        // 3 超时(截止-30) → 4 升级(截止-10) → 5 截止+1h → 1 截止+2h → 2 已签收
        assertThat(rows).extracting(CriticalValueAlertEntity::getId)
                .containsExactly(3L, 4L, 5L, 1L, 2L);
    }
}
