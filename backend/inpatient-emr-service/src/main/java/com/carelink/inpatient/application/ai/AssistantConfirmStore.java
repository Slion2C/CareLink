package com.carelink.inpatient.application.ai;

import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.carelink.inpatient.application.common.ConfirmTokenHasher;
import com.carelink.inpatient.application.common.JsonTextSupport;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.TraceContext;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 聊天内确认令牌：复用 ai_tool_call 表持久化（call_mode=CONFIRM_TOKEN），
 * 支持多实例原子抢占（DB CAS）与本地内存降级（纯单测 mock JdbcTemplate）。
 *
 * <p>令牌哈希存库（V19）：confirmation_id 只存 SHA-256 哈希，明文仅签发时返回；
 * 校验对入参哈希后比对。存量明文行双读兜底（哈希优先），10 分钟 TTL 内自然失效，
 * 新签发不再写明文。内存缓存键仍为明文（进程内，不落盘）。</p>
 */
@org.springframework.stereotype.Component
public class AssistantConfirmStore {

    private static final Logger log = LoggerFactory.getLogger(AssistantConfirmStore.class);
    private static final long TOKEN_TTL_MS = 10 * 60_000L;
    private static final int MAX_CACHED_CONFIRMS = 2000;

    public record PendingConfirm(String userId, String kind, Map<String, String> params,
                                 long expiresAt, AtomicBoolean claimed) {
    }

    public enum ClaimStatus {
        NOT_FOUND_OR_EXPIRED,
        ALREADY_CLAIMED,
        CLAIMED
    }

    public record ClaimOutcome(ClaimStatus status, PendingConfirm pending) {
        static ClaimOutcome notFound() {
            return new ClaimOutcome(ClaimStatus.NOT_FOUND_OR_EXPIRED, null);
        }

        static ClaimOutcome alreadyClaimed() {
            return new ClaimOutcome(ClaimStatus.ALREADY_CLAIMED, null);
        }

        static ClaimOutcome claimed(PendingConfirm pending) {
            return new ClaimOutcome(ClaimStatus.CLAIMED, pending);
        }
    }

    private final ObjectMapper objectMapper;
    private final JdbcTemplate jdbc;
    private final Map<String, PendingConfirm> pendingConfirms = new ConcurrentHashMap<>();

    public AssistantConfirmStore(ObjectMapper objectMapper, JdbcTemplate jdbc) {
        this.objectMapper = objectMapper;
        this.jdbc = jdbc;
    }

    public String issue(AuthenticatedActor actor, String kind, Map<String, String> params) {
        evictExpired();
        long now = System.currentTimeMillis();
        String token = UUID.randomUUID().toString();
        long expiresAt = now + TOKEN_TTL_MS;
        Map<String, String> safeParams = params == null ? Map.of() : Map.copyOf(params);
        PendingConfirm pending = new PendingConfirm(actor.userId(), kind, safeParams, expiresAt, new AtomicBoolean(false));
        pendingConfirms.put(token, pending);
        evictExpired();
        persistIssue(actor, token, kind, safeParams, expiresAt);
        return token;
    }

    private void evictExpired() {
        long now = System.currentTimeMillis();
        pendingConfirms.entrySet().removeIf(entry -> entry.getValue().expiresAt() < now);
        if (pendingConfirms.size() <= MAX_CACHED_CONFIRMS) {
            return;
        }
        List<Map.Entry<String, PendingConfirm>> entries = new java.util.ArrayList<>(pendingConfirms.entrySet());
        entries.sort(java.util.Comparator.comparingLong(entry -> entry.getValue().expiresAt()));
        int removeCount = pendingConfirms.size() - MAX_CACHED_CONFIRMS;
        for (Map.Entry<String, PendingConfirm> entry : entries) {
            if (removeCount <= 0) break;
            if (pendingConfirms.remove(entry.getKey(), entry.getValue())) {
                removeCount--;
            }
        }
    }

    private void persistIssue(AuthenticatedActor actor, String token, String kind,
                              Map<String, String> params, long expiresAt) {
        try {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("userId", actor.userId());
            payload.put("kind", kind);
            payload.put("params", params);
            payload.put("expiresAt", expiresAt);
            String requestJson = objectMapper.writeValueAsString(payload);
            String responseJson = objectMapper.writeValueAsString(Map.of("summary",
                    params.getOrDefault("summary", kind)));
            Timestamp now = Timestamp.valueOf(LocalDateTime.now());
            jdbc.update("INSERT INTO ai_tool_call (id,trace_id,tool_name,tool_version,call_mode,"
                            + "request_args_json,response_summary_json,status,confirmation_id,"
                            + "started_at,finished_at,duration_ms,version) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,0)",
                    IdWorker.getId(),
                    TraceContext.currentTraceId(),
                    "confirm_token",
                    "1",
                    "CONFIRM_TOKEN",
                    requestJson,
                    responseJson,
                    "PENDING_CONFIRM",
                    ConfirmTokenHasher.hash(token),
                    now,
                    now,
                    0);
        } catch (RuntimeException | com.fasterxml.jackson.core.JsonProcessingException ex) {
            log.warn("assistant confirm token persist failed error={}", ex.getClass().getSimpleName());
        }
    }

    public ClaimOutcome claim(String token, String userId) {
        evictExpired();
        ClaimOutcome outcome;
        if (token == null || userId == null) {
            outcome = ClaimOutcome.notFound();
        } else {
            outcome = null;
            try {
                var rows = jdbc.queryForList(
                        "SELECT confirmation_id,request_args_json,status,version FROM ai_tool_call "
                                + "WHERE confirmation_id IN (?,?) AND call_mode='CONFIRM_TOKEN'",
                        ConfirmTokenHasher.hash(token), token);
                if (rows != null && !rows.isEmpty()) {
                    // 双读过渡：哈希行优先，存量明文行兜底。
                    Map<String, Object> row = rows.stream()
                            .filter(candidate -> ConfirmTokenHasher.hash(token).equals(
                                    String.valueOf(lowerKeys(candidate).get("confirmation_id"))))
                            .findFirst().orElse(rows.get(0));
                    outcome = claimFromDb(token, userId, row);
                }
            } catch (RuntimeException ex) {
                log.warn("assistant confirm token db load failed error={}", ex.getClass().getSimpleName());
            }
            if (outcome == null) {
                outcome = claimFromMemory(token, userId);
            }
        }
        evictExpired();
        return outcome;
    }

    private ClaimOutcome claimFromDb(String token, String userId, Map<String, Object> rawRow) {
        Map<String, Object> row = lowerKeys(rawRow);
        JsonNode args;
        try {
            args = objectMapper.readTree(jsonText(row.get("request_args_json")));
        } catch (RuntimeException | com.fasterxml.jackson.core.JsonProcessingException ex) {
            return ClaimOutcome.notFound();
        }
        if (!userId.equals(args.path("userId").asText(""))) {
            return ClaimOutcome.notFound();
        }
        long expiresAt = args.path("expiresAt").asLong(0L);
        if (expiresAt > 0L && System.currentTimeMillis() > expiresAt) {
            return ClaimOutcome.notFound();
        }
        String status = String.valueOf(row.get("status"));
        if (!"PENDING_CONFIRM".equals(status)) {
            return ClaimOutcome.alreadyClaimed();
        }
        Object versionValue = row.get("version");
        int version = 0;
        try {
            if (versionValue instanceof Number number) {
                version = number.intValue();
            } else if (versionValue != null && !String.valueOf(versionValue).isBlank()) {
                version = Integer.parseInt(String.valueOf(versionValue).trim());
            }
        } catch (NumberFormatException ignored) {
            version = 0;
        }
        int updated;
        try {
            updated = jdbc.update(
                    "UPDATE ai_tool_call SET status='CLAIMED', version=version+1, updated_at=CURRENT_TIMESTAMP(3) "
                            + "WHERE confirmation_id=? AND call_mode='CONFIRM_TOKEN' "
                            + "AND status='PENDING_CONFIRM' AND version=?",
                    String.valueOf(row.get("confirmation_id")), version);
        } catch (RuntimeException ex) {
            log.warn("assistant confirm token claim failed error={}", ex.getClass().getSimpleName());
            return ClaimOutcome.alreadyClaimed();
        }
        if (updated != 1) {
            return ClaimOutcome.alreadyClaimed();
        }
        String kind = args.path("kind").asText("");
        Map<String, String> params = new LinkedHashMap<>();
        JsonNode paramsNode = args.path("params");
        if (paramsNode.isObject()) {
            paramsNode.fields().forEachRemaining(entry -> params.put(entry.getKey(), entry.getValue().asText("")));
        }
        PendingConfirm pending = new PendingConfirm(userId, kind, params, expiresAt, new AtomicBoolean(true));
        PendingConfirm existing = pendingConfirms.putIfAbsent(token, pending);
        if (existing != null) {
            existing.claimed().set(true);
            pending = existing;
        }
        return ClaimOutcome.claimed(pending);
    }

    private ClaimOutcome claimFromMemory(String token, String userId) {
        PendingConfirm pending = pendingConfirms.get(token);
        if (pending == null || !pending.userId().equals(userId)
                || System.currentTimeMillis() > pending.expiresAt()) {
            return ClaimOutcome.notFound();
        }
        if (!pending.claimed().compareAndSet(false, true)) {
            return ClaimOutcome.alreadyClaimed();
        }
        return ClaimOutcome.claimed(pending);
    }

    public void markSucceeded(String token) {
        evictExpired();
        if (token == null) return;
        PendingConfirm pending = pendingConfirms.get(token);
        if (pending != null) {
            pending.claimed().set(true);
        }
        boolean persisted = false;
        try {
            int rows = jdbc.update("UPDATE ai_tool_call SET status='SUCCEEDED', version=version+1, "
                            + "updated_at=CURRENT_TIMESTAMP(3) "
                            + "WHERE confirmation_id IN (?,?) AND call_mode='CONFIRM_TOKEN'",
                    ConfirmTokenHasher.hash(token), token);
            persisted = rows > 0;
        } catch (RuntimeException ex) {
            log.warn("assistant confirm token mark succeeded failed error={}", ex.getClass().getSimpleName());
        }
        if (persisted) {
            pendingConfirms.remove(token);
        }
        evictExpired();
    }

    public void release(String token) {
        evictExpired();
        if (token == null) return;
        PendingConfirm pending = pendingConfirms.get(token);
        if (pending != null) {
            pending.claimed().set(false);
        }
        try {
            jdbc.update("UPDATE ai_tool_call SET status='PENDING_CONFIRM', version=version+1, "
                            + "updated_at=CURRENT_TIMESTAMP(3) "
                            + "WHERE confirmation_id IN (?,?) AND call_mode='CONFIRM_TOKEN' AND status='CLAIMED'",
                    ConfirmTokenHasher.hash(token), token);
        } catch (RuntimeException ex) {
            log.warn("assistant confirm token release failed error={}", ex.getClass().getSimpleName());
        }
        evictExpired();
    }

    private static Map<String, Object> lowerKeys(Map<String, Object> raw) {
        Map<String, Object> row = new LinkedHashMap<>();
        raw.forEach((key, value) -> row.put(String.valueOf(key).toLowerCase(java.util.Locale.ROOT), value));
        return row;
    }

    private static String jsonText(Object value) {
        return JsonTextSupport.unwrapJsonText(value);
    }
}
