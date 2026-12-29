package com.carelink.inpatient.infrastructure.integration.joint;

import com.carelink.inpatient.application.port.LocalAllergyLookupPort;
import com.carelink.inpatient.application.port.LocalInpatientAccessPort;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.domain.exception.InpatientException;
import com.carelink.inpatient.application.port.PatientPort;
import com.carelink.inpatient.infrastructure.security.ActorContext;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.function.Supplier;

@Component
@ConditionalOnProperty(name = "carelink.integration.mode", havingValue = "joint")
public class JointPatientAdapter implements PatientPort {

    private final CommonInternalFeignClient common;
    private final LocalAllergyLookupPort localAllergies;
    private final ShenInpatientGrantSigner grantSigner;
    private final LocalInpatientAccessPort localInpatientAccess;

    @Autowired
    public JointPatientAdapter(CommonInternalFeignClient common, LocalAllergyLookupPort localAllergies,
                               ShenInpatientGrantSigner grantSigner,
                               LocalInpatientAccessPort localInpatientAccess) {
        this.common = common;
        this.localAllergies = localAllergies;
        this.grantSigner = grantSigner;
        this.localInpatientAccess = localInpatientAccess;
    }

    public JointPatientAdapter(CommonInternalFeignClient common, LocalAllergyLookupPort localAllergies,
                               ShenInpatientGrantSigner grantSigner) {
        this(common, localAllergies, grantSigner, null);
    }

    public JointPatientAdapter(CommonInternalFeignClient common, LocalAllergyLookupPort localAllergies) {
        this(common, localAllergies, null, null);
    }

    @Override
    public PatientBasic getPatientBasic(String patientId, PatientAccessContext access) {
        access.validate();
        String grant = signGrantSingle(patientId, access);
        try {
            RemoteEnvelope<PatientBasic> envelope = common.getPatientBasic(
                    patientId, access.purpose(), access.applicationId(), access.encounterId(), access.registrationId(), grant
            );
            return JointErrorMapper.unwrap(envelope.code(), envelope.message(), envelope.data());
        } catch (DomainExceptions.AccessDeniedForResourceException
                 | DomainExceptions.ResourceNotFoundException ex) {
            // 余组未同步本地住院患者时基本信息 403/404：责任医生/护士与管理员/质控
            // 凭本地住院记录回落占位（姓名未记录，不冒充真实主数据），与过敏回落同口径；
            // 非责任人及其余用途仍拒绝。否则 AI 生成仅为收集脱敏姓名即被 403 挡死。
            if (canReadLocalInpatientAllergy(patientId, access)) {
                return new PatientBasic(patientId, null, null, "UNKNOWN", null, null, null, null);
            }
            throw ex;
        }
    }

    @Override
    public AccessCheckResult verifyAccess(String patientId, PatientAccessContext access) {
        access.validate();
        String grant = signGrantSingle(patientId, access);
        try {
            CommonInternalFeignClient.PatientAccessRequest request = new CommonInternalFeignClient.PatientAccessRequest(
                    patientId, access.purpose(), access.applicationId(), access.encounterId(), access.registrationId()
            );
            RemoteEnvelope<AccessCheckResult> envelope = grant == null
                    ? common.verifyAccess(request)
                    : common.verifyAccess(request, grant);
            AccessCheckResult result = JointErrorMapper.unwrap(envelope.code(), envelope.message(), envelope.data());
            // 200+allowed=false 与 403 都按拒绝；patientId 缺失时回填请求值供调用方核对归属。
            return result.patientId() == null
                    ? new AccessCheckResult(result.allowed(), patientId, result.relationType())
                    : result;
        } catch (DomainExceptions.AccessDeniedForResourceException
                 | DomainExceptions.ResourceNotFoundException ex) {
            // 余组未同步本地患者时可能 403 或 404，均归一为拒绝，本地责任关系再回落判定。
            return new AccessCheckResult(false, patientId, null);
        }
    }

    @Override
    public List<PatientBasic> batchGetBasic(String purpose, List<PatientBatchItem> items) {
        String grant = signGrantBatch(purpose, items);
        CommonInternalFeignClient.PatientBatchRequest request =
                new CommonInternalFeignClient.PatientBatchRequest(purpose, items);
        RemoteEnvelope<CommonInternalFeignClient.PatientBatchData> envelope = grant == null
                ? common.batchPatients(request)
                : common.batchPatients(request, grant);
        CommonInternalFeignClient.PatientBatchData data =
                JointErrorMapper.unwrap(envelope.code(), envelope.message(), envelope.data());
        return data.items() == null ? List.of() : List.copyOf(data.items());
    }

    private String signGrantSingle(String patientId, PatientAccessContext access) {
        if (grantSigner == null || !grantSigner.isEnabled()) {
            return null;
        }
        String actorUserId = currentActorUserId();
        if (actorUserId == null) {
            return null;
        }
        return grantSigner.signSingle(actorUserId, patientId, access.purpose(),
                access.registrationId(), access.encounterId(), access.applicationId());
    }

    private String signGrantBatch(String purpose, List<PatientBatchItem> items) {
        if (grantSigner == null || !grantSigner.isEnabled()) {
            return null;
        }
        String actorUserId = currentActorUserId();
        if (actorUserId == null) {
            return null;
        }
        return grantSigner.signBatch(actorUserId, purpose, items);
    }

    private static String currentActorUserId() {
        return ActorContext.currentActor()
                .map(actor -> actor.userId())
                .filter(userId -> userId != null && !userId.isBlank())
                .orElse(null);
    }

    @Override
    public AllergyProfile getAllergies(String patientId, PatientAccessContext access) {
        access.validate();
        String pid = positivePatientId(patientId);
        AccessCheckResult check = externalCall(() -> verifyAccess(pid, access), "患者访问校验");
        if (check == null || !pid.equals(check.patientId())) {
            throw new DomainExceptions.AccessDeniedForResourceException("无权查询患者过敏 " + pid);
        }
        if (!check.allowed() && !canReadLocalInpatientAllergy(pid, access)) {
            throw new DomainExceptions.AccessDeniedForResourceException("无权查询患者过敏 " + pid);
        }
        AllergyProfile local = externalCall(() -> localAllergies.lookup(pid), "本地过敏史查询");
        return local == null ? new AllergyProfile("UNKNOWN", List.of()) : local;
    }

    /**
     * 过敏史为沈组主域：住院场景余组未同步本地住院患者时 verify 返回拒绝，
     * 责任医生/护士与管理员/质控凭本地住院记录回落读本地档案（与 AllergyService 口径一致，
     * 覆盖签名预检/医嘱/AI 等内部 getAllergies 调用方）；其余场景仍以余组校验为准。
     */
    private boolean canReadLocalInpatientAllergy(String pid, PatientAccessContext access) {
        if (localInpatientAccess == null) {
            return false;
        }
        if (!PatientAccessContext.PURPOSE_INPATIENT_RECORD.equals(access.purpose())
                && !PatientAccessContext.PURPOSE_NURSING.equals(access.purpose())) {
            return false;
        }
        return localInpatientAccess.isResponsibleForEncounter(pid, access.encounterId());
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
