package com.carelink.inpatient.application.emr;

import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.concurrent.ConcurrentHashMap;

@Component
public class EmrExportStore {

    public record ExportFile(
            String exportId,
            long encounterId,
            long recordId,
            String format,
            String fileName,
            String contentType,
            byte[] content,
            OffsetDateTime expiresAt
    ) {
    }

    private final Clock clock;
    private final ConcurrentHashMap<String, ExportFile> files = new ConcurrentHashMap<>();

    public EmrExportStore(Clock clock) {
        this.clock = clock;
    }

    public void put(ExportFile file) {
        files.put(file.exportId(), file);
    }

    public ExportFile get(String exportId) {
        OffsetDateTime now = OffsetDateTime.now(clock);
        files.entrySet().removeIf(entry -> expired(entry.getValue(), now));
        return files.get(exportId);
    }

    private static boolean expired(ExportFile file, OffsetDateTime now) {
        return file.expiresAt() != null && file.expiresAt().isBefore(now);
    }

    public void remove(String exportId) {
        files.remove(exportId);
    }
}
