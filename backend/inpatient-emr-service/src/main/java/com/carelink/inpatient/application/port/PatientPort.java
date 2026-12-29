package com.carelink.inpatient.application.port;

import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.time.LocalDate;
import java.util.List;

/**
 * 患者与过敏防腐层，对接余组 COM-02、COM-03、COM-04、COM-18。
 * v2.0 起过敏史由沈组本地三表主写；getAllergies 保留统一查询语义并优先读本地主域。
 * 查询失败必须抛出异常，禁止返回空列表冒充无过敏。医保类型未知保持 null，禁止默认 SELF_PAY。
 */
public interface PatientPort {

    PatientBasic getPatientBasic(String patientId, PatientAccessContext access);

    /**
     * COM-03 授权校验。拒绝双兼容：余组 200 返回 allowed=false 或直接 403，
     * 沈组统一按 allowed=false 处理，调用方必须据此拒绝，不得放行。
     */
    AccessCheckResult verifyAccess(String patientId, PatientAccessContext access);

    List<PatientBasic> batchGetBasic(String purpose, List<PatientBatchItem> items);

    AllergyProfile getAllergies(String patientId, PatientAccessContext access);

    /**
     * COM-18 本人关系校验：由余组公共域返回当前登录账号是否与患者本人一致。
     * 拒绝双兼容：200 返回 isSelf=false 或直接 403，沈组统一按 isSelf=false 处理。
     */
    SelfCheckResult verifySelf(String patientId, String userId);

    /**
     * 与 patientId 同层传递。purpose 必填。
     * INPATIENT_RECORD、NURSING 必须带 encounterId。
     * OUTPATIENT 必须带 registrationId。
     * INPATIENT_APPLICATION 在 A-01 建单前允许暂无 applicationId 与 registrationId，调用方仍须有可核验的受理依据。
     */
    record PatientAccessContext(
            String purpose,
            String applicationId,
            String encounterId,
            String registrationId
    ) {
        public static final String PURPOSE_INPATIENT_APPLICATION = "INPATIENT_APPLICATION";
        public static final String PURPOSE_INPATIENT_RECORD = "INPATIENT_RECORD";
        public static final String PURPOSE_NURSING = "NURSING";
        public static final String PURPOSE_OUTPATIENT = "OUTPATIENT";

        public PatientAccessContext {
            if (purpose == null || purpose.isBlank()) {
                throw new DomainExceptions.ValidationException("患者访问必须携带 purpose");
            }
            validate(purpose, encounterId, registrationId);
        }

        /** 住院病历访问上下文（INPATIENT_RECORD，必须携带 encounterId）。 */
        public static PatientAccessContext inpatientRecord(String encounterId) {
            return new PatientAccessContext(PURPOSE_INPATIENT_RECORD, null, encounterId, null);
        }

        /** 门诊访问上下文（OUTPATIENT，必须携带 registrationId）。 */
        public static PatientAccessContext outpatient(String registrationId) {
            return new PatientAccessContext(PURPOSE_OUTPATIENT, null, null, registrationId);
        }

        public void validate() {
            validate(purpose, encounterId, registrationId);
        }

        private static void validate(String purpose, String encounterId, String registrationId) {
            switch (purpose) {
                case PURPOSE_INPATIENT_RECORD, PURPOSE_NURSING -> {
                    if (encounterId == null || encounterId.isBlank()) {
                        throw new DomainExceptions.ValidationException("purpose=" + purpose + " 必须携带 encounterId");
                    }
                }
                case PURPOSE_INPATIENT_APPLICATION -> {
                    // 建单前可以没有 applicationId / registrationId。
                }
                case PURPOSE_OUTPATIENT -> {
                    if (registrationId == null || registrationId.isBlank()) {
                        throw new DomainExceptions.ValidationException("purpose=OUTPATIENT 必须携带 registrationId");
                    }
                }
                default -> throw new DomainExceptions.ValidationException("住院域不支持的患者访问 purpose: " + purpose);
            }
        }
    }

    record PatientBatchItem(
            String patientId,
            String registrationId,
            String encounterId,
            String applicationId
    ) {
    }

    /**
     * COM-02/04 患者基本信息 8 字段（gender=MALE/FEMALE/UNKNOWN，
     * insuranceType=EMPLOYEE_MI/RESIDENT_MI/SELF_PAY/COMMERCIAL/CROSS_PROVINCE，未知为 null）。
     * 过敏状态不在此返回（沈组本地主域，见 getAllergies）；余组多返/少返字段均宽容忽略，不崩。
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    record PatientBasic(
            String patientId,
            String patientNo,
            String patientName,
            String gender,
            LocalDate birthDate,
            Integer age,
            String ageUnit,
            String insuranceType,
            // 患者本人登录账号（余组若返回 userId 则可作付款账号；现接口未返回时为 null）
            String userId
    ) {
        public PatientBasic(String patientId, String patientNo, String patientName, String gender,
                            LocalDate birthDate, Integer age, String ageUnit, String insuranceType) {
            this(patientId, patientNo, patientName, gender, birthDate, age, ageUnit, insuranceType, null);
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record AccessCheckResult(boolean allowed, String patientId, String relationType) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record SelfCheckResult(boolean isSelf) {
    }

    record AllergyItem(
            String allergyId,
            String allergyType,
            String allergenName,
            String reaction,
            String severity,
            String sourceType,
            String status
    ) {
    }

    record AllergyProfile(String allergyStatus, List<AllergyItem> items) {
        public AllergyProfile {
            if (items == null) {
                throw new DomainExceptions.ValidationException("过敏查询失败时禁止用空列表冒充无过敏");
            }
            items = List.copyOf(items);
        }
    }
}
