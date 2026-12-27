package com.carelink.inpatient.application.emr;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;

class EmrExportStoreTest {

    @Test
    void getReadsFromDbAndDropsExpiredEntries() {
        Clock clock = Clock.fixed(Instant.parse("2026-12-20T00:00:00Z"), ZoneOffset.UTC);
        JdbcTemplate jdbc = h2Jdbc();
        EmrExportStore store = new EmrExportStore(clock, jdbc);
        store.put(file("expired", OffsetDateTime.now(clock).minusMinutes(1)));
        store.put(file("live", OffsetDateTime.now(clock).plusMinutes(10)));

        // 新实例（模拟重启/另一实例）仍可从 DB 下载，不再单机内存。
        EmrExportStore otherInstance = new EmrExportStore(clock, jdbc);
        EmrExportStore.ExportFile live = otherInstance.get("live");
        assertThat(live).isNotNull();
        assertThat(live.recordId()).isEqualTo(2L);
        assertThat(live.content()).containsExactly((byte) 1);
        assertThat(otherInstance.get("expired")).isNull();
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM emr_export_file WHERE export_id='expired'", Integer.class)).isZero();

        otherInstance.remove("live");
        assertThat(otherInstance.get("live")).isNull();
    }

    private static JdbcTemplate h2Jdbc() {
        DriverManagerDataSource dataSource = new DriverManagerDataSource(
                "jdbc:h2:mem:export-store-" + System.nanoTime() + ";MODE=MySQL;DB_CLOSE_DELAY=-1",
                "sa", "");
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("CREATE TABLE emr_export_file (export_id VARCHAR(64) PRIMARY KEY,"
                + "encounter_id BIGINT NOT NULL,record_id BIGINT NOT NULL,format VARCHAR(16) NOT NULL,"
                + "file_name VARCHAR(255) NOT NULL,content_type VARCHAR(128) NOT NULL,"
                + "content MEDIUMBLOB NOT NULL,expires_at DATETIME(3) NOT NULL,"
                + "created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3))");
        return jdbc;
    }

    private static EmrExportStore.ExportFile file(String id, OffsetDateTime expiresAt) {
        return new EmrExportStore.ExportFile(id, 1L, 2L, "PDF", id + ".pdf", "application/pdf", new byte[]{1}, expiresAt);
    }
}
