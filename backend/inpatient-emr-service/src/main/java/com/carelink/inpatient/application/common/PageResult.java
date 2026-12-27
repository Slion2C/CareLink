package com.carelink.inpatient.application.common;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.databind.SerializerProvider;
import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import com.fasterxml.jackson.databind.ser.std.StdSerializer;

import java.io.IOException;
import java.util.List;

/**
 * 统一分页结果（与联合设计 Page<T> / PageResult<T> 同形）。
 * total 为分页计数而非业务 ID，显式按 JSON 数值输出，避免被全局 Long->String 策略误伤。
 * Jackson 的 NumberSerializer 没有无参构造，注解无法直接实例化，这里用同等的数值写入器。
 */
public record PageResult<T>(
        List<T> items,
        int page,
        int size,
        @JsonSerialize(using = TotalSerializer.class) long total,
        int pages
) {
    public static final class TotalSerializer extends StdSerializer<Long> {
        public TotalSerializer() {
            super(Long.class);
        }

        @Override
        public void serialize(Long value, JsonGenerator gen, SerializerProvider provider) throws IOException {
            gen.writeNumber(value);
        }
    }

    public static <T> PageResult<T> of(List<T> items, int page, int size, long total) {
        int safeSize = Math.max(size, 1);
        int pages = (int) ((total + safeSize - 1) / safeSize);
        return new PageResult<>(items == null ? List.of() : List.copyOf(items), page, size, total, pages);
    }
}
