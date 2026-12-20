package com.carelink.inpatient.infrastructure.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 病区临时加床上限。缺省 2，可用环境变量覆盖，测试档不必改 application-test.yml。
 */
@ConfigurationProperties(prefix = "carelink.bed")
public class BedProperties {

    /**
     * 未停用、未归档的临时加床数量达到该值后，只有主任医师可以继续加床。
     */
    private int wardTempBedLimit = 2;

    public int getWardTempBedLimit() {
        return wardTempBedLimit;
    }

    public void setWardTempBedLimit(int wardTempBedLimit) {
        this.wardTempBedLimit = wardTempBedLimit;
    }
}
