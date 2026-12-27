package com.carelink.inpatient.application.ai;

import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 有界 LRU 会话内存缓存 + 原子冷加载 + 持久化。
 * 单用户最多缓存 30 个活跃会话，全局最多 500 个用户；DB 仍持久保留，淘汰后再次访问经 compute 恢复。
 */
@org.springframework.stereotype.Component
public class AssistantSessionStore {

    private static final int MAX_SESSIONS_PER_USER = 30;
    private static final int MAX_CACHED_USERS = 500;

    public static final class Session {
        public final String id;
        public final String encounterId;
        public String title = "新会话";
        public final Deque<AssistantChatService.Turn> turns = new ArrayDeque<>();
        /** 被压缩的原文归档：压缩只影响上下文视图，原文可恢复。 */
        public final List<AssistantChatService.Turn> archivedTurns = new ArrayList<>();
        public String summary = "";
        /** 会话级串行锁：同一 sessionId 的并发提问按序写回，不同会话完全并发互不阻塞。 */
        public final ReentrantLock chatLock = new ReentrantLock();
        public volatile long lastAccessAt = System.currentTimeMillis();
        /** 最近一轮对话/落库时间（毫秒），历史会话列表按其降序；与 LRU 的 lastAccessAt 分开。 */
        public volatile long updatedAtMillis = System.currentTimeMillis();

        public Session(String id, String encounterId) {
            this.id = id;
            this.encounterId = encounterId;
        }
    }

    private final ObjectMapper objectMapper;
    private final JdbcTemplate jdbc;
    private final Map<String, ConcurrentHashMap<String, Session>> sessions = new ConcurrentHashMap<>();

    public AssistantSessionStore(ObjectMapper objectMapper, JdbcTemplate jdbc) {
        this.objectMapper = objectMapper;
        this.jdbc = jdbc;
    }

    public Session resolveSession(AuthenticatedActor actor, String sessionId, String encounterId) {
        String normalizedEncounterId = blankToNull(encounterId);
        ConcurrentHashMap<String, Session> mine = sessionsOf(actor.userId());
        Session result;
        if (sessionId != null && !sessionId.isBlank()) {
            // 对同一 sessionId 的查找/加载/放入保持桶级原子性：冷缓存并发只加载一次并返回同一 Session 实例。
            Session existing = mine.compute(sessionId, (id, current) -> {
                if (current != null) {
                    return current;
                }
                return loadSession(actor.userId(), sessionId);
            });
            if (existing != null && Objects.equals(existing.encounterId, normalizedEncounterId)) {
                touch(existing);
                enforceBounds(actor.userId());
                return existing;
            }
        }
        result = new Session(newSessionId(normalizedEncounterId), normalizedEncounterId);
        mine.put(result.id, result);
        touch(result);
        enforceBounds(actor.userId());
        return result;
    }

    public Session resolveExistingSession(AuthenticatedActor actor, String sessionId) {
        ConcurrentHashMap<String, Session> mine = sessionsOf(actor.userId());
        if (sessionId != null && !sessionId.isBlank()) {
            Session existing = mine.compute(sessionId, (id, current) -> {
                if (current != null) {
                    return current;
                }
                return loadSession(actor.userId(), sessionId);
            });
            if (existing != null) {
                touch(existing);
                enforceBounds(actor.userId());
                return existing;
            }
        }
        Session created = new Session(newSessionId(null), null);
        mine.put(created.id, created);
        touch(created);
        enforceBounds(actor.userId());
        return created;
    }

    public void touch(Session session) {
        if (session != null) {
            session.lastAccessAt = System.currentTimeMillis();
        }
    }

    public ConcurrentHashMap<String, Session> sessionsOf(String userId) {
        return sessions.computeIfAbsent(userId, k -> new ConcurrentHashMap<>());
    }

    public List<Session> otherSessions(String userId, String excludeSessionId) {
        Map<String, Session> mine = sessions.get(userId);
        if (mine == null || mine.isEmpty()) {
            return List.of();
        }
        return mine.values().stream()
                .filter(existing -> !existing.id.equals(excludeSessionId))
                .toList();
    }

    /**
     * 历史会话列表查 DB（assistant_session）为准：重启/多实例/缓存淘汰后仍可见，
     * 不再单机内存语义。内存中刚创建尚未落库的会话合并展示（同 id 取更新时间较新者）；
     * DB 查询失败（纯单测 mock）时降级内存列表，不阻断聊天。
     */
    public List<AssistantChatService.SessionInfo> listSessions(AuthenticatedActor actor) {
        Map<String, AssistantChatService.SessionInfo> byId = new java.util.LinkedHashMap<>();
        Map<String, Long> updatedById = new java.util.HashMap<>();
        for (AssistantChatService.SessionInfo info : listSessionsFromDb(actor.userId())) {
            byId.put(info.sessionId(), info);
            updatedById.put(info.sessionId(), epochMillis(info.updatedAt()));
        }
        Map<String, Session> mine = sessions.get(actor.userId());
        if (mine != null) {
            for (Session session : mine.values()) {
                Long dbUpdated = updatedById.get(session.id);
                if (dbUpdated != null && dbUpdated >= session.updatedAtMillis) {
                    continue;
                }
                synchronized (session.turns) {
                    String firstUser = session.turns.stream()
                            .filter(turn -> "user".equals(turn.role()))
                            .map(AssistantChatService.Turn::text)
                            .findFirst().orElse(null);
                    byId.put(session.id, new AssistantChatService.SessionInfo(
                            session.id, AssistantSessionTitles.displayTitle(session.title, firstUser),
                            session.turns.size() / 2, session.encounterId,
                            java.time.Instant.ofEpochMilli(session.updatedAtMillis).toString()));
                    updatedById.put(session.id, session.updatedAtMillis);
                }
            }
        }
        List<AssistantChatService.SessionInfo> result = new ArrayList<>(byId.values());
        result.sort(Comparator
                .comparingLong((AssistantChatService.SessionInfo info) ->
                        updatedById.getOrDefault(info.sessionId(), 0L)).reversed()
                .thenComparing(AssistantChatService.SessionInfo::sessionId));
        return result;
    }

    private List<AssistantChatService.SessionInfo> listSessionsFromDb(String userId) {
        try {
            var rows = jdbc.queryForList(
                    "SELECT id,title,turns_json,updated_at FROM assistant_session "
                            + "WHERE user_id=? ORDER BY updated_at DESC, id ASC LIMIT 200", userId);
            if (rows == null || rows.isEmpty()) {
                return List.of();
            }
            List<AssistantChatService.SessionInfo> result = new ArrayList<>();
            for (Map<String, Object> row : rows) {
                String id = String.valueOf(row.get("id"));
                String title = row.get("title") == null ? "新会话" : String.valueOf(row.get("title"));
                int turnPairs = 0;
                String firstUser = null;
                Object turnsJson = row.get("turns_json");
                if (turnsJson != null) {
                    try {
                        var node = objectMapper.readTree(String.valueOf(turnsJson));
                        if (node.isArray()) {
                            turnPairs = node.size() / 2;
                            for (var item : node) {
                                if ("user".equals(item.path("role").asText(""))) {
                                    firstUser = item.path("text").asText(null);
                                    break;
                                }
                            }
                        }
                    } catch (RuntimeException | com.fasterxml.jackson.core.JsonProcessingException ignored) {
                        // 单行 turns 解析失败不阻断整表列表
                    }
                }
                long updatedMillis = updatedAtMillisOf(row.get("updated_at"), null);
                result.add(new AssistantChatService.SessionInfo(
                        id, AssistantSessionTitles.displayTitle(title, firstUser),
                        turnPairs, encounterIdFromSessionId(id),
                        java.time.Instant.ofEpochMilli(updatedMillis).toString()));
            }
            return result;
        } catch (RuntimeException ex) {
            return List.of();
        }
    }

    private static long epochMillis(String instantText) {
        if (instantText == null || instantText.isBlank()) {
            return 0L;
        }
        try {
            return java.time.Instant.parse(instantText.trim()).toEpochMilli();
        } catch (RuntimeException ex) {
            return 0L;
        }
    }

    public List<AssistantChatService.Turn> historyOf(Session session) {
        synchronized (session.turns) {
            List<AssistantChatService.Turn> result = new ArrayList<>();
            if (!session.summary.isBlank()) {
                result.add(new AssistantChatService.Turn("assistant", "【早期对话摘要】" + session.summary, null));
            }
            result.addAll(session.turns);
            return result;
        }
    }

    public void compressIfNeeded(Session session, int maxTurns,
                                 java.util.function.BiFunction<String, Integer, String> summarizer) {
        if (session.turns.size() <= maxTurns * 2) {
            return;
        }
        List<AssistantChatService.Turn> oldest = new ArrayList<>();
        int take = session.turns.size() / 2;
        for (int i = 0; i < take; i++) {
            oldest.add(session.turns.removeFirst());
        }
        StringBuilder raw = new StringBuilder();
        oldest.forEach(turn -> raw.append(turn.role()).append(": ").append(turn.text()).append("\n"));
        int target = Math.max(40, raw.length() / 5);
        String compressed = summarizer.apply(raw.toString(), target);
        if (compressed == null || compressed.isBlank()) {
            StringBuilder points = new StringBuilder();
            oldest.stream().filter(t -> "user".equals(t.role())).forEach(t -> points.append(t.text()).append("；"));
            compressed = points.length() > target ? points.substring(0, target) : points.toString();
        }
        if (!summaryKeepsKeyFacts(raw.toString(), compressed)) {
            StringBuilder points = new StringBuilder();
            oldest.stream().filter(t -> "user".equals(t.role())).forEach(t -> points.append(t.text()).append("；"));
            compressed = points.length() > target ? points.substring(0, target) : points.toString();
        }
        session.archivedTurns.addAll(oldest);
        session.summary = (session.summary + " " + compressed).trim();
        if (session.summary.length() > target * 2) {
            session.summary = session.summary.substring(session.summary.length() - target * 2);
        }
    }

    private static boolean summaryKeepsKeyFacts(String raw, String summary) {
        var numbers = java.util.regex.Pattern.compile("\\d+").matcher(raw);
        while (numbers.find()) {
            if (!summary.contains(numbers.group())) {
                return false;
            }
        }
        return true;
    }

    public int restoreArchivedTurns(AuthenticatedActor actor, String sessionId) {
        Session session = resolveExistingSession(actor, sessionId);
        synchronized (session.turns) {
            int restored = session.archivedTurns.size();
            List<AssistantChatService.Turn> all = new ArrayList<>(session.archivedTurns);
            all.addAll(session.turns);
            session.turns.clear();
            all.forEach(session.turns::addLast);
            session.archivedTurns.clear();
            persistSession(actor, session);
            return restored;
        }
    }

    public void persistSession(AuthenticatedActor actor, Session session) {
        session.updatedAtMillis = System.currentTimeMillis();
        try {
            String turnsJson;
            synchronized (session.turns) {
                List<AssistantChatService.Turn> all = new ArrayList<>(session.archivedTurns);
                all.addAll(session.turns);
                turnsJson = objectMapper.writeValueAsString(all);
            }
            jdbc.update("INSERT INTO assistant_session (id,user_id,title,summary,turns_json) VALUES (?,?,?,?,?) "
                            + "ON DUPLICATE KEY UPDATE title=VALUES(title),summary=VALUES(summary),turns_json=VALUES(turns_json),updated_at=CURRENT_TIMESTAMP(3)",
                    session.id, actor.userId(), session.title, session.summary, turnsJson);
        } catch (RuntimeException | com.fasterxml.jackson.core.JsonProcessingException ignored) {
            // 降级内存模式
        }
    }

    private Session loadSession(String userId, String sessionId) {
        try {
            var rows = jdbc.queryForList(
                    "SELECT title,summary,turns_json,updated_at FROM assistant_session WHERE id=? AND user_id=?", sessionId, userId);
            if (rows.isEmpty()) return null;
            Session session = new Session(sessionId, encounterIdFromSessionId(sessionId));
            session.title = String.valueOf(rows.get(0).get("title"));
            Object summary = rows.get(0).get("summary");
            session.summary = summary == null ? "" : String.valueOf(summary);
            Object turnsJson = rows.get(0).get("turns_json");
            if (turnsJson != null) {
                var node = objectMapper.readTree(String.valueOf(turnsJson));
                node.forEach(item -> session.turns.addLast(
                        new AssistantChatService.Turn(item.path("role").asText("user"), item.path("text").asText(""),
                                item.path("createdAt").isTextual() ? item.path("createdAt").asText() : null)));
            }
            session.updatedAtMillis = updatedAtMillisOf(rows.get(0).get("updated_at"), session);
            return session;
        } catch (RuntimeException | com.fasterxml.jackson.core.JsonProcessingException ex) {
            return null;
        }
    }

    /** 冷加载恢复更新时间：优先库内 updated_at，缺失时取最后一轮 createdAt，再缺失保持创建时间。 */
    private static long updatedAtMillisOf(Object updatedAt, Session session) {
        if (updatedAt instanceof java.sql.Timestamp timestamp) {
            return timestamp.getTime();
        }
        if (updatedAt instanceof java.time.LocalDateTime local) {
            return local.atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli();
        }
        if (updatedAt instanceof java.util.Date date) {
            return date.getTime();
        }
        if (updatedAt != null) {
            try {
                return java.time.Instant.parse(String.valueOf(updatedAt).trim()).toEpochMilli();
            } catch (RuntimeException ignored) {
                // 落到最后一轮时间兜底
            }
        }
        if (session == null) {
            return 0L;
        }
        synchronized (session.turns) {
            var last = session.turns.peekLast();
            if (last != null && last.createdAt() != null) {
                try {
                    return java.time.Instant.parse(last.createdAt()).toEpochMilli();
                } catch (RuntimeException ignored) {
                    // 保持默认
                }
            }
        }
        return session.updatedAtMillis;
    }

    public static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    public static String newSessionId(String encounterId) {
        String uuid = UUID.randomUUID().toString().replace("-", "");
        String normalized = blankToNull(encounterId);
        if (normalized == null) {
            return uuid;
        }
        String safe = normalized.replaceAll("[^0-9A-Za-z_-]", "");
        if (safe.isEmpty()) {
            return uuid;
        }
        String id = uuid + "-e" + safe;
        return id.length() <= 64 ? id : id.substring(0, 64);
    }

    public static String encounterIdFromSessionId(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return null;
        }
        java.util.regex.Matcher matcher = java.util.regex.Pattern
                .compile("^[0-9a-f]{32}-e([0-9A-Za-z_-]+)$")
                .matcher(sessionId.trim());
        return matcher.matches() ? matcher.group(1) : null;
    }

    private void enforceBounds(String activeUserId) {
        ConcurrentHashMap<String, Session> mine = sessions.get(activeUserId);
        if (mine != null && mine.size() > MAX_SESSIONS_PER_USER) {
            evictOldest(mine, mine.size() - MAX_SESSIONS_PER_USER);
        }
        if (sessions.size() <= MAX_CACHED_USERS) {
            return;
        }
        // 全局超限：优先淘汰最久未活跃且未持有会话锁的用户缓存
        List<Map.Entry<String, ConcurrentHashMap<String, Session>>> entries = new ArrayList<>(sessions.entrySet());
        entries.removeIf(entry -> entry.getKey().equals(activeUserId));
        entries.sort(Comparator.comparingLong(entry -> latestAccess(entry.getValue())));
        int need = sessions.size() - MAX_CACHED_USERS;
        for (var entry : entries) {
            if (need <= 0) break;
            ConcurrentHashMap<String, Session> map = entry.getValue();
            evictOldest(map, Integer.MAX_VALUE);
            if (map.isEmpty() && sessions.remove(entry.getKey(), map)) {
                need--;
            }
        }
    }

    private static long latestAccess(Map<String, Session> map) {
        long latest = Long.MIN_VALUE;
        for (Session session : map.values()) {
            latest = Math.max(latest, session.lastAccessAt);
        }
        return latest == Long.MIN_VALUE ? 0L : latest;
    }

    private static void evictOldest(ConcurrentHashMap<String, Session> mine, int count) {
        if (count <= 0) return;
        List<Session> candidates = new ArrayList<>(mine.values());
        candidates.sort(Comparator.comparingLong(session -> session.lastAccessAt));
        int removed = 0;
        for (Session candidate : candidates) {
            if (removed >= count) break;
            if (candidate.chatLock.isLocked()) continue;
            if (candidate.chatLock.tryLock()) {
                try {
                    if (mine.remove(candidate.id, candidate)) {
                        removed++;
                    }
                } finally {
                    candidate.chatLock.unlock();
                }
            }
        }
    }
}
