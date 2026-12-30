package com.carelink.inpatient.infrastructure.integration.joint;

import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.application.port.FilePort;
import com.carelink.inpatient.application.port.IdempotencyKeys;
import com.fasterxml.jackson.databind.ObjectMapper;
import feign.Response;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.web.multipart.MultipartFile;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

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
        MultipartFile multipart = new InMemoryMultipartFile(
                "file",
                upload.fileName(),
                upload.contentType(),
                upload.content() == null ? new byte[0] : upload.content()
        );
        RemoteEnvelope<FileMeta> envelope = common.uploadFile(idempotencyKey, multipart, upload.bizType(), upload.bizId());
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

    /** OpenFeign SpringFormEncoder 仅对 MultipartFile 走标准二进制文件段编码，避免 Resource 退化为 JSON。 */
    private static final class InMemoryMultipartFile implements MultipartFile {
        private final String name;
        private final String originalFilename;
        private final String contentType;
        private final byte[] content;

        private InMemoryMultipartFile(String name, String originalFilename, String contentType, byte[] content) {
            this.name = name;
            this.originalFilename = originalFilename;
            this.contentType = contentType;
            this.content = content;
        }

        @Override public String getName() { return name; }
        @Override public String getOriginalFilename() { return originalFilename; }
        @Override public String getContentType() { return contentType; }
        @Override public boolean isEmpty() { return content.length == 0; }
        @Override public long getSize() { return content.length; }
        @Override public byte[] getBytes() { return content.clone(); }
        @Override public InputStream getInputStream() { return new ByteArrayInputStream(content); }
        @Override public void transferTo(File dest) throws IOException { Files.write(dest.toPath(), content); }
    }
}
