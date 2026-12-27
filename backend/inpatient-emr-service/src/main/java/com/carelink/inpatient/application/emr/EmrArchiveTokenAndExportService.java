package com.carelink.inpatient.application.emr;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.carelink.inpatient.application.admission.AdmissionRules;
import com.carelink.inpatient.application.common.ConfirmTokenHasher;
import com.carelink.inpatient.application.common.ConfigJson;
import com.carelink.inpatient.application.common.PersistenceFailures;
import com.carelink.inpatient.application.emr.EmrArchiveModels.ArchiveEmrRequest;
import com.carelink.inpatient.application.emr.EmrArchiveModels.ArchiveProposal;
import com.carelink.inpatient.application.emr.EmrArchiveModels.ArchiveResult;
import com.carelink.inpatient.application.emr.EmrArchiveModels.ExportEmrRequest;
import com.carelink.inpatient.application.emr.EmrArchiveModels.ExportResult;
import com.carelink.inpatient.application.emr.EmrExportStore.ExportFile;
import com.carelink.inpatient.application.emr.EmrTexts.SectionView;
import com.carelink.inpatient.application.port.EmrRecordRepository;
import com.carelink.inpatient.application.port.FilePort;
import com.carelink.inpatient.application.port.FilePort.FileUpload;
import com.carelink.inpatient.application.port.InpatientEncounterRepository;
import com.carelink.inpatient.application.port.OutpatientPort;
import com.carelink.inpatient.application.port.StaffPort;
import com.carelink.inpatient.application.port.WardRepository;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.domain.exception.ErrorCode;
import com.carelink.inpatient.infrastructure.idempotency.IdempotencyGuard;
import com.carelink.inpatient.infrastructure.persistence.entity.AiToolCallEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrArchiveEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrEvidenceEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrRecordEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrRecordVersionEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrSignatureEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientEncounterEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.WardEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.AiToolCallMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrArchiveMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrEvidenceMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrRecordVersionMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrSignatureMapper;
import com.carelink.inpatient.infrastructure.security.ActorContext;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.carelink.inpatient.infrastructure.security.TraceContext;
import com.carelink.inpatient.infrastructure.security.WorkstationGuard;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.apache.ibatis.session.SqlSession;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.regex.Pattern;
@Service
public class EmrArchiveTokenAndExportService {
    private static final String PROPOSE = "propose_emr_archive";
    private static final String COMMIT = "archive_emr_record";
    private static final String TOKEN_MESSAGE = "确认令牌无效、过期或绑定对象不符";
    private static final String CLAIMED = "CLAIMED";
    private static final String PENDING = "PENDING_UPLOAD";
    private static final String ACTIVE = "ACTIVE";
    private static final Pattern SHA256 = Pattern.compile("[0-9a-fA-F]{64}");
    final EmrRecordRepository emrRecordRepository;
    final EmrRecordVersionMapper versionMapper;
    final EmrSignatureMapper signatureMapper;
    final EmrArchiveMapper archiveMapper;
    final EmrEvidenceMapper evidenceMapper;
    final AiToolCallMapper toolCallMapper;
    final InpatientEncounterRepository encounterRepository;
    final WardRepository wardRepository;
    final FilePort filePort;
    final StaffPort staffPort;
    final OutpatientPort outpatientPort;
    final IdempotencyGuard idempotencyGuard;
    final EmrExportStore exportStore;
    final ObjectMapper objectMapper;
    final SqlSession sqlSession;
    final TransactionTemplate transactionTemplate;
    final Clock clock;
    public EmrArchiveTokenAndExportService( EmrRecordRepository emrRecordRepository, EmrRecordVersionMapper versionMapper, EmrSignatureMapper signatureMapper, EmrArchiveMapper archiveMapper, EmrEvidenceMapper evidenceMapper, AiToolCallMapper toolCallMapper, InpatientEncounterRepository encounterRepository, WardRepository wardRepository, FilePort filePort, StaffPort staffPort, OutpatientPort outpatientPort, IdempotencyGuard idempotencyGuard, EmrExportStore exportStore, ObjectMapper objectMapper, SqlSession sqlSession, PlatformTransactionManager transactionManager, Clock clock
    ) {
        this.emrRecordRepository = emrRecordRepository;
        this.versionMapper = versionMapper;
        this.signatureMapper = signatureMapper;
        this.archiveMapper = archiveMapper;
        this.evidenceMapper = evidenceMapper;
        this.toolCallMapper = toolCallMapper;
        this.encounterRepository = encounterRepository;
        this.wardRepository = wardRepository;
        this.filePort = filePort;
        this.staffPort = staffPort;
        this.outpatientPort = outpatientPort;
        this.idempotencyGuard = idempotencyGuard;
        this.exportStore = exportStore;
        this.objectMapper = objectMapper;
        this.sqlSession = sqlSession;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.clock = clock;
    }
    public ArchiveProposal propose(String encounterId, String recordId, String versionId, String archiveType) {
        AuthenticatedActor actor = requireHuman();
        long record = EmrIds.parse(recordId, "病历编号");
        long version = EmrIds.parse(versionId, "版本编号");
        String type = requiredFormat(archiveType, "归档格式不能为空");
        EmrRecordEntity current = requireRecord(record);
        WorkstationGuard.assertEmrCategoryAllowed(actor, current.getEmrCategory());
        WorkstationGuard.assertOutpatientArchiveToolAllowed(actor, encounterId, current.getEmrCategory());
        assertArchiveRole(actor, current);
        if (current.getEncounterId() != null) {
            long encounter = EmrIds.parse(encounterId, "住院编号");
            if (!Objects.equals(current.getEncounterId(), encounter)) { throw new DomainExceptions.ValidationException("病历不属于当前住院记录"); }
        }
        Prepared prepared = prepare(actor, current, version, type);
        return write(() -> {
            refresh();
            EmrRecordEntity locked = lockRecord(record);
            EmrRecordVersionEntity freshVersion = requireVersion(locked, version);
            assertSigned(locked, freshVersion);
            return insertProposal(actor, prepared.doctorId(), locked, freshVersion, type);
        });
    }
    public ExportResult export(String recordId, String idempotencyKey, ExportEmrRequest command) {
        AuthenticatedActor actor = requireReader();
        if (command == null) { throw new DomainExceptions.ValidationException("请求体不能为空"); }
        long record = EmrIds.parse(recordId, "病历编号");
        return idempotencyGuard.execute(actor.userId(), "F-13:" + record, idempotencyKey, json(command), () ->
                exportAfterGuard(actor, record, command));
    }
    public ExportFile download(String exportId) {
        AuthenticatedActor actor = requireReader();
        if (exportId == null || exportId.isBlank()) { throw new DomainExceptions.ResourceNotFoundException("导出文件不存在"); }
        ExportFile file = exportStore.get(exportId.trim());
        if (file == null) { throw new DomainExceptions.ResourceNotFoundException("导出文件不存在"); }
        if (file.expiresAt() != null && file.expiresAt().isBefore(OffsetDateTime.now(clock))) {
            exportStore.remove(file.exportId());
            throw new DomainExceptions.ResourceNotFoundException("导出文件已过期");
        }
        EmrRecordEntity record = requireRecord(file.recordId());
        WorkstationGuard.assertEmrCategoryAllowed(actor, record.getEmrCategory());
        assertScope(actor, record);
        return file;
    }
    ExportResult exportAfterGuard(AuthenticatedActor actor, long recordId, ExportEmrRequest command) {
        long versionId = EmrIds.parse(command.versionId(), "版本编号");
        String format = requiredFormat(command.format(), "导出格式不能为空");
        boolean evidence = Boolean.TRUE.equals(command.includeEvidence());
        EmrRecordEntity record = requireRecord(recordId);
        assertScope(actor, record);
        EmrRecordVersionEntity version = requireVersion(record, versionId);
        assertConfirmed(record, version);
        byte[] payload = render(format, record, version, evidence);
        String exportId = IdWorker.getIdStr();
        String fileName = "emr-" + recordId + ("PDF".equals(format) ? ".pdf" : ".json");
        String contentType = "PDF".equals(format) ? "application/pdf" : "application/json";
        upload(new FileUpload(fileName, contentType, payload, FilePort.BIZ_EMR_ATTACHMENT, exportId), "EMR_EXPORT:" + exportId);
        OffsetDateTime expiresAt = OffsetDateTime.now(clock).plusMinutes(15);
        long encounterId = record.getEncounterId() == null ? 0L : record.getEncounterId();
        exportStore.put(new ExportFile(exportId, encounterId, recordId, format, fileName, contentType, payload, expiresAt));
        return new ExportResult( exportId, EmrIds.text(recordId), EmrIds.text(versionId), format, fileName, "/api/inpatient/v1/emr-exports/" + exportId + "/download", expiresAt
        );
    }
    ArchiveProposal insertProposal( AuthenticatedActor actor, long doctorId, EmrRecordEntity record, EmrRecordVersionEntity version, String type
    ) {
        LocalDateTime now = AdmissionRules.utcNow(clock);
        String confirmationId = "c" + UUID.randomUUID().toString().replace("-", "");
        AiToolCallEntity call = newToolCall(actor, auditEncounter(record), PROPOSE, "WRITE_SUGGEST", "PENDING_CONFIRM");
        call.setStatus("PENDING_CONFIRM");
        // 令牌哈希存库：明文只经 ArchiveProposal 返回一次，库内只存 SHA-256。
        call.setConfirmationId(ConfirmTokenHasher.hash(confirmationId));
        call.setRequestArgsJson(binding(record, EmrIds.text(version.getId()), version.getContentHash(), type));
        call.setResponseSummaryJson("{\"status\":\"PENDING_CONFIRM\"}");
        call.setFinishedAt(now);
        call.setConfirmedBy(doctorId);
        insert(() -> toolCallMapper.insert(call), "归档建议已存在");
        return new ArchiveProposal(confirmationId, EmrIds.text(call.getId()), "PENDING_CONFIRM", true);
    }
    void rejectToken( AuthenticatedActor actor, EmrRecordEntity record, ArchiveEmrRequest command, String hash, String type
    ) {
        write(() -> {
            insertBlocked(actor, record, command, hash, type);
            return Boolean.TRUE;
        });
        throw new DomainExceptions.ConfirmationRequiredException(TOKEN_MESSAGE);
    }
    void insertBlocked( AuthenticatedActor actor, EmrRecordEntity record, ArchiveEmrRequest command, String hash, String type
    ) {
        LocalDateTime now = AdmissionRules.utcNow(clock);
        AiToolCallEntity blocked = newToolCall(actor, auditEncounter(record), COMMIT, "WRITE_COMMIT", "BLOCKED");
        blocked.setStatus("BLOCKED");
        String supplied = command.confirmationId() == null ? "" : command.confirmationId().trim();
        // 拦截审计同样只存哈希，不把入参令牌明文落库。
        blocked.setConfirmationId(supplied.isEmpty() ? null : ConfirmTokenHasher.hash(supplied));
        blocked.setRequestArgsJson(binding(record, safeVersion(command.versionId()), hash, type));
        blocked.setResponseSummaryJson("{\"status\":\"BLOCKED\"}");
        blocked.setErrorCode(Integer.toString(ErrorCode.CONFIRMATION_REQUIRED.getCode()));
        blocked.setFinishedAt(now);
        blocked.setDurationMs(0);
        insert(() -> toolCallMapper.insert(blocked), "拦截审计已存在");
    }
    Claim claimToken( AuthenticatedActor actor, EmrRecordEntity record, EmrRecordVersionEntity version, String type, long tokenId, ArchiveEmrRequest command
    ) {
        refresh();
        AiToolCallEntity locked = lockToolCall(tokenId);
        if (!tokenHeld(locked, actor, record, version, type, "PENDING_CONFIRM")) {
            insertBlocked(actor, record, command, version.getContentHash(), type);
            return new Claim(false, tokenId);
        }
        locked.setStatus(CLAIMED);
        locked.setUpdatedBy(EmrIds.actorId(actor));
        keepStoredJson(locked);
        PersistenceFailures.update(() -> toolCallMapper.updateById(locked), "确认令牌状态冲突");
        return new Claim(true, tokenId);
    }
    void releaseClaim(long tokenId) {
        try {
            write(() -> {
                refresh();
                AiToolCallEntity token = lockToolCall(tokenId);
                if (CLAIMED.equals(token.getStatus())) {
                    token.setStatus("PENDING_CONFIRM");
                    keepStoredJson(token);
                    PersistenceFailures.update(() -> toolCallMapper.updateById(token), "确认令牌状态冲突");
                }
                return Boolean.TRUE;
            });
        } catch (RuntimeException ignored) {
            // 释放失败不能盖住原来的归档错误
        }
    }
    void auditToolFailure( AuthenticatedActor actor, EmrRecordEntity record, long versionId, String hash, String type, String errorCode
    ) {
        try {
            write(() -> {
                AiToolCallEntity failed = newToolCall(actor, auditEncounter(record), COMMIT, "WRITE_COMMIT", "FAILED");
                failed.setRequestArgsJson(binding(record, EmrIds.text(versionId), hash, type));
                failed.setResponseSummaryJson("{\"status\":\"FAILED\"}");
                failed.setErrorCode(errorCode);
                failed.setFinishedAt(AdmissionRules.utcNow(clock));
                failed.setDurationMs(0);
                insert(() -> toolCallMapper.insert(failed), "归档失败审计已存在");
                return Boolean.TRUE;
            });
        } catch (RuntimeException ignored) {
            // 审计失败不能盖住 COM-12 错误
        }
    }
    static void keepStoredJson(AiToolCallEntity token) {
        token.setRequestArgsJson(null);
        token.setResponseSummaryJson(null);
    }
    boolean tokenMatches( AiToolCallEntity token, AuthenticatedActor actor, EmrRecordEntity record, EmrRecordVersionEntity version, String type
    ) {
        return tokenHeld(token, actor, record, version, type, "PENDING_CONFIRM");
    }
    boolean tokenHeld( AiToolCallEntity token, AuthenticatedActor actor, EmrRecordEntity record, EmrRecordVersionEntity version, String type, String status
    ) {
        if (token == null || !status.equals(token.getStatus()) || !PROPOSE.equals(token.getToolName())) { return false; }
        if (!Objects.equals(token.getCreatedBy(), EmrIds.actorId(actor))) { return false; }
        LocalDateTime created = token.getCreatedAt() == null ? token.getStartedAt() : token.getCreatedAt();
        // D-17 归档确认令牌 5 分钟有效（原 15 分钟）。
        if (created == null || created.plusMinutes(5).isBefore(AdmissionRules.utcNow(clock))) { return false; }
        var args = ConfigJson.read(objectMapper, token.getRequestArgsJson());
        if (args == null || !args.isObject()) { return false; }
        return Objects.equals(args.path("recordId").asText(), EmrIds.text(record.getId()))
                && Objects.equals(args.path("versionId").asText(), EmrIds.text(version.getId()))
                && Objects.equals(args.path("contentHash").asText(), version.getContentHash())
                && Objects.equals(args.path("archiveType").asText(), type);
    }
    AiToolCallEntity locateToken(String confirmationId) {
        if (confirmationId == null || confirmationId.isBlank()) { return null; }
        // 双读过渡：哈希优先、存量明文兜底（5 分钟 TTL 内自然失效）。
        String supplied = confirmationId.trim();
        List<AiToolCallEntity> rows = toolCallMapper.selectList(new LambdaQueryWrapper<AiToolCallEntity>()
                .in(AiToolCallEntity::getConfirmationId, ConfirmTokenHasher.hash(supplied), supplied)
                .eq(AiToolCallEntity::getToolName, PROPOSE)
                .orderByDesc(AiToolCallEntity::getId)
                .last("LIMIT 2"));
        if (rows.isEmpty()) { return null; }
        return rows.stream()
                .filter(row -> ConfirmTokenHasher.hash(supplied).equals(row.getConfirmationId()))
                .findFirst().orElse(rows.get(0));
    }
    String optionalArchiveType(String raw, AiToolCallEntity token) {
        if (raw != null && !raw.isBlank()) { return requiredFormat(raw, "归档格式不能为空"); }
        if (token != null) {
            var args = ConfigJson.read(objectMapper, token.getRequestArgsJson());
            String bound = args == null ? "" : args.path("archiveType").asText("");
            if (!bound.isBlank()) { return requiredFormat(bound, "归档格式不能为空"); }
        }
        return "JSON";
    }
    static String requiredFormat(String raw, String emptyMessage) {
        if (raw == null || raw.isBlank()) { throw new DomainExceptions.ValidationException(emptyMessage); }
        String value = raw.trim().toUpperCase(Locale.ROOT);
        if (!Set.of("PDF", "JSON").contains(value)) { throw new DomainExceptions.ValidationException("格式只允许 JSON 或 PDF"); }
        return value;
    }
    Prepared prepare(AuthenticatedActor actor, EmrRecordEntity record, long versionId, String type) {
        WorkstationGuard.assertEmrCategoryAllowed(actor, record.getEmrCategory());
        assertScope(actor, record);
        EmrRecordVersionEntity version = requireVersion(record, versionId);
        assertSigned(record, version);
        StaffPort.DoctorBrief doctor = requireDoctor(actor, record.getDepartmentId());
        long doctorId = EmrIds.parse(doctor.doctorId(), "医生编号");
        if (EmrRules.OUTPATIENT.equals(record.getEmrCategory())
                && !Objects.equals(record.getAuthorDoctorId(), doctorId)
                && !Objects.equals(record.getSignedBy(), doctorId)) {
            throw new DomainExceptions.AccessDeniedForResourceException("门诊病历须由接诊医生归档");
        }
        return new Prepared(record, version, doctorId, type);
    }
    void assertConfirmed(EmrRecordEntity record, EmrRecordVersionEntity version) {
        if (!EmrRules.SIGNED.equals(record.getStatus()) && !EmrRules.ARCHIVED.equals(record.getStatus())) { throw new DomainExceptions.StateConflictException("只能导出已确认的病历版本"); }
        if (!EmrRules.SIGNED.equals(version.getVersionStatus()) && !EmrRules.ARCHIVED.equals(version.getVersionStatus())) { throw new DomainExceptions.StateConflictException("只能导出已确认的病历版本"); }
        assertHashAndSignature(record, version);
    }
    void assertSigned(EmrRecordEntity record, EmrRecordVersionEntity version) {
        if (EmrRules.VOID.equals(record.getStatus())) { throw new DomainExceptions.StateConflictException("已作废病历不能归档"); }
        boolean resumable = PENDING.equals(currentArchiveStatus(record.getId(), version.getId()));
        if (!EmrRules.SIGNED.equals(record.getStatus()) && !resumable) { throw new DomainExceptions.StateConflictException("只有已签名病历可以归档"); }
        if (!EmrRules.SIGNED.equals(version.getVersionStatus()) && !EmrRules.ARCHIVED.equals(version.getVersionStatus()) && !resumable) { throw new DomainExceptions.StateConflictException("只有已签名病历可以归档"); }
        assertHashAndSignature(record, version);
    }
    void assertHashAndSignature(EmrRecordEntity record, EmrRecordVersionEntity version) {
        String hash = version.getContentHash();
        if (hash == null || !SHA256.matcher(hash).matches()) { throw new DomainExceptions.StateConflictException("病历版本缺少内容哈希"); }
        List<EmrSignatureEntity> signatures = signatureMapper.selectList(new LambdaQueryWrapper<EmrSignatureEntity>()
                .eq(EmrSignatureEntity::getRecordId, record.getId())
                .eq(EmrSignatureEntity::getVersionId, version.getId())
                .eq(EmrSignatureEntity::getStatus, "VALID"));
        boolean matched = false;
        for (EmrSignatureEntity signature : signatures) {
            if (Objects.equals(signature.getContentHash(), hash)) {
                matched = true;
                break;
            }
        }
        if (!matched) { throw new DomainExceptions.StateConflictException("缺少与当前版本一致的有效签名"); }
    }
    String currentArchiveStatus(long recordId, long versionId) {
        List<EmrArchiveEntity> rows = archiveMapper.selectList(new LambdaQueryWrapper<EmrArchiveEntity>()
                .eq(EmrArchiveEntity::getRecordId, recordId)
                .eq(EmrArchiveEntity::getVersionId, versionId)
                .eq(EmrArchiveEntity::getStatus, PENDING)
                .last("LIMIT 1"));
        return rows.isEmpty() ? null : rows.get(0).getStatus();
    }
    void assertScope(AuthenticatedActor actor, EmrRecordEntity record) {
        WorkstationGuard.assertEmrCategoryAllowed(actor, record.getEmrCategory());
        if (outpatient(record)) {
            assertOutpatientScope(actor, record);
            return;
        }
        InpatientEncounterEntity encounter = encounterRepository.selectById(record.getEncounterId());
        if (encounter == null) { throw new DomainExceptions.ResourceNotFoundException("住院记录不存在"); }
        String wardCode = null;
        if (encounter.getWardId() != null) {
            WardEntity ward = wardRepository.selectById(encounter.getWardId());
            wardCode = ward == null ? null : ward.getWardCode();
        }
        ClinicalAccess.assertCanRead(actor, encounter.getAdmittingDepartmentId(), encounter.getWardId(), wardCode);
    }
    void assertOutpatientScope(AuthenticatedActor actor, EmrRecordEntity record) {
        ClinicalAccess.assertOutpatientRead(actor, record, staffPort, outpatientPort);
    }
    static boolean outpatient(EmrRecordEntity record) {
        return ClinicalAccess.outpatient(record);
    }
    static long auditEncounter(EmrRecordEntity record) {
        return record.getEncounterId() == null ? 0L : record.getEncounterId();
    }
    static String safeVersion(String raw) {
        if (raw == null) { return ""; }
        String trimmed = raw.trim();
        try {
            return EmrIds.text(EmrIds.parse(trimmed, "版本编号"));
        } catch (RuntimeException ex) {
            return trimmed.length() > 64 ? trimmed.substring(0, 64) : trimmed;
        }
    }
    void assertArchiveRole(AuthenticatedActor actor, EmrRecordEntity record) {
        if (actor.hasRole(RoleCode.ADMIN) || actor.hasRole(RoleCode.QC_OFFICER)
                || actor.hasRole(RoleCode.NURSE) || actor.hasRole(RoleCode.HEAD_NURSE)) {
            throw new DomainExceptions.AccessDeniedForResourceException("当前角色不能归档病历");
        }
        if (!EmrRules.OUTPATIENT.equals(record.getEmrCategory())
                && !actor.hasRole(RoleCode.ATTENDING)
                && !actor.hasRole(RoleCode.CHIEF)) {
            throw new DomainExceptions.AccessDeniedForResourceException("住院病历须由主治或主任医师归档");
        }
    }
    byte[] render(String type, EmrRecordEntity record, EmrRecordVersionEntity version, boolean includeEvidence) {
        List<SectionView> sections = EmrTexts.read(objectMapper, version.getContentJson());
        List<EmrEvidenceEntity> evidences = includeEvidence
                ? evidenceMapper.selectList(new LambdaQueryWrapper<EmrEvidenceEntity>()
                .eq(EmrEvidenceEntity::getVersionId, version.getId()))
                : List.of();
        if ("PDF".equals(type)) {
            List<String> lines = new ArrayList<>();
            lines.add("recordId=" + record.getId());
            lines.add("versionId=" + version.getId());
            lines.add("hash=" + version.getContentHash());
            lines.add("archiveType=" + type);
            for (SectionView section : sections) {
                lines.add("section " + section.code() + " " + section.title());
                lines.add(section.content());
            }
            for (EmrEvidenceEntity evidence : evidences) {
                lines.add("evidence " + evidence.getSourceType() + " " + evidence.getExcerpt());
            }
            return EmrPdf.render(record.getTitle(), lines);
        }
        ObjectNode root = objectMapper.createObjectNode();
        root.put("recordId", EmrIds.text(record.getId()));
        root.put("versionId", EmrIds.text(version.getId()));
        root.put("contentHash", version.getContentHash());
        root.put("archiveType", type);
        root.put("title", record.getTitle());
        ArrayNode sectionNode = root.putArray("sections");
        for (SectionView section : sections) {
            ObjectNode item = sectionNode.addObject();
            item.put("code", section.code());
            item.put("title", section.title());
            item.put("content", section.content());
        }
        if (includeEvidence) {
            ArrayNode evidenceNode = root.putArray("evidence");
            for (EmrEvidenceEntity evidence : evidences) {
                ObjectNode item = evidenceNode.addObject();
                item.put("sourceType", evidence.getSourceType());
                item.put("excerpt", evidence.getExcerpt());
            }
        }
        return ConfigJson.write(objectMapper, root).getBytes(StandardCharsets.UTF_8);
    }
    FilePort.FileMeta upload(FileUpload upload, String key) {
        try {
            return filePort.uploadFile(upload, key);
        } catch (DomainExceptions.ExternalServiceException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            throw new DomainExceptions.ExternalServiceException("COM-12 文件服务暂不可用", ex);
        }
    }
    static long numericFileId(FilePort.FileMeta meta) {
        if (meta == null || meta.fileId() == null || meta.fileId().isBlank()
                || !meta.fileId().chars().allMatch(Character::isDigit)) {
            throw new DomainExceptions.ExternalServiceException("COM-12 未返回数字文件编号");
        }
        try {
            return Long.parseLong(meta.fileId());
        } catch (NumberFormatException ex) {
            throw new DomainExceptions.ExternalServiceException("COM-12 未返回数字文件编号");
        }
    }
    String binding(EmrRecordEntity record, String versionId, String hash, String type) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("recordId", EmrIds.text(record.getId()));
        node.put("versionId", versionId == null ? "" : versionId);
        node.put("contentHash", hash == null ? "" : hash);
        node.put("archiveType", type == null ? "" : type);
        node.put("emrCategory", outpatient(record) ? EmrRules.OUTPATIENT : EmrRules.INPATIENT);
        if (record.getRegistrationId() != null) { node.put("registrationId", EmrIds.text(record.getRegistrationId())); }
        return ConfigJson.write(objectMapper, node);
    }
    AiToolCallEntity newToolCall( AuthenticatedActor actor, Long encounterId, String toolName, String mode, String status
    ) {
        LocalDateTime now = AdmissionRules.utcNow(clock);
        AiToolCallEntity call = new AiToolCallEntity();
        call.setVersion(0);
        call.setTraceId(EmrIds.clip(TraceContext.currentTraceId(), 64));
        call.setEncounterId(encounterId == null ? 0L : encounterId);
        call.setToolName(toolName);
        call.setToolVersion("1");
        call.setCallMode(mode);
        call.setStatus(status);
        call.setStartedAt(now);
        call.setCreatedBy(EmrIds.actorId(actor));
        call.setUpdatedBy(EmrIds.actorId(actor));
        return call;
    }
    EmrRecordEntity lockRecord(long id) {
        List<EmrRecordEntity> rows = emrRecordRepository.selectList(new LambdaQueryWrapper<EmrRecordEntity>()
                .eq(EmrRecordEntity::getId, id)
                .last("FOR UPDATE"));
        if (rows.isEmpty()) { throw new DomainExceptions.ResourceNotFoundException("病历不存在"); }
        return rows.get(0);
    }
    AiToolCallEntity lockToolCall(long id) {
        List<AiToolCallEntity> rows = toolCallMapper.selectList(new LambdaQueryWrapper<AiToolCallEntity>()
                .eq(AiToolCallEntity::getId, id)
                .last("FOR UPDATE"));
        if (rows.isEmpty()) { throw new DomainExceptions.ConfirmationRequiredException(TOKEN_MESSAGE); }
        return rows.get(0);
    }
    EmrRecordEntity requireRecord(long id) {
        EmrRecordEntity record = emrRecordRepository.selectById(id);
        if (record == null) { throw new DomainExceptions.ResourceNotFoundException("病历不存在"); }
        return record;
    }
    EmrRecordVersionEntity requireVersion(EmrRecordEntity record, long versionId) {
        EmrRecordVersionEntity version = versionMapper.selectById(versionId);
        if (version == null || !Objects.equals(version.getRecordId(), record.getId())) { throw new DomainExceptions.ResourceNotFoundException("病历版本不存在"); }
        return version;
    }
    StaffPort.DoctorBrief requireDoctor(AuthenticatedActor actor, Long departmentId) {
        StaffPort.DoctorIdentity identity;
        try {
            identity = staffPort.getDoctorByUser(actor.userId());
        } catch (DomainExceptions.ResourceNotFoundException ex) {
            throw new DomainExceptions.AccessDeniedForResourceException("当前账号没有可用的医生档案");
        }
        if (identity == null || identity.doctorId() == null || !"ACTIVE".equals(identity.status())) { throw new DomainExceptions.AccessDeniedForResourceException("医生未启用"); }
        try {
            return staffPort.getDoctor(identity.doctorId(), departmentId == null ? null : Long.toString(departmentId));
        } catch (DomainExceptions.ResourceNotFoundException ex) {
            throw new DomainExceptions.AccessDeniedForResourceException("当前账号没有可用的医生档案");
        }
    }
    static AuthenticatedActor requireHuman() {
        return ActorContext.requireStaff();
    }
    static AuthenticatedActor requireReader() {
        return ActorContext.requireRole( RoleCode.RESIDENT, RoleCode.ATTENDING, RoleCode.CHIEF, RoleCode.NURSE, RoleCode.HEAD_NURSE, RoleCode.QC_OFFICER, RoleCode.ADMIN);
    }
    String json(Object body) {
        try {
            return objectMapper.writeValueAsString(body);
        } catch (JsonProcessingException ex) {
            throw new DomainExceptions.ValidationException("请求体无法序列化");
        }
    }
    void refresh() {
        sqlSession.flushStatements();
        sqlSession.clearCache();
    }
    <T> T write(Supplier<T> action) {
        T result = transactionTemplate.execute(status -> action.get());
        if (result == null) { throw new IllegalStateException("写事务没有返回结果"); }
        return result;
    }
    static void insert(java.util.function.IntSupplier action, String duplicate) {
        int rows = PersistenceFailures.insert(action, duplicate);
        if (rows != 1) { throw new IllegalStateException("插入没有写入一行"); }
    }
}
record Prepared(EmrRecordEntity record, EmrRecordVersionEntity version, long doctorId, String type) {
}
record Claim(boolean held, long tokenId) {
}
