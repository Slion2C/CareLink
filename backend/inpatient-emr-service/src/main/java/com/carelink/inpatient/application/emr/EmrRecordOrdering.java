package com.carelink.inpatient.application.emr;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.carelink.inpatient.application.emr.EmrModels.EmrRecord;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrRecordEntity;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.Comparator;
import java.util.List;

/**
 * 病历列表统一排序（病历书时间轴为准，所有病历列表共用，禁止各处自写日期/创建时间倒序）：
 * recordDate DESC（无日期沉底）→ 同日临床发生顺序权重 DESC
 * （出院70 &gt; 抢救60 &gt; 日常/查房50 &gt; 首次40 &gt; 入院30 &gt; 门诊复诊20 &gt; 门诊初诊10 &gt; 其他0）
 * → recordSeq DESC → createdAt DESC → id DESC。
 *
 * <p>补记旧病历 createdAt 最新但 recordDate 旧，不得跳到列表最前；同日出院小结
 * 临床上最晚发生，须排在入院记录之前。前端镜像实现见
 * {@code frontend/src/components/emr/emrPatientTimeline.ts} 的
 * {@code compareEmrRecordOrder}，权重表两边必须同步修改。</p>
 */
public final class EmrRecordOrdering {

    private EmrRecordOrdering() {
    }

    /** 同日临床发生顺序权重：越大发生越晚，列表中越靠前。 */
    public static int clinicalOrderWeight(String recordType) {
        if (recordType == null) {
            return 0;
        }
        return switch (recordType.trim().toUpperCase()) {
            case "DISCHARGE", "SUMMARY" -> 70;
            case "RESCUE" -> 60;
            case "DAILY_COURSE", "WARD_ROUND" -> 50;
            case "FIRST_COURSE" -> 40;
            case "ADMISSION" -> 30;
            case "OUTPATIENT_FOLLOWUP" -> 20;
            case "OUTPATIENT_INITIAL" -> 10;
            default -> 0;
        };
    }

    /**
     * SQL 版权重表达式，与 {@link #clinicalOrderWeight} 同表。
     * record_type 可能为 NULL/小写/带空格，CASE 兜底 0；H2 与 MySQL 均支持。
     */
    static final String CLINICAL_WEIGHT_SQL = """
            CASE UPPER(TRIM(COALESCE(record_type, '')))
                WHEN 'DISCHARGE' THEN 70
                WHEN 'SUMMARY' THEN 70
                WHEN 'RESCUE' THEN 60
                WHEN 'DAILY_COURSE' THEN 50
                WHEN 'WARD_ROUND' THEN 50
                WHEN 'FIRST_COURSE' THEN 40
                WHEN 'ADMISSION' THEN 30
                WHEN 'OUTPATIENT_FOLLOWUP' THEN 20
                WHEN 'OUTPATIENT_INITIAL' THEN 10
                ELSE 0
            END""";

    /**
     * 给查询追加统一 ORDER BY（分页/LIMIT 必须在数据库层排序，否则截断后再排会丢最新病历）。
     * record_date 为 NULL 时 DESC 在 MySQL/H2 均沉底，与内存版 nullsLast 一致。
     */
    public static QueryWrapper<EmrRecordEntity> applyOrder(QueryWrapper<EmrRecordEntity> query) {
        // LambdaQueryWrapper 不支持表达式排序（临床权重 CASE），故统一用列名 QueryWrapper
        // （与入院申请队列排序同一先例，列名与 DDL 一致）。
        return query.orderByDesc(
                "record_date",
                "(" + CLINICAL_WEIGHT_SQL + ")",
                "record_seq",
                "created_at",
                "id");
    }

    /** 内存版比较器（已取回的实体列表/取最新一条时用），与 {@link #applyOrder} 同序。 */
    public static Comparator<EmrRecordEntity> comparator() {
        return Comparator
                .comparing(EmrRecordEntity::getRecordDate,
                        Comparator.nullsLast(Comparator.reverseOrder()))
                .thenComparingInt(record -> -clinicalOrderWeight(record.getRecordType()))
                .thenComparing(record -> record.getRecordSeq() == null ? 0 : record.getRecordSeq(),
                        Comparator.reverseOrder())
                .thenComparing(EmrRecordEntity::getCreatedAt,
                        Comparator.nullsLast(Comparator.reverseOrder()))
                .thenComparing(EmrRecordEntity::getId,
                        Comparator.nullsLast(Comparator.reverseOrder()));
    }

    /** 就地按统一顺序排序并返回原列表，便于链式调用。 */
    public static List<EmrRecordEntity> sort(List<EmrRecordEntity> records) {
        records.sort(comparator());
        return records;
    }

    /**
     * DTO 版比较器：仅有 {@link EmrRecord}（如助手经病历列表接口取回）时用。
     * 「最新一份」= min(comparator)；注意不能用 max(日期) 代替，同日临床顺序会反。
     */
    public static Comparator<EmrRecord> dtoComparator() {
        return Comparator
                .comparing(EmrRecord::recordDate,
                        Comparator.nullsLast(Comparator.<LocalDate>reverseOrder()))
                .thenComparingInt(record -> -clinicalOrderWeight(record.recordType()))
                .thenComparing(record -> record.recordSeq() == null ? 0 : record.recordSeq(),
                        Comparator.reverseOrder())
                .thenComparing(EmrRecord::createdAt,
                        Comparator.nullsLast(Comparator.<OffsetDateTime>reverseOrder()))
                .thenComparing(EmrRecord::recordId,
                        Comparator.nullsLast(EmrRecordOrdering::compareIdDesc));
    }

    private static int compareIdDesc(String left, String right) {
        try {
            return Long.compare(Long.parseLong(right), Long.parseLong(left));
        } catch (NumberFormatException ex) {
            return right.compareTo(left);
        }
    }

    /** 供需要原始字段比较的调用方复用权重兜底（日期相同/同分时）。 */
    public static int compareClinicalKeys(
            LocalDate leftDate, String leftType, Integer leftSeq, LocalDateTime leftCreated, Long leftId,
            LocalDate rightDate, String rightType, Integer rightSeq, LocalDateTime rightCreated, Long rightId
    ) {
        int diff = compareNullableDesc(leftDate, rightDate);
        if (diff != 0) {
            return diff;
        }
        diff = Integer.compare(clinicalOrderWeight(rightType), clinicalOrderWeight(leftType));
        if (diff != 0) {
            return diff;
        }
        diff = Integer.compare(rightSeq == null ? 0 : rightSeq, leftSeq == null ? 0 : leftSeq);
        if (diff != 0) {
            return diff;
        }
        diff = compareNullableDesc(leftCreated, rightCreated);
        if (diff != 0) {
            return diff;
        }
        return compareNullableDesc(leftId, rightId);
    }

    private static <T extends Comparable<T>> int compareNullableDesc(T left, T right) {
        if (left == null && right == null) {
            return 0;
        }
        if (left == null) {
            return 1;
        }
        if (right == null) {
            return -1;
        }
        return right.compareTo(left);
    }
}
