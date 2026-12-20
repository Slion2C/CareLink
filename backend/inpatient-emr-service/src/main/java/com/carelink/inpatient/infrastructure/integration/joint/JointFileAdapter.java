package com.carelink.inpatient.infrastructure.integration.joint;

import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.integration.port.FilePort;
import com.carelink.inpatient.infrastructure.integration.port.IdempotencyKeys;
import com.fasterxml.jackson.databind.ObjectMapper;
import feign.Response;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

@Component
@ConditionalOnProperty(name = "carelink.integration.mode", havingValue = "joint")
public class JointFileAdapter implements FilePort {

    private final CommonInternalFeignClient common;
    private final ObjectMapper objectMapper;

    public JointFileAdapter(CommonInternalFeignClient common, ObjectMapper objectMapper) {
        this.common = common;
        this.objectMapper = objectMapper;
    }

    @Override
    public FileMeta getFileMeta(String fileId, String bizType, String bizId) {
        RemoteEnvelope<FileMeta> envelope = common.getFileMeta(fileId, bizType, bizId);
        return JointErrorMapper.unwrap(envelope.code(), envelope.message(), envelope.data());
    }

    @Override
    public FileMeta uploadFile(FileUpload upload, String idempotencyKey) {
        IdempotencyKeys.requireValid(idempotencyKey);
        ByteArrayResource resource = new ByteArrayResource(upload.content()) {
            @Override
            public String getFilename() {
                return upload.fileName();
            }
        };
        RemoteEnvelope<FileMeta> envelope = common.uploadFile(idempotencyKey, resource, upload.bizType(), upload.bizId());
        return JointErrorMapper.unwrap(envelope.code(), envelope.message(), envelope.data());
    }

    @Override
    public FileDownload downloadFile(String fileId, String bizType, String bizId) {
        try (Response response = common.downloadFile(fileId, bizType, bizId)) {
            if (response.status() != 200) {
                String body = response.body() == null ? "" : new String(response.body().asInputStream().readAllBytes(), StandardCharsets.UTF_8);
                throw JointErrorBodies.toException(response.status(), body, objectMapper);
            }
            byte[] content = response.body() == null ? new byte[0] : response.body().asInputStream().readAllBytes();
            String contentType = header(response, "Content-Type");
            String fileName = fileName(header(response, "Content-Disposition"));
            return new FileDownload(fileId, contentType, fileName, content);
        } catch (IOException ex) {
            throw new DomainExceptions.ExternalServiceException("读取受控文件失败", ex);
        }
    }

    private static String header(Response response, String name) {
        var values = response.headers().get(name);
        if (values == null || values.isEmpty()) {
            return null;
        }
        return values.iterator().next();
    }

    private static String fileName(String contentDisposition) {
        if (contentDisposition == null) {
            return null;
        }
        int index = contentDisposition.indexOf("filename=");
        if (index < 0) {
            return null;
        }
        String value = contentDisposition.substring(index + "filename=".length()).trim();
        if (value.startsWith("\"") && value.endsWith("\"") && value.length() >= 2) {
            return value.substring(1, value.length() - 1);
        }
        return value;
    }
}
