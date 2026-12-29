package com.carelink.inpatient.application.bed;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.carelink.inpatient.application.bed.BedModels.AddBedOption;
import com.carelink.inpatient.application.bed.BedModels.TransferBedCandidate;
import com.carelink.inpatient.application.bed.BedModels.TransferDoctorCandidate;
import com.carelink.inpatient.application.bed.BedModels.TransferRecommendation;
import com.carelink.inpatient.application.bed.BedModels.TransferRecommendationRequest;
import com.carelink.inpatient.application.config.BedApprovalMarks;
import com.carelink.inpatient.application.common.ConfigJson;
import com.carelink.inpatient.application.doctor.DoctorAssignmentService;
import com.carelink.inpatient.application.doctor.DoctorModels.DoctorCandidate;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.config.BedProperties;
import com.carelink.inpatient.infrastructure.idempotency.IdempotencyGuard;
import com.carelink.inpatient.application.port.AiPort;
import com.carelink.inpatient.application.port.PatientPort;
import com.carelink.inpatient.application.port.PatientPort.PatientAccessContext;
import com.carelink.inpatient.infrastructure.persistence.entity.AiRecommendationEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.BedEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientApplicationEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientEncounterEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.RoomEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.RoomTypeEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.WardEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.AiRecommendationMapper;
import com.carelink.inpatient.application.port.BedRepository;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientApplicationMapper;
import com.carelink.inpatient.application.port.InpatientEncounterRepository;
import com.carelink.inpatient.infrastructure.persistence.mapper.RoomMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.RoomTypeMapper;
import com.carelink.inpatient.application.port.WardRepository;
import com.carelink.inpatient.infrastructure.security.ActorContext;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.apache.ibatis.session.SqlSession;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Phase 2（issue #21）跨病区调配推荐：规则候选 + 硬约束（性别/隔离/空床），
 * AI 只对候选排序并给出理由，失败降级 RULE 并以 engine 标注；只读不占床，
 * 仅写 ai_recommendation(BED_TRANSFER) 快照，调配执行仍走转床确认接口人工确认。
 */
@Service
public class TransferRecommendationService {

    static final String TYPE_BED_TRANSFER = "BED_TRANSFER";
    private static final Set<String> OCCUPANT_STATUS = Set.of("PRE_ADMISSION", "IN_HOSPITAL", "PENDING_DISCHARGE");
    private static final int MAX_CANDIDATES = 20;
    private static final int MAX_ADD_BED_OPTIONS = 20;

    private final InpatientEncounterRepository encounterRepository;
    private final InpatientApplicationMapper applicationMapper;
    private final WardRepository wardRepository;
    private com.carelink.inpatient.application.port.StaffPort staffPort;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setStaffPort(com.carelink.inpatient.application.port.StaffPort staffPort) {
        this.staffPort = staffPort;
    }
    private final RoomMapper roomMapper;
    private final BedRepository bedRepository;
    private final RoomTypeMapper roomTypeMapper;
    private final AiRecommendationMapper recommendationMapper;
    private final PatientPort patientPort;
    private final AiPort aiPort;
    private final DoctorAssignmentService doctorAssignmentService;
    private final IdempotencyGuard idempotencyGuard;
    private final ObjectMapper objectMapper;
    private final SqlSession sqlSession;
    private final Clock clock;
    private final TransactionTemplate transactionTemplate;
    private final BedProperties bedProperties;

    public TransferRecommendationService(
            InpatientEncounterRepository encounterRepository,
            InpatientApplicationMapper applicationMapper,
            WardRepository wardRepository,
            RoomMapper roomMapper,
            BedRepository bedRepository,
            RoomTypeMapper roomTypeMapper,
            AiRecommendationMapper recommendationMapper,
            PatientPort patientPort,
            AiPort aiPort,
            DoctorAssignmentService doctorAssignmentService,
            IdempotencyGuard idempotencyGuard,
            ObjectMapper objectMapper,
            SqlSession sqlSession,
            Clock clock,
            PlatformTransactionManager transactionManager,
            BedProperties bedProperties
    ) {
        this.encounterRepository = encounterRepository;
        this.applicationMapper = applicationMapper;
        this.wardRepository = wardRepository;
        this.roomMapper = roomMapper;
        this.bedRepository = bedRepository;
        this.roomTypeMapper = roomTypeMapper;
        this.recommendationMapper = recommendationMapper;
        this.patientPort = patientPort;
        this.aiPort = aiPort;
        this.doctorAssignmentService = doctorAssignmentService;
        this.idempotencyGuard = idempotencyGuard;
        this.objectMapper = objectMapper;
        this.sqlSession = sqlSession;
        this.clock = clock;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.bedProperties = bedProperties;
    }

    public TransferRecommendation recommend(
            String encounterId,
            String idempotencyKey,
            TransferRecommendationRequest command
    ) {
        AuthenticatedActor actor = ActorContext.requireRole(RoleCode.HEAD_NURSE, RoleCode.CHIEF);
        long id = requiredId(encounterId, "住院记录编号");
        TransferRecommendationRequest safe = command == null
                ? new TransferRecommendationRequest(null, null)
                : command;
        return idempotencyGuard.execute(actor.userId(), "BED-TRANSFER-REC:" + id, idempotencyKey,
                canonical(safe), () -> recommendInternal(actor, id, safe));
    }

    private TransferRecommendation recommendInternal(
            AuthenticatedActor actor,
            long encounterId,
            TransferRecommendationRequest request
    ) {
        InpatientEncounterEntity encounter = requireEncounter(encounterId);
        if (!"IN_HOSPITAL".equals(encounter.getStatus())) {
            throw new DomainExceptions.StateConflictException("只有在院记录可以生成调配推荐");
        }
        WardEntity currentWard = currentWard(encounter);
        assertCurrentWardScope(actor, encounter, currentWard);
        BigDecimal currentFee = dailyFeeOfBed(encounter.getBedId());
        boolean preferCost = Boolean.TRUE.equals(request.preferCostEfficient());

        List<Draft> drafts = scoreCandidates(encounter, currentWard, currentFee, preferCost);
        attachDoctorCandidates(encounter, drafts);
        Ranked ranked = rerankWithAi(encounter, drafts);
        List<TransferBedCandidate> candidates = ranked.candidates;
        List<AddBedOption> addBedOptions = Boolean.FALSE.equals(request.includeAddBed())
                ? List.of()
                : addBedOptions(encounter, currentWard);
        return write(() -> store(actor, encounter, request, currentWard, currentFee, ranked, candidates, addBedOptions));
    }

    private List<Draft> scoreCandidates(
            InpatientEncounterEntity encounter,
            WardEntity currentWard,
            BigDecimal currentFee,
            boolean preferCost
    ) {
        String gender = patientGender(encounter);
        InpatientApplicationEntity application = encounter.getApplicationId() == null
                ? null : applicationMapper.selectById(encounter.getApplicationId());
        boolean isolationRequired = application != null
                && application.getIsolationRequired() != null && application.getIsolationRequired() != 0;
        String isolationType = application == null ? null : application.getIsolationType();
        Map<Long, String> occupantGender = occupantGenderByRoom(encounter.getId());

        List<WardEntity> wards = wardRepository.selectList(new LambdaQueryWrapper<WardEntity>()
                .eq(WardEntity::getStatus, "ACTIVE"));
        Map<Long, WardEntity> wardById = new HashMap<>();
        for (WardEntity ward : wards) {
            wardById.put(ward.getId(), ward);
        }
        if (wardById.isEmpty()) {
            return List.of();
        }
        List<RoomEntity> rooms = roomMapper.selectList(new LambdaQueryWrapper<RoomEntity>()
                .in(RoomEntity::getWardId, wardById.keySet())
                .eq(RoomEntity::getStatus, "ACTIVE"));
        Map<Long, RoomEntity> roomById = new HashMap<>();
        for (RoomEntity room : rooms) {
            roomById.put(room.getId(), room);
        }
        if (roomById.isEmpty()) {
            return List.of();
        }
        List<BedEntity> beds = bedRepository.selectList(new LambdaQueryWrapper<BedEntity>()
                .in(BedEntity::getRoomId, roomById.keySet())
                .eq(BedEntity::getStatus, "AVAILABLE")
                .isNull(BedEntity::getArchivedAt));
        Map<Long, RoomTypeEntity> typeCache = new HashMap<>();
        List<Draft> drafts = new ArrayList<>();
        for (BedEntity bed : beds) {
            if (flag(bed.getLocked()) || Objects.equals(bed.getId(), encounter.getBedId())) {
                continue;
            }
            RoomEntity room = roomById.get(bed.getRoomId());
            WardEntity ward = room == null ? null : wardById.get(room.getWardId());
            if (room == null || ward == null) {
                continue;
            }
            if (!genderAllows(gender, room, occupantGender)) {
                continue;
            }
            if (isolationRequired && !isolationRoom(ward, room, isolationType)) {
                continue;
            }
            RoomTypeEntity type = room.getRoomTypeId() == null ? null
                    : typeCache.computeIfAbsent(room.getRoomTypeId(), roomTypeMapper::selectById);
            drafts.add(scoreOne(encounter, currentWard, currentFee, preferCost, bed, room, ward, type));
        }
        drafts.sort(Comparator.comparingInt((Draft draft) -> draft.score).reversed()
                .thenComparing(draft -> draft.bed.getBedNo(), Comparator.nullsLast(String::compareTo))
                .thenComparing(draft -> draft.bed.getId(), Comparator.nullsLast(Long::compareTo)));
        if (drafts.size() > MAX_CANDIDATES) {
            drafts = new ArrayList<>(drafts.subList(0, MAX_CANDIDATES));
        }
        int rank = 1;
        for (Draft draft : drafts) {
            draft.rank = rank++;
        }
        return drafts;
    }

    private Draft scoreOne(
            InpatientEncounterEntity encounter,
            WardEntity currentWard,
            BigDecimal currentFee,
            boolean preferCost,
            BedEntity bed,
            RoomEntity room,
            WardEntity ward,
            RoomTypeEntity type
    ) {
        Draft draft = new Draft(bed, room, ward, type);
        draft.sameDepartment = Objects.equals(ward.getDepartmentId(), encounter.getAdmittingDepartmentId());
        draft.sameWard = currentWard != null && Objects.equals(ward.getId(), currentWard.getId());
        // 候选日费按实际床位定价：加床优先其创建时 dailyFee 标记价，正式床/无标记回退房型标准价。
        draft.fee = BedModels.TemporaryBedFee.resolveDailyFee(
                flag(bed.getAddedBed()), bed.getRemark(), type == null ? null : type.getDailyFee());
        draft.delta = draft.fee == null || currentFee == null ? null
                : draft.fee.subtract(currentFee).setScale(2, RoundingMode.HALF_UP);
        draft.requiresChiefApproval = overflowBed(bed);
        if (draft.sameDepartment) {
            draft.score += 1000;
            draft.reasons.add("同科室");
        } else {
            draft.reasons.add("跨科室调配");
        }
        if (draft.sameWard) {
            draft.score += 200;
            draft.reasons.add("同病区");
        } else {
            draft.reasons.add("跨病区调配");
        }
        if (!flag(bed.getAddedBed())) {
            draft.score += 50;
            draft.reasons.add("优先非加床");
        } else {
            draft.reasons.add(draft.requiresChiefApproval ? "超上限加床需主任审批" : "临时加床");
        }
        if (draft.fee != null) {
            int fee = draft.fee.setScale(0, RoundingMode.HALF_UP).intValue();
            if (preferCost) {
                draft.score += Math.max(0, 500 - Math.min(fee, 500));
                draft.reasons.add("费用优先");
            } else {
                draft.score += Math.max(0, 100 - Math.min(fee, 1000) / 10);
            }
        }
        if (draft.delta != null) {
            int delta = draft.delta.setScale(0, RoundingMode.HALF_UP).intValue();
            draft.score += Math.max(-100, Math.min(100, -delta));
            if (delta < 0) {
                draft.reasons.add("日费用降低");
            } else if (delta > 0) {
                draft.reasons.add("日费用增加");
            } else {
                draft.reasons.add("日费用持平");
            }
        }
        return draft;
    }

    private void attachDoctorCandidates(InpatientEncounterEntity encounter, List<Draft> drafts) {
        Map<Long, List<TransferDoctorCandidate>> byDepartment = new HashMap<>();
        for (Draft draft : drafts) {
            Long departmentId = draft.ward.getDepartmentId();
            draft.doctorCandidates = departmentId == null ? List.of()
                    : byDepartment.computeIfAbsent(departmentId, dept -> doctorAssignmentService
                            .candidatesForDepartment(encounter, text(dept), 3)
                            .stream().map(TransferRecommendationService::toDoctorCandidate).toList());
        }
    }

    private static TransferDoctorCandidate toDoctorCandidate(DoctorCandidate candidate) {
        return new TransferDoctorCandidate(
                candidate.rank(),
                candidate.doctorId(),
                candidate.doctorName(),
                candidate.departmentId(),
                candidate.title(),
                candidate.specialtyMatch() == null ? List.of() : candidate.specialtyMatch(),
                candidate.activePatientCount() == null ? 0 : candidate.activePatientCount(),
                candidate.score(),
                candidate.reasons() == null ? List.of() : candidate.reasons()
        );
    }

    /**
     * AI 只排序/给理由：白名单校验 bedId，任何异常或空结果降级 RULE。
     * engine 如实标注排序来源：无候选 NONE（前端不显示排序来源/标无候选）；
     * AI 顺序与规则顺序不同才 HYBRID 并展示 AI 理由，顺序相同（智能排序无可观察增益）
     * 如实标 RULE 且不展示 AI 理由。分数始终为规则分，不因标注改变。
     */
    private Ranked rerankWithAi(InpatientEncounterEntity encounter, List<Draft> drafts) {
        List<TransferBedCandidate> ruleOrder = drafts.stream().map(Draft::toCandidate).toList();
        if (drafts.isEmpty()) {
            return new Ranked(ruleOrder, "NONE", null, null, new BigDecimal("0.000"));
        }
        try {
            ObjectNode input = objectMapper.createObjectNode();
            input.put("encounterId", text(encounter.getId()));
            input.put("recommendationType", TYPE_BED_TRANSFER);
            ObjectNode patient = input.putObject("patient");
            patient.put("diagnosisName", encounter.getAdmissionDiagnosisName());
            patient.put("diagnosisCode", encounter.getAdmissionDiagnosisCode());
            patient.put("severity", encounter.getSeverity());
            patient.put("insuranceType", encounter.getInsuranceType());
            var ids = input.putArray("candidateBedIds");
            var profiles = input.putArray("candidates");
            Set<String> allowed = new LinkedHashSet<>();
            for (Draft draft : drafts) {
                String bedId = text(draft.bed.getId());
                ids.add(bedId);
                allowed.add(bedId);
                ObjectNode profile = profiles.addObject();
                profile.put("bedId", bedId);
                profile.put("sameDepartment", draft.sameDepartment);
                profile.put("sameWard", draft.sameWard);
                profile.put("ruleScore", draft.score);
                if (draft.delta != null) {
                    profile.put("dailyFeeDelta", draft.delta);
                }
                if (draft.fee != null) {
                    profile.put("estimatedDailyFee", draft.fee);
                }
                profile.put("requiresChiefApproval", draft.requiresChiefApproval);
                if (!draft.doctorCandidates.isEmpty()) {
                    profile.put("doctorActivePatientCount", draft.doctorCandidates.get(0).activePatientCount());
                }
            }
            AiPort.AiStructuredResponse response = aiPort.structured(new AiPort.AiStructuredRequest(
                    "bed-transfer-" + encounter.getId() + "-" + clock.millis(),
                    AiPort.InpatientAiScene.PATHWAY_RECOMMEND,
                    "1",
                    input
            ));
            LinkedHashSet<String> known = new LinkedHashSet<>();
            Map<String, String> aiReasons = new HashMap<>();
            collectBedOrder(response == null ? null : response.output(), known, allowed, aiReasons);
            if (known.isEmpty()) {
                return new Ranked(ruleOrder, "RULE", null, null, new BigDecimal("0.550"));
            }
            Map<String, Draft> byId = new LinkedHashMap<>();
            for (Draft draft : drafts) {
                byId.put(text(draft.bed.getId()), draft);
            }
            List<Draft> ordered = new ArrayList<>();
            for (String bedId : known) {
                Draft draft = byId.remove(bedId);
                if (draft != null) {
                    ordered.add(draft);
                }
            }
            ordered.addAll(byId.values());
            String model = response == null ? null : clip(response.modelVersion(), 64);
            String prompt = response == null ? null : clip(response.promptVersion(), 32);
            List<String> ruleIds = drafts.stream().map(draft -> text(draft.bed.getId())).toList();
            List<String> orderedIds = ordered.stream().map(draft -> text(draft.bed.getId())).toList();
            if (orderedIds.equals(ruleIds)) {
                // AI 顺序与规则顺序完全一致：如实标规则排序，不展示 AI 理由（模型信息留痕审计）
                return new Ranked(ruleOrder, "RULE", model, prompt, new BigDecimal("0.550"));
            }
            for (Draft draft : ordered) {
                String reason = aiReasons.get(text(draft.bed.getId()));
                if (reason != null && !reason.isBlank()) {
                    draft.reasons.add("AI排序：" + clip(reason.trim(), 200));
                }
            }
            int rank = 1;
            for (Draft draft : ordered) {
                draft.rank = rank++;
            }
            return new Ranked(ordered.stream().map(Draft::toCandidate).toList(),
                    "HYBRID", model, prompt, new BigDecimal("0.800"));
        } catch (RuntimeException ex) {
            return new Ranked(ruleOrder, "RULE", null, null, new BigDecimal("0.550"));
        }
    }

    /** 宽容解析：递归收集对象中的 bedId 顺序及同对象 reason/explanation 文本；纯字符串数组亦可。 */
    private void collectBedOrder(JsonNode node, Set<String> into, Set<String> allowed, Map<String, String> reasons) {
        if (node == null || node.isNull()) {
            return;
        }
        if (node.isObject()) {
            JsonNode bedIdNode = node.get("bedId");
            if (bedIdNode != null && bedIdNode.isValueNode()) {
                String bedId = bedIdNode.asText();
                if (allowed.contains(bedId)) {
                    into.add(bedId);
                    for (String field : List.of("reason", "explanation", "rationale")) {
                        JsonNode reason = node.get(field);
                        if (reason != null && reason.isTextual() && !reason.asText().isBlank()) {
                            reasons.putIfAbsent(bedId, reason.asText());
                            break;
                        }
                    }
                }
            }
            node.fields().forEachRemaining(entry -> {
                if (!"bedId".equals(entry.getKey())) {
                    collectBedOrder(entry.getValue(), into, allowed, reasons);
                }
            });
        } else if (node.isArray()) {
            node.forEach(child -> {
                if (child.isTextual() && allowed.contains(child.asText())) {
                    into.add(child.asText());
                } else {
                    collectBedOrder(child, into, allowed, reasons);
                }
            });
        }
    }

    private List<AddBedOption> addBedOptions(InpatientEncounterEntity encounter, WardEntity currentWard) {
        Map<Long, WardEntity> wards = new LinkedHashMap<>();
        if (currentWard != null && "ACTIVE".equals(currentWard.getStatus())) {
            wards.put(currentWard.getId(), currentWard);
        }
        if (encounter.getAdmittingDepartmentId() != null) {
            List<WardEntity> sameDepartment = wardRepository.selectList(new LambdaQueryWrapper<WardEntity>()
                    .eq(WardEntity::getStatus, "ACTIVE")
                    .eq(WardEntity::getDepartmentId, encounter.getAdmittingDepartmentId())
                    .orderByAsc(WardEntity::getId));
            for (WardEntity ward : sameDepartment) {
                wards.putIfAbsent(ward.getId(), ward);
            }
        }
        if (wards.isEmpty()) {
            return List.of();
        }
        List<RoomEntity> rooms = roomMapper.selectList(new LambdaQueryWrapper<RoomEntity>()
                .in(RoomEntity::getWardId, wards.keySet())
                .eq(RoomEntity::getStatus, "ACTIVE")
                .orderByAsc(RoomEntity::getWardId)
                .orderByAsc(RoomEntity::getRoomNo));
        int limit = tempBedLimit();
        Map<Long, RoomTypeEntity> typeCache = new HashMap<>();
        Map<Long, Integer> counts = new HashMap<>();
        List<AddBedOption> options = new ArrayList<>();
        // 当前病区房间优先展示
        rooms.sort(Comparator.comparingInt(room ->
                currentWard != null && Objects.equals(room.getWardId(), currentWard.getId()) ? 0 : 1));
        for (RoomEntity room : rooms) {
            WardEntity ward = wards.get(room.getWardId());
            if (ward == null) {
                continue;
            }
            int count = counts.computeIfAbsent(ward.getId(), this::tempBedCount);
            boolean canAdd = count < limit;
            // 加床尚未创建、未单独定价：拟收日费按计费回退口径取该病房房型
            // 标准床日费，差价为 0；前端改填日费后差价提示随输入重算。
            RoomTypeEntity type = room.getRoomTypeId() == null ? null
                    : typeCache.computeIfAbsent(room.getRoomTypeId(), roomTypeMapper::selectById);
            BigDecimal standardDailyFee = type == null ? null : money(type.getDailyFee());
            BigDecimal estimatedDailyFee = BedModels.TemporaryBedFee.resolveDailyFee(
                    true, null, standardDailyFee);
            BigDecimal dailyFeeDelta = estimatedDailyFee == null || standardDailyFee == null ? null
                    : estimatedDailyFee.subtract(standardDailyFee).setScale(2, RoundingMode.HALF_UP);
            options.add(new AddBedOption(
                    text(ward.getId()),
                    ward.getWardName(),
                    text(ward.getDepartmentId()),
                    text(room.getId()),
                    room.getRoomNo(),
                    canAdd,
                    !canAdd,
                    canAdd
                            ? "病区临时加床未达上限（" + count + "/" + limit + "），护士长可加床"
                            : "病区临时加床已达上限（" + count + "/" + limit + "），继续加床需主任审批",
                    estimatedDailyFee,
                    standardDailyFee,
                    dailyFeeDelta
            ));
            if (options.size() >= MAX_ADD_BED_OPTIONS) {
                break;
            }
        }
        return List.copyOf(options);
    }

    private TransferRecommendation store(
            AuthenticatedActor actor,
            InpatientEncounterEntity encounter,
            TransferRecommendationRequest request,
            WardEntity currentWard,
            BigDecimal currentFee,
            Ranked ranked,
            List<TransferBedCandidate> candidates,
            List<AddBedOption> addBedOptions
    ) {
        sqlSession.clearCache();
        InpatientEncounterEntity fresh = requireEncounter(encounter.getId());
        if (!"IN_HOSPITAL".equals(fresh.getStatus())) {
            throw new DomainExceptions.StateConflictException("只有在院记录可以生成调配推荐");
        }
        LocalDateTime now = utcNow();
        Long actorId = actorId(actor);
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("encounterId", text(encounter.getId()));
        input.put("preferCostEfficient", Boolean.TRUE.equals(request.preferCostEfficient()));
        input.put("includeAddBed", !Boolean.FALSE.equals(request.includeAddBed()));
        AiRecommendationEntity entity = new AiRecommendationEntity();
        entity.setVersion(0);
        entity.setEncounterId(encounter.getId());
        entity.setRecommendationType(TYPE_BED_TRANSFER);
        entity.setStatus("GENERATED");
        entity.setEngine(ranked.engine);
        entity.setModelName(ranked.modelName);
        entity.setPromptVersion(ranked.promptVersion);
        entity.setInputSummaryJson(json(input));
        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("candidates", candidates);
        snapshot.put("addBedOptions", addBedOptions);
        entity.setCandidatesJson(json(snapshot));
        entity.setRecommendedJson(candidates.isEmpty() ? "{}" : json(candidates.get(0)));
        entity.setExplanation("跨病区调配推荐：规则硬约束筛选后排序（AI 仅排序/理由），未直接占用床位，执行需人工确认转床");
        entity.setExpiresAt(now.plusMinutes(30));
        entity.setConfidence(ranked.confidence);
        entity.setCreatedBy(actorId);
        entity.setUpdatedBy(actorId);
        recommendationMapper.insert(entity);
        sqlSession.clearCache();
        AiRecommendationEntity stored = recommendationMapper.selectById(entity.getId());
        AiRecommendationEntity shown = stored == null ? entity : stored;
        return new TransferRecommendation(
                text(shown.getId()),
                text(encounter.getId()),
                shown.getEngine(),
                currentWard == null ? text(encounter.getWardId()) : text(currentWard.getId()),
                currentWard == null ? null : currentWard.getWardName(),
                currentFee,
                candidates,
                addBedOptions,
                utc(shown.getExpiresAt()),
                utc(shown.getCreatedAt() == null ? now : shown.getCreatedAt())
        );
    }

    private WardEntity currentWard(InpatientEncounterEntity encounter) {
        Long wardId = encounter.getWardId();
        if (wardId == null && encounter.getBedId() != null) {
            BedEntity bed = bedRepository.selectById(encounter.getBedId());
            wardId = bed == null ? null : bed.getWardId();
        }
        return wardId == null ? null : wardRepository.selectById(wardId);
    }

    private void assertCurrentWardScope(
            AuthenticatedActor actor,
            InpatientEncounterEntity encounter,
            WardEntity currentWard
    ) {
        // 护士长 wardIds 未下发：管理本地 ACTIVE 病区（床位调配入口）
        if (currentWard != null && com.carelink.inpatient.application.emr.ClinicalAccess
                .canManageLocalWard(actor, currentWard.getStatus())) {
            return;
        }
        String wardCode = currentWard == null ? null : currentWard.getWardCode();
        com.carelink.inpatient.application.emr.ClinicalAccess.assertWardOrResponsible(
                actor, encounter, wardCode, staffPort, "无权为该病区患者生成调配推荐");
    }

    private BigDecimal dailyFeeOfBed(Long bedId) {
        if (bedId == null) {
            return null;
        }
        BedEntity bed = bedRepository.selectById(bedId);
        RoomEntity room = bed == null || bed.getRoomId() == null ? null : roomMapper.selectById(bed.getRoomId());
        RoomTypeEntity type = room == null || room.getRoomTypeId() == null
                ? null : roomTypeMapper.selectById(room.getRoomTypeId());
        // 当前日费同样按实际床位定价（当前住加床时取加床 dailyFee，而非房型标准价）。
        return BedModels.TemporaryBedFee.resolveDailyFee(
                bed != null && flag(bed.getAddedBed()),
                bed == null ? null : bed.getRemark(),
                type == null ? null : type.getDailyFee());
    }

    private Map<Long, String> occupantGenderByRoom(Long currentEncounterId) {
        List<BedEntity> occupied = bedRepository.selectList(new LambdaQueryWrapper<BedEntity>()
                .isNotNull(BedEntity::getCurrentEncounterId)
                .ne(currentEncounterId != null, BedEntity::getCurrentEncounterId, currentEncounterId));
        Map<Long, String> genders = new HashMap<>();
        Map<Long, String> patientGender = new HashMap<>();
        for (BedEntity bed : occupied) {
            InpatientEncounterEntity occupant = encounterRepository.selectById(bed.getCurrentEncounterId());
            if (occupant == null || !OCCUPANT_STATUS.contains(occupant.getStatus()) || bed.getRoomId() == null) {
                continue;
            }
            String gender = patientGender.computeIfAbsent(occupant.getPatientId(), id -> {
                PatientPort.PatientBasic basic = patientPort.getPatientBasic(
                        text(id),
                        new PatientAccessContext(PatientAccessContext.PURPOSE_INPATIENT_RECORD,
                                null, text(occupant.getId()), null));
                return basic == null ? null : basic.gender();
            });
            if (gender != null) {
                genders.putIfAbsent(bed.getRoomId(), gender);
            }
        }
        return genders;
    }

    private boolean genderAllows(String patientGender, RoomEntity room, Map<Long, String> occupantGender) {
        String restriction = room.getGenderRestriction();
        if ("M".equals(patientGender) && "FEMALE".equals(restriction)) {
            return false;
        }
        if ("F".equals(patientGender) && "MALE".equals(restriction)) {
            return false;
        }
        if (restriction != null && !"MIXED".equals(restriction)) {
            String occupant = occupantGender.get(room.getId());
            if (occupant != null && patientGender != null && !patientGender.equals(occupant)
                    && ("M".equals(patientGender) || "F".equals(patientGender))
                    && ("M".equals(occupant) || "F".equals(occupant))) {
                return false;
            }
        }
        return true;
    }

    private boolean isolationRoom(WardEntity ward, RoomEntity room, String isolationType) {
        if (ward == null || ward.getIsolationSupported() == null || ward.getIsolationSupported() == 0) {
            return false;
        }
        if (room.getIsolationLevel() == null || "NONE".equals(room.getIsolationLevel())) {
            return false;
        }
        return isolationType == null || isolationType.isBlank() || isolationType.equals(room.getIsolationLevel());
    }

    private boolean overflowBed(BedEntity bed) {
        if (!flag(bed.getAddedBed())) {
            return false;
        }
        return BedApprovalMarks.marked(bed.getRemark()) || tempBedCount(bed.getWardId()) > tempBedLimit();
    }

    private int tempBedCount(Long wardId) {
        if (wardId == null) {
            return 0;
        }
        Long count = bedRepository.selectCount(new LambdaQueryWrapper<BedEntity>()
                .eq(BedEntity::getWardId, wardId)
                .eq(BedEntity::getAddedBed, 1)
                .ne(BedEntity::getStatus, "DISABLED")
                .isNull(BedEntity::getArchivedAt));
        return count == null ? 0 : count.intValue();
    }

    private int tempBedLimit() {
        int configured = bedProperties == null ? 2 : bedProperties.getWardTempBedLimit();
        return Math.max(configured, 0);
    }

    private String patientGender(InpatientEncounterEntity encounter) {
        PatientPort.PatientBasic patient = patientPort.getPatientBasic(
                text(encounter.getPatientId()),
                new PatientAccessContext(PatientAccessContext.PURPOSE_INPATIENT_RECORD,
                        null, text(encounter.getId()), null));
        if (patient == null) {
            throw new DomainExceptions.ResourceNotFoundException("患者不存在");
        }
        return patient.gender();
    }

    private InpatientEncounterEntity requireEncounter(long id) {
        sqlSession.clearCache();
        InpatientEncounterEntity encounter = encounterRepository.selectById(id);
        if (encounter == null) {
            throw new DomainExceptions.ResourceNotFoundException("住院记录不存在");
        }
        return encounter;
    }

    private <T> T write(Supplier<T> action) {
        T result = transactionTemplate.execute(status -> action.get());
        if (result == null) {
            throw new IllegalStateException("写事务没有返回结果");
        }
        return result;
    }

    private String json(Object value) {
        JsonNode node = value == null ? objectMapper.createObjectNode() : objectMapper.valueToTree(value);
        String raw = ConfigJson.write(objectMapper, node);
        return raw == null || raw.isBlank() ? "{}" : raw;
    }

    private String canonical(Object body) {
        try {
            return objectMapper.writeValueAsString(body);
        } catch (JsonProcessingException ex) {
            throw new DomainExceptions.ValidationException("请求体无法序列化");
        }
    }

    private LocalDateTime utcNow() {
        return LocalDateTime.ofInstant(clock.instant().truncatedTo(ChronoUnit.MILLIS), ZoneOffset.UTC);
    }

    private static OffsetDateTime utc(LocalDateTime time) {
        return time == null ? null : time.atOffset(ZoneOffset.UTC);
    }

    private static String text(Long id) {
        return id == null ? null : Long.toString(id);
    }

    private static boolean flag(Integer value) {
        return value != null && value != 0;
    }

    private static BigDecimal money(BigDecimal value) {
        return value == null ? null : value.setScale(2, RoundingMode.HALF_UP);
    }

    private static String clip(String value, int max) {
        if (value == null || value.length() <= max) {
            return value;
        }
        return value.substring(0, max);
    }

    private static long requiredId(String raw, String label) {
        if (raw == null || raw.isBlank()) {
            throw new DomainExceptions.ValidationException(label + "不能为空");
        }
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException ex) {
            throw new DomainExceptions.ValidationException(label + "格式错误");
        }
    }

    private static Long actorId(AuthenticatedActor actor) {
        if (actor == null || actor.userId() == null) {
            return null;
        }
        try {
            return Long.valueOf(actor.userId());
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private record Ranked(
            List<TransferBedCandidate> candidates,
            String engine,
            String modelName,
            String promptVersion,
            BigDecimal confidence
    ) {
    }

    private final class Draft {
        private final BedEntity bed;
        private final RoomEntity room;
        private final WardEntity ward;
        private final RoomTypeEntity type;
        private int rank;
        private int score;
        private boolean sameDepartment;
        private boolean sameWard;
        private boolean requiresChiefApproval;
        private BigDecimal fee;
        private BigDecimal delta;
        private final List<String> reasons = new ArrayList<>();
        private List<TransferDoctorCandidate> doctorCandidates = List.of();

        private Draft(BedEntity bed, RoomEntity room, WardEntity ward, RoomTypeEntity type) {
            this.bed = bed;
            this.room = room;
            this.ward = ward;
            this.type = type;
        }

        private TransferBedCandidate toCandidate() {
            return new TransferBedCandidate(
                    rank,
                    text(bed.getId()),
                    bed.getBedNo(),
                    text(room.getId()),
                    room.getRoomNo(),
                    text(ward.getId()),
                    ward.getWardName(),
                    text(ward.getDepartmentId()),
                    sameDepartment,
                    sameWard,
                    type == null ? null : type.getTypeName(),
                    score,
                    List.copyOf(reasons),
                    fee,
                    delta,
                    requiresChiefApproval,
                    doctorCandidates
            );
        }
    }
}
