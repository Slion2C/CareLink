package com.carelink.inpatient.infrastructure.json;

import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * 全仓唯一的 ObjectMapper 实例化点（线程安全单例）。
 * application 层经 JsonTextSupport.sharedMapper() 取用，
 * infrastructure 层直接取 INSTANCE，避免各处 new。
 */
public final class SharedObjectMapper {

    public static final ObjectMapper INSTANCE = new ObjectMapper();

    private SharedObjectMapper() {
    }
}
