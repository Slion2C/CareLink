package com.carelink.inpatient.infrastructure.integration.joint;

import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.domain.exception.InpatientException;
import com.carelink.inpatient.infrastructure.integration.port.IdempotencyKeys;
import com.carelink.inpatient.infrastructure.integration.port.LiExamPort;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.function.Supplier;

@Component
@ConditionalOnProperty(name = "carelink.integration.mode", havingValue = "joint")
public class JointLiExamAdapter implements LiExamPort {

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
        }, "李组检查项目目录");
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
        }, "李组检查项目详情");
        return item == null ? null : normalizeMedicalTechItem(item);
    }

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
        }, "李组检查执行推送");
    }

    @Override
    public ExamExecutionCancelResult cancelExamExecution(String examOrderId, String reason, String idempotencyKey) {
        String id = required(examOrderId, "检查申请单编号");
        IdempotencyKeys.requireValid(idempotencyKey);
        return externalCall(() -> {
            RemoteEnvelope<ExamExecutionCancelResult> envelope =
                    li.cancelExamExecution(id, idempotencyKey, new ExamExecutionCancelRequest(reason));
            return JointErrorMapper.unwrap(envelope.code(), envelope.message(), envelope.data());
        }, "李组检查执行撤销");
    }

    @Override
    public List<LiExamReport> listExamReports(String registrationId) {
        String regId = required(registrationId, "挂号单编号");
        List<LiExamReport> result = externalCall(() -> {
            RemoteEnvelope<List<LiExamReport>> envelope = li.listExamReports(regId);
            return JointErrorMapper.unwrap(envelope.code(), envelope.message(), envelope.data());
        }, "李组检查报告");
        return result == null ? List.of() : List.copyOf(result);
    }

    @Override
    public List<LiLabResult> listLisResults(String registrationId) {
        String regId = required(registrationId, "挂号单编号");
        List<LiLabResult> result = externalCall(() -> {
            RemoteEnvelope<List<LiLabResult>> envelope = li.listLisResults(regId);
            return JointErrorMapper.unwrap(envelope.code(), envelope.message(), envelope.data());
        }, "李组检验结果");
        return result == null ? List.of() : List.copyOf(result);
    }

    @Override
    public LiExamRequestResult getExamRequestResult(String examRequestId) {
        String id = required(examRequestId, "检查分项编号");
        return externalCall(() -> {
            RemoteEnvelope<LiExamRequestResult> envelope = li.getExamRequestResult(id);
            return JointErrorMapper.unwrap(envelope.code(), envelope.message(), envelope.data());
        }, "李组检查结果查询");
    }

    @Override
    public LiDiagnosisAdvice getDiagnosisAdvice(String examOrderId) {
        String id = required(examOrderId, "检查申请单编号");
        return externalCall(() -> {
            RemoteEnvelope<LiDiagnosisAdvice> envelope = li.getDiagnosisAdvice(id);
            return JointErrorMapper.unwrap(envelope.code(), envelope.message(), envelope.data());
        }, "李组 AI 诊断建议");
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
