package com.carelink.inpatient.application.emr;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

/**
 * 病历导出文件存储（V19 落库）：原单机内存 ConcurrentHashMap，重启即丢、
 * 多实例下载随机 404；改为 emr_export_file 表共享，任意实例可下载。
 * 过期行读取时惰性清理（单行删除 + 顺带批量清过期），不依赖定时任务。
 */
@Component
public class EmrExportStore {

    private static final Logger log = LoggerFactory.getLogger(EmrExportStore.class);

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
    private final JdbcTemplate jdbc;

    public EmrExportStore(Clock clock, JdbcTemplate jdbc) {
        this.clock = clock;
        this.jdbc = jdbc;
    }

    public void put(ExportFile file) {
        jdbc.update("INSERT INTO emr_export_file (export_id,encounter_id,record_id,format,"
                        + "file_name,content_type,content,expires_at) VALUES (?,?,?,?,?,?,?,?) "
                        + "ON DUPLICATE KEY UPDATE encounter_id=VALUES(encounter_id),record_id=VALUES(record_id),"
                        + "format=VALUES(format),file_name=VALUES(file_name),content_type=VALUES(content_type),"
                        + "content=VALUES(content),expires_at=VALUES(expires_at)",
                file.exportId(), file.encounterId(), file.recordId(), file.format(),
                file.fileName(), file.contentType(), file.content(),
                Timestamp.valueOf(LocalDateTime.ofInstant(file.expiresAt().toInstant(), ZoneOffset.UTC)));
    }

    public ExportFile get(String exportId) {
        if (exportId == null || exportId.isBlank()) {
            return null;
        }
        purgeExpiredQuietly();
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT export_id,encounter_id,record_id,format,file_name,content_type,content,expires_at "
                        + "FROM emr_export_file WHERE export_id=?", exportId.trim());
        if (rows.isEmpty()) {
            return null;
        }
        Map<String, Object> row = rows.get(0);
        OffsetDateTime expiresAt = toOffset(row.get("expires_at"));
        if (expiresAt != null && expiresAt.isBefore(OffsetDateTime.now(clock))) {
            remove(exportId.trim());
            return null;
        }
        return new ExportFile(
                String.valueOf(row.get("export_id")),
                number(row.get("encounter_id")),
                number(row.get("record_id")),
                String.valueOf(row.get("format")),
                String.valueOf(row.get("file_name")),
                String.valueOf(row.get("content_type")),
                bytes(row.get("content")),
                expiresAt);
    }

    public void remove(String exportId) {
        if (exportId != null && !exportId.isBlank()) {
            jdbc.update("DELETE FROM emr_export_file WHERE export_id=?", exportId.trim());
        }
    }

    /** 惰性清理过期导出（上限一批，避免下载请求被大清理拖住）；失败不阻断下载。 */
    private void purgeExpiredQuietly() {
        try {
            jdbc.update("DELETE FROM emr_export_file WHERE expires_at < ?",
                    Timestamp.valueOf(LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC)));
        } catch (RuntimeException ex) {
            log.debug("导出文件过期清理失败，下次读取重试: {}", ex.getMessage());
        }
    }

    private static long number(Object value) {
        return value instanceof Number number ? number.longValue() : 0L;
    }

    private static byte[] bytes(Object value) {
        if (value instanceof byte[] bytes) {
            return bytes;
        }
        if (value instanceof java.sql.Blob blob) {
            try {
                return blob.getBytes(1, (int) blob.length());
            } catch (java.sql.SQLException ex) {
                throw new IllegalStateException("导出文件内容读取失败", ex);
            }
        }
        return new byte[0];
    }

    private static OffsetDateTime toOffset(Object value) {
        if (value instanceof Timestamp timestamp) {
            return OffsetDateTime.ofInstant(timestamp.toInstant(), ZoneOffset.UTC);
        }
        if (value instanceof LocalDateTime local) {
            return local.atOffset(ZoneOffset.UTC);
        }
        if (value instanceof java.util.Date date) {
            return OffsetDateTime.ofInstant(date.toInstant(), ZoneOffset.UTC);
        }
        return null;
    }
}
