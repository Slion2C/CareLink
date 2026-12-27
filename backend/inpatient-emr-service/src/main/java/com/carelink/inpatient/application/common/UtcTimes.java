package com.carelink.inpatient.application.common;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;

/** 服务端 UTC 时间统一口径：毫秒截断，与落库时间精度一致。 */
public final class UtcTimes {

    private UtcTimes() {
    }

    public static LocalDateTime now(Clock clock) {
        return LocalDateTime.ofInstant(clock.instant().truncatedTo(ChronoUnit.MILLIS), ZoneOffset.UTC);
    }
}
