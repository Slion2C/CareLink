package com.carelink.inpatient.interfaces.rest;

import com.carelink.inpatient.infrastructure.security.TraceContext;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;

@RestController
@RequestMapping("/api/inpatient/v1")
public class HealthController {

    @GetMapping("/health")
    public ApiResponse<HealthView> health() {
        return ApiResponse.ok(
                new HealthView("inpatient-emr-service", "v1.3", 1900000000000000001L, OffsetDateTime.now(ZoneOffset.UTC)),
                TraceContext.currentTraceId()
        );
    }

    public record HealthView(
            String service,
            String contractVersion,
            Long sampleSnowflakeId,
            OffsetDateTime serverTimeUtc
    ) {
    }
}
