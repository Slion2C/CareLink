package com.carelink.inpatient.infrastructure.integration.joint;

import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.domain.exception.InpatientException;
import com.carelink.inpatient.application.port.IdempotencyKeys;
import com.carelink.inpatient.application.port.LiExamPort;
import com.carelink.inpatient.infrastructure.security.ActorContext;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * 李组检查/检验 joint 适配器（LI-CAT-01/02、LI-EXAM-01~05、LI-AI-01）。
 *
 * <p>主数据 ID：Port 边界恒为沈组检查项目 ID，出站经 {@link LiMasterDataIdMapping}
 * 翻译为李组目录 ID（血常规 21 → 21、胸部CT平扫 35 → 35、腹部超声沈组 39 → 李组 36），目录/详情响应
 * 李组 ID 反查回沈组 ID；joint 目录只展示李组已映射项目（腹部超声保留不可开状态），
 * 未映射条目过滤；无对应项目（心电图/核磁共振/骨密度测定等）下单与
 * 执行推送时本地拦截，不发李组，防串检查。执行回调只带沈组分项 ID，无需反查。</p>
 */
@Component
@ConditionalOnProperty(name = "carelink.integration.mode", havingValue = "joint")
public class JointLiExamAdapter implements LiExamPort {

    private static final Logger log = LoggerFactory.getLogger(JointLiExamAdapter.class);

    private final LiInternalFeignClient li;
    private final LiExamGrantSigner grantSigner;

    @Autowired
    public JointLiExamAdapter(LiInternalFeignClient li, LiExamGrantSigner grantSigner) {
        this.li = li;
        this.grantSigner = grantSigner == null ? LiExamGrantSigner.disabled() : grantSigner;
    }

    /** 旧构造兼容（无 Grant 签发器，报告接口仅带检查 Bearer 凭据降级）。 */
    public JointLiExamAdapter(LiInternalFeignClient li) {
        this(li, LiExamGrantSigner.disabled());
    }

    @Override
    public PortPage<MedicalTechItem> listMedicalTechnologies(
            String techType,
            String keyword,
            Boolean enabled,
            Integer page,
            Integer size
    ) {
        String normalizedType = trimToNull(techType);
        if (normalizedType != null && !"CHECK".equals(normalizedType) && !"INSPECTION".equals(normalizedType)) {
            throw new DomainExceptions.ValidationException("techType 必须为 CHECK 或 INSPECTION");
        }
        if (page != null && page < 1) {
            throw new DomainExceptions.ValidationException("page 必须大于等于 1");
        }
        if (size != null && (size < 1 || size > 100)) {
            throw new DomainExceptions.ValidationException("size 必须在 1～100 之间");
        }
        PortPage<MedicalTechItem> catalogPage = externalCall(() -> {
            RemoteEnvelope<PortPage<MedicalTechItem>> envelope =
                    li.listMedicalTechnologies(normalizedType, trimToNull(keyword), enabled, page, size);
            return JointErrorMapper.unwrap(envelope.code(), envelope.message(), envelope.data());
        }, "检查项目目录");
        if (catalogPage == null) {
            return null;
        }
        List<MedicalTechItem> rawItems = catalogPage.items() == null
                ? List.of()
                : catalogPage.items().stream().filter(Objects::nonNull).toList();
        List<MedicalTechItem> items = rawItems.stream()
                // joint 目录只展示李组有的已映射项目，未映射条目过滤不展示
                .filter(item -> LiMasterDataIdMapping.examToShen(item.medicalTechnologyId()).isPresent())
                .map(JointLiExamAdapter::normalizeMedicalTechItem)
                .toList();
        long removed = rawItems.size() - items.size();
        long total = Math.max(items.size(), catalogPage.total() - removed);
        return new PortPage<>(items, catalogPage.page(), catalogPage.size(), total);
    }

    @Override
    public MedicalTechItem getMedicalTechnology(String medicalTechnologyId) {
        String liId = LiMasterDataIdMapping.examToLi(required(medicalTechnologyId, "检查项目编号"));
        MedicalTechItem item = externalCall(() -> {
            RemoteEnvelope<MedicalTechItem> envelope = li.getMedicalTechnology(liId);
            return JointErrorMapper.unwrap(envelope.code(), envelope.message(), envelope.data());
        }, "检查项目详情");
        return item == null ? null : normalizeMedicalTechItem(item);
    }

    // LI-CAT-01/02 宽容规范化：orderable/unavailableReason 缺失时 isOrderable() 按 enabled 回退
    // （启用即可开），不因李组按 07 文档未返回两字段而误判不可开；停用恒 DISABLED。
    private static MedicalTechItem normalizeMedicalTechItem(MedicalTechItem source) {
        // 李组目录 ID 反查回沈组 ID（腹部超声李组 36 → 沈组 39）；
        // 目录列表已过滤未映射条目，详情未映射 ID 保留原样，下单按沈组口径拦截，不会串检查。
        String shenId = LiMasterDataIdMapping.examToShen(source.medicalTechnologyId())
                .orElse(source.medicalTechnologyId());
        if (!source.enabled()) {
            return new MedicalTechItem(
                    shenId,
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
        if (source.enabled() && source.orderable() == null) {
            log.warn("LI-CAT 响应缺少 orderable 字段，已按 enabled 回退可开: techId={}", source.medicalTechnologyId());
        }
        if (source.isOrderable()) {
            return new MedicalTechItem(
                    shenId,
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
                shenId,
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
        required(request.examOrderId(), "检查申请单编号");
        required(request.examOrderNo(), "检查申请单号");
        required(request.registrationId(), "挂号单编号");
        required(request.patientId(), "患者编号");
        required(request.doctorId(), "医生编号");
        required(request.payOrderNo(), "缴费单号");
        String payStatus = required(request.payStatus(), "支付状态");
        if (!"PAID".equals(payStatus)) {
            throw new DomainExceptions.StateConflictException("仅已支付检查单可以推送执行");
        }
        if (request.items() == null || request.items().isEmpty()) {
            throw new DomainExceptions.ValidationException("检查执行推送明细不能为空");
        }
        java.util.Set<String> requestIds = new java.util.HashSet<>();
        List<ExamExecutionItem> liItems = new java.util.ArrayList<>();
        for (ExamExecutionItem item : request.items()) {
            if (item == null) {
                throw new DomainExceptions.ValidationException("检查执行推送明细不能包含空行");
            }
            required(item.examRequestId(), "检查分项编号");
            required(item.medicalTechnologyId(), "检查项目编号");
            String examType = required(item.examType(), "检查类型");
            if (!"CHECK".equals(examType) && !"INSPECTION".equals(examType)) {
                throw new DomainExceptions.ValidationException("检查类型必须为 CHECK 或 INSPECTION");
            }
            required(item.requestInfo(), "检查目的");
            required(item.itemName(), "检查项目名称");
            if (item.itemPrice() == null || item.itemPrice().signum() < 0) {
                throw new DomainExceptions.ValidationException("检查项目单价不能为空且不能为负");
            }
            if (item.quantity() == null || item.quantity().signum() <= 0) {
                throw new DomainExceptions.ValidationException("检查项目数量必须大于 0");
            }
            if (!requestIds.add(item.examRequestId().trim())) {
                throw new DomainExceptions.ValidationException(
                        "同一推送请求内 examRequestId 不得重复: " + item.examRequestId());
            }
            // 沈组项目 ID 翻译为李组目录 ID 后再推送；无对应项目在此拦截，
            // 已支付的历史单也不会把沈组 ID 发给李组串检查。
            liItems.add(new ExamExecutionItem(
                    item.examRequestId(),
                    LiMasterDataIdMapping.examToLi(item.medicalTechnologyId().trim()),
                    item.examType(),
                    item.requestInfo(),
                    item.itemName(),
                    item.itemPrice(),
                    item.quantity()));
        }
        ExamExecutionPushRequest liRequest = new ExamExecutionPushRequest(
                request.examOrderId(), request.examOrderNo(), request.registrationId(),
                request.patientId(), request.doctorId(), request.payOrderNo(),
                request.payStatus(), List.copyOf(liItems));
        return externalCall(() -> {
            RemoteEnvelope<ExamExecutionPushResult> envelope = li.pushExamExecution(idempotencyKey, liRequest);
            return JointErrorMapper.unwrap(envelope.code(), envelope.message(), envelope.data());
        }, "检查执行推送");
    }

    /**
     * LI-EXAM-05（07 文档）：请求 examRequestIds[]+reason，响应读 stoppedRequestIds/status
     * 并核对覆盖全部请求分项；兼容旧 cancelled 字段（判定见
     * {@link ExamExecutionCancelResult#isCancelledFor}）。未确认全停抛状态冲突，
     * 调用方据此不退款、不置取消。执行中/已完成时李组整体 409，经错误映射透传。
     */
    @Override
    public ExamExecutionCancelResult cancelExamExecution(
            String examOrderId,
            List<String> examRequestIds,
            String reason,
            String idempotencyKey
    ) {
        String id = required(examOrderId, "检查申请单编号");
        IdempotencyKeys.requireValid(idempotencyKey);
        ExamExecutionCancelRequest request = new ExamExecutionCancelRequest(examRequestIds, reason);
        if (request.examRequestIds().isEmpty()) {
            throw new DomainExceptions.ValidationException("停止检查执行必须传全部分项 examRequestIds");
        }
        return externalCall(() -> {
            RemoteEnvelope<ExamExecutionCancelResult> envelope =
                    li.cancelExamExecution(id, idempotencyKey, request);
            ExamExecutionCancelResult result =
                    JointErrorMapper.unwrap(envelope.code(), envelope.message(), envelope.data());
            if (result == null) {
                throw new DomainExceptions.ExternalServiceException("停止检查执行返回为空");
            }
            if (!result.isCancelledFor(request.examRequestIds())) {
                throw new DomainExceptions.StateConflictException(
                        "检查系统未确认停止全部检查分项: 请求 " + request.examRequestIds()
                                + "，已停 " + result.stoppedRequestIds()
                                + "，status=" + result.status());
            }
            return result;
        }, "检查执行撤销");
    }

    @Override
    public List<LiExamReport> listExamReports(String registrationId) {
        return listExamReports(registrationId, null);
    }

    @Override
    public List<LiExamReport> listExamReports(String registrationId, ExamReadContext context) {
        String regId = required(registrationId, "挂号单编号");
        String grant = signGrantIfAuthorized(context, regId, null, null);
        List<LiExamReport> result = externalCall(() -> {
            RemoteEnvelope<List<LiExamReport>> envelope = li.listExamReports(regId, grant);
            return JointErrorMapper.unwrap(envelope.code(), envelope.message(), envelope.data());
        }, "检查报告");
        return result == null ? List.of() : result.stream().filter(Objects::nonNull).toList();
    }

    @Override
    public List<LiLabResult> listLisResults(String registrationId) {
        return listLisResults(registrationId, null);
    }

    @Override
    public List<LiLabResult> listLisResults(String registrationId, ExamReadContext context) {
        String regId = required(registrationId, "挂号单编号");
        String grant = signGrantIfAuthorized(context, regId, null, null);
        List<LiLabResult> result = externalCall(() -> {
            RemoteEnvelope<List<LiLabResult>> envelope = li.listLisResults(regId, grant);
            return JointErrorMapper.unwrap(envelope.code(), envelope.message(), envelope.data());
        }, "检查系统检验结果");
        return result == null ? List.of() : result.stream().filter(Objects::nonNull).toList();
    }

    @Override
    // LI-EXAM-04：examState 同义词/未知枚举在 LiExamRequestResult 紧凑构造器内映射兼容，不崩。
    public LiExamRequestResult getExamRequestResult(String examRequestId) {
        return getExamRequestResult(examRequestId, null);
    }

    @Override
    public LiExamRequestResult getExamRequestResult(String examRequestId, ExamReadContext context) {
        String id = required(examRequestId, "检查分项编号");
        String grant = signGrantIfAuthorized(context, null, null, id);
        return externalCall(() -> {
            RemoteEnvelope<LiExamRequestResult> envelope = li.getExamRequestResult(id, grant);
            return JointErrorMapper.unwrap(envelope.code(), envelope.message(), envelope.data());
        }, "检查结果查询");
    }

    @Override
    // LI-AI-01：allergyStatus 同义词在 LiDiagnosisAdvice 紧凑构造器内映射到沈组三值。
    public LiDiagnosisAdvice getDiagnosisAdvice(String examOrderId) {
        return getDiagnosisAdvice(examOrderId, null);
    }

    @Override
    public LiDiagnosisAdvice getDiagnosisAdvice(String examOrderId, ExamReadContext context) {
        String id = required(examOrderId, "检查申请单编号");
        String grant = signGrantIfAuthorized(context, null, id, null);
        return externalCall(() -> {
            RemoteEnvelope<LiDiagnosisAdvice> envelope = li.getDiagnosisAdvice(id, grant);
            return JointErrorMapper.unwrap(envelope.code(), envelope.message(), envelope.data());
        }, "检查系统 AI 诊断建议");
    }

    /**
     * 签发前权限确认：上下文齐全（操作人 + 患者/挂号依据）、当前登录操作人与
     * 上下文操作人一致、且具备检查报告读取资格（临床医生/护士/质控，或内部
     * 检查 scope 的服务身份；患者与管理员无临床读取权）时才签发 RS256 Grant。
     * 任一条件无法确认则不签发并明确记录降级原因（不含令牌/密钥），报告调用
     * 仅带李组检查 Bearer 凭据，由李组决定是否放行。
     * 路径参数（挂号/检查单/分项）与上下文不一致时同样不签发，防串患者授权。
     */
    private String signGrantIfAuthorized(ExamReadContext context, String registrationId,
                                         String examOrderId, String examRequestId) {
        if (!grantSigner.isEnabled()) {
            log.warn("李组 Grant 私钥未配置（CARELINK_LI_GRANT_PRIVATE_KEY），报告接口不签发 X-CareLink-Grant，仅带检查 Bearer 凭据降级");
            return null;
        }
        if (context == null || isBlank(context.actorUserId())
                || (isBlank(context.patientId()) && isBlank(context.registrationId()))) {
            log.warn("检查报告读取上下文缺失（操作人/患者/挂号），不签发 X-CareLink-Grant，仅带检查 Bearer 凭据降级");
            return null;
        }
        if (mismatch(registrationId, context.registrationId())
                || mismatch(examOrderId, context.examOrderId())
                || mismatch(examRequestId, context.examRequestId())) {
            log.warn("检查报告读取上下文与请求参数不一致，不签发 X-CareLink-Grant，仅带检查 Bearer 凭据降级");
            return null;
        }
        AuthenticatedActor actor = ActorContext.currentActor().orElse(null);
        if (actor == null || isBlank(actor.userId())
                || !actor.userId().trim().equals(context.actorUserId().trim())
                || !canReadExamReports(actor)) {
            log.warn("检查报告操作人权限无法确认，不签发 X-CareLink-Grant，仅带检查 Bearer 凭据降级");
            return null;
        }
        ExamReadContext effective = new ExamReadContext(
                context.actorUserId().trim(),
                trimToNull(context.patientId()),
                firstNonBlank(context.registrationId(), registrationId),
                firstNonBlank(context.examOrderId(), examOrderId),
                firstNonBlank(context.examRequestId(), examRequestId));
        return grantSigner.sign(effective);
    }

    /** 与检查申请读取门禁同口径：临床医生/护士/护士长/质控可读；患者、管理员、药师不可；内部检查 scope 服务身份可读。 */
    private static boolean canReadExamReports(AuthenticatedActor actor) {
        if (!actor.isStaff() || actor.hasRole(RoleCode.PATIENT) || actor.hasRole(RoleCode.ADMIN)) {
            return false;
        }
        if (actor.hasScope("exam:read") || actor.hasScope("shen.exam:read")
                || actor.hasScope("shen.exam:write")) {
            return true;
        }
        return actor.roles().stream().anyMatch(role -> role.isClinicalDoctor()
                || role == RoleCode.NURSE || role == RoleCode.HEAD_NURSE
                || role == RoleCode.QC_OFFICER);
    }

    private static boolean mismatch(String pathValue, String contextValue) {
        return !isBlank(pathValue) && !isBlank(contextValue)
                && !pathValue.trim().equals(contextValue.trim());
    }

    private static String firstNonBlank(String first, String second) {
        return isBlank(first) ? trimToNull(second) : first.trim();
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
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

    private static <T> T externalCall(Supplier<T> action, String label) {
        try {
            return action.get();
        } catch (InpatientException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            throw new DomainExceptions.ExternalServiceException(label + "调用失败", ex);
        }
    }
}
