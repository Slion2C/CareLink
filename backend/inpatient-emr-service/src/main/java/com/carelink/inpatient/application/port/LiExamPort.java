package com.carelink.inpatient.application.port;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

/**
 * 李组检查/检验与 AI 诊断防腐层，对接 /internal/li/v1 的 8 个接口：
 * LI-CAT-01/02、LI-EXAM-01～05、LI-AI-01。
 *
 * <p>宽容解析原则（沈组侧适配，李组零改动）：07 文档未定义/未冻结的字段与枚举，
 * 缺失或出现同义词/未知值时不崩，按安全侧回退或映射到沈组规范值（见各记录注释）。
 * 未知字段一律忽略，李组新增字段不影响沈组反序列化。</p>
 */
public interface LiExamPort {

    PortPage<MedicalTechItem> listMedicalTechnologies(
            String techType,
            String keyword,
            Boolean enabled,
            Integer page,
            Integer size
    );

    MedicalTechItem getMedicalTechnology(String medicalTechnologyId);

    ExamExecutionPushResult pushExamExecution(ExamExecutionPushRequest request, String idempotencyKey);

    /**
     * LI-EXAM-05 停止检查执行（按 07 文档）：请求携带全部分项 {@code examRequestIds[]} + reason，
     * 响应以 {@code stoppedRequestIds/status=STOPPED} 为准并核对覆盖全部请求 ID；
     * 兼容旧响应 {@code cancelled:boolean}（见 {@link ExamExecutionCancelResult#isCancelledFor}）。
     */
    ExamExecutionCancelResult cancelExamExecution(
            String examOrderId,
            List<String> examRequestIds,
            String reason,
            String idempotencyKey
    );

    /**
     * 旧三参兼容入口（无分项 ID）：仅 local-stub 演示容忍（停该单全部分项）；
     * joint 模式按 07 文档要求 examRequestIds 非空，将本地校验拒绝。
     * 新代码必须用四参版本传全部分项 ID。
     */
    @Deprecated
    default ExamExecutionCancelResult cancelExamExecution(String examOrderId, String reason, String idempotencyKey) {
        return cancelExamExecution(examOrderId, List.of(), reason, idempotencyKey);
    }

    List<LiExamReport> listExamReports(String registrationId);

    List<LiLabResult> listLisResults(String registrationId);

    LiExamRequestResult getExamRequestResult(String examRequestId);

    LiDiagnosisAdvice getDiagnosisAdvice(String examOrderId);

    /**
     * 带读取上下文的报告类入口（LI-EXAM-02/03/04、LI-AI-01）：joint 模式据此
     * 在操作人权限确认后签发 RS256 X-CareLink-Grant（aud=carelink-li、
     * scope=exam:read）；上下文缺失或权限无法确认时不签发，仅带检查 Bearer
     * 凭据降级调用。默认实现忽略上下文（local-stub 不签发），新代码必须用
     * 本组入口传全操作人/患者/挂号上下文，不得再用只传 ID 的旧入口读报告。
     */
    default List<LiExamReport> listExamReports(String registrationId, ExamReadContext context) {
        return listExamReports(registrationId);
    }

    default List<LiLabResult> listLisResults(String registrationId, ExamReadContext context) {
        return listLisResults(registrationId);
    }

    default LiExamRequestResult getExamRequestResult(String examRequestId, ExamReadContext context) {
        return getExamRequestResult(examRequestId);
    }

    default LiDiagnosisAdvice getDiagnosisAdvice(String examOrderId, ExamReadContext context) {
        return getDiagnosisAdvice(examOrderId);
    }

    /**
     * 检查报告读取上下文：操作人（Grant sub）+ 患者/挂号依据 + 可选检查单/分项。
     * patientId 与 registrationId 至少其一非空才可签发；两者齐全时 Grant 同时携带。
     */
    record ExamReadContext(
            String actorUserId,
            String patientId,
            String registrationId,
            String examOrderId,
            String examRequestId
    ) {
        public static ExamReadContext of(String actorUserId, String patientId, String registrationId) {
            return new ExamReadContext(actorUserId, patientId, registrationId, null, null);
        }

        public ExamReadContext withExamOrderId(String orderId) {
            return new ExamReadContext(actorUserId, patientId, registrationId, orderId, examRequestId);
        }

        public ExamReadContext withExamRequestId(String requestId) {
            return new ExamReadContext(actorUserId, patientId, registrationId, examOrderId, requestId);
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record PortPage<T>(List<T> items, int page, int size, long total) {
        public PortPage {
            items = items == null
                    ? List.of()
                    : items.stream().filter(Objects::nonNull).toList();
        }
    }

    /**
     * LI-CAT-01/02 检查项目。07 文档 7 字段无 {@code orderable/unavailableReason}，两字段可空且缺失容错：
     * orderable 缺失时按 enabled 回退（启用且无不可用原因即可开），unavailableReason 缺失/空白归 null、
     * 非空时 trim 大写；仅在 orderable=false 或带原因时才判不可开。见 {@link #isOrderable()}。
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    record MedicalTechItem(
            String medicalTechnologyId,
            String techName,
            String techType,
            BigDecimal techPrice,
            String requiredEquipType,
            String departmentId,
            boolean enabled,
            Boolean orderable,
            String unavailableReason
    ) {
        public MedicalTechItem {
            unavailableReason = unavailableReason == null || unavailableReason.isBlank()
                    ? null
                    : unavailableReason.trim().toUpperCase(Locale.ROOT);
        }

        /** 旧 7 参兼容：未显式提供 orderable 时按 enabled 回退，停用项统一标记 DISABLED。 */
        public MedicalTechItem(
                String medicalTechnologyId,
                String techName,
                String techType,
                BigDecimal techPrice,
                String requiredEquipType,
                String departmentId,
                boolean enabled
        ) {
            this(
                    medicalTechnologyId,
                    techName,
                    techType,
                    techPrice,
                    requiredEquipType,
                    departmentId,
                    enabled,
                    enabled,
                    enabled ? null : "DISABLED"
            );
        }

        /**
         * 是否可开单。orderable/unavailableReason 缺失（李组按 07 文档返回）时回退到 enabled：
         * 启用即可开；orderable 明确给出时以其为准；仅有 unavailableReason 时判不可开。
         */
        public boolean isOrderable() {
            if (!enabled) {
                return false;
            }
            if (orderable != null) {
                return orderable;
            }
            return unavailableReason == null;
        }

        public String effectiveUnavailableReason() {
            if (!enabled) {
                return "DISABLED";
            }
            if (isOrderable()) {
                return null;
            }
            return unavailableReason == null ? "UNAVAILABLE" : unavailableReason;
        }
    }

    record ExamExecutionItem(
            String examRequestId,
            String medicalTechnologyId,
            String examType,
            String requestInfo,
            String itemName,
            BigDecimal itemPrice,
            BigDecimal quantity
    ) {
    }

    record ExamExecutionPushRequest(
            String examOrderId,
            String examOrderNo,
            String registrationId,
            String patientId,
            String doctorId,
            String payOrderNo,
            String payStatus,
            List<ExamExecutionItem> items
    ) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record ExamExecutionPushResult(String examOrderId, List<String> acceptedRequestIds) {
        public ExamExecutionPushResult {
            acceptedRequestIds = acceptedRequestIds == null
                    ? List.of()
                    : acceptedRequestIds.stream().filter(Objects::nonNull).toList();
        }
    }

    /** LI-EXAM-05 请求（07 文档）：examRequestIds[] 为该单全部分项 ID，reason 为停止原因。 */
    record ExamExecutionCancelRequest(List<String> examRequestIds, String reason) {
        public ExamExecutionCancelRequest {
            examRequestIds = examRequestIds == null
                    ? List.of()
                    : examRequestIds.stream()
                            .filter(id -> id != null && !id.isBlank())
                            .map(String::trim)
                            .distinct()
                            .toList();
        }

        /** 旧单参兼容（仅 reason）；新代码须传 examRequestIds。 */
        public ExamExecutionCancelRequest(String reason) {
            this(List.of(), reason);
        }
    }

    /**
     * LI-EXAM-05 响应。07 文档为 {@code {stoppedRequestIds[], status=STOPPED}}；
     * 兼容旧 {@code {cancelled:boolean, message}}。字段均可空，判定请用
     * {@link #isCancelledFor(Collection)} 核对覆盖全部请求分项，不要只看单个字段。
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    record ExamExecutionCancelResult(
            String examOrderId,
            Boolean cancelled,
            List<String> stoppedRequestIds,
            String status,
            String message
    ) {
        public ExamExecutionCancelResult {
            stoppedRequestIds = stoppedRequestIds == null
                    ? List.of()
                    : stoppedRequestIds.stream()
                            .filter(id -> id != null && !id.isBlank())
                            .map(String::trim)
                            .distinct()
                            .toList();
            status = status == null || status.isBlank()
                    ? null
                    : status.trim().toUpperCase(Locale.ROOT);
        }

        /** 旧三参兼容构造（cancelled + message）。 */
        public ExamExecutionCancelResult(String examOrderId, boolean cancelled, String message) {
            this(examOrderId, cancelled, List.of(), cancelled ? "STOPPED" : null, message);
        }

        /**
         * 是否确认已停止全部请求分项（退款前门禁，宁严勿松）：
         * <ul>
         *   <li>stoppedRequestIds 非空：必须覆盖全部请求 ID（部分覆盖判未确认，哪怕 status=STOPPED）；</li>
         *   <li>stoppedRequestIds 缺失/为空：兼容旧 cancelled=true，或 status=STOPPED/CANCELLED
         *       且 cancelled 未明确为 false，视为整单已停；</li>
         *   <li>其余（全缺失、cancelled=false、未知 status）判未确认。</li>
         * </ul>
         * 请求 ID 为空（旧三参入口）时退化为整单判定。
         */
        public boolean isCancelledFor(Collection<String> requestedIds) {
            Set<String> requested = new LinkedHashSet<>();
            if (requestedIds != null) {
                for (String id : requestedIds) {
                    if (id != null && !id.isBlank()) {
                        requested.add(id.trim());
                    }
                }
            }
            if (!stoppedRequestIds.isEmpty()) {
                return stoppedRequestIds.containsAll(requested);
            }
            if (Boolean.TRUE.equals(cancelled)) {
                return true;
            }
            return ("STOPPED".equals(status) || "CANCELLED".equals(status) || "CANCELED".equals(status))
                    && !Boolean.FALSE.equals(cancelled);
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record LiExamReport(
            String examRequestId,
            String examOrderId,
            String registrationId,
            String itemName,
            String examResult,
            String resultFileId,
            OffsetDateTime finishTime
    ) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record LiLabResult(
            String examRequestId,
            String examOrderId,
            String registrationId,
            String itemName,
            String examResult,
            String resultFileId,
            OffsetDateTime finishTime
    ) {
    }

    /**
     * LI-EXAM-04 分项结果。examState 枚举 07 文档未冻结，宽容映射到沈组规范值
     * （PAID/CHECKED_IN/ASSIGNED/EXECUTING/DONE/CANCELLED），同义词见 {@link #normalizeExamState}；
     * 未知值 trim 大写原样透传不崩。pending 可空：缺失时按状态推导（DONE/CANCELLED 为 false，
     * 其余 true）；终态强制 pending=false，避免与状态矛盾。规范化后 pending 恒非空。
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    record LiExamRequestResult(
            String examRequestId,
            String examOrderId,
            String examType,
            String examState,
            String examResult,
            String resultFileId,
            OffsetDateTime finishTime,
            Boolean pending
    ) {
        public LiExamRequestResult {
            examState = normalizeExamState(examState);
            boolean terminal = "DONE".equals(examState) || "CANCELLED".equals(examState);
            if (terminal) {
                pending = Boolean.FALSE;
            } else if (pending == null) {
                pending = Boolean.TRUE;
            }
        }

        public boolean isPending() {
            return Boolean.TRUE.equals(pending);
        }

        /** examState 同义词映射；未知枚举原样（大写）透传，空白归 null。 */
        static String normalizeExamState(String raw) {
            if (raw == null || raw.isBlank()) {
                return null;
            }
            return switch (raw.trim().toUpperCase(Locale.ROOT)) {
                case "COMPLETED", "COMPLETE", "FINISHED", "FINISH", "REPORTED", "RESULT_READY" -> "DONE";
                case "IN_PROGRESS", "PROCESSING", "RUNNING", "STARTED", "EXAMINING" -> "EXECUTING";
                case "CANCELED", "STOPPED", "VOID", "VOIDED", "REVOKED" -> "CANCELLED";
                case "WAITING", "PENDING", "QUEUED", "UNEXECUTED", "NOT_STARTED", "CREATED" -> "PAID";
                case "CHECKIN", "SIGNED_IN" -> "CHECKED_IN";
                case "ALLOCATED", "SCHEDULED" -> "ASSIGNED";
                default -> raw.trim().toUpperCase(Locale.ROOT);
            };
        }
    }

    /**
     * LI-AI-01 AI 诊断建议。allergyStatus 宽容映射到沈组三值
     * （UNKNOWN/NONE_KNOWN/HAS_ALLERGY）：同义词见 {@link #normalizeAllergyStatus}；
     * 缺失/无法识别一律归 UNKNOWN，绝不把未知显示为无过敏。status 同义词归 READY/FAILED，
     * 未知值大写透传（调用方只认 READY，其余按失败降级）。
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    record LiDiagnosisAdvice(
            String adviceId,
            String examOrderId,
            String diagnosisAdvice,
            String evidence,
            String allergyStatus,
            String status
    ) {
        public LiDiagnosisAdvice {
            allergyStatus = normalizeAllergyStatus(allergyStatus);
            status = normalizeAdviceStatus(status);
        }

        static String normalizeAllergyStatus(String raw) {
            if (raw == null || raw.isBlank()) {
                return "UNKNOWN";
            }
            return switch (raw.trim().toUpperCase(Locale.ROOT)) {
                case "NONE_KNOWN", "NO_ALLERGY", "NO_ALLERGIES", "NO_KNOWN_ALLERGY", "NONE", "NEGATIVE" ->
                        "NONE_KNOWN";
                case "HAS_ALLERGY", "HAS_ALLERGIES", "ALLERGIC", "POSITIVE", "HAS_ALLERGY_HISTORY" ->
                        "HAS_ALLERGY";
                default -> "UNKNOWN";
            };
        }

        static String normalizeAdviceStatus(String raw) {
            if (raw == null || raw.isBlank()) {
                return null;
            }
            return switch (raw.trim().toUpperCase(Locale.ROOT)) {
                case "SUCCESS", "SUCCEEDED", "COMPLETED", "DONE", "OK" -> "READY";
                case "ERROR", "FAIL", "FAILURE" -> "FAILED";
                default -> raw.trim().toUpperCase(Locale.ROOT);
            };
        }
    }
}
