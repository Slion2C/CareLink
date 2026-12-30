package com.carelink.inpatient.infrastructure.integration.stub;

import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.application.port.IdempotencyKeys;
import com.carelink.inpatient.application.port.LiExamPort;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 李组检查/检验本地桩（local-stub）。数据均标明原型来源，不作为真实医技结果。
 */
@Component
@ConditionalOnProperty(name = "carelink.integration.mode", havingValue = "local-stub", matchIfMissing = true)
public class StubLiExamPort implements LiExamPort {

    private static final List<MedicalTechItem> TECHNOLOGIES = List.of(
            new MedicalTechItem("21", "血常规", "INSPECTION", new BigDecimal("25.00"), "LAB", "1001", true, true, null),
            new MedicalTechItem("35", "胸部CT", "CHECK", new BigDecimal("260.00"), "CT", "1001", true, true, null),
            new MedicalTechItem("36", "心电图", "CHECK", new BigDecimal("45.00"), "ECG", "1001", true, true, null),
            new MedicalTechItem("99", "停用项目", "CHECK", new BigDecimal("10.00"), "CT", "1001", false, false, "DISABLED")
    );

    private final Object lock = new Object();
    private final Map<String, MedicalTechItem> demoTechnologies = new LinkedHashMap<>();
    private final Map<String, OrderableOverride> orderableOverrides = new HashMap<>();
    private final Map<String, PushRecord> pushedByKey = new HashMap<>();
    private final Map<String, ExamRequestState> requests = new LinkedHashMap<>();
    private final Set<String> knownOrders = new HashSet<>();
    private final Map<String, ExamExecutionCancelResult> cancelledOrders = new HashMap<>();
    private final Set<String> cancelRejectedOrders = new HashSet<>();
    private final Set<String> failedAdviceOrders = new HashSet<>();
    private final Set<String> throwingAdviceOrders = new HashSet<>();

    @Override
    public PortPage<MedicalTechItem> listMedicalTechnologies(
            String techType,
            String keyword,
            Boolean enabled,
            Integer page,
            Integer size
    ) {
        int safePage = page == null ? 1 : page;
        int safeSize = size == null ? 20 : size;
        if (safePage < 1 || safeSize < 1 || safeSize > 100) {
            throw new DomainExceptions.ValidationException("分页参数必须为 page>=1、1<=size<=100");
        }
        String typeFilter = trimToNull(techType);
        String keywordFilter = trimToNull(keyword);
        synchronized (lock) {
            List<MedicalTechItem> matched = allTechnologies().stream()
                    .map(this::applyOverrideAndNormalize)
                    .filter(item -> typeFilter == null || typeFilter.equals(item.techType()))
                    .filter(item -> keywordFilter == null
                            || item.techName().contains(keywordFilter)
                            || item.medicalTechnologyId().contains(keywordFilter))
                    .filter(item -> enabled == null || item.enabled() == enabled)
                    .toList();
            int from = (safePage - 1) * safeSize;
            List<MedicalTechItem> items = from >= matched.size()
                    ? List.of()
                    : matched.subList(from, Math.min(from + safeSize, matched.size()));
            return new PortPage<>(items, safePage, safeSize, matched.size());
        }
    }

    @Override
    public MedicalTechItem getMedicalTechnology(String medicalTechnologyId) {
        String id = required(medicalTechnologyId, "检查项目编号");
        if ("999".equals(id)) {
            throw new DomainExceptions.ExternalServiceException("检查项目服务暂不可用");
        }
        synchronized (lock) {
            MedicalTechItem raw = allTechnologies().stream()
                    .filter(item -> item.medicalTechnologyId().equals(id))
                    .findFirst()
                    .orElseThrow(() -> new DomainExceptions.ResourceNotFoundException("检查项目不存在: " + id));
            return applyOverrideAndNormalize(raw);
        }
    }

    private List<MedicalTechItem> allTechnologies() {
        Map<String, MedicalTechItem> merged = new LinkedHashMap<>();
        for (MedicalTechItem item : TECHNOLOGIES) {
            merged.put(item.medicalTechnologyId(), item);
        }
        for (Map.Entry<String, MedicalTechItem> entry : demoTechnologies.entrySet()) {
            merged.put(entry.getKey(), entry.getValue());
        }
        return new ArrayList<>(merged.values());
    }

    private MedicalTechItem applyOverrideAndNormalize(MedicalTechItem raw) {
        MedicalTechItem source = raw;
        OrderableOverride override = orderableOverrides.get(raw.medicalTechnologyId());
        if (override != null) {
            source = new MedicalTechItem(
                    raw.medicalTechnologyId(),
                    raw.techName(),
                    raw.techType(),
                    raw.techPrice(),
                    raw.requiredEquipType(),
                    raw.departmentId(),
                    raw.enabled(),
                    override.orderable(),
                    override.unavailableReason()
            );
        }
        if (!source.enabled()) {
            return new MedicalTechItem(
                    source.medicalTechnologyId(),
                    source.techName(),
                    source.techType(),
                    source.techPrice(),
                    source.requiredEquipType(),
                    source.departmentId(),
                    false,
                    false,
                    "DISABLED"
            );
        }
        if (source.isOrderable()) {
            return new MedicalTechItem(
                    source.medicalTechnologyId(),
                    source.techName(),
                    source.techType(),
                    source.techPrice(),
                    source.requiredEquipType(),
                    source.departmentId(),
                    true,
                    true,
                    null
            );
        }
        String reason = source.effectiveUnavailableReason();
        if (reason == null || reason.isBlank()) {
            reason = "UNAVAILABLE";
        }
        return new MedicalTechItem(
                source.medicalTechnologyId(),
                source.techName(),
                source.techType(),
                source.techPrice(),
                source.requiredEquipType(),
                source.departmentId(),
                true,
                false,
                reason.trim().toUpperCase(Locale.ROOT)
        );
    }

    @Override
    public ExamExecutionPushResult pushExamExecution(ExamExecutionPushRequest request, String idempotencyKey) {
        if (request == null) {
            throw new DomainExceptions.ValidationException("检查执行推送请求不能为空");
        }
        IdempotencyKeys.requireValid(idempotencyKey);
        String orderId = required(request.examOrderId(), "检查申请单编号");
        if (!"PAID".equals(request.payStatus())) {
            throw new DomainExceptions.StateConflictException("仅已支付检查单可以推送执行");
        }
        if (request.items() == null || request.items().isEmpty()) {
            throw new DomainExceptions.ValidationException("检查执行推送明细不能为空");
        }
        List<ExamExecutionItem> items = List.copyOf(request.items());
        java.util.Set<String> requestIds = new HashSet<>();
        for (ExamExecutionItem item : items) {
            if (item == null) {
                throw new DomainExceptions.ValidationException("检查执行推送明细不能包含空行");
            }
            String requestId = required(item.examRequestId(), "检查分项编号");
            if (!requestIds.add(requestId)) {
                throw new DomainExceptions.ValidationException("同一推送请求内 examRequestId 不得重复: " + requestId);
            }
            validateItemAgainstCatalog(item);
        }
        synchronized (lock) {
            PushRecord existing = pushedByKey.get(idempotencyKey);
            if (existing != null) {
                if (!samePush(existing.request, request)) {
                    throw new DomainExceptions.IdempotencyConflictException("检查执行推送幂等键复用但请求体不一致");
                }
                return existing.result;
            }
            // 以 examRequestId 为幂等单元：先对全部明细做完整快照核对，任一冲突都在任何写入前失败。
            for (ExamExecutionItem item : items) {
                ExamRequestState state = requests.get(item.examRequestId());
                if (state != null && !sameSnapshot(state, request, item)) {
                    throw new DomainExceptions.IdempotencyConflictException(
                            "检查分项已接收但请求快照不一致: " + item.examRequestId());
                }
            }
            List<String> accepted = new ArrayList<>();
            for (ExamExecutionItem item : items) {
                accepted.add(item.examRequestId());
                requests.computeIfAbsent(item.examRequestId(), id -> new ExamRequestState(
                        item.examRequestId(),
                        orderId,
                        request.examOrderNo(),
                        request.registrationId(),
                        request.patientId(),
                        request.doctorId(),
                        request.payOrderNo(),
                        item.medicalTechnologyId(),
                        item.examType(),
                        item.requestInfo(),
                        item.itemName(),
                        item.itemPrice(),
                        item.quantity()
                ));
            }
            knownOrders.add(orderId);
            ExamExecutionPushResult result = new ExamExecutionPushResult(orderId, accepted);
            pushedByKey.put(idempotencyKey, new PushRecord(copyRequest(request, items), result));
            return result;
        }
    }

    private void validateItemAgainstCatalog(ExamExecutionItem item) {
        String techId = required(item.medicalTechnologyId(), "检查项目编号");
        String examType = required(item.examType(), "检查类型");
        MedicalTechItem tech;
        if ("999".equals(techId)) {
            throw new DomainExceptions.ExternalServiceException("检查项目服务暂不可用");
        }
        synchronized (lock) {
            tech = allTechnologies().stream()
                    .filter(candidate -> candidate.medicalTechnologyId().equals(techId))
                    .findFirst()
                    .orElseThrow(() -> new DomainExceptions.ResourceNotFoundException("检查项目不存在: " + techId));
        }
        // 已建单推送仅校验启用与类型；历史订单不因实时 orderable=false 被阻断。
        if (!tech.enabled()) {
            throw new DomainExceptions.ValidationException("检查项目已停用: " + techId);
        }
        if (!tech.techType().equals(examType)) {
            throw new DomainExceptions.ValidationException("检查类型与项目字典不一致: " + examType);
        }
    }

    private static boolean sameSnapshot(
            ExamRequestState state,
            ExamExecutionPushRequest request,
            ExamExecutionItem item
    ) {
        return Objects.equals(state.examOrderId, request.examOrderId())
                && Objects.equals(state.examOrderNo, request.examOrderNo())
                && Objects.equals(state.registrationId, request.registrationId())
                && Objects.equals(state.patientId, request.patientId())
                && Objects.equals(state.doctorId, request.doctorId())
                && Objects.equals(state.payOrderNo, request.payOrderNo())
                && Objects.equals(state.medicalTechnologyId, item.medicalTechnologyId())
                && Objects.equals(state.examType, item.examType())
                && Objects.equals(state.requestInfo, item.requestInfo())
                && Objects.equals(state.itemName, item.itemName())
                && sameDecimal(state.itemPrice, item.itemPrice())
                && sameDecimal(state.quantity, item.quantity());
    }

    /**
     * 桩行为边界：LI-EXAM-05 对未推送过的 examOrderId 在真实李组契约中应由李组返回 404/不产生记录；
     * 本 local-stub 为支持提前撤销演示，对任意非空 examOrderId 未执行时容忍确认停止并缓存幂等结果。
     * Stub 不代表真实契约语义，joint 模式必须走 JointLiExamAdapter。
     * 按 07 文档语义：传 examRequestIds 时仅停这些分项并回 stoppedRequestIds/status=STOPPED
     * （同时带旧 cancelled=true 兼容）；不传（旧三参入口）停该单全部分项。
     */
    @Override
    public ExamExecutionCancelResult cancelExamExecution(
            String examOrderId,
            List<String> examRequestIds,
            String reason,
            String idempotencyKey
    ) {
        String orderId = required(examOrderId, "检查申请单编号");
        IdempotencyKeys.requireValid(idempotencyKey);
        List<String> requestedIds = examRequestIds == null
                ? List.of()
                : examRequestIds.stream()
                        .filter(id -> id != null && !id.isBlank())
                        .map(String::trim)
                        .distinct()
                        .toList();
        synchronized (lock) {
            ExamExecutionCancelResult existing = cancelledOrders.get(orderId);
            if (existing != null) {
                // 已确认撤销的订单若后续又被推送执行，重复撤销仍应把新分项置为 CANCELLED，
                // 且 stoppedRequestIds 须覆盖本次请求的全部 ID。
                List<String> stopped = new ArrayList<>(existing.stoppedRequestIds());
                for (ExamRequestState state : requests.values()) {
                    if (orderId.equals(state.examOrderId) && !"DONE".equals(state.examState)
                            && (requestedIds.isEmpty() || requestedIds.contains(state.examRequestId))) {
                        state.examState = "CANCELLED";
                        if (!stopped.contains(state.examRequestId)) {
                            stopped.add(state.examRequestId);
                        }
                    }
                }
                for (String requestedId : requestedIds) {
                    if (!stopped.contains(requestedId)) {
                        stopped.add(requestedId);
                    }
                }
                ExamExecutionCancelResult merged = new ExamExecutionCancelResult(
                        orderId, true, stopped, "STOPPED", existing.message());
                cancelledOrders.put(orderId, merged);
                return merged;
            }
            boolean started = cancelRejectedOrders.contains(orderId)
                    || requests.values().stream().anyMatch(state -> orderId.equals(state.examOrderId)
                    && (requestedIds.isEmpty() || requestedIds.contains(state.examRequestId))
                    && ("EXECUTING".equals(state.examState) || "DONE".equals(state.examState)));
            if (started) {
                throw new DomainExceptions.StateConflictException("检查已开始执行或完成，不能撤销");
            }
            List<String> stopped = new ArrayList<>();
            for (ExamRequestState state : requests.values()) {
                if (orderId.equals(state.examOrderId)
                        && (requestedIds.isEmpty() || requestedIds.contains(state.examRequestId))) {
                    state.examState = "CANCELLED";
                    stopped.add(state.examRequestId);
                }
            }
            // 未推送过的分项（提前撤销演示）也确认停止，保证 stopped 覆盖全部请求 ID。
            for (String requestedId : requestedIds) {
                if (!stopped.contains(requestedId)) {
                    stopped.add(requestedId);
                }
            }
            ExamExecutionCancelResult result = new ExamExecutionCancelResult(
                    orderId, true, stopped, "STOPPED", "已撤销（原型来源：检查本地桩）");
            cancelledOrders.put(orderId, result);
            return result;
        }
    }

    @Override
    public List<LiExamReport> listExamReports(String registrationId) {
        String regId = required(registrationId, "挂号单编号");
        synchronized (lock) {
            return requests.values().stream()
                    .filter(state -> regId.equals(state.registrationId))
                    .filter(state -> "CHECK".equals(state.examType))
                    .filter(state -> "DONE".equals(state.examState))
                    .map(state -> new LiExamReport(
                            state.examRequestId,
                            state.examOrderId,
                            state.registrationId,
                            state.itemName,
                            state.examResult,
                            state.resultFileId,
                            state.finishTime
                    ))
                    .toList();
        }
    }

    @Override
    public List<LiLabResult> listLisResults(String registrationId) {
        String regId = required(registrationId, "挂号单编号");
        synchronized (lock) {
            return requests.values().stream()
                    .filter(state -> regId.equals(state.registrationId))
                    .filter(state -> "INSPECTION".equals(state.examType))
                    .filter(state -> "DONE".equals(state.examState))
                    .map(state -> new LiLabResult(
                            state.examRequestId,
                            state.examOrderId,
                            state.registrationId,
                            state.itemName,
                            state.examResult,
                            state.resultFileId,
                            state.finishTime
                    ))
                    .toList();
        }
    }

    @Override
    public LiExamRequestResult getExamRequestResult(String examRequestId) {
        String id = required(examRequestId, "检查分项编号");
        synchronized (lock) {
            ExamRequestState state = requests.get(id);
            if (state == null) {
                throw new DomainExceptions.ResourceNotFoundException("检查分项不存在: " + id);
            }
            boolean pending = !"DONE".equals(state.examState) && !"CANCELLED".equals(state.examState);
            return new LiExamRequestResult(
                    state.examRequestId,
                    state.examOrderId,
                    state.examType,
                    state.examState,
                    pending ? null : state.examResult,
                    pending ? null : state.resultFileId,
                    pending ? null : state.finishTime,
                    pending
            );
        }
    }

    /**
     * 桩行为边界：真实李组契约要求检查申请单全部项目 DONE 后才可生成 AI 诊断建议；
     * 本 local-stub 为支持前端/联调降级模拟，对任意非空 examOrderId 直接返回 READY/FAILED 原型建议，
     * 未校验是否全部 DONE，不作为真实契约语义依据（joint 模式必须走 JointLiExamAdapter）。
     */
    @Override
    public LiDiagnosisAdvice getDiagnosisAdvice(String examOrderId) {
        String orderId = required(examOrderId, "检查申请单编号");
        synchronized (lock) {
            if (throwingAdviceOrders.contains(orderId)) {
                throw new DomainExceptions.ExternalServiceException("模拟 LI-AI-01 运行时异常");
            }
            boolean failed = failedAdviceOrders.contains(orderId);
            return new LiDiagnosisAdvice(
                    "ADV-" + orderId,
                    orderId,
                    failed ? null : "请结合临床表现与检查结果综合判断（原型来源：检查系统 AI 诊断本地桩）",
                    failed ? null : "LI-STUB",
                    "UNKNOWN",
                    failed ? "FAILED" : "READY"
            );
        }
    }

    // ---- 测试辅助方法 ----

    public void reset() {
        synchronized (lock) {
            pushedByKey.clear();
            requests.clear();
            knownOrders.clear();
            cancelledOrders.clear();
            cancelRejectedOrders.clear();
            failedAdviceOrders.clear();
            throwingAdviceOrders.clear();
            orderableOverrides.clear();
        }
    }

    public void setOrderableOverride(String medicalTechnologyId, boolean orderable, String unavailableReason) {
        String id = required(medicalTechnologyId, "检查项目编号");
        synchronized (lock) {
            boolean exists = allTechnologies().stream()
                    .anyMatch(item -> item.medicalTechnologyId().equals(id));
            if (!exists) {
                throw new DomainExceptions.ResourceNotFoundException("检查项目不存在: " + id);
            }
            orderableOverrides.put(id, new OrderableOverride(orderable, unavailableReason));
        }
    }

    public void registerDemoTechnology(MedicalTechItem item) {
        if (item == null) {
            throw new DomainExceptions.ValidationException("演示检查项目不能为空");
        }
        String id = required(item.medicalTechnologyId(), "检查项目编号");
        synchronized (lock) {
            demoTechnologies.put(id, item);
        }
    }

    public void clearDemoTechnologies() {
        synchronized (lock) {
            demoTechnologies.clear();
        }
    }

    public void markExamExecuting(String examOrderId) {
        String orderId = required(examOrderId, "检查申请单编号");
        synchronized (lock) {
            for (ExamRequestState state : requests.values()) {
                if (orderId.equals(state.examOrderId) && !"DONE".equals(state.examState)
                        && !"CANCELLED".equals(state.examState)) {
                    state.examState = "EXECUTING";
                }
            }
        }
    }

    public void markExamCompleted(String examRequestId, String examResult, String resultFileId) {
        markExamCompleted(examRequestId, examResult, resultFileId, OffsetDateTime.now(ZoneOffset.UTC));
    }

    public void markExamCompleted(
            String examRequestId,
            String examResult,
            String resultFileId,
            OffsetDateTime finishTime
    ) {
        String id = required(examRequestId, "检查分项编号");
        synchronized (lock) {
            ExamRequestState state = requests.get(id);
            if (state == null) {
                throw new DomainExceptions.ResourceNotFoundException("检查分项不存在: " + id);
            }
            state.examState = "DONE";
            state.examResult = examResult;
            state.resultFileId = resultFileId;
            state.finishTime = finishTime == null ? OffsetDateTime.now(ZoneOffset.UTC) : finishTime;
        }
    }

    public void markCancelRejected(String examOrderId) {
        String orderId = required(examOrderId, "检查申请单编号");
        synchronized (lock) {
            cancelRejectedOrders.add(orderId);
        }
    }

    public void markDiagnosisAdviceFailed(String examOrderId) {
        String orderId = required(examOrderId, "检查申请单编号");
        synchronized (lock) {
            failedAdviceOrders.add(orderId);
        }
    }

    public void markDiagnosisAdviceThrows(String examOrderId) {
        String orderId = required(examOrderId, "检查申请单编号");
        synchronized (lock) {
            throwingAdviceOrders.add(orderId);
        }
    }

    public void clearDiagnosisAdviceOverride(String examOrderId) {
        String orderId = required(examOrderId, "检查申请单编号");
        synchronized (lock) {
            failedAdviceOrders.remove(orderId);
            throwingAdviceOrders.remove(orderId);
        }
    }

    private static ExamExecutionPushRequest copyRequest(
            ExamExecutionPushRequest source,
            List<ExamExecutionItem> items
    ) {
        return new ExamExecutionPushRequest(
                source.examOrderId(),
                source.examOrderNo(),
                source.registrationId(),
                source.patientId(),
                source.doctorId(),
                source.payOrderNo(),
                source.payStatus(),
                items
        );
    }

    private static boolean samePush(ExamExecutionPushRequest left, ExamExecutionPushRequest right) {
        if (!Objects.equals(left.examOrderId(), right.examOrderId())
                || !Objects.equals(left.examOrderNo(), right.examOrderNo())
                || !Objects.equals(left.registrationId(), right.registrationId())
                || !Objects.equals(left.patientId(), right.patientId())
                || !Objects.equals(left.doctorId(), right.doctorId())
                || !Objects.equals(left.payOrderNo(), right.payOrderNo())
                || !Objects.equals(left.payStatus(), right.payStatus())) {
            return false;
        }
        List<ExamExecutionItem> leftItems = left.items() == null ? List.of() : left.items();
        List<ExamExecutionItem> rightItems = right.items() == null ? List.of() : right.items();
        if (leftItems.size() != rightItems.size()) {
            return false;
        }
        for (int i = 0; i < leftItems.size(); i++) {
            ExamExecutionItem a = leftItems.get(i);
            ExamExecutionItem b = rightItems.get(i);
            if (a == null || b == null) {
                if (a != b) {
                    return false;
                }
                continue;
            }
            if (!Objects.equals(a.examRequestId(), b.examRequestId())
                    || !Objects.equals(a.medicalTechnologyId(), b.medicalTechnologyId())
                    || !Objects.equals(a.examType(), b.examType())
                    || !Objects.equals(a.requestInfo(), b.requestInfo())
                    || !Objects.equals(a.itemName(), b.itemName())
                    || !sameDecimal(a.itemPrice(), b.itemPrice())
                    || !sameDecimal(a.quantity(), b.quantity())) {
                return false;
            }
        }
        return true;
    }

    private static boolean sameDecimal(BigDecimal left, BigDecimal right) {
        if (left == null || right == null) {
            return left == right;
        }
        return left.compareTo(right) == 0;
    }

    private static String required(String raw, String label) {
        if (raw == null || raw.isBlank()) {
            throw new DomainExceptions.ValidationException(label + "不能为空");
        }
        return raw.trim();
    }

    private static String trimToNull(String raw) {
        return raw == null || raw.isBlank() ? null : raw.trim();
    }

    private record PushRecord(ExamExecutionPushRequest request, ExamExecutionPushResult result) {
    }

    private record OrderableOverride(boolean orderable, String unavailableReason) {
    }

    private static final class ExamRequestState {
        private final String examRequestId;
        private final String examOrderId;
        private final String examOrderNo;
        private final String registrationId;
        private final String patientId;
        private final String doctorId;
        private final String payOrderNo;
        private final String medicalTechnologyId;
        private final String examType;
        private final String requestInfo;
        private final String itemName;
        private final BigDecimal itemPrice;
        private final BigDecimal quantity;
        private String examState = "PAID";
        private String examResult;
        private String resultFileId;
        private OffsetDateTime finishTime;

        private ExamRequestState(
                String examRequestId,
                String examOrderId,
                String examOrderNo,
                String registrationId,
                String patientId,
                String doctorId,
                String payOrderNo,
                String medicalTechnologyId,
                String examType,
                String requestInfo,
                String itemName,
                BigDecimal itemPrice,
                BigDecimal quantity
        ) {
            this.examRequestId = examRequestId;
            this.examOrderId = examOrderId;
            this.examOrderNo = examOrderNo;
            this.registrationId = registrationId;
            this.patientId = patientId;
            this.doctorId = doctorId;
            this.payOrderNo = payOrderNo;
            this.medicalTechnologyId = medicalTechnologyId;
            this.examType = examType;
            this.requestInfo = requestInfo;
            this.itemName = itemName;
            this.itemPrice = itemPrice;
            this.quantity = quantity;
        }
    }
}
