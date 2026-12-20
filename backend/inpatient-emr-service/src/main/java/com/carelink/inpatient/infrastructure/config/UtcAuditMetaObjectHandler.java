package com.carelink.inpatient.infrastructure.config;

import com.baomidou.mybatisplus.core.handlers.MetaObjectHandler;
import org.apache.ibatis.reflection.MetaObject;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Objects;

/**
 * 补上 Flyway 脚本里不能写的 {@code ON UPDATE CURRENT_TIMESTAMP(3)}。
 * 后续实体用 {@code @TableField(fill = FieldFill.INSERT)} 标记 createdAt，
 * 用 {@code FieldFill.INSERT_UPDATE} 标记 updatedAt。时间按 UTC 截到毫秒，对应 DATETIME(3)。
 */
@Component
public class UtcAuditMetaObjectHandler implements MetaObjectHandler {

    private final Clock clock;

    public UtcAuditMetaObjectHandler(Clock clock) {
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    @Override
    public void insertFill(MetaObject metaObject) {
        Instant now = clock.instant();
        strictFillInsert(metaObject, "createdAt", now);
        strictFillInsert(metaObject, "updatedAt", now);
    }

    @Override
    public void updateFill(MetaObject metaObject) {
        refreshUpdatedAt(metaObject, clock.instant());
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private void strictFillInsert(MetaObject metaObject, String fieldName, Instant now) {
        Class<?> type = temporalType(metaObject, fieldName);
        Object value = toColumnValue(type, now);
        if (value == null) {
            return;
        }
        strictInsertFill(metaObject, fieldName, (Class) type, value);
    }

    /**
     * strictUpdateFill 只在字段为 null 时写入。更新路径要刷新已有的 updatedAt，
     * 所以先清空，严格填充失败再把原值放回去，避免误伤未声明 FieldFill.UPDATE 的字段。
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private void refreshUpdatedAt(MetaObject metaObject, Instant now) {
        Class<?> type = temporalType(metaObject, "updatedAt");
        Object value = toColumnValue(type, now);
        if (value == null) {
            return;
        }
        Object previous = metaObject.getValue("updatedAt");
        metaObject.setValue("updatedAt", null);
        strictUpdateFill(metaObject, "updatedAt", (Class) type, value);
        if (metaObject.getValue("updatedAt") == null) {
            metaObject.setValue("updatedAt", previous);
        }
    }

    private static Class<?> temporalType(MetaObject metaObject, String fieldName) {
        if (!metaObject.hasSetter(fieldName)) {
            return null;
        }
        return metaObject.getSetterType(fieldName);
    }

    static Object toColumnValue(Class<?> type, Instant now) {
        if (type == null || now == null) {
            return null;
        }
        Instant instant = now.truncatedTo(ChronoUnit.MILLIS);
        if (Instant.class.equals(type)) {
            return instant;
        }
        if (LocalDateTime.class.equals(type)) {
            return LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
        }
        if (OffsetDateTime.class.equals(type)) {
            return instant.atOffset(ZoneOffset.UTC);
        }
        return null;
    }
}
