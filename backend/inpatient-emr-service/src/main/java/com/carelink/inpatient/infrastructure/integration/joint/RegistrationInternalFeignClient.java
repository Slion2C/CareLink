package com.carelink.inpatient.infrastructure.integration.joint;

import com.carelink.inpatient.infrastructure.integration.port.OutpatientPort;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;

import java.time.LocalDate;

/**
 * R026、R035。
 */
@FeignClient(
        name = "carelink-registration-internal",
        contextId = "registrationInternal",
        url = "${carelink.registration-base-url}",
        configuration = JointFeignConfig.class
)
public interface RegistrationInternalFeignClient {

    @GetMapping("/internal/v1/registration/orders/visit-valid")
    RemoteEnvelope<OutpatientPort.VisitValidity> visitValid(
            @RequestParam("registrationId") String registrationId,
            @RequestParam("patientId") String patientId,
            @RequestParam(value = "visitDate", required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate visitDate
    );

    @GetMapping("/internal/v1/registration/orders/{registrationId}/summary")
    RemoteEnvelope<OutpatientPort.RegistrationSummary> summary(
            @PathVariable("registrationId") String registrationId,
            @RequestParam(value = "patientId", required = false) String patientId
    );
}
