package com.carelink.inpatient.application.ai;

import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.carelink.inpatient.infrastructure.security.ActorContext;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.carelink.inpatient.infrastructure.security.TraceContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import static com.carelink.inpatient.application.ai.AssistantClinicalFormatter.jsonText;

/** 助手审计：每次调用落 ai_tool_call（入表前统一脱敏并截断），并提供审计查询。 */
@Component
class AssistantAuditSupport {

    private static final Logger log = LoggerFactory.getLogger(AssistantAuditSupport.class);

    private final ObjectMapper objectMapper;
    private final JdbcTemplate jdbc;
    private final AssistantMemoryStore memoryStore;

    AssistantAuditSupport(ObjectMapper objectMapper, JdbcTemplate jdbc, AssistantMemoryStore memoryStore) {
        this.objectMapper = objectMapper;
        this.jdbc = jdbc;
        this.memoryStore = memoryStore;
    }

    /** 审计查询：仅管理员/质控可看全量，普通用户只看自己。 */

    public List<AssistantChatService.AuditEntry> auditLog(int limit) {
        AuthenticatedActor actor = ActorContext.requireStaff();
        boolean privileged = actor.hasRole(RoleCode.ADMIN) || actor.hasRole(RoleCode.QC_OFFICER);
        try {
            var rows = jdbc.queryForList(
                    "SELECT request_args_json,tool_name,response_summary_json,status,duration_ms,started_at "
                            + "FROM ai_tool_call WHERE call_mode='ASSISTANT' ORDER BY id DESC LIMIT ?",
                    privileged ? Math.max(1, Math.min(limit, 200))
                            : Math.max(1, Math.min(limit * 20, 1000)));
            List<AssistantChatService.AuditEntry> result = new ArrayList<>();
            for (var rawRow : rows) {
                // H2 返回大写列名，统一转小写
                Map<String, Object> row = new LinkedHashMap<>();
                rawRow.forEach((key, value) -> row.put(key.toLowerCase(java.util.Locale.ROOT), value));
                var args = objectMapper.readTree(jsonText(row.get("request_args_json")));
                String userId = args.path("userId").asText("");
                if (!privileged && !actor.userId().equals(userId)) {
                    continue;
                }
                var summary = objectMapper.readTree(jsonText(row.get("response_summary_json")));
                result.add(new AssistantChatService.AuditEntry(userId, String.valueOf(row.get("tool_name")),
                        args.path("message").asText(""), summary.path("reply").asText(""),
                        String.valueOf(row.get("status")),
                        row.get("duration_ms") == null ? null : ((Number) row.get("duration_ms")).intValue(),
                        String.valueOf(row.get("started_at"))));
            }
            return result;
        } catch (RuntimeException | com.fasterxml.jackson.core.JsonProcessingException ex) {
            log.warn("assistant audit read failed error={}", ex.getClass().getSimpleName());
            return List.of();
        }
    }

    /** 审计：每次助手调用落 ai_tool_call，谁问、调什么工具、结果摘要（入表前统一脱敏并截断）。 */
    void audit(AuthenticatedActor actor, String toolUsed, String message, String reply, long durationMs) {
        audit(actor, toolUsed, message, reply, durationMs, "SUCCEEDED");
    }

    void audit(AuthenticatedActor actor, String toolUsed, String message, String reply,
                       long durationMs, String status) {
        try {
            List<String> tokens = memoryStore.knownPatientTokens(actor);
            String safeMessage = truncateAuditText(AssistantMemoryStore.sanitizeMemoryText(message, tokens));
            String safeReply = truncateAuditText(AssistantMemoryStore.sanitizeMemoryText(reply, tokens));
            jdbc.update("INSERT INTO ai_tool_call (id,trace_id,tool_name,tool_version,call_mode,"
                            + "request_args_json,response_summary_json,status,started_at,finished_at,duration_ms,version) "
                            + "VALUES (?,?,?,?,?,?,?,?,?,?,?,0)",
                    IdWorker.getId(),
                    TraceContext.currentTraceId(),
                    toolUsed == null ? "assistant_chat" : toolUsed, "1", "ASSISTANT",
                    objectMapper.writeValueAsString(java.util.Map.of("userId", actor.userId(),
                            "message", safeMessage)),
                    objectMapper.writeValueAsString(java.util.Map.of("reply", safeReply)),
                    status == null || status.isBlank() ? "SUCCEEDED" : status,
                    java.sql.Timestamp.valueOf(java.time.LocalDateTime.now().minusNanos(durationMs * 1_000_000)),
                    java.sql.Timestamp.valueOf(java.time.LocalDateTime.now()),
                    (int) Math.min(durationMs, Integer.MAX_VALUE));
        } catch (RuntimeException | com.fasterxml.jackson.core.JsonProcessingException ex) {
            log.warn("assistant audit failed error={}", ex.getClass().getSimpleName());
        }
    }

    private static String truncateAuditText(String text) {
        if (text == null) return "";
        return text.length() <= 200 ? text : text.substring(0, 200);
    }

}
