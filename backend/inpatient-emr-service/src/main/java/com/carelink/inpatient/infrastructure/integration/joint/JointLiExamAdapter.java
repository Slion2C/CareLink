package com.carelink.inpatient.infrastructure.integration.joint;

import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.domain.exception.InpatientException;
import com.carelink.inpatient.infrastructure.integration.port.IdempotencyKeys;
import com.carelink.inpatient.infrastructure.integration.port.LiExamPort;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.function.Supplier;

@Component
@ConditionalOnProperty(name = "carelink.integration.mode", havingValue = "joint")
public class JointLiExamAdapter implements LiExamPort {

    private static final Logger log = LoggerFactory.getLogger(JointLiExamAdapter.class);

    private final LiInternalFeignClient li;

    public JointLiExamAdapter(LiInternalFeignClient li) {
        this.li = li;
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
        List<MedicalTechItem> items = catalogPage.items() == null
                ? List.of()
                : catalogPage.items().stream()
                        .filter(Objects::nonNull)
                        .map(JointLiExamAdapter::normalizeMedicalTechItem)
                        .toList();
        return new PortPage<>(items, catalogPage.page(), catalogPage.size(), catalogPage.total());
    }

    @Override
    public MedicalTechItem getMedicalTechnology(String medicalTechnologyId) {
        String id = required(medicalTechnologyId, "检查项目编号");
        MedicalTechItem item = externalCall(() -> {
            RemoteEnvelope<MedicalTechItem> envelope = li.getMedicalTechnology(id);
            return JointErrorMapper.unwrap(envelope.code(), envelope.message(), envelope.data());
        }, "检查项目详情");
        return item == null ? null : normalizeMedicalTechItem(item);
    }

    // LI-CAT-01/02 宽容规范化：orderable/unavailableReason 缺失时 isOrderable() 按 enabled 回退
    // （启用即可开），不因李组按 07 文档未返回两字段而误判不可开；停用恒 DISABLED。
    private static MedicalTechItem normalizeMedicalTechItem(MedicalTechItem source) {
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
        if (source.enabled() && source.orderable() == null) {
            log.warn("LI-CAT 响应缺少 orderable 字段，已按 enabled 回退可开: techId={}", source.medicalTechnologyId());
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
        }
        return externalCall(() -> {
            RemoteEnvelope<ExamExecutionPushResult> envelope = li.pushExamExecution(idempotencyKey, request);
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
        String regId = required(registrationId, "挂号单编号");
        List<LiExamReport> result = externalCall(() -> {
            RemoteEnvelope<List<LiExamReport>> envelope = li.listExamReports(regId);
            return JointErrorMapper.unwrap(envelope.code(), envelope.message(), envelope.data());
        }, "检查报告");
        return result == null ? List.of() : result.stream().filter(Objects::nonNull).toList();
    }

    @Override
    public List<LiLabResult> listLisResults(String registrationId) {
        String regId = required(registrationId, "挂号单编号");
        List<LiLabResult> result = externalCall(() -> {
            RemoteEnvelope<List<LiLabResult>> envelope = li.listLisResults(regId);
            return JointErrorMapper.unwrap(envelope.code(), envelope.message(), envelope.data());
        }, "检查系统检验结果");
        return result == null ? List.of() : result.stream().filter(Objects::nonNull).toList();
    }

    @Override
    // LI-EXAM-04：examState 同义词/未知枚举在 LiExamRequestResult 紧凑构造器内映射兼容，不崩。
    public LiExamRequestResult getExamRequestResult(String examRequestId) {
        String id = required(examRequestId, "检查分项编号");
        return externalCall(() -> {
            RemoteEnvelope<LiExamRequestResult> envelope = li.getExamRequestResult(id);
            return JointErrorMapper.unwrap(envelope.code(), envelope.message(), envelope.data());
        }, "检查结果查询");
    }

    @Override
    // LI-AI-01：allergyStatus 同义词在 LiDiagnosisAdvice 紧凑构造器内映射到沈组三值。
    public LiDiagnosisAdvice getDiagnosisAdvice(String examOrderId) {
        String id = required(examOrderId, "检查申请单编号");
        return externalCall(() -> {
            RemoteEnvelope<LiDiagnosisAdvice> envelope = li.getDiagnosisAdvice(id);
            return JointErrorMapper.unwrap(envelope.code(), envelope.message(), envelope.data());
        }, "检查系统 AI 诊断建议");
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
