package com.carelink.inpatient.infrastructure.integration.stub;

import com.carelink.inpatient.application.allergy.LocalAllergyLookup;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.integration.port.PatientPort;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * 本地患者桩。P-UNKNOWN 的医保保持 null，过敏状态保持 UNKNOWN，查询失败不返回空列表冒充无过敏。
 * v2.0 起优先读取沈组本地过敏主域档案，本地无档案时回退既有测试桩。
 */
@Component
@ConditionalOnProperty(name = "carelink.integration.mode", havingValue = "local-stub", matchIfMissing = true)
public class StubPatientPort implements PatientPort {

    static final String NORMAL = "P-10001";
    static final String UNKNOWN = "P-UNKNOWN";
    static final String FORBIDDEN = "P-FORBIDDEN";
    static final String FAIL = "P-FAIL";

    private final LocalAllergyLookup localAllergies;

    /**
     * 无参构造供既有单元测试直接实例化，不依赖 Spring 上下文与本地过敏查询。
     */
    public StubPatientPort() {
        this.localAllergies = null;
    }

    @Autowired
    public StubPatientPort(LocalAllergyLookup localAllergies) {
        this.localAllergies = localAllergies;
    }

    @Override
    public PatientBasic getPatientBasic(String patientId, PatientAccessContext access) {
        requireAccess(access);
        return basic(patientId);
    }

    @Override
    public AccessCheckResult verifyAccess(String patientId, PatientAccessContext access) {
        requireAccess(access);
        if (FORBIDDEN.equals(patientId) || "10003".equals(patientId)) {
            throw new DomainExceptions.AccessDeniedForResourceException("无权访问患者 " + patientId);
        }
        if (FAIL.equals(patientId)) {
            throw new DomainExceptions.ExternalServiceException("患者访问校验失败");
        }
        if ("10006".equals(patientId) || "10007".equals(patientId)) {
            return new AccessCheckResult(true, patientId, "SELF");
        }
        return new AccessCheckResult(true, patientId, "SELF");
    }

    @Override
    public List<PatientBasic> batchGetBasic(String purpose, List<PatientBatchItem> items) {
        if (purpose == null || purpose.isBlank()) {
            throw new DomainExceptions.ValidationException("批量查人缺少 purpose");
        }
        if (items == null || items.isEmpty()) {
            throw new DomainExceptions.ValidationException("批量查人缺少明细");
        }
        for (PatientBatchItem item : items) {
            if (item == null || FORBIDDEN.equals(item.patientId())) {
                throw new DomainExceptions.AccessDeniedForResourceException("批量查人存在越权患者，整批拒绝");
            }
        }
        List<PatientBasic> result = new ArrayList<>();
        for (PatientBatchItem item : items) {
            result.add(basic(item.patientId()));
        }
        return List.copyOf(result);
    }

    @Override
    public AllergyProfile getAllergies(String patientId, PatientAccessContext access) {
        requireAccess(access);
        if (patientId == null || patientId.isBlank()) {
            throw new DomainExceptions.ValidationException("患者编号不能为空");
        }
        if (FAIL.equals(patientId)) {
            throw new DomainExceptions.ExternalServiceException("过敏查询失败");
        }
        if (FORBIDDEN.equals(patientId) || "10003".equals(patientId)) {
            throw new DomainExceptions.AccessDeniedForResourceException("无权查询患者过敏 " + patientId);
        }
        if (localAllergies != null) {
            AllergyProfile local = localAllergies.lookup(patientId);
            if (local != null) {
                return local;
            }
        }
        if ("10004".equals(patientId)) {
            throw new DomainExceptions.ExternalServiceException("过敏查询失败");
        }
        if (UNKNOWN.equals(patientId) || "10002".equals(patientId)) {
            return new AllergyProfile("UNKNOWN", List.of());
        }
        if (NORMAL.equals(patientId) || "10001".equals(patientId)
                || "10006".equals(patientId) || "10007".equals(patientId)) {
            return new AllergyProfile("NONE_KNOWN", List.of());
        }
        if ("10005".equals(patientId)) {
            return new AllergyProfile("HAS_ALLERGY", List.of(new AllergyItem(
                    "ALG-10005", "DRUG", "青霉素", "皮疹伴呼吸困难", "SEVERE", "CLINICAL", "ACTIVE"
            )));
        }
        throw new DomainExceptions.ResourceNotFoundException("患者不存在: " + patientId);
    }

    @Override
    public SelfCheckResult verifySelf(String patientId, String userId) {
        if (FAIL.equals(patientId) || "10004".equals(patientId)) {
            throw new DomainExceptions.ExternalServiceException("患者本人关系校验失败");
        }
        if (FORBIDDEN.equals(patientId) || "10003".equals(patientId)) {
            return new SelfCheckResult(false);
        }
        if (patientId == null || patientId.isBlank()) {
            throw new DomainExceptions.ValidationException("患者编号不能为空");
        }
        String pid;
        try {
            long value = Long.parseLong(patientId.trim());
            if (value <= 0) {
                throw new NumberFormatException("non-positive");
            }
            pid = Long.toString(value);
        } catch (NumberFormatException ex) {
            throw new DomainExceptions.ValidationException("患者编号必须为正整数");
        }
        if (userId == null || userId.isBlank()) {
            return new SelfCheckResult(false);
        }
        return new SelfCheckResult(pid.equals(userId.trim()));
    }

    private static void requireAccess(PatientAccessContext access) {
        if (access == null) {
            throw new DomainExceptions.ValidationException("患者访问缺少上下文");
        }
        access.validate();
    }

    private static PatientBasic basic(String patientId) {
        if (FORBIDDEN.equals(patientId)) {
            throw new DomainExceptions.AccessDeniedForResourceException("无权访问患者 " + patientId);
        }
        if (FAIL.equals(patientId)) {
            throw new DomainExceptions.ExternalServiceException("患者查询失败");
        }
        if (UNKNOWN.equals(patientId)) {
            return new PatientBasic(UNKNOWN, "PT-UNKNOWN", "未知医保患者", "UNKNOWN", null, null, null, null);
        }
        if (NORMAL.equals(patientId)) {
            return new PatientBasic(NORMAL, "PT-10001", "张测试", "MALE", LocalDate.of(1990, 1, 1), 36, "YEAR", "EMPLOYEE_MI");
        }
        if ("10003".equals(patientId)) {
            throw new DomainExceptions.AccessDeniedForResourceException("无权访问患者 " + patientId);
        }
        if ("10001".equals(patientId)) {
            return new PatientBasic("10001", "PT-10001", "张心内", "MALE", LocalDate.of(1980, 5, 1), 46, "YEAR", "EMPLOYEE_MI");
        }
        if ("10002".equals(patientId)) {
            return new PatientBasic("10002", "PT-10002", "李未知", "FEMALE", null, null, null, null);
        }
        if ("10004".equals(patientId)) {
            return new PatientBasic("10004", "PT-10004", "孙降级", "MALE", null, null, null, "EMPLOYEE_MI");
        }
        if ("10005".equals(patientId)) {
            return new PatientBasic("10005", "PT-10005", "周过敏", "FEMALE", null, null, null, "EMPLOYEE_MI");
        }
        if ("10006".equals(patientId)) {
            return new PatientBasic("10006", "PT-10006", "陈待入", "MALE", null, null, null, "RESIDENT_MI");
        }
        if ("10007".equals(patientId)) {
            return new PatientBasic("10007", "PT-10007", "林新收", "FEMALE", null, null, null, "EMPLOYEE_MI");
        }
        throw new DomainExceptions.ResourceNotFoundException("患者不存在: " + patientId);
    }
}
