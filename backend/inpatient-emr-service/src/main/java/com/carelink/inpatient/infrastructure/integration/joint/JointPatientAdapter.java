package com.carelink.inpatient.infrastructure.integration.joint;

import com.carelink.inpatient.application.allergy.LocalAllergyLookup;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.domain.exception.InpatientException;
import com.carelink.inpatient.infrastructure.integration.port.PatientPort;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.function.Supplier;

@Component
@ConditionalOnProperty(name = "carelink.integration.mode", havingValue = "joint")
public class JointPatientAdapter implements PatientPort {

    private final CommonInternalFeignClient common;
    private final LocalAllergyLookup localAllergies;

    public JointPatientAdapter(CommonInternalFeignClient common, LocalAllergyLookup localAllergies) {
        this.common = common;
        this.localAllergies = localAllergies;
    }

    @Override
    public PatientBasic getPatientBasic(String patientId, PatientAccessContext access) {
        access.validate();
        RemoteEnvelope<PatientBasic> envelope = common.getPatientBasic(
                patientId, access.purpose(), access.applicationId(), access.encounterId(), access.registrationId()
        );
        return JointErrorMapper.unwrap(envelope.code(), envelope.message(), envelope.data());
    }

    @Override
    public AccessCheckResult verifyAccess(String patientId, PatientAccessContext access) {
        access.validate();
        try {
            RemoteEnvelope<AccessCheckResult> envelope = common.verifyAccess(new CommonInternalFeignClient.PatientAccessRequest(
                    patientId, access.purpose(), access.applicationId(), access.encounterId(), access.registrationId()
            ));
            AccessCheckResult result = JointErrorMapper.unwrap(envelope.code(), envelope.message(), envelope.data());
            // 200+allowed=false 与 403 都按拒绝；patientId 缺失时回填请求值供调用方核对归属。
            return result.patientId() == null
                    ? new AccessCheckResult(result.allowed(), patientId, result.relationType())
                    : result;
        } catch (DomainExceptions.AccessDeniedForResourceException ex) {
            return new AccessCheckResult(false, patientId, null);
        }
    }

    @Override
    public List<PatientBasic> batchGetBasic(String purpose, List<PatientBatchItem> items) {
        RemoteEnvelope<CommonInternalFeignClient.PatientBatchData> envelope =
                common.batchPatients(new CommonInternalFeignClient.PatientBatchRequest(purpose, items));
        CommonInternalFeignClient.PatientBatchData data =
                JointErrorMapper.unwrap(envelope.code(), envelope.message(), envelope.data());
        return data.items() == null ? List.of() : List.copyOf(data.items());
    }

    @Override
    public AllergyProfile getAllergies(String patientId, PatientAccessContext access) {
        access.validate();
        String pid = positivePatientId(patientId);
        AccessCheckResult check = externalCall(() -> verifyAccess(pid, access), "患者访问校验");
        if (check == null || !check.allowed() || !pid.equals(check.patientId())) {
            throw new DomainExceptions.AccessDeniedForResourceException("无权查询患者过敏 " + pid);
        }
        AllergyProfile local = externalCall(() -> localAllergies.lookup(pid), "本地过敏史查询");
        return local == null ? new AllergyProfile("UNKNOWN", List.of()) : local;
    }

    @Override
    public SelfCheckResult verifySelf(String patientId, String userId) {
        String pid = positivePatientId(patientId);
        if (userId == null || userId.isBlank()) {
            throw new DomainExceptions.ValidationException("用户编号不能为空");
        }
        SelfCheckResult result;
        try {
            result = externalCall(() -> {
                RemoteEnvelope<SelfCheckResult> envelope = common.verifySelf(pid, userId.trim());
                return JointErrorMapper.unwrap(envelope.code(), envelope.message(), envelope.data());
            }, "患者本人关系校验");
        } catch (DomainExceptions.AccessDeniedForResourceException ex) {
            // COM-18 拒绝双兼容：403 与 200+isSelf=false 同义。
            return new SelfCheckResult(false);
        }
        if (result == null) {
            throw new DomainExceptions.ExternalServiceException("患者本人关系校验返回空数据");
        }
        return result;
    }

    private static String positivePatientId(String patientId) {
        if (patientId == null || patientId.isBlank()) {
            throw new DomainExceptions.ValidationException("患者编号不能为空");
        }
        String text = patientId.trim();
        try {
            long value = Long.parseLong(text);
            if (value <= 0) {
                throw new NumberFormatException("non-positive");
            }
            return text;
        } catch (NumberFormatException ex) {
            throw new DomainExceptions.ValidationException("患者编号必须为正整数");
        }
    }

    /**
     * 业务异常（由 JointErrorMapper 映射的 InpatientException）原样透传；
     * 非业务 Feign/传输/运行时异常统一 fail-closed 映射为 424/50010。
     */
    private static <T> T externalCall(Supplier<T> action, String label) {
        try {
            return action.get();
        } catch (InpatientException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            throw new DomainExceptions.ExternalServiceException(label + "失败", ex);
        }
    }
}
