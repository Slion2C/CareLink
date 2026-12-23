package com.carelink.inpatient.application.nursing;

import com.carelink.inpatient.application.nursing.NursingModels.NurseWorkload;
import com.carelink.inpatient.infrastructure.integration.port.AiPort;
import com.carelink.inpatient.infrastructure.security.ActorContext;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.carelink.inpatient.infrastructure.security.TraceContext;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * 护士长派工推荐：规则按待执行任务与工作量点数打分，AI 在候选内重排并给理由。
 * 只推荐不自动派工，护士长确认后走既有 assign 接口。
 */
@Service
public class NurseAssignmentRecommendService {

    private final NursingQueryService queries;
    private final AiPort aiPort;
    private final ObjectMapper objectMapper;

    public NurseAssignmentRecommendService(NursingQueryService queries, AiPort aiPort, ObjectMapper objectMapper) {
        this.queries = queries;
        this.aiPort = aiPort;
        this.objectMapper = objectMapper;
    }

    public record Candidate(String nurseId, String nurseName, int taskPending, int taskCompleted,
                            double workloadPoints, double score, List<String> reasons) {
    }

    public record Recommendation(String engine, List<Candidate> candidates) {
    }

    public Recommendation recommend(String wardId, String date, String shiftCode, String taskDescription) {
        ActorContext.requireRole(RoleCode.HEAD_NURSE);
        List<NurseWorkload> rows = queries.workload(wardId, date, shiftCode);
        if (rows.isEmpty()) {
            return new Recommendation("RULE", List.of());
        }
        List<Candidate> scored = new ArrayList<>();
        for (NurseWorkload row : rows) {
            int pending = row.taskPending() == null ? 0 : row.taskPending();
            int completed = row.taskCompleted() == null ? 0 : row.taskCompleted();
            double points = row.workloadPoints() == null ? 0 : row.workloadPoints().doubleValue();
            double score = 100 - pending * 12 - points * 2 + Math.min(completed, 10);
            List<String> reasons = new ArrayList<>();
            reasons.add("待执行任务 " + pending + " 项");
            reasons.add("工作量点数 " + points);
            if (pending == 0) {
                reasons.add("当前无待执行任务");
            }
            scored.add(new Candidate(row.nurseId(), row.nurseName(), pending, completed, points, score, reasons));
        }
        scored.sort(Comparator.comparingDouble(Candidate::score).reversed());
        return rerank(scored, taskDescription);
    }

    private Recommendation rerank(List<Candidate> scored, String taskDescription) {
        try {
            ObjectNode input = objectMapper.createObjectNode();
            input.put("taskDescription", taskDescription == null ? "" : taskDescription);
            ArrayNode array = input.putArray("candidates");
            for (Candidate c : scored) {
                ObjectNode node = array.addObject();
                node.put("nurseId", c.nurseId());
                node.put("taskPending", c.taskPending());
                node.put("taskCompleted", c.taskCompleted());
                node.put("workloadPoints", c.workloadPoints());
                node.put("ruleScore", c.score());
            }
            AiPort.AiStructuredResponse response = aiPort.structured(new AiPort.AiStructuredRequest(
                    TraceContext.currentTraceId(), AiPort.InpatientAiScene.NURSE_TASK_ASSIGN, "1", input));
            JsonNode ranking = response == null || response.output() == null ? null : response.output().get("ranking");
            if (ranking == null || !ranking.isArray() || ranking.isEmpty()) {
                return new Recommendation("RULE", scored);
            }
            List<Candidate> ordered = new ArrayList<>();
            for (JsonNode node : ranking) {
                String nurseId = node.path("nurseId").asText("");
                scored.stream().filter(c -> c.nurseId().equals(nurseId)).findFirst().ifPresent(c -> {
                    String reason = node.path("reason").asText("");
                    List<String> reasons = new ArrayList<>(c.reasons());
                    if (!reason.isBlank()) {
                        reasons.add(0, reason);
                    }
                    ordered.add(new Candidate(c.nurseId(), c.nurseName(), c.taskPending(), c.taskCompleted(),
                            c.workloadPoints(), c.score(), reasons));
                });
            }
            scored.stream().filter(c -> ordered.stream().noneMatch(o -> o.nurseId().equals(c.nurseId())))
                    .forEach(ordered::add);
            return ordered.isEmpty() ? new Recommendation("RULE", scored) : new Recommendation("HYBRID", ordered);
        } catch (RuntimeException ex) {
            return new Recommendation("RULE", scored);
        }
    }
}
