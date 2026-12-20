package com.carelink.inpatient.infrastructure.integration.port;

import java.time.OffsetDateTime;

/**
 * 受控文件防腐层，对接 COM-11、COM-12、COM-17。
 * 只使用 fileId，不暴露 storageUri、storagePath 或预签名地址。
 */
public interface FilePort {

    String BIZ_EMR_ARCHIVE = "EMR_ARCHIVE";
    String BIZ_EMR_ATTACHMENT = "EMR_ATTACHMENT";
    String BIZ_RAG_DOCUMENT = "RAG_DOCUMENT";

    FileMeta getFileMeta(String fileId, String bizType, String bizId);

    FileMeta uploadFile(FileUpload upload, String idempotencyKey);

    /**
     * 兼容入口。同一业务对象的上传键固定为 {@code bizType:bizId}。
     */
    default FileMeta uploadFile(FileUpload upload) {
        return uploadFile(upload, IdempotencyKeys.fit(upload.bizType() + ":" + upload.bizId()));
    }

    FileDownload downloadFile(String fileId, String bizType, String bizId);

    record FileUpload(
            String fileName,
            String contentType,
            byte[] content,
            String bizType,
            String bizId
    ) {
    }

    record FileMeta(
            String fileId,
            String originalName,
            long fileSize,
            String contentType,
            String bizType,
            String bizId,
            OffsetDateTime createTime
    ) {
    }

    record FileDownload(
            String fileId,
            String contentType,
            String fileName,
            byte[] content
    ) {
    }
}
