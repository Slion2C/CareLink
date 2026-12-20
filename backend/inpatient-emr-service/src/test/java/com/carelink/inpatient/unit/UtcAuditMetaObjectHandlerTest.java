package com.carelink.inpatient.unit;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableName;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.carelink.inpatient.infrastructure.config.UtcAuditMetaObjectHandler;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.apache.ibatis.reflection.SystemMetaObject;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * updated_at 不能靠数据库 ON UPDATE，插入和更新都要由 UTC MetaObjectHandler 填充。
 */
class UtcAuditMetaObjectHandlerTest {

    @BeforeAll
    static void registerProbeTables() {
        MybatisConfiguration configuration = new MybatisConfiguration();
        MapperBuilderAssistant assistant = new MapperBuilderAssistant(configuration, "");
        assistant.setCurrentNamespace("audit-probe");
        TableInfoHelper.initTableInfo(assistant, InstantAuditProbe.class);
        TableInfoHelper.initTableInfo(assistant, LocalDateTimeAuditProbe.class);
        TableInfoHelper.initTableInfo(assistant, OffsetDateTimeAuditProbe.class);
    }

    @Test
    void insertFillAndLaterUpdateRefreshUpdatedAtForInstant() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-20T09:00:00.123456789Z"));
        UtcAuditMetaObjectHandler handler = new UtcAuditMetaObjectHandler(clock);
        InstantAuditProbe probe = new InstantAuditProbe();

        handler.insertFill(SystemMetaObject.forObject(probe));

        Instant inserted = Instant.parse("2026-12-20T09:00:00.123Z");
        assertThat(probe.getCreatedAt()).isEqualTo(inserted);
        assertThat(probe.getUpdatedAt()).isEqualTo(inserted);

        clock.advance(Duration.ofMinutes(5));
        handler.updateFill(SystemMetaObject.forObject(probe));

        assertThat(probe.getCreatedAt()).isEqualTo(inserted);
        assertThat(probe.getUpdatedAt()).isEqualTo(Instant.parse("2026-12-20T09:05:00.123Z"));
    }

    @Test
    void supportsLocalDateTimeAndOffsetDateTime() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-20T01:02:03.004Z"));
        UtcAuditMetaObjectHandler handler = new UtcAuditMetaObjectHandler(clock);
        LocalDateTimeAuditProbe local = new LocalDateTimeAuditProbe();
        OffsetDateTimeAuditProbe offset = new OffsetDateTimeAuditProbe();

        handler.insertFill(SystemMetaObject.forObject(local));
        handler.insertFill(SystemMetaObject.forObject(offset));

        assertThat(local.getCreatedAt()).isEqualTo(LocalDateTime.parse("2026-12-20T01:02:03.004"));
        assertThat(local.getUpdatedAt()).isEqualTo(local.getCreatedAt());
        assertThat(offset.getCreatedAt()).isEqualTo(OffsetDateTime.parse("2026-12-20T01:02:03.004Z"));
        assertThat(offset.getUpdatedAt()).isEqualTo(offset.getCreatedAt());

        clock.advance(Duration.ofSeconds(2));
        handler.updateFill(SystemMetaObject.forObject(local));
        handler.updateFill(SystemMetaObject.forObject(offset));

        assertThat(local.getCreatedAt()).isEqualTo(LocalDateTime.parse("2026-12-20T01:02:03.004"));
        assertThat(local.getUpdatedAt()).isEqualTo(LocalDateTime.parse("2026-12-20T01:02:05.004"));
        assertThat(offset.getCreatedAt()).isEqualTo(OffsetDateTime.parse("2026-12-20T01:02:03.004Z"));
        assertThat(offset.getUpdatedAt()).isEqualTo(OffsetDateTime.parse("2026-12-20T01:02:05.004Z"));
    }

    @TableName("audit_instant_probe")
    static class InstantAuditProbe {
        @TableField(value = "created_at", fill = FieldFill.INSERT)
        private Instant createdAt;
        @TableField(value = "updated_at", fill = FieldFill.INSERT_UPDATE)
        private Instant updatedAt;

        Instant getCreatedAt() {
            return createdAt;
        }

        void setCreatedAt(Instant createdAt) {
            this.createdAt = createdAt;
        }

        Instant getUpdatedAt() {
            return updatedAt;
        }

        void setUpdatedAt(Instant updatedAt) {
            this.updatedAt = updatedAt;
        }
    }

    @TableName("audit_local_probe")
    static class LocalDateTimeAuditProbe {
        @TableField(value = "created_at", fill = FieldFill.INSERT)
        private LocalDateTime createdAt;
        @TableField(value = "updated_at", fill = FieldFill.INSERT_UPDATE)
        private LocalDateTime updatedAt;

        LocalDateTime getCreatedAt() {
            return createdAt;
        }

        void setCreatedAt(LocalDateTime createdAt) {
            this.createdAt = createdAt;
        }

        LocalDateTime getUpdatedAt() {
            return updatedAt;
        }

        void setUpdatedAt(LocalDateTime updatedAt) {
            this.updatedAt = updatedAt;
        }
    }

    @TableName("audit_offset_probe")
    static class OffsetDateTimeAuditProbe {
        @TableField(value = "created_at", fill = FieldFill.INSERT)
        private OffsetDateTime createdAt;
        @TableField(value = "updated_at", fill = FieldFill.INSERT_UPDATE)
        private OffsetDateTime updatedAt;

        OffsetDateTime getCreatedAt() {
            return createdAt;
        }

        void setCreatedAt(OffsetDateTime createdAt) {
            this.createdAt = createdAt;
        }

        OffsetDateTime getUpdatedAt() {
            return updatedAt;
        }

        void setUpdatedAt(OffsetDateTime updatedAt) {
            this.updatedAt = updatedAt;
        }
    }

    static final class MutableClock extends Clock {
        private Instant instant;

        MutableClock(Instant instant) {
            this.instant = instant;
        }

        void advance(Duration duration) {
            instant = instant.plus(duration);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return Clock.fixed(instant, zone);
        }

        @Override
        public Instant instant() {
            return instant;
        }
    }
}
