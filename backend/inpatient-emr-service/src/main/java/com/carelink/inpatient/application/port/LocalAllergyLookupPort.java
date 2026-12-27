package com.carelink.inpatient.application.port;

/**
 * 本地过敏史档案查询端口：供基础设施患者适配器依赖倒置使用。
 */
public interface LocalAllergyLookupPort {

    PatientPort.AllergyProfile lookup(String patientId);
}
