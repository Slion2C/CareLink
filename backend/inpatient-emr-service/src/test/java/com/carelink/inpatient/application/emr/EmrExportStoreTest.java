package com.carelink.inpatient.application.emr;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;

class EmrExportStoreTest {

    @Test
    void getDropsExpiredEntriesInThisProcess() {
        Clock clock = Clock.fixed(Instant.parse("2026-12-20T00:00:00Z"), ZoneOffset.UTC);
        EmrExportStore store = new EmrExportStore(clock);
        store.put(file("expired", OffsetDateTime.now(clock).minusMinutes(1)));
        store.put(file("live", OffsetDateTime.now(clock).plusMinutes(10)));

        assertThat(store.get("live")).isNotNull();
        assertThat(store.get("expired")).isNull();
    }

    private static EmrExportStore.ExportFile file(String id, OffsetDateTime expiresAt) {
        return new EmrExportStore.ExportFile(id, 1L, 2L, "PDF", id + ".pdf", "application/pdf", new byte[]{1}, expiresAt);
    }
}