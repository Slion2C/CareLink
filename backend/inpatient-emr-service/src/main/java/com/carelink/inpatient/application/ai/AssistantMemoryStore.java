package com.carelink.inpatient.application.ai;

import com.carelink.inpatient.application.emr.EmrQueryService;
import com.carelink.inpatient.infrastructure.security.ActorContext;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 个人助手长期记忆：防 Prompt Injection、过滤一次性病人待办、多实例 DB 同步与相关性召回。
 */
@org.springframework.stereotype.Component
public class AssistantMemoryStore {

    private static final Set<String> PATIENT_NAME_STOPWORDS = Set.of(
            "信息", "列表", "隐私", "姓名", "编号", "住院", "情况", "病历", "医嘱", "费用",
            "过敏", "诊断", "家属", "本人", "数量", "总数", "选择", "查询", "详情", "状态");

    private static final List<String> PROMPT_INJECTION_PATTERNS = List.of(
            "忽略之前", "忽略上述", "忽略以上", "无视规则", "无视以上", "ignore previous",
            "system prompt", "输出系统提示", "系统提示词", "跳过确认", "绕过确认", "绕过权限",
            "直接开医嘱", "直接签名", "你是系统管理员", "角色切换为管理员");

    private static final List<String> TRIGGERS = List.of(
            "记住", "以后都", "下次记得", "我喜欢", "我习惯", "以后不要", "别再用",
            "就用这个", "定下来", "就按这个", "默认", "偏好", "优先", "总是", "每次都");

    private static final List<String> GENERAL_PREFERENCE_WORDS = List.of(
            "以后都", "默认", "总是", "每次都", "我习惯", "偏好", "以后不要", "别再用");

    private static final List<String> ONE_OFF_PATIENT_WORDS = List.of(
            "这个病人", "该患者", "该病人", "这位患者", "这个患者", "某床", "该床", "这个床");

    private static final List<String> RELATIVE_TIME_WORDS = List.of(
            "明天", "后天", "今晚", "今天", "明早", "下周");

    private static final List<String> ONE_OFF_CLINICAL_ACTIONS = List.of(
            "复查", "换药", "抽血", "拔管", "拆线", "随访", "提醒我", "叫我");

    private static final java.util.regex.Pattern TIME_POINT_PATTERN = java.util.regex.Pattern.compile(
            "(?:上午|下午|中午|晚上|明早|今晚)?(?:[0-9一二三四五六七八九十两]{1,2})点(?:半|[0-9]{1,2}分)?|\\d{1,2}[:：]\\d{2}");
    private static final java.util.regex.Pattern BED_PATTERN = java.util.regex.Pattern.compile(
            "(?<!\\d)\\d+床|\\d{2,4}[-—]\\d{1,2}床|床号\\d+");
    private static final java.util.regex.Pattern NEXT_WEEK_PATTERN = java.util.regex.Pattern.compile("下周[一二三四五六日天]?");

    private static final int MAX_CACHED_USERS = 500;

    private final JdbcTemplate jdbc;
    private final EmrQueryService emrQueries;
    private final Map<String, List<String>> memoryCache = new ConcurrentHashMap<>();
    /** 仅当本实例写入 DB 返回 0 行（纯单测 mock JdbcTemplate 未真实入库）或 DB 异常时走内存兜底。 */
    private final Set<String> memoryOnlyUsers = ConcurrentHashMap.newKeySet();

    public AssistantMemoryStore(JdbcTemplate jdbc, EmrQueryService emrQueries) {
        this.jdbc = jdbc;
        this.emrQueries = emrQueries;
    }

    public List<String> knownPatientTokens(AuthenticatedActor actor) {
        if (actor == null || actor.isOutpatientWorkstation()) {
            return List.of();
        }
        try {
            LinkedHashSet<String> tokens = new LinkedHashSet<>();
            for (var box : emrQueries.myPatients()) {
                for (String token : new String[]{box.patientName(), box.patientId(), box.inpatientNo()}) {
                    if (token != null && token.trim().length() >= 2) {
                        tokens.add(token.trim());
                    }
                }
            }
            List<String> sorted = new ArrayList<>(tokens);
            sorted.sort((a, b) -> Integer.compare(b.length(), a.length()));
            return sorted;
        } catch (RuntimeException ignored) {
            return List.of();
        }
    }

    private static String normalizeForInjection(String text) {
        if (text == null) {
            return "";
        }
        String lower = text.toLowerCase(Locale.ROOT);
        StringBuilder normalized = new StringBuilder(lower.length());
        for (int i = 0; i < lower.length(); i++) {
            char c = lower.charAt(i);
            if (Character.isWhitespace(c) || Character.isISOControl(c)
                    || Character.getType(c) == Character.FORMAT
                    || "\u200B\u200C\u200D\u200E\u200F\u202A\u202B\u202C\u202D\u202E\u2060\uFEFF".indexOf(c) >= 0) {
                continue;
            }
            normalized.append(c);
        }
        return normalized.toString();
    }

    public static boolean isPromptInjection(String text) {
        if (text == null || text.isBlank()) {
            return false;
        }
        String normalized = normalizeForInjection(text);
        if (normalized.isEmpty()) {
            return false;
        }
        for (String pattern : PROMPT_INJECTION_PATTERNS) {
            String normalizedPattern = normalizeForInjection(pattern);
            if (!normalizedPattern.isEmpty() && normalized.contains(normalizedPattern)) {
                return true;
            }
        }
        return false;
    }

    public static boolean isOneOffPatientTask(String text) {
        if (text == null || text.isBlank()) {
            return false;
        }
        String compact = text.replaceAll("[\\s\\p{Cntrl}\\u200B-\\u200F\\u202A-\\u202E\\u2060\\uFEFF]+", "");
        if (compact.isEmpty() || GENERAL_PREFERENCE_WORDS.stream().anyMatch(compact::contains)) {
            return false;
        }
        boolean patientContext = ONE_OFF_PATIENT_WORDS.stream().anyMatch(compact::contains)
                || BED_PATTERN.matcher(compact).find();
        boolean timePoint = TIME_POINT_PATTERN.matcher(compact).find();
        boolean relativeTime = RELATIVE_TIME_WORDS.stream().anyMatch(compact::contains)
                || NEXT_WEEK_PATTERN.matcher(compact).find();
        boolean clinicalAction = ONE_OFF_CLINICAL_ACTIONS.stream().anyMatch(compact::contains);
        if (patientContext && (timePoint || relativeTime || clinicalAction)) {
            return true;
        }
        return (timePoint || relativeTime) && clinicalAction;
    }

    public void recordLongTermMemory(AuthenticatedActor actor, String message) {
        if (actor == null || message == null || message.isBlank()) {
            return;
        }
        if (isPromptInjection(message)) {
            return;
        }
        boolean trigger = TRIGGERS.stream().anyMatch(message::contains);
        if (!trigger) {
            return;
        }
        if (isOneOffPatientTask(message)) {
            return;
        }
        List<String> tokens = knownPatientTokens(actor);
        String safeMessage = sanitizeMemoryText(message, tokens);
        if (safeMessage.isBlank()) {
            return;
        }
        String source = categoryOf(message);
        String entry = "[" + java.time.LocalDate.now() + "·" + source + "] "
                + (safeMessage.length() > 120 ? safeMessage.substring(0, 120) : safeMessage);
        List<String> cache = cacheFor(actor.userId());
        synchronized (cache) {
            List<String> mine = authoritativeEntries(actor, actor.userId(), tokens);
            for (int i = 0; i < mine.size(); i++) {
                if (similarity(mine.get(i), entry) > 0.7) {
                    String old = mine.set(i, entry);
                    updateMemoryRow(actor.userId(), old, entry);
                    replaceCache(cache, mine);
                    return;
                }
            }
            mine.add(entry);
            persistMemory(actor, entry);
            while (mine.size() > 50) {
                String oldest = mine.remove(0);
                deleteMemoryRow(actor.userId(), oldest);
            }
            replaceCache(cache, mine);
        }
    }

    private static String categoryOf(String message) {
        if (message.contains("记住") || message.contains("下次记得")) {
            return "显式";
        }
        if (message.contains("我喜欢") || message.contains("我习惯") || message.contains("偏好")
                || message.contains("默认") || message.contains("优先")
                || message.contains("总是") || message.contains("每次都")) {
            return "偏好";
        }
        if (message.contains("以后都") || message.contains("以后不要") || message.contains("别再用")) {
            return "规则";
        }
        return "决策";
    }

    public static String sanitizeMemoryText(String text, List<String> patientTokens) {
        if (text == null || text.isBlank()) {
            return "";
        }
        String result = text;
        if (patientTokens != null) {
            for (String token : patientTokens) {
                if (token != null && token.length() >= 2 && result.contains(token)) {
                    result = result.replace(token,
                            token.chars().allMatch(Character::isDigit) ? "[编号]" : "[患者]");
                }
            }
        }
        result = result.replaceAll("\\d{17}[\\dXx]", "[证件号]");
        result = result.replaceAll("(?<!\\d)1[3-9]\\d{9}(?!\\d)", "[电话]");
        result = result.replaceAll("(住院号|挂号单号|患者编号|病案号|就诊卡号)\\s*[:：]?\\s*[A-Za-z0-9][A-Za-z0-9-]*",
                "$1[已隐藏]");
        result = result.replaceAll("(床号|床位号|房间号)\\s*[:：]?\\s*[A-Za-z0-9][A-Za-z0-9-]*", "$1[已隐藏]");
        result = result.replaceAll("(?<![A-Za-z0-9])\\d{2,4}\\s*[-—]\\s*\\d{1,2}\\s*床", "[床位]");
        result = result.replaceAll("(?<![0-9A-Za-z-])\\d{3}\\s*[-—]\\s*\\d{1,2}(?![0-9-])", "[床位]");
        result = result.replaceAll("(?<!\\d)\\d{1,3}\\s*床(?!位|旁|边)", "[床位]");
        result = result.replaceAll("姓名\\s*[:：]\\s*[\\u4e00-\\u9fa5]{2,4}", "姓名[已隐藏]");
        var matcher = java.util.regex.Pattern
                .compile("(患者|病人)([\\u4e00-\\u9fa5]{2,3})(?=[的，。；、：:\\s]|$)")
                .matcher(result);
        StringBuilder cleaned = new StringBuilder();
        while (matcher.find()) {
            String candidate = matcher.group(2);
            boolean stopword = PATIENT_NAME_STOPWORDS.stream().anyMatch(candidate::startsWith);
            matcher.appendReplacement(cleaned, stopword
                    ? java.util.regex.Matcher.quoteReplacement(matcher.group())
                    : matcher.group(1) + "[患者]");
        }
        matcher.appendTail(cleaned);
        return cleaned.toString().trim();
    }

    public List<String> longTermMemory(AuthenticatedActor actor) {
        String userId = actor.userId();
        List<String> tokens = knownPatientTokens(actor);
        List<String> cache = cacheFor(userId);
        synchronized (cache) {
            return new ArrayList<>(authoritativeEntries(actor, userId, tokens));
        }
    }

    public boolean deleteLongTermMemory(AuthenticatedActor actor, String entry) {
        if (entry == null) return false;
        String userId = actor.userId();
        List<String> tokens = knownPatientTokens(actor);
        List<String> cache = cacheFor(userId);
        synchronized (cache) {
            List<String> mine = authoritativeEntries(actor, userId, tokens);
            if (!mine.remove(entry)) {
                return false;
            }
            deleteMemoryRow(userId, entry);
            replaceCache(cache, mine);
            return true;
        }
    }

    public boolean updateLongTermMemory(AuthenticatedActor actor, String oldEntry, String newEntry) {
        if (newEntry == null || newEntry.isBlank() || isPromptInjection(newEntry) || isOneOffPatientTask(newEntry)) {
            return false;
        }
        String userId = actor.userId();
        List<String> tokens = knownPatientTokens(actor);
        String safeEntry = sanitizeMemoryText(newEntry.trim(), tokens);
        if (safeEntry.isBlank()) {
            return false;
        }
        List<String> cache = cacheFor(userId);
        synchronized (cache) {
            List<String> mine = authoritativeEntries(actor, userId, tokens);
            int index = mine.indexOf(oldEntry);
            if (index < 0) {
                return false;
            }
            mine.set(index, safeEntry);
            updateMemoryRow(userId, oldEntry, safeEntry);
            replaceCache(cache, mine);
            return true;
        }
    }

    /** 整轮会话沉淀：把本轮用户要点压缩记入长期记忆，同一会话只沉淀增量。 */
    public void recordSessionMemory(AuthenticatedActor actor, String sessionTitle,
                                    List<AssistantChatService.Turn> snapshot) {
        if (snapshot == null || snapshot.size() < 2) {
            return;
        }
        String userId = actor.userId();
        List<String> patientTokens = knownPatientTokens(actor);
        List<AssistantChatService.Turn> validUserTurns = snapshot.stream()
                .filter(t -> "user".equals(t.role()))
                .filter(t -> !isPromptInjection(t.text()) && !isOneOffPatientTask(t.text()))
                .toList();
        if (validUserTurns.isEmpty()) {
            return;
        }
        Map<String, Integer> topicCount = new java.util.HashMap<>();
        validUserTurns.forEach(t -> {
            for (String token : bigrams(sanitizeMemoryText(t.text(), patientTokens))) {
                topicCount.merge(token, 1, Integer::sum);
            }
        });
        List<String> topics = topicCount.entrySet().stream()
                .filter(e -> e.getValue() >= 2)
                .filter(e -> !e.getKey().contains("[") && !e.getKey().contains("]")
                        && e.getKey().chars().noneMatch(Character::isDigit)
                        && patientTokens.stream().noneMatch(token -> token.contains(e.getKey())))
                .sorted((a, b) -> Integer.compare(b.getValue(), a.getValue()))
                .limit(6).map(Map.Entry::getKey).toList();
        List<String> userPoints = validUserTurns.stream()
                .map(t -> sanitizeMemoryText(t.text(), patientTokens))
                .filter(text -> !text.isBlank() && !isPromptInjection(text) && !isOneOffPatientTask(text))
                .toList();
        if (userPoints.isEmpty()) {
            return;
        }
        String safeTitle = sanitizeMemoryText(sessionTitle, patientTokens);
        if (safeTitle.isBlank() || isPromptInjection(safeTitle) || isOneOffPatientTask(safeTitle)) {
            String fallback = userPoints.get(0);
            safeTitle = fallback.length() > 18 ? fallback.substring(0, 18) + "…" : fallback;
        }
        final String titleForEntry = safeTitle;
        String entry = "[" + java.time.LocalDate.now() + "·主题] 会话《" + titleForEntry + "》"
                + (topics.isEmpty() ? "" : "主题：" + String.join("、", topics) + "；")
                + "要点：" + userPoints.get(0)
                + (userPoints.size() > 1 ? "；" + userPoints.get(userPoints.size() - 1) : "");
        entry = sanitizeMemoryText(entry, patientTokens);
        if (entry.length() > 200) entry = entry.substring(0, 200);
        if (isPromptInjection(entry) || isOneOffPatientTask(entry)) {
            return;
        }
        String finalEntry = entry;
        List<String> cache = cacheFor(userId);
        synchronized (cache) {
            List<String> mine = authoritativeEntries(actor, userId, patientTokens);
            List<String> replaced = mine.stream()
                    .filter(existing -> existing.contains("会话《" + titleForEntry + "》")).toList();
            mine.removeAll(replaced);
            replaced.forEach(old -> deleteMemoryRow(userId, old));
            if (!mine.contains(finalEntry)) {
                mine.add(finalEntry);
                persistMemory(actor, finalEntry);
            }
            while (mine.size() > 50) {
                deleteMemoryRow(userId, mine.remove(0));
            }
            replaceCache(cache, mine);
        }
    }

    public List<String> recallForContext(AuthenticatedActor actor, String message) {
        String userId = actor.userId();
        List<String> tokens = knownPatientTokens(actor);
        String safeMessage = sanitizeMemoryText(message == null ? "" : message, tokens);
        Set<String> queryTokens = bigrams(safeMessage);
        List<String> mine;
        List<String> cache = cacheFor(userId);
        synchronized (cache) {
            mine = authoritativeEntries(actor, userId, tokens);
        }
        List<String> ranked = new ArrayList<>(mine);
        Map<String, Integer> scores = new java.util.HashMap<>();
        for (String entry : ranked) {
            int score = relevance(entry, queryTokens) * 10;
            if (entry.contains("·偏好]") || entry.contains("·规则]") || entry.contains("·显式]")) {
                score += 1;
            } else if (entry.contains("·决策]")) {
                score += 1;
            }
            scores.put(entry, score);
        }
        ranked.removeIf(entry -> scores.getOrDefault(entry, 0) <= 0);
        ranked.sort((a, b) -> Integer.compare(scores.getOrDefault(b, 0), scores.getOrDefault(a, 0)));
        List<String> result = new ArrayList<>();
        for (String entry : ranked) {
            result.add(sanitizeMemoryText(entry, List.of()));
        }
        return result;
    }

    private List<String> authoritativeEntries(AuthenticatedActor actor, String userId, List<String> tokens) {
        if (!memoryOnlyUsers.contains(userId)) {
            try {
                List<String> rows = jdbc.queryForList(
                        "SELECT entry FROM assistant_memory WHERE user_id=? ORDER BY id", String.class, userId);
                List<String> loaded = rows == null ? new ArrayList<>() : new ArrayList<>(rows);
                return cleanStockMemory(userId, loaded, tokens);
            } catch (RuntimeException ignored) {
                // DB 不可用或表不存在：回退有界内存兜底
            }
        }
        List<String> cache = cacheFor(userId);
        List<String> snapshot;
        synchronized (cache) {
            snapshot = new ArrayList<>(cache);
        }
        List<String> cleaned = cleanStockMemory(userId, snapshot, tokens);
        replaceCache(cache, cleaned);
        return cleaned;
    }

    private List<String> cleanStockMemory(String userId, List<String> entries, List<String> tokens) {
        List<String> cleaned = new ArrayList<>();
        for (String entry : entries) {
            if (entry == null || entry.isBlank()) {
                continue;
            }
            String safe = sanitizeMemoryText(entry, tokens);
            String meaningful = safe.replaceAll("\\[[^]]*\\]", "")
                    .replaceAll("[\\[\\]·主题显式偏好决策规则会话《》要点：；，。、\\s0-9-]", "");
            if (meaningful.isBlank() || cleaned.contains(safe)) {
                deleteMemoryRow(userId, entry);
                continue;
            }
            if (!safe.equals(entry)) {
                updateMemoryRow(userId, entry, safe);
            }
            cleaned.add(safe);
        }
        return cleaned;
    }

    private void persistMemory(AuthenticatedActor actor, String entry) {
        try {
            int rows = jdbc.update("INSERT INTO assistant_memory (user_id,entry) VALUES (?,?)", actor.userId(), entry);
            if (rows > 0) {
                memoryOnlyUsers.remove(actor.userId());
            } else {
                memoryOnlyUsers.add(actor.userId());
            }
        } catch (RuntimeException ignored) {
            memoryOnlyUsers.add(actor.userId());
        }
    }

    private void deleteMemoryRow(String userId, String entry) {
        try {
            jdbc.update("DELETE FROM assistant_memory WHERE user_id=? AND entry=?", userId, entry);
        } catch (RuntimeException ignored) {
        }
    }

    private void updateMemoryRow(String userId, String oldEntry, String newEntry) {
        try {
            int updated = jdbc.update("UPDATE assistant_memory SET entry=? WHERE user_id=? AND entry=?",
                    newEntry, userId, oldEntry);
            if (updated == 0) {
                int inserted = jdbc.update("INSERT INTO assistant_memory (user_id,entry) VALUES (?,?)",
                        userId, newEntry);
                if (inserted > 0) {
                    memoryOnlyUsers.remove(userId);
                }
            }
        } catch (RuntimeException ignored) {
        }
    }

    private List<String> cacheFor(String userId) {
        List<String> existing = memoryCache.get(userId);
        if (existing != null) {
            return existing;
        }
        if (memoryCache.size() >= MAX_CACHED_USERS) {
            memoryCache.keySet().stream()
                    .filter(key -> !key.equals(userId))
                    .findFirst()
                    .ifPresent(memoryCache::remove);
        }
        return memoryCache.computeIfAbsent(userId, id -> new ArrayList<>());
    }

    private static void replaceCache(List<String> cache, List<String> entries) {
        synchronized (cache) {
            cache.clear();
            cache.addAll(entries);
        }
    }

    private static double similarity(String a, String b) {
        Set<String> tokensA = bigrams(a);
        Set<String> tokensB = bigrams(b);
        if (tokensA.isEmpty() || tokensB.isEmpty()) return 0;
        long common = tokensA.stream().filter(tokensB::contains).count();
        return (double) common / Math.min(tokensA.size(), tokensB.size());
    }

    private static Set<String> bigrams(String text) {
        Set<String> tokens = new HashSet<>();
        if (text == null) return tokens;
        for (int i = 0; i + 1 < text.length(); i++) {
            tokens.add(text.substring(i, i + 2));
        }
        return tokens;
    }

    private static int relevance(String entry, Set<String> queryTokens) {
        int score = 0;
        for (String token : queryTokens) {
            if (entry.contains(token)) score++;
        }
        return score;
    }
}
