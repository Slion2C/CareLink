package com.carelink.inpatient.infrastructure.integration.stub;

import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.integration.port.FilePort;
import com.carelink.inpatient.infrastructure.integration.port.IdempotencyKeys;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

@Component
@ConditionalOnProperty(name = "carelink.integration.mode", havingValue = "local-stub", matchIfMissing = true)
public class StubFilePort implements FilePort {

    private final ConcurrentHashMap<String, StoredFile> files = new ConcurrentHashMap<>();
    private final AtomicLong fileIds = new AtomicLong(700_001L);

    @Override
    public FileMeta getFileMeta(String fileId, String bizType, String bizId) {
        return require(fileId, bizType, bizId).meta();
    }

    @Override
    public FileMeta uploadFile(FileUpload upload, String idempotencyKey) {
        IdempotencyKeys.requireValid(idempotencyKey);
        if (upload == null || upload.content() == null
                || isBlank(upload.fileName()) || isBlank(upload.contentType())
                || isBlank(upload.bizType()) || isBlank(upload.bizId())) {
            throw new DomainExceptions.ValidationException("上传文件缺少文件名、类型、内容或业务绑定");
        }
        String fileId = Long.toString(fileIds.getAndIncrement());
        StoredFile stored = new StoredFile(
                fileId,
                upload.fileName(),
                upload.contentType(),
                upload.bizType(),
                upload.bizId(),
                Arrays.copyOf(upload.content(), upload.content().length),
                OffsetDateTime.now(ZoneOffset.UTC)
        );
        files.put(fileId, stored);
        return stored.meta();
    }

    @Override
    public FileDownload downloadFile(String fileId, String bizType, String bizId) {
        StoredFile stored = require(fileId, bizType, bizId);
        return new FileDownload(stored.fileId, stored.contentType, stored.fileName, Arrays.copyOf(stored.content, stored.content.length));
    }

    private StoredFile require(String fileId, String bizType, String bizId) {
        if (isBlank(fileId)) {
            throw new DomainExceptions.ValidationException("文件编号不能为空");
        }
        StoredFile stored = files.get(fileId);
        if (stored == null) {
            throw new DomainExceptions.ResourceNotFoundException("文件不存在: " + fileId);
        }
        if (!stored.bizType.equals(bizType) || !stored.bizId.equals(bizId)) {
            throw new DomainExceptions.AccessDeniedForResourceException("文件与业务对象不匹配");
        }
        return stored;
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private record StoredFile(
            String fileId,
            String fileName,
            String contentType,
            String bizType,
            String bizId,
            byte[] content,
            OffsetDateTime createTime
    ) {
        private FileMeta meta() {
            return new FileMeta(fileId, fileName, content.length, contentType, bizType, bizId, createTime);
        }
    }
}
