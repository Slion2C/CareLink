package com.carelink.inpatient.application.ai;

import com.carelink.inpatient.application.emr.EmrRecordOrdering;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 规范类按技能阈值过滤。病史 Top-5 不受该阈值清空。
 */
public final class RagRanking {

    static final double DEFAULT_MIN_SCORE = 0.60d;
    private static final Pattern TOKEN = Pattern.compile("[\\p{IsHan}]{2,}|[A-Za-z0-9][A-Za-z0-9.+%-]{1,}");
    private static final Set<String> GUIDELINE_SCOPE = Set.of("GUIDELINE", "DRUG_KB", "QC_RULE");

    private RagRanking() {
    }

    public record Doc(
            String docCode,
            String title,
            String abstractText,
            String sourceType,
            String version,
            double authority,
            List<String> tags
    ) {
    }

    public record Skill(String code, List<String> keywords, List<String> scope, Double minScore, int topK) {
    }

    /**
     * 病史命中。recordDate/recordType/recordSeq 为临床排序键（规范类 EMR_HISTORY 无日期为 null），
     * 仅在相关性同分时兜底，不覆盖相关性主序。
     */
    public record HistoryHit(
            String kind, String ref, String excerpt, double score,
            LocalDate recordDate, String recordType, Integer recordSeq
    ) {
        public HistoryHit(String kind, String ref, String excerpt, double score) {
            this(kind, ref, excerpt, score, null, null, null);
        }
    }

    public record GuidelineHit(String docCode, String version, String title, double score) {
    }

    /** 检索状态：OK 命中规范；NO_MATCH 查过但无达阈值规范；TIMEOUT 超时降级。与“患者无历史病历”是两回事。 */
    public enum Status { OK, NO_MATCH, TIMEOUT }

    public record Retrieval(
            boolean degraded,
            String degradeReason,
            double threshold,
            List<GuidelineHit> guidelines,
            List<HistoryHit> history,
            Status status,
            boolean hasHistory
    ) {
        public Retrieval(boolean degraded, String degradeReason, double threshold,
                         List<GuidelineHit> guidelines, List<HistoryHit> history) {
            this(degraded, degradeReason, threshold, guidelines, history,
                    degraded ? Status.NO_MATCH : Status.OK, history != null && !history.isEmpty());
        }
    }

    public static Retrieval rank(String query, List<Doc> docs, List<Skill> skills, List<HistoryHit> history) {
        Skill skill = matchSkill(query, skills);
        double threshold = skill == null || skill.minScore() == null ? DEFAULT_MIN_SCORE : skill.minScore();
        int topK = skill == null || skill.topK() < 1 ? 5 : skill.topK();
        Set<String> scope = skill == null || skill.scope().isEmpty() ? GUIDELINE_SCOPE : Set.copyOf(skill.scope());
        Set<String> queryTokens = tokens(query);
        List<GuidelineHit> hits = new ArrayList<>();
        List<HistoryHit> fromDocs = new ArrayList<>();
        if (docs != null) {
            for (Doc doc : docs) {
                if (doc == null || doc.sourceType() == null) {
                    continue;
                }
                double score = score(queryTokens, doc);
                if ("EMR_HISTORY".equals(doc.sourceType())) {
                    fromDocs.add(new HistoryHit("EMR_HISTORY", safe(doc.docCode()), safe(doc.title()), score));
                    continue;
                }
                if (!scope.contains(doc.sourceType()) || score < threshold) {
                    continue;
                }
                hits.add(new GuidelineHit(safe(doc.docCode()), safe(doc.version()), safe(doc.title()), score));
            }
        }
        hits.sort((left, right) -> Double.compare(right.score(), left.score()));
        if (hits.size() > topK) {
            hits = new ArrayList<>(hits.subList(0, topK));
        }
        List<HistoryHit> kept = new ArrayList<>();
        if (history != null) {
            kept.addAll(history);
        }
        kept.addAll(fromDocs);
        // 相关性为主序；同分（患者病史恒 1.0、规范命中同分）按临床序兜底：
        // 同日出院小结在入院记录之前，无日期的规范类病史同分沉底。
        kept.sort((left, right) -> {
            int diff = Double.compare(right.score(), left.score());
            if (diff != 0) {
                return diff;
            }
            return EmrRecordOrdering.compareClinicalKeys(
                    left.recordDate(), left.recordType(), left.recordSeq(), null, parseRef(left.ref()),
                    right.recordDate(), right.recordType(), right.recordSeq(), null, parseRef(right.ref()));
        });
        if (kept.size() > 5) {
            kept = new ArrayList<>(kept.subList(0, 5));
        }
        boolean degraded = hits.isEmpty();
        String reason = degraded
                ? "未检索到达到阈值 " + String.format(Locale.ROOT, "%.3f", threshold) + " 的规范文档"
                : null;
        return new Retrieval(degraded, reason, threshold, List.copyOf(hits), List.copyOf(kept),
                degraded ? Status.NO_MATCH : Status.OK, !kept.isEmpty());
    }

    public static Retrieval timeout(List<HistoryHit> history) {
        List<HistoryHit> kept = history == null ? List.of() : List.copyOf(history.size() > 5 ? history.subList(0, 5) : history);
        return new Retrieval(true, "规范检索超时，已降级且不返回低分指南", DEFAULT_MIN_SCORE, List.of(), kept, Status.TIMEOUT, !kept.isEmpty());
    }

    static Skill matchSkill(String query, List<Skill> skills) {
        if (skills == null || query == null || query.isBlank()) {
            return null;
        }
        Skill best = null;
        for (Skill skill : skills) {
            if (skill == null || skill.keywords() == null) {
                continue;
            }
            boolean hit = false;
            for (String keyword : skill.keywords()) {
                if (keyword != null && keyword.length() >= 2 && query.contains(keyword)) {
                    hit = true;
                    break;
                }
            }
            if (!hit) {
                continue;
            }
            if (best == null) {
                best = skill;
                continue;
            }
            double left = best.minScore() == null ? DEFAULT_MIN_SCORE : best.minScore();
            double right = skill.minScore() == null ? DEFAULT_MIN_SCORE : skill.minScore();
            if (right > left) {
                best = skill;
            }
        }
        return best;
    }

    static double score(Set<String> queryTokens, Doc doc) {
        Set<String> docTokens = new LinkedHashSet<>();
        docTokens.addAll(tokens(doc.title()));
        docTokens.addAll(tokens(doc.abstractText()));
        if (doc.tags() != null) {
            for (String tag : doc.tags()) {
                docTokens.addAll(tokens(tag));
            }
        }
        if (docTokens.isEmpty() || queryTokens.isEmpty()) {
            return 0d;
        }
        int matched = 0;
        for (String token : queryTokens) {
            if (docTokens.contains(token)) {
                matched++;
            }
        }
        // 双向覆盖取高：查询覆盖率防长文档稀释，文档覆盖率保短规范召回；标签精确命中加权
        double overlap = Math.max(matched / (double) queryTokens.size(),
                matched / (double) docTokens.size());
        if (doc.tags() != null) {
            for (String tag : doc.tags()) {
                if (tag != null && tag.length() >= 2 && queryTokens.contains(tag)) {
                    overlap = Math.min(1d, overlap + 0.25d);
                }
            }
        }
        double authority = doc.authority() <= 0d ? 1d : Math.min(doc.authority(), 1d);
        return overlap * authority;
    }

    static Set<String> tokens(String text) {
        LinkedHashSet<String> found = new LinkedHashSet<>();
        if (text == null || text.isBlank()) {
            return found;
        }
        Matcher matcher = TOKEN.matcher(text);
        while (matcher.find()) {
            String token = matcher.group();
            if (token.codePoints().allMatch(ch -> Character.UnicodeScript.of(ch) == Character.UnicodeScript.HAN)) {
                if (token.length() == 2) {
                    found.add(token);
                } else {
                    for (int i = 0; i < token.length() - 1; i++) {
                        found.add(token.substring(i, i + 2));
                    }
                }
            } else {
                found.add(token.toLowerCase(Locale.ROOT));
            }
        }
        return found;
    }

    private static Long parseRef(String ref) {
        try {
            return ref == null ? null : Long.parseLong(ref.trim());
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private static String safe(String value) {
        return value == null ? "" : value;
    }
}
