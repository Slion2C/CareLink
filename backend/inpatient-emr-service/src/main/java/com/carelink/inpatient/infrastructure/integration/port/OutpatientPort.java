package com.carelink.inpatient.infrastructure.integration.port;

import java.time.LocalDate;

/**
 * 挂号来源防腐层，对接 R026、R035。只覆盖挂号事实。
 * 急诊或院内申请没有挂号单时不调用本端口。sourceRegistrationId 不能代替 sourceVisitId。
 */
public interface OutpatientPort {

    VisitValidity isVisitValid(String registrationId, String patientId, LocalDate visitDate);

    RegistrationSummary getRegistrationSummary(String registrationId, String patientId);

    record VisitValidity(
            boolean valid,
            String registrationId,
            String patientId,
            String doctorId,
            String departmentId,
            LocalDate visitDate,
            String slotId,
            String status
    ) {
    }

    record RegistrationSummary(
            String registrationId,
            String patientId,
            String doctorId,
            String departmentId,
            LocalDate visitDate,
            String startTime,
            String endTime,
            String status
    ) {
    }
}
