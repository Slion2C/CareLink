package com.carelink.inpatient.application.safety;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.carelink.inpatient.application.allergy.AllergyStatusText;
import com.carelink.inpatient.application.common.ClinicalIds;
import com.carelink.inpatient.application.common.NaturalOrder;
import com.carelink.inpatient.application.emr.EmrRecordOrdering;
import com.carelink.inpatient.application.safety.ClinicalSafetyModels.HandoverItem;
import com.carelink.inpatient.application.safety.ClinicalSafetyModels.HandoverReport;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.application.port.AiPort;
import com.carelink.inpatient.application.port.AiPort.AiStructuredRequest;
import com.carelink.inpatient.application.port.AiPort.AiStructuredResponse;
import com.carelink.inpatient.application.port.AiPort.InpatientAiScene;
import com.carelink.inpatient.application.port.PatientPort;
import com.carelink.inpatient.application.port.PatientPort.PatientAccessContext;
import com.carelink.inpatient.infrastructure.persistence.entity.BedEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.CriticalValueAlertEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrRecordEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.ExecutionTaskEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientEncounterEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.RoomEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.WardEntity;
import com.carelink.inpatient.application.port.BedRepository;
import com.carelink.inpatient.infrastructure.persistence.mapper.CriticalValueAlertMapper;
import com.carelink.inpatient.application.port.EmrRecordRepository;
import com.carelink.inpatient.infrastructure.persistence.mapper.ExecutionTaskMapper;
import com.carelink.inpatient.application.port.InpatientEncounterRepository;
import com.carelink.inpatient.infrastructure.persistence.mapper.RoomMapper;
import com.carelink.inpatient.application.port.WardRepository;
import com.carelink.inpatient.infrastructure.security.ActorContext;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.carelink.inpatient.infrastructure.security.TraceContext;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.apache.ibatis.session.SqlSession;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * 模块 L SBAR 交接班汇总（L-03）：只读汇总病区在院患者，AI 润色失败或空输出时平滑降级。
 */
@Service
public class HandoverService {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final Set<String> SHIFTS = Set.of("DAY", "EVENING", "NIGHT");
    private static final Set<String> PENDING_TASK_STATUSES = Set.of("PENDING", "ASSIGNED", "IN_PROGRESS", "DELAYED");

    private final WardRepository wardRepository;
    private com.carelink.inpatient.application.port.StaffPort staffPort;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setStaffPort(com.carelink.inpatient.application.port.StaffPort staffPort) {
        this.staffPort = staffPort;
    }
    private final InpatientEncounterRepository encounterRepository;
    private final BedRepository bedRepository;
    private final RoomMapper roomMapper;
    private final ExecutionTaskMapper taskMapper;
    private final CriticalValueAlertMapper alertMapper;
    private final EmrRecordRepository emrRecordRepository;
    private final PatientPort patientPort;
    private final AiPort aiPort;
    private final ObjectMapper objectMapper;
    private final SqlSession sqlSession;
    private final Clock clock;

    public HandoverService(
            WardRepository wardRepository,
            InpatientEncounterRepository encounterRepository,
            BedRepository bedRepository,
            RoomMapper roomMapper,
            ExecutionTaskMapper taskMapper,
            CriticalValueAlertMapper alertMapper,
            EmrRecordRepository emrRecordRepository,
            PatientPort patientPort,
            AiPort aiPort,
            ObjectMapper objectMapper,
            SqlSession sqlSession,
            Clock clock
    ) {
        this.wardRepository = wardRepository;
        this.encounterRepository = encounterRepository;
        this.bedRepository = bedRepository;
        this.roomMapper = roomMapper;
        this.taskMapper = taskMapper;
        this.alertMapper = alertMapper;
        this.emrRecordRepository = emrRecordRepository;
        this.patientPort = patientPort;
        this.aiPort = aiPort;
        this.objectMapper = objectMapper;
        this.sqlSession = sqlSession;
        this.clock = clock;
    }

    public HandoverReport report(String wardId, String shiftCode, String date) {
        AuthenticatedActor actor = ActorContext.requireRole(
                RoleCode.RESIDENT, RoleCode.ATTENDING, RoleCode.CHIEF,
                RoleCode.NURSE, RoleCode.HEAD_NURSE, RoleCode.QC_OFFICER);
        long wardKey = ClinicalIds.parseId(wardId, "病区编号");
        String shift = shiftOrCurrent(shiftCode);
        LocalDate day = dateOrToday(date);
        flush();
        WardEntity ward = wardRepository.selectById(wardKey);
        if (ward == null) {
            throw new DomainExceptions.ResourceNotFoundException("病区不存在");
        }
        List<InpatientEncounterEntity> encounters = encounterRepository.selectList(
                new LambdaQueryWrapper<InpatientEncounterEntity>()
                        .eq(InpatientEncounterEntity::getWardId, wardKey)
                        .in(InpatientEncounterEntity::getStatus, "IN_HOSPITAL", "PENDING_DISCHARGE")
                        .orderByAsc(InpatientEncounterEntity::getId));
        if (!com.carelink.inpatient.application.common.WardAccessGuard.canAccessLocalWard(actor, ward)) {
            // 病区未命中回落责任∪指派：交班只汇总本人责任/指派任务患者；
            // 护士长 wardIds 未下发时管理本地 ACTIVE 病区，汇总全病区（canAccessLocalWard 已放行）
            java.util.Set<Long> visible = new java.util.LinkedHashSet<>(
                    com.carelink.inpatient.application.emr.ClinicalAccess
                            .responsibleEncounterIds(actor, encounters, staffPort));
            Long selfNurse = com.carelink.inpatient.application.emr.ClinicalAccess
                    .resolveNurseId(actor, staffPort);
            if (selfNurse != null && taskMapper != null) {
                taskMapper.selectList(new LambdaQueryWrapper<ExecutionTaskEntity>()
                                .eq(ExecutionTaskEntity::getWardId, wardKey)
                                .eq(ExecutionTaskEntity::getAssignedNurseId, selfNurse)
                                .select(ExecutionTaskEntity::getEncounterId))
                        .forEach(task -> {
                            if (task.getEncounterId() != null) {
                                visible.add(task.getEncounterId());
                            }
                        });
            }
            if (visible.isEmpty()) {
                throw new DomainExceptions.AccessDeniedForResourceException("无权访问该病区");
            }
            encounters = encounters.stream()
                    .filter(e -> visible.contains(e.getId())).toList();
        }
        OffsetDateTime generatedAt = OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
        if (encounters.isEmpty()) {
            return new HandoverReport(Long.toString(wardKey), shift, generatedAt, 0, 0, List.of());
        }
        List<Long> encounterIds = encounters.stream().map(InpatientEncounterEntity::getId).toList();
        Map<Long, List<ExecutionTaskEntity>> tasksByEncounter = pendingTasks(wardKey, day, shift, encounterIds);
        Map<Long, List<CriticalValueAlertEntity>> alertsByEncounter = openAlerts(encounterIds);
        Map<Long, List<EmrRecordEntity>> returnedByEncounter = returnedRecords(encounterIds);
        Map<Long, String> bedCodes = bedCodes(encounters);
        Map<Long, String> isolationLevels = isolationLevels(encounters);
        Map<Long, String> patientNames = patientNames(encounters);
        List<ItemDraft> drafts = new ArrayList<>();
        for (InpatientEncounterEntity encounter : encounters) {
            drafts.add(buildDraft(
                    encounter,
                    // bedCodes 以床位 ID 为键，必须按 encounter.bedId 取（旧代码误用 encounterId，恒为空→全「床位待定」）
                    encounter.getBedId() == null ? null : bedCodes.get(encounter.getBedId()),
                    patientNames.get(encounter.getId()),
                    isolationLevels.get(encounter.getId()),
                    tasksByEncounter.getOrDefault(encounter.getId(), List.of()),
                    alertsByEncounter.getOrDefault(encounter.getId(), List.of()),
                    returnedByEncounter.getOrDefault(encounter.getId(), List.of())
            ));
        }
        // 交接排序：风险优先（未闭环危急值/危重 > 较重/高风险标记 > 其余），
        // 组内按床号自然序便于按床巡房交接，无床位沉底；AI 润色保持该序。
        drafts.sort(HandoverService::compareHandoverDrafts);
        List<HandoverItem> items = polishWithAi(shift, day, wardKey, drafts);
        int criticalCount = 0;
        for (HandoverItem item : items) {
            if (!item.alerts().isEmpty() || !item.highRiskFlags().isEmpty()) {
                criticalCount++;
            }
        }
        return new HandoverReport(
                Long.toString(wardKey),
                shift,
                generatedAt,
                items.size(),
                criticalCount,
                items
        );
    }

    /** 交接班患者排序权重：0 未闭环危急值或危重，1 较重或带高风险标记，2 其余。 */
    static int handoverRiskRank(ItemDraft draft) {
        if (!draft.item().alerts().isEmpty() || "CRITICAL".equals(draft.severity())) {
            return 0;
        }
        if ("SERIOUS".equals(draft.severity()) || !draft.item().highRiskFlags().isEmpty()) {
            return 1;
        }
        return 2;
    }

    static int compareHandoverDrafts(ItemDraft left, ItemDraft right) {
        int byRisk = Integer.compare(handoverRiskRank(left), handoverRiskRank(right));
        if (byRisk != 0) {
            return byRisk;
        }
        String bedLeft = left.item().bedCode();
        String bedRight = right.item().bedCode();
        boolean hasLeft = bedLeft != null && !bedLeft.isBlank();
        boolean hasRight = bedRight != null && !bedRight.isBlank();
        if (hasLeft != hasRight) {
            return hasLeft ? -1 : 1;
        }
        if (hasLeft) {
            int byBed = NaturalOrder.compare(bedLeft.trim(), bedRight.trim());
            if (byBed != 0) {
                return byBed;
            }
        }
        String noLeft = left.item().inpatientNo() == null ? "" : left.item().inpatientNo();
        String noRight = right.item().inpatientNo() == null ? "" : right.item().inpatientNo();
        int byNo = NaturalOrder.compare(noLeft, noRight);
        if (byNo != 0) {
            return byNo;
        }
        return String.valueOf(left.item().encounterId())
                .compareTo(String.valueOf(right.item().encounterId()));
    }

    private ItemDraft buildDraft(
            InpatientEncounterEntity encounter,
            String bedCode,
            String patientName,
            String isolationLevel,
            List<ExecutionTaskEntity> tasks,
            List<CriticalValueAlertEntity> alerts,
            List<EmrRecordEntity> returned
    ) {
        String allergyStatus;
        String allergyText;
        try {
            PatientPort.AllergyProfile profile = patientPort.getAllergies(
                    Long.toString(encounter.getPatientId()),
                    new PatientAccessContext(
                            PatientAccessContext.PURPOSE_INPATIENT_RECORD,
                            null,
                            Long.toString(encounter.getId()),
                            null
                    )
            );
            // D-07：SBAR 过敏结论统一经 AllergyStatusText.conclude 三态判定，
            // 未知状态码按未知待核实呈现，绝不透出英文状态码。
            AllergyStatusText.Conclusion conclusion = AllergyStatusText.conclude(
                    profile == null ? null : profile.allergyStatus(),
                    profile == null || profile.items() == null ? java.util.List.of()
                            : profile.items().stream()
                                    .filter(java.util.Objects::nonNull)
                                    .map(item -> new AllergyStatusText.Item(item.allergenName(), item.status()))
                                    .toList());
            allergyStatus = conclusion.statusCode();
            String pending = profile == null ? "" : pendingDetail(profile.items());
            allergyText = switch (conclusion.state()) {
                case VERIFIED_HAS_ALLERGY -> {
                    String detail = profile == null ? "" : allergyDetail(profile);
                    yield detail.isEmpty() ? "有过敏史（明细未返回）" : "有过敏史：" + detail;
                }
                case VERIFIED_NO_ALLERGY -> "无已知过敏";
                case UNKNOWN_PENDING -> pending.isEmpty()
                        ? "过敏史未知" : "过敏史未知（待核：" + pending + "）";
            };
        } catch (RuntimeException ex) {
            allergyStatus = "FETCH_FAILED";
            allergyText = "过敏史未获取";
        }
        String severity = encounter.getSeverity() == null || encounter.getSeverity().isBlank()
                ? "STABLE"
                : encounter.getSeverity();
        List<String> pendingTasks = tasks.stream()
                .map(task -> task.getTitle() == null || task.getTitle().isBlank()
                        ? (task.getTaskType() == null ? "护理任务" : task.getTaskType())
                        : task.getTitle())
                .toList();
        List<String> alertLines = new ArrayList<>();
        for (CriticalValueAlertEntity alert : alerts) {
            StringBuilder line = new StringBuilder()
                    .append("危急值[").append(alert.getStatus()).append("] ")
                    .append(nullToEmpty(alert.getItemName()))
                    .append(' ').append(nullToEmpty(alert.getValueText()));
            if (alert.getEscalated() != null && alert.getEscalated() != 0) {
                line.append("（已超时升级）");
            }
            alertLines.add(line.toString());
        }
        for (EmrRecordEntity record : returned) {
            alertLines.add("质控退回病历：" + (record.getTitle() == null
                    ? (record.getRecordNo() == null ? "病历" : record.getRecordNo())
                    : record.getTitle()));
        }
        List<String> flags = new ArrayList<>();
        if ("CRITICAL".equals(severity) || "SERIOUS".equals(severity)) {
            flags.add("病情等级:" + severity);
        }
        if ("UNKNOWN".equals(allergyStatus) || "FETCH_FAILED".equals(allergyStatus)) {
            flags.add(allergyText);
        } else if ("HAS_ALLERGY".equals(allergyStatus)) {
            flags.add("过敏史阳性");
        }
        if (isolationLevel != null && !isolationLevel.isBlank() && !"NONE".equals(isolationLevel)) {
            flags.add("隔离等级:" + isolationLevel);
        }
        String bedText = bedCode == null || bedCode.isBlank() ? "未分配床位" : bedCode + "床";
        String inpatientNo = encounter.getInpatientNo() == null ? "" : encounter.getInpatientNo();
        String nameText = patientName == null || patientName.isBlank() ? "姓名未记录" : patientName;
        String situation = "患者 " + nameText + "（" + bedText
                + (inpatientNo.isBlank() ? "" : "，住院号 " + inpatientNo)
                + "）当前在院，病情等级 " + severity + "，" + allergyText + "。";
        String background = "待完成护理任务 " + pendingTasks.size() + " 项，未闭环危急值 "
                + alerts.size() + " 条，质控退回病历 " + returned.size() + " 份。";
        String assessment = ("CRITICAL".equals(severity) || "SERIOUS".equals(severity))
                ? "病情较重或危重，需重点交接并密切观察。"
                : "当前病情相对平稳，仍需按护理级别动态评估。";
        StringBuilder recommendation = new StringBuilder();
        if (!alerts.isEmpty()) {
            recommendation.append("优先复核未闭环危急值并确认处置记录；");
        }
        if (!pendingTasks.isEmpty()) {
            recommendation.append("按计划完成当日待执行护理任务；");
        }
        if (!returned.isEmpty()) {
            recommendation.append("跟进质控退回病历的修订、补充与再提交；");
        }
        if ("UNKNOWN".equals(allergyStatus) || "FETCH_FAILED".equals(allergyStatus)) {
            recommendation.append("给药或治疗前必须核实过敏史；");
        } else if ("HAS_ALLERGY".equals(allergyStatus)) {
            recommendation.append("执行给药类操作前核对已知过敏史；");
        }
        if ("CRITICAL".equals(severity) || "SERIOUS".equals(severity)) {
            recommendation.append("加强病情观察与生命体征监测；");
        }
        if (recommendation.isEmpty()) {
            recommendation.append("继续常规观察并按需复评。");
        }
        return new ItemDraft(
                new HandoverItem(
                        Long.toString(encounter.getId()),
                        encounter.getInpatientNo(),
                        patientName,
                        bedCode,
                        situation,
                        background,
                        assessment,
                        recommendation.toString(),
                        flags,
                        pendingTasks,
                        alertLines
                ),
                severity,
                allergyStatus
        );
    }

    private List<HandoverItem> polishWithAi(
            String shift,
            LocalDate day,
            long wardId,
            List<ItemDraft> drafts
    ) {
        List<HandoverItem> deterministic = drafts.stream().map(ItemDraft::item).toList();
        try {
            ObjectNode input = buildAiInput(shift, day, wardId, deterministic);
            String traceId = TraceContext.currentTraceId();
            String requestId = traceId == null || traceId.isBlank()
                    ? "handover-" + UUID.randomUUID()
                    : traceId + "-handover";
            AiStructuredResponse response = aiPort.structured(new AiStructuredRequest(
                    requestId,
                    InpatientAiScene.HANDOVER_SUMMARY,
                    "1",
                    input
            ));
            if (response == null || response.output() == null || response.output().isNull()) {
                return deterministic;
            }
            JsonNode output = response.output();
            List<HandoverItem> polished = new ArrayList<>(deterministic);
            JsonNode aiItems = output.get("items");
            if (aiItems == null || !aiItems.isArray()) {
                // 顶层 summary/recommendation/draftText 是全局摘要，绝不覆写每位患者各自的确定性建议。
                return List.copyOf(polished);
            }
            for (JsonNode node : aiItems) {
                if (node == null || !node.isObject()) {
                    continue;
                }
                JsonNode encounterNode = node.get("encounterId");
                if (encounterNode == null || !encounterNode.isTextual()) {
                    continue;
                }
                String encounterId = encounterNode.asText().trim();
                if (encounterId.isEmpty()) {
                    continue;
                }
                int targetIndex = -1;
                for (int i = 0; i < polished.size(); i++) {
                    if (encounterId.equals(polished.get(i).encounterId())) {
                        targetIndex = i;
                        break;
                    }
                }
                if (targetIndex < 0) {
                    continue;
                }
                JsonNode recommendationNode = node.get("recommendation");
                if (recommendationNode == null || !recommendationNode.isTextual()) {
                    continue;
                }
                String recommendation = nonBlank(recommendationNode.asText());
                if (recommendation == null) {
                    continue;
                }
                polished.set(targetIndex, withRecommendation(polished.get(targetIndex), recommendation));
            }
            return List.copyOf(polished);
        } catch (RuntimeException ex) {
            return deterministic;
        }
    }

    private ObjectNode buildAiInput(String shift, LocalDate day, long wardId, List<HandoverItem> items) {
        ObjectNode root = objectMapper.createObjectNode();
        root.put("wardId", Long.toString(wardId));
        root.put("shiftCode", shift);
        root.put("date", day.toString());
        ArrayNode array = root.putArray("handoverItems");
        for (HandoverItem item : items) {
            ObjectNode node = array.addObject();
            node.put("encounterId", item.encounterId());
            node.put("bedCode", item.bedCode() == null ? "" : item.bedCode());
            node.put("situation", redactIdentifiers(item.situation(), item));
            node.put("background", redactIdentifiers(item.background(), item));
            node.put("assessment", redactIdentifiers(item.assessment(), item));
            node.put("recommendation", redactIdentifiers(item.recommendation(), item));
            ArrayNode flags = node.putArray("highRiskFlags");
            item.highRiskFlags().forEach(flag -> flags.add(redactIdentifiers(flag, item)));
            ArrayNode tasks = node.putArray("pendingTasks");
            item.pendingTasks().forEach(task -> tasks.add(redactIdentifiers(task, item)));
            ArrayNode alerts = node.putArray("alerts");
            item.alerts().forEach(alert -> alerts.add(redactIdentifiers(alert, item)));
        }
        return root;
    }

    /** 送给公共 AI 的脱敏 JSON 不携带患者姓名、证件号或住院号等可定位标识。 */
    private static String redactIdentifiers(String text, HandoverItem item) {
        String result = redactIdentifier(text, item.inpatientNo());
        return redactIdentifier(result, item.patientName());
    }

    private static String redactIdentifier(String text, String identifier) {
        if (text == null) {
            return "";
        }
        if (identifier == null || identifier.isBlank()) {
            return text;
        }
        return text.replace(identifier, "***");
    }

    private static HandoverItem withRecommendation(HandoverItem item, String recommendation) {
        String value = recommendation.length() > 1000 ? recommendation.substring(0, 1000) : recommendation;
        return new HandoverItem(
                item.encounterId(),
                item.inpatientNo(),
                item.patientName(),
                item.bedCode(),
                item.situation(),
                item.background(),
                item.assessment(),
                value,
                item.highRiskFlags(),
                item.pendingTasks(),
                item.alerts()
        );
    }

    private Map<Long, List<ExecutionTaskEntity>> pendingTasks(
            long wardId,
            LocalDate day,
            String shift,
            List<Long> encounterIds
    ) {
        LocalDateTime start = LocalDateTime.ofInstant(day.atStartOfDay(SHANGHAI).toInstant(), ZoneOffset.UTC);
        LocalDateTime end = LocalDateTime.ofInstant(day.plusDays(1).atStartOfDay(SHANGHAI).toInstant(), ZoneOffset.UTC);
        Set<Long> encounterSet = new HashSet<>(encounterIds);
        List<ExecutionTaskEntity> rows = taskMapper.selectList(new LambdaQueryWrapper<ExecutionTaskEntity>()
                .eq(ExecutionTaskEntity::getWardId, wardId)
                .ge(ExecutionTaskEntity::getPlannedAt, start)
                .lt(ExecutionTaskEntity::getPlannedAt, end)
                .eq(ExecutionTaskEntity::getShiftCode, shift)
                .in(ExecutionTaskEntity::getStatus, PENDING_TASK_STATUSES)
                .orderByAsc(ExecutionTaskEntity::getPlannedAt)
                .orderByAsc(ExecutionTaskEntity::getId));
        Map<Long, List<ExecutionTaskEntity>> grouped = new LinkedHashMap<>();
        for (ExecutionTaskEntity row : rows) {
            if (row.getEncounterId() != null && encounterSet.contains(row.getEncounterId())) {
                grouped.computeIfAbsent(row.getEncounterId(), ignored -> new ArrayList<>()).add(row);
            }
        }
        return grouped;
    }

    private Map<Long, List<CriticalValueAlertEntity>> openAlerts(List<Long> encounterIds) {
        // 交接班告警与危急值队列同序：升级/超时未签收在前，已签收沉底（分组内保持该序）。
        List<CriticalValueAlertEntity> rows = new ArrayList<>(alertMapper.selectList(
                new LambdaQueryWrapper<CriticalValueAlertEntity>()
                        .in(CriticalValueAlertEntity::getEncounterId, encounterIds)
                        .in(CriticalValueAlertEntity::getStatus, "UNACKED", "ACKED")));
        CriticalValueOrdering.sortQueue(rows, LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC));
        Map<Long, List<CriticalValueAlertEntity>> grouped = new LinkedHashMap<>();
        for (CriticalValueAlertEntity row : rows) {
            if (row.getEncounterId() != null) {
                grouped.computeIfAbsent(row.getEncounterId(), ignored -> new ArrayList<>()).add(row);
            }
        }
        return grouped;
    }

    private Map<Long, List<EmrRecordEntity>> returnedRecords(List<Long> encounterIds) {
        List<EmrRecordEntity> rows = emrRecordRepository.selectList(EmrRecordOrdering.applyOrder(
                new QueryWrapper<EmrRecordEntity>()
                        .in("encounter_id", encounterIds)
                        .eq("review_stage", "RETURNED_QC")));
        Map<Long, List<EmrRecordEntity>> grouped = new LinkedHashMap<>();
        for (EmrRecordEntity row : rows) {
            if (row.getEncounterId() != null) {
                grouped.computeIfAbsent(row.getEncounterId(), ignored -> new ArrayList<>()).add(row);
            }
        }
        return grouped;
    }

    private Map<Long, String> bedCodes(List<InpatientEncounterEntity> encounters) {
        Set<Long> bedIds = new HashSet<>();
        for (InpatientEncounterEntity encounter : encounters) {
            if (encounter.getBedId() != null) {
                bedIds.add(encounter.getBedId());
            }
        }
        if (bedIds.isEmpty()) {
            return Map.of();
        }
        Map<Long, String> result = new HashMap<>();
        for (BedEntity bed : bedRepository.selectList(new LambdaQueryWrapper<BedEntity>()
                .in(BedEntity::getId, bedIds))) {
            result.put(bed.getId(), bed.getBedNo());
        }
        return result;
    }

    /**
     * 按住院记录批量取患者姓名（COM-04 一次 Feign，与过敏查询同一访问上下文）；
     * 整批失败时逐个重试，单人失败不拖垮整份交接报告（姓名留空显示「姓名未记录」）。
     */
    private Map<Long, String> patientNames(List<InpatientEncounterEntity> encounters) {
        Map<Long, String> result = new HashMap<>();
        List<InpatientEncounterEntity> named = encounters.stream()
                .filter(encounter -> encounter.getPatientId() != null)
                .toList();
        if (named.isEmpty()) {
            return result;
        }
        Map<Long, Long> encounterByPatient = new LinkedHashMap<>();
        for (InpatientEncounterEntity encounter : named) {
            encounterByPatient.putIfAbsent(encounter.getPatientId(), encounter.getId());
        }
        List<PatientPort.PatientBatchItem> items = encounterByPatient.entrySet().stream()
                .map(entry -> new PatientPort.PatientBatchItem(
                        Long.toString(entry.getKey()), null, Long.toString(entry.getValue()), null))
                .toList();
        Map<Long, String> nameByPatient = new HashMap<>();
        try {
            List<PatientPort.PatientBasic> basics = patientPort.batchGetBasic(
                    PatientAccessContext.PURPOSE_INPATIENT_RECORD, items);
            if (basics != null) {
                for (PatientPort.PatientBasic basic : basics) {
                    if (basic != null && basic.patientId() != null
                            && basic.patientName() != null && !basic.patientName().isBlank()) {
                        try {
                            nameByPatient.put(Long.valueOf(basic.patientId().trim()), basic.patientName());
                        } catch (NumberFormatException ignored) {
                            // 非数字患者编号不入表。
                        }
                    }
                }
            }
        } catch (RuntimeException ignored) {
            // 落到逐个查询。
        }
        for (InpatientEncounterEntity encounter : named) {
            String name = nameByPatient.get(encounter.getPatientId());
            if (name == null && !nameByPatient.containsKey(encounter.getPatientId())) {
                try {
                    PatientPort.PatientBasic basic = patientPort.getPatientBasic(
                            Long.toString(encounter.getPatientId()),
                            new PatientAccessContext(
                                    PatientAccessContext.PURPOSE_INPATIENT_RECORD,
                                    null,
                                    Long.toString(encounter.getId()),
                                    null));
                    name = basic == null ? null : basic.patientName();
                } catch (RuntimeException ignored) {
                    name = null;
                }
            }
            if (name != null && !name.isBlank()) {
                result.put(encounter.getId(), name);
            }
        }
        return result;
    }

    private Map<Long, String> isolationLevels(List<InpatientEncounterEntity> encounters) {
        Set<Long> roomIds = new HashSet<>();
        for (InpatientEncounterEntity encounter : encounters) {
            if (encounter.getRoomId() != null) {
                roomIds.add(encounter.getRoomId());
            }
        }
        if (roomIds.isEmpty()) {
            return Map.of();
        }
        Map<Long, String> result = new HashMap<>();
        for (RoomEntity room : roomMapper.selectList(new LambdaQueryWrapper<RoomEntity>()
                .in(RoomEntity::getId, roomIds))) {
            result.put(room.getId(), room.getIsolationLevel());
        }
        return result;
    }

    private static String allergyDetail(PatientPort.AllergyProfile profile) {
        String confirmed = confirmedDetail(profile.items());
        String pending = pendingDetail(profile.items());
        if (confirmed.isEmpty()) {
            return pending.isEmpty() ? "" : "待核：" + pending;
        }
        if (pending.isEmpty()) {
            return confirmed;
        }
        return confirmed + "；待核：" + pending;
    }

    private static String confirmedDetail(List<PatientPort.AllergyItem> items) {
        return formatAllergyItems(items, true);
    }

    private static String pendingDetail(List<PatientPort.AllergyItem> items) {
        return formatAllergyItems(items, false);
    }

    private static String formatAllergyItems(List<PatientPort.AllergyItem> items, boolean confirmed) {
        if (items == null || items.isEmpty()) {
            return "";
        }
        List<String> parts = new ArrayList<>();
        for (PatientPort.AllergyItem item : items) {
            if (item == null || item.allergenName() == null || item.allergenName().isBlank()) {
                continue;
            }
            boolean matched = confirmed
                    ? AllergyStatusText.isConfirmed(item.status())
                    : AllergyStatusText.isPending(item.status());
            if (!matched) {
                continue;
            }
            String part = item.allergenName();
            if (item.reaction() != null && !item.reaction().isBlank()) {
                part += "(" + item.reaction() + ")";
            }
            parts.add(part);
        }
        return String.join("；", parts);
    }

    private String shiftOrCurrent(String raw) {
        if (raw != null && !raw.isBlank()) {
            String value = raw.trim();
            if (!SHIFTS.contains(value)) {
                throw new DomainExceptions.ValidationException("班次不在允许范围内");
            }
            return value;
        }
        int hour = clock.instant().atZone(SHANGHAI).getHour();
        if (hour >= 8 && hour <= 15) {
            return "DAY";
        }
        if (hour >= 16) {
            return "EVENING";
        }
        return "NIGHT";
    }

    private LocalDate dateOrToday(String raw) {
        if (raw == null || raw.isBlank()) {
            return LocalDate.ofInstant(clock.instant(), SHANGHAI);
        }
        try {
            return LocalDate.parse(raw.trim());
        } catch (DateTimeParseException ex) {
            throw new DomainExceptions.ValidationException("日期格式必须为 YYYY-MM-DD");
        }
    }

    private static String nonBlank(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    private void flush() {
        sqlSession.flushStatements();
        sqlSession.clearCache();
    }

    record ItemDraft(HandoverItem item, String severity, String allergyStatus) {
    }
}
