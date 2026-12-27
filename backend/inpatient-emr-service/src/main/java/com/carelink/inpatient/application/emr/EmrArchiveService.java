package com.carelink.inpatient.application.emr;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.carelink.inpatient.application.admission.AdmissionRules;
import com.carelink.inpatient.application.common.ConfirmTokenHasher;
import com.carelink.inpatient.application.compensation.CompensationEnqueuer;
import com.carelink.inpatient.application.common.ConfigJson;
import com.carelink.inpatient.application.common.PersistenceFailures;
import com.carelink.inpatient.application.emr.EmrArchiveModels.ArchiveEmrRequest;
import com.carelink.inpatient.application.emr.EmrArchiveModels.ArchiveProposal;
import com.carelink.inpatient.application.emr.EmrArchiveModels.ArchiveResult;
import com.carelink.inpatient.application.emr.EmrArchiveModels.ExportEmrRequest;
import com.carelink.inpatient.application.emr.EmrArchiveModels.ExportResult;
import com.carelink.inpatient.application.emr.EmrExportStore.ExportFile;
import com.carelink.inpatient.application.emr.EmrTexts.SectionView;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.domain.exception.ErrorCode;
import com.carelink.inpatient.infrastructure.idempotency.IdempotencyGuard;
import com.carelink.inpatient.application.port.FilePort;
import com.carelink.inpatient.application.port.FilePort.FileUpload;
import com.carelink.inpatient.application.port.OutpatientPort;
import com.carelink.inpatient.application.port.StaffPort;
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
import com.carelink.inpatient.application.port.EmrRecordRepository;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrRecordVersionMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrSignatureMapper;
import com.carelink.inpatient.application.port.InpatientEncounterRepository;
import com.carelink.inpatient.application.port.WardRepository;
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
public class EmrArchiveService {

    private static final String PENDING = "PENDING_UPLOAD";
    private static final String ACTIVE = "ACTIVE";
    private static final String SUPERSEDED = "SUPERSEDED";
    private static final String PROPOSE = "propose_emr_archive";
    private static final String COMMIT = "archive_emr_record";
    private static final String TOKEN_MESSAGE = "确认令牌无效、过期或绑定对象不符";
    private static final String CLAIMED = "CLAIMED";
    private static final Pattern SHA256 = Pattern.compile("[0-9a-fA-F]{64}");

    private final EmrRecordRepository emrRecordRepository;
    private final EmrRecordVersionMapper versionMapper;
    private final EmrSignatureMapper signatureMapper;
    private final EmrArchiveMapper archiveMapper;
    private final EmrEvidenceMapper evidenceMapper;
    private final AiToolCallMapper toolCallMapper;
    private final InpatientEncounterRepository encounterRepository;
    private final WardRepository wardRepository;
    private final FilePort filePort;
    private final StaffPort staffPort;
    private final OutpatientPort outpatientPort;
    private final IdempotencyGuard idempotencyGuard;
    private final EmrExportStore exportStore;
    private final ObjectMapper objectMapper;
    private final SqlSession sqlSession;
    private final TransactionTemplate transactionTemplate;
    private final Clock clock;
    private CompensationEnqueuer compensationEnqueuer;

    /** 补偿落单（可选注入：手动构造的单测可缺省，生产由 Spring 注入）。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setCompensationEnqueuer(CompensationEnqueuer compensationEnqueuer) {
        this.compensationEnqueuer = compensationEnqueuer;
    }

    public EmrArchiveService(
            EmrRecordRepository emrRecordRepository,
            EmrRecordVersionMapper versionMapper,
            EmrSignatureMapper signatureMapper,
            EmrArchiveMapper archiveMapper,
            EmrEvidenceMapper evidenceMapper,
            AiToolCallMapper toolCallMapper,
            InpatientEncounterRepository encounterRepository,
            WardRepository wardRepository,
            FilePort filePort,
            StaffPort staffPort,
            OutpatientPort outpatientPort,
            IdempotencyGuard idempotencyGuard,
            EmrExportStore exportStore,
            ObjectMapper objectMapper,
            SqlSession sqlSession,
            PlatformTransactionManager transactionManager,
            Clock clock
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
            if (!Objects.equals(current.getEncounterId(), encounter)) {
                throw new DomainExceptions.ValidationException("病历不属于当前住院记录");
            }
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

    public ArchiveResult archive(String recordId, String idempotencyKey, ArchiveEmrRequest command) {
        return archive(recordId, idempotencyKey, command, true);
    }

    /**
     * @param auditUploadFailure F-12 由本服务写入 FAILED。K-02 传 false，改由工具层记一条，避免同一次上传失败写两行。
     */
    public ArchiveResult archive(String recordId, String idempotencyKey, ArchiveEmrRequest command, boolean auditUploadFailure) {
        AuthenticatedActor actor = requireHuman();
        if (command == null) {
            throw new DomainExceptions.ValidationException("请求体不能为空");
        }
        long record = EmrIds.parse(recordId, "病历编号");
        EmrRecordEntity current = requireRecord(record);
        WorkstationGuard.assertEmrCategoryAllowed(actor, current.getEmrCategory());
        assertArchiveRole(actor, current);
        return idempotencyGuard.execute(actor.userId(), "F-12:" + record, idempotencyKey, json(command), () ->
                archiveAfterGuard(actor, record, command, auditUploadFailure));
    }

    public ExportResult export(String recordId, String idempotencyKey, ExportEmrRequest command) {
        AuthenticatedActor actor = requireReader();
        if (command == null) {
            throw new DomainExceptions.ValidationException("请求体不能为空");
        }
        long record = EmrIds.parse(recordId, "病历编号");
        return idempotencyGuard.execute(actor.userId(), "F-13:" + record, idempotencyKey, json(command), () ->
                exportAfterGuard(actor, record, command));
    }

    public ExportFile download(String exportId) {
        AuthenticatedActor actor = requireReader();
        if (exportId == null || exportId.isBlank()) {
            throw new DomainExceptions.ResourceNotFoundException("导出文件不存在");
        }
        ExportFile file = exportStore.get(exportId.trim());
        if (file == null) {
            throw new DomainExceptions.ResourceNotFoundException("导出文件不存在");
        }
        if (file.expiresAt() != null && file.expiresAt().isBefore(OffsetDateTime.now(clock))) {
            exportStore.remove(file.exportId());
            throw new DomainExceptions.ResourceNotFoundException("导出文件已过期");
        }
        EmrRecordEntity record = requireRecord(file.recordId());
        WorkstationGuard.assertEmrCategoryAllowed(actor, record.getEmrCategory());
        assertScope(actor, record);
        return file;
    }

    /**
     * 归档补偿恢复（补偿扫描调用）：PENDING_UPLOAD 归档以原幂等键重传并激活。
     * 确认令牌在首次归档时已校验，此处按归档行事实恢复，不再要求令牌（多半已过期）。
     * 病历已作废或已有更新版本归档生效时，待上传行标 VOID 收尾，不覆盖新归档。
     *
     * @return 是否已收尾（激活或作废）；上传仍失败抛错由补偿退避重试
     */
    public boolean recoverPendingArchive(long archiveId, long actorId) {
        EmrArchiveEntity archive = archiveMapper.selectById(archiveId);
        if (archive == null || !PENDING.equals(archive.getStatus())) {
            return true;
        }
        EmrRecordEntity record = requireRecord(archive.getRecordId());
        EmrRecordVersionEntity version = requireVersion(record, archive.getVersionId());
        if (EmrRules.VOID.equals(record.getStatus()) || staleAgainstActiveArchive(archive)) {
            write(() -> {
                EmrArchiveEntity locked = lockArchive(archiveId);
                if (PENDING.equals(locked.getStatus())) {
                    locked.setStatus("VOID");
                    locked.setUpdatedBy(actorId);
                    PersistenceFailures.update(() -> archiveMapper.updateById(locked), "归档状态冲突");
                }
                return Boolean.TRUE;
            });
            return true;
        }
        assertHashAndSignature(record, version);
        String type = archive.getArchiveType() == null ? "PDF" : archive.getArchiveType();
        byte[] payload = render(type, record, version, false);
        String fileName = archive.getArchiveNo() + ("PDF".equals(type) ? ".pdf" : ".json");
        String contentType = "PDF".equals(type) ? "application/pdf" : "application/json";
        FilePort.FileMeta uploaded = upload(
                new FileUpload(fileName, contentType, payload, FilePort.BIZ_EMR_ARCHIVE,
                        Long.toString(archive.getId())),
                "EMR_ARCHIVE:" + archive.getId());
        long fileId = numericFileId(uploaded);
        AuthenticatedActor system = new AuthenticatedActor(
                Long.toString(actorId), "system-compensation",
                Set.of(RoleCode.ADMIN), Set.of(), null, "SYSTEM");
        write(() -> activateRecovered(system, archiveId, type, fileId));
        return true;
    }

    /** 已有生效归档且版本不同（更新版本已归档）：本待上传行为过期残留。 */
    private boolean staleAgainstActiveArchive(EmrArchiveEntity archive) {
        List<EmrArchiveEntity> active = archiveMapper.selectList(new LambdaQueryWrapper<EmrArchiveEntity>()
                .eq(EmrArchiveEntity::getRecordId, archive.getRecordId())
                .eq(EmrArchiveEntity::getStatus, ACTIVE));
        return active.stream().anyMatch(row -> !Objects.equals(row.getId(), archive.getId()));
    }

    private Boolean activateRecovered(AuthenticatedActor actor, long archiveId, String type, long fileId) {
        refresh();
        EmrArchiveEntity archive = lockArchive(archiveId);
        if (!PENDING.equals(archive.getStatus())) {
            return Boolean.TRUE;
        }
        EmrRecordEntity record = lockRecord(archive.getRecordId());
        EmrRecordVersionEntity version = requireVersion(record, archive.getVersionId());
        assertHashAndSignature(record, version);
        LocalDateTime now = AdmissionRules.utcNow(clock);
        long userId = EmrIds.actorId(actor);
        AiToolCallEntity commit = newToolCall(actor, auditEncounter(record), COMMIT, "WRITE_COMMIT", "SUCCEEDED");
        commit.setRequestArgsJson(binding(record, EmrIds.text(version.getId()), version.getContentHash(), type));
        commit.setResponseSummaryJson("{\"status\":\"SUCCEEDED\",\"recovered\":true}");
        commit.setFinishedAt(now);
        commit.setDurationMs(0);
        insert(() -> toolCallMapper.insert(commit), "归档工具调用已存在");
        archive.setArchiveType(type);
        archive.setContentHash(version.getContentHash());
        archive.setFileId(fileId);
        archive.setStatus(ACTIVE);
        archive.setToolCallId(commit.getId());
        archive.setArchivedAt(now);
        archive.setQcRevisionNotice(0);
        archive.setUpdatedBy(userId);
        PersistenceFailures.update(() -> archiveMapper.updateById(archive), "归档状态冲突");
        closePrevious(record.getId(), archive.getId(), userId);
        version.setVersionStatus(EmrRules.ARCHIVED);
        PersistenceFailures.update(() -> versionMapper.updateById(version), "病历版本冲突");
        record.setStatus(EmrRules.ARCHIVED);
        record.setQcStatus(EmrRules.qcStatus(EmrRules.ARCHIVED, record.getDueAt(), now));
        record.setReviewStage(EmrRules.ARCHIVED);
        record.setArchivedAt(now);
        record.setUpdatedBy(userId);
        PersistenceFailures.update(() -> emrRecordRepository.updateById(record), "病历状态冲突");
        return Boolean.TRUE;
    }

    private ArchiveResult archiveAfterGuard(
            AuthenticatedActor actor,
            long recordId,
            ArchiveEmrRequest command,
            boolean auditUploadFailure
    ) {
        long versionId = EmrIds.parse(command.versionId(), "版本编号");
        EmrRecordEntity record = requireRecord(recordId);
        WorkstationGuard.assertEmrCategoryAllowed(actor, record.getEmrCategory());
        assertArchiveRole(actor, record);
        assertScope(actor, record);
        EmrRecordVersionEntity version = requireVersion(record, versionId);
        AiToolCallEntity token = locateToken(command.confirmationId());
        String type = optionalArchiveType(command.archiveType(), token);
        if (!tokenMatches(token, actor, record, version, type)) {
            rejectToken(actor, record, command, version.getContentHash(), type);
        }
        Claim claim = write(() -> claimToken(actor, record, version, type, token.getId(), command));
        if (!claim.held()) {
            throw new DomainExceptions.ConfirmationRequiredException(TOKEN_MESSAGE);
        }
        boolean finished = false;
        try {
            Prepared prepared = prepare(actor, record, versionId, type);
            EmrArchiveEntity pending = write(() -> ensurePending(actor, prepared, recordId, versionId, type));
            byte[] payload = render(type, prepared.record(), prepared.version(), false);
            String fileName = pending.getArchiveNo() + ("PDF".equals(type) ? ".pdf" : ".json");
            String contentType = "PDF".equals(type) ? "application/pdf" : "application/json";
            FilePort.FileMeta uploaded;
            try {
                uploaded = upload(
                        new FileUpload(fileName, contentType, payload, FilePort.BIZ_EMR_ARCHIVE, Long.toString(pending.getId())),
                        "EMR_ARCHIVE:" + pending.getId()
                );
            } catch (RuntimeException ex) {
                if (auditUploadFailure) {
                    auditToolFailure(actor, record, versionId, version.getContentHash(), type, "50010");
                }
                // 归档补偿：PENDING_UPLOAD 已落库，上传失败落补偿单，
                // 扫描以同幂等键重传并激活，不再等令牌过期后永久卡死。
                if (compensationEnqueuer != null) {
                    compensationEnqueuer.enqueueArchiveUpload(pending.getId(), EmrIds.actorId(actor));
                }
                throw ex;
            }
            long fileId = numericFileId(uploaded);
            ActivateOutcome outcome = write(() -> activate(
                    actor, prepared.doctorId(), recordId, versionId, pending.getId(), claim.tokenId(), type, fileId, command));
            if (outcome.blocked()) {
                throw new DomainExceptions.ConfirmationRequiredException(TOKEN_MESSAGE);
            }
            finished = true;
            return outcome.result();
        } finally {
            if (!finished) {
                releaseClaim(claim.tokenId());
            }
        }
    }

    private ExportResult exportAfterGuard(AuthenticatedActor actor, long recordId, ExportEmrRequest command) {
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
        return new ExportResult(
                exportId,
                EmrIds.text(recordId),
                EmrIds.text(versionId),
                format,
                fileName,
                "/api/inpatient/v1/emr-exports/" + exportId + "/download",
                expiresAt
        );
    }

    private EmrArchiveEntity ensurePending(
            AuthenticatedActor actor,
            Prepared prepared,
            long recordId,
            long versionId,
            String type
    ) {
        refresh();
        EmrRecordEntity locked = lockRecord(recordId);
        WorkstationGuard.assertEmrCategoryAllowed(actor, locked.getEmrCategory());
        EmrRecordVersionEntity version = requireVersion(locked, versionId);
        assertSigned(locked, version);
        List<EmrArchiveEntity> pending = archiveMapper.selectList(new LambdaQueryWrapper<EmrArchiveEntity>()
                .eq(EmrArchiveEntity::getRecordId, recordId)
                .eq(EmrArchiveEntity::getVersionId, versionId)
                .eq(EmrArchiveEntity::getStatus, PENDING)
                .last("FOR UPDATE"));
        if (!pending.isEmpty()) {
            return pending.get(0);
        }
        LocalDateTime now = AdmissionRules.utcNow(clock);
        EmrArchiveEntity row = new EmrArchiveEntity();
        row.setVersion(0);
        row.setArchiveNo("AR" + IdWorker.getIdStr());
        row.setRecordId(recordId);
        row.setVersionId(versionId);
        row.setArchiveType(type);
        row.setContentHash(version.getContentHash());
        row.setArchiveScope("SINGLE");
        row.setStatus(PENDING);
        row.setArchivedBy(prepared.doctorId());
        row.setArchivedAt(now);
        row.setQcRevisionNotice(0);
        row.setCreatedBy(EmrIds.actorId(actor));
        row.setUpdatedBy(EmrIds.actorId(actor));
        insert(() -> archiveMapper.insert(row), "归档号已存在");
        return row;
    }

    private ActivateOutcome activate(
            AuthenticatedActor actor,
            long doctorId,
            long recordId,
            long versionId,
            long archiveId,
            long tokenId,
            String type,
            long fileId,
            ArchiveEmrRequest command
    ) {
        refresh();
        AiToolCallEntity token = lockToolCall(tokenId);
        EmrRecordEntity record = lockRecord(recordId);
        WorkstationGuard.assertEmrCategoryAllowed(actor, record.getEmrCategory());
        EmrRecordVersionEntity version = requireVersion(record, versionId);
        if (!tokenHeld(token, actor, record, version, type, CLAIMED)) {
            insertBlocked(actor, record, command, version.getContentHash(), type);
            return new ActivateOutcome(null, true);
        }
        assertSigned(record, version);
        EmrArchiveEntity archive = lockArchive(archiveId);
        if (!PENDING.equals(archive.getStatus()) || !Objects.equals(archive.getRecordId(), recordId)
                || !Objects.equals(archive.getVersionId(), versionId)) {
            throw new DomainExceptions.StateConflictException("归档任务状态已变化");
        }
        LocalDateTime now = AdmissionRules.utcNow(clock);
        long userId = EmrIds.actorId(actor);
        AiToolCallEntity commit = newToolCall(actor, auditEncounter(record), COMMIT, "WRITE_COMMIT", "SUCCEEDED");
        commit.setRequestArgsJson(binding(record, EmrIds.text(versionId), version.getContentHash(), type));
        commit.setResponseSummaryJson("{\"status\":\"SUCCEEDED\"}");
        commit.setFinishedAt(now);
        commit.setDurationMs(0);
        insert(() -> toolCallMapper.insert(commit), "归档工具调用已存在");
        archive.setArchiveType(type);
        archive.setContentHash(version.getContentHash());
        archive.setFileId(fileId);
        archive.setStatus(ACTIVE);
        archive.setToolCallId(commit.getId());
        archive.setArchivedBy(doctorId);
        archive.setArchivedAt(now);
        archive.setQcRevisionNotice(0);
        archive.setUpdatedBy(userId);
        PersistenceFailures.update(() -> archiveMapper.updateById(archive), "归档状态冲突");
        closePrevious(recordId, archive.getId(), userId);
        version.setVersionStatus(EmrRules.ARCHIVED);
        PersistenceFailures.update(() -> versionMapper.updateById(version), "病历版本冲突");
        record.setStatus(EmrRules.ARCHIVED);
        record.setQcStatus(EmrRules.qcStatus(EmrRules.ARCHIVED, record.getDueAt(), now));
        record.setReviewStage(EmrRules.ARCHIVED);
        record.setArchivedAt(now);
        record.setUpdatedBy(userId);
        PersistenceFailures.update(() -> emrRecordRepository.updateById(record), "病历状态冲突");
        token.setStatus(SUPERSEDED);
        token.setConfirmedBy(userId);
        token.setFinishedAt(now);
        token.setUpdatedBy(userId);
        keepStoredJson(token);
        PersistenceFailures.update(() -> toolCallMapper.updateById(token), "确认令牌状态冲突");
        return new ActivateOutcome(result(archive, commit.getId(), EmrRules.ARCHIVED), false);
    }

    private void closePrevious(long recordId, long currentId, long userId) {
        List<EmrArchiveEntity> others = archiveMapper.selectList(new LambdaQueryWrapper<EmrArchiveEntity>()
                .eq(EmrArchiveEntity::getRecordId, recordId)
                .ne(EmrArchiveEntity::getId, currentId));
        for (EmrArchiveEntity other : others) {
            if ("VOID".equals(other.getStatus()) || PENDING.equals(other.getStatus())) {
                continue;
            }
            if (ACTIVE.equals(other.getStatus())) {
                other.setStatus(SUPERSEDED);
            }
            other.setSupersededByArchiveId(currentId);
            other.setQcRevisionNotice(0);
            other.setUpdatedBy(userId);
            PersistenceFailures.update(() -> archiveMapper.updateById(other), "历史归档状态冲突");
        }
    }

    private ArchiveProposal insertProposal(
            AuthenticatedActor actor,
            long doctorId,
            EmrRecordEntity record,
            EmrRecordVersionEntity version,
            String type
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

    private void rejectToken(
            AuthenticatedActor actor,
            EmrRecordEntity record,
            ArchiveEmrRequest command,
            String hash,
            String type
    ) {
        write(() -> {
            insertBlocked(actor, record, command, hash, type);
            return Boolean.TRUE;
        });
        throw new DomainExceptions.ConfirmationRequiredException(TOKEN_MESSAGE);
    }

    private void insertBlocked(
            AuthenticatedActor actor,
            EmrRecordEntity record,
            ArchiveEmrRequest command,
            String hash,
            String type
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

    private Claim claimToken(
            AuthenticatedActor actor,
            EmrRecordEntity record,
            EmrRecordVersionEntity version,
            String type,
            long tokenId,
            ArchiveEmrRequest command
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

    private void releaseClaim(long tokenId) {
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

    private void auditToolFailure(
            AuthenticatedActor actor,
            EmrRecordEntity record,
            long versionId,
            String hash,
            String type,
            String errorCode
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

    /**
     * H2 会把 JSON 列再包一层字符串。状态更新若把读出来的文本写回去，下次解析就不再是对象。
     */
    private static void keepStoredJson(AiToolCallEntity token) {
        token.setRequestArgsJson(null);
        token.setResponseSummaryJson(null);
    }

    private boolean tokenMatches(
            AiToolCallEntity token,
            AuthenticatedActor actor,
            EmrRecordEntity record,
            EmrRecordVersionEntity version,
            String type
    ) {
        return tokenHeld(token, actor, record, version, type, "PENDING_CONFIRM");
    }

    private boolean tokenHeld(
            AiToolCallEntity token,
            AuthenticatedActor actor,
            EmrRecordEntity record,
            EmrRecordVersionEntity version,
            String type,
            String status
    ) {
        if (token == null || !status.equals(token.getStatus()) || !PROPOSE.equals(token.getToolName())) {
            return false;
        }
        if (!Objects.equals(token.getCreatedBy(), EmrIds.actorId(actor))) {
            return false;
        }
        LocalDateTime created = token.getCreatedAt() == null ? token.getStartedAt() : token.getCreatedAt();
        // D-17 归档确认令牌 5 分钟有效（原 15 分钟）。
        if (created == null || created.plusMinutes(5).isBefore(AdmissionRules.utcNow(clock))) {
            return false;
        }
        var args = ConfigJson.read(objectMapper, token.getRequestArgsJson());
        if (args == null || !args.isObject()) {
            return false;
        }
        return Objects.equals(args.path("recordId").asText(), EmrIds.text(record.getId()))
                && Objects.equals(args.path("versionId").asText(), EmrIds.text(version.getId()))
                && Objects.equals(args.path("contentHash").asText(), version.getContentHash())
                && Objects.equals(args.path("archiveType").asText(), type);
    }

    private AiToolCallEntity locateToken(String confirmationId) {
        if (confirmationId == null || confirmationId.isBlank()) {
            return null;
        }
        // 双读过渡：哈希优先、存量明文兜底（5 分钟 TTL 内自然失效）。
        String supplied = confirmationId.trim();
        List<AiToolCallEntity> rows = toolCallMapper.selectList(new LambdaQueryWrapper<AiToolCallEntity>()
                .in(AiToolCallEntity::getConfirmationId, ConfirmTokenHasher.hash(supplied), supplied)
                .eq(AiToolCallEntity::getToolName, PROPOSE)
                .orderByDesc(AiToolCallEntity::getId)
                .last("LIMIT 2"));
        if (rows.isEmpty()) {
            return null;
        }
        return rows.stream()
                .filter(row -> ConfirmTokenHasher.hash(supplied).equals(row.getConfirmationId()))
                .findFirst().orElse(rows.get(0));
    }

    private Prepared prepare(AuthenticatedActor actor, EmrRecordEntity record, long versionId, String type) {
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

    private void assertConfirmed(EmrRecordEntity record, EmrRecordVersionEntity version) {
        if (!EmrRules.SIGNED.equals(record.getStatus()) && !EmrRules.ARCHIVED.equals(record.getStatus())) {
            throw new DomainExceptions.StateConflictException("只能导出已确认的病历版本");
        }
        if (!EmrRules.SIGNED.equals(version.getVersionStatus()) && !EmrRules.ARCHIVED.equals(version.getVersionStatus())) {
            throw new DomainExceptions.StateConflictException("只能导出已确认的病历版本");
        }
        assertHashAndSignature(record, version);
    }

    private void assertSigned(EmrRecordEntity record, EmrRecordVersionEntity version) {
        if (EmrRules.VOID.equals(record.getStatus())) {
            throw new DomainExceptions.StateConflictException("已作废病历不能归档");
        }
        boolean resumable = PENDING.equals(currentArchiveStatus(record.getId(), version.getId()));
        if (!EmrRules.SIGNED.equals(record.getStatus()) && !resumable) {
            throw new DomainExceptions.StateConflictException("只有已签名病历可以归档");
        }
        if (!EmrRules.SIGNED.equals(version.getVersionStatus()) && !EmrRules.ARCHIVED.equals(version.getVersionStatus()) && !resumable) {
            throw new DomainExceptions.StateConflictException("只有已签名病历可以归档");
        }
        assertHashAndSignature(record, version);
    }

    private void assertHashAndSignature(EmrRecordEntity record, EmrRecordVersionEntity version) {
        String hash = version.getContentHash();
        if (hash == null || !SHA256.matcher(hash).matches()) {
            throw new DomainExceptions.StateConflictException("病历版本缺少内容哈希");
        }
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
        if (!matched) {
            throw new DomainExceptions.StateConflictException("缺少与当前版本一致的有效签名");
        }
    }

    private String currentArchiveStatus(long recordId, long versionId) {
        List<EmrArchiveEntity> rows = archiveMapper.selectList(new LambdaQueryWrapper<EmrArchiveEntity>()
                .eq(EmrArchiveEntity::getRecordId, recordId)
                .eq(EmrArchiveEntity::getVersionId, versionId)
                .eq(EmrArchiveEntity::getStatus, PENDING)
                .last("LIMIT 1"));
        return rows.isEmpty() ? null : rows.get(0).getStatus();
    }

    private void assertScope(AuthenticatedActor actor, EmrRecordEntity record) {
        WorkstationGuard.assertEmrCategoryAllowed(actor, record.getEmrCategory());
        if (outpatient(record)) {
            assertOutpatientScope(actor, record);
            return;
        }
        InpatientEncounterEntity encounter = encounterRepository.selectById(record.getEncounterId());
        if (encounter == null) {
            throw new DomainExceptions.ResourceNotFoundException("住院记录不存在");
        }
        String wardCode = null;
        if (encounter.getWardId() != null) {
            WardEntity ward = wardRepository.selectById(encounter.getWardId());
            wardCode = ward == null ? null : ward.getWardCode();
        }
        ClinicalAccess.assertCanRead(actor, encounter.getAdmittingDepartmentId(), encounter.getWardId(), wardCode);
    }

    private void assertOutpatientScope(AuthenticatedActor actor, EmrRecordEntity record) {
        ClinicalAccess.assertOutpatientRead(actor, record, staffPort, outpatientPort);
    }

    private static boolean outpatient(EmrRecordEntity record) {
        return ClinicalAccess.outpatient(record);
    }

    private static long auditEncounter(EmrRecordEntity record) {
        return record.getEncounterId() == null ? 0L : record.getEncounterId();
    }

    private static String safeVersion(String raw) {
        if (raw == null) {
            return "";
        }
        String trimmed = raw.trim();
        try {
            return EmrIds.text(EmrIds.parse(trimmed, "版本编号"));
        } catch (RuntimeException ex) {
            return trimmed.length() > 64 ? trimmed.substring(0, 64) : trimmed;
        }
    }

    private void assertArchiveRole(AuthenticatedActor actor, EmrRecordEntity record) {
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

    private byte[] render(String type, EmrRecordEntity record, EmrRecordVersionEntity version, boolean includeEvidence) {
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

    private FilePort.FileMeta upload(FileUpload upload, String key) {
        try {
            return filePort.uploadFile(upload, key);
        } catch (DomainExceptions.ExternalServiceException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            throw new DomainExceptions.ExternalServiceException("COM-12 文件服务暂不可用", ex);
        }
    }

    private static long numericFileId(FilePort.FileMeta meta) {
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

    private String binding(EmrRecordEntity record, String versionId, String hash, String type) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("recordId", EmrIds.text(record.getId()));
        node.put("versionId", versionId == null ? "" : versionId);
        node.put("contentHash", hash == null ? "" : hash);
        node.put("archiveType", type == null ? "" : type);
        node.put("emrCategory", outpatient(record) ? EmrRules.OUTPATIENT : EmrRules.INPATIENT);
        if (record.getRegistrationId() != null) {
            node.put("registrationId", EmrIds.text(record.getRegistrationId()));
        }
        return ConfigJson.write(objectMapper, node);
    }

    private AiToolCallEntity newToolCall(
            AuthenticatedActor actor,
            Long encounterId,
            String toolName,
            String mode,
            String status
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

    private ArchiveResult result(EmrArchiveEntity archive, Long toolCallId, String documentStatus) {
        return new ArchiveResult(
                EmrIds.text(archive.getId()),
                archive.getArchiveNo(),
                EmrIds.text(archive.getRecordId()),
                EmrIds.text(archive.getVersionId()),
                archive.getContentHash(),
                archive.getArchiveType(),
                documentStatus,
                archive.getFileId() == null ? null : Long.toString(archive.getFileId()),
                EmrIds.text(toolCallId),
                archive.getArchivedAt() == null ? null : archive.getArchivedAt().atOffset(ZoneOffset.UTC),
                EmrIds.text(archive.getSupersededByArchiveId()),
                archive.getQcRevisionNotice() != null && archive.getQcRevisionNotice() != 0
        );
    }

    private EmrRecordEntity lockRecord(long id) {
        List<EmrRecordEntity> rows = emrRecordRepository.selectList(new LambdaQueryWrapper<EmrRecordEntity>()
                .eq(EmrRecordEntity::getId, id)
                .last("FOR UPDATE"));
        if (rows.isEmpty()) {
            throw new DomainExceptions.ResourceNotFoundException("病历不存在");
        }
        return rows.get(0);
    }

    private EmrArchiveEntity lockArchive(long id) {
        List<EmrArchiveEntity> rows = archiveMapper.selectList(new LambdaQueryWrapper<EmrArchiveEntity>()
                .eq(EmrArchiveEntity::getId, id)
                .last("FOR UPDATE"));
        if (rows.isEmpty()) {
            throw new DomainExceptions.ResourceNotFoundException("归档记录不存在");
        }
        return rows.get(0);
    }

    private AiToolCallEntity lockToolCall(long id) {
        List<AiToolCallEntity> rows = toolCallMapper.selectList(new LambdaQueryWrapper<AiToolCallEntity>()
                .eq(AiToolCallEntity::getId, id)
                .last("FOR UPDATE"));
        if (rows.isEmpty()) {
            throw new DomainExceptions.ConfirmationRequiredException(TOKEN_MESSAGE);
        }
        return rows.get(0);
    }

    private EmrRecordEntity requireRecord(long id) {
        EmrRecordEntity record = emrRecordRepository.selectById(id);
        if (record == null) {
            throw new DomainExceptions.ResourceNotFoundException("病历不存在");
        }
        return record;
    }

    private EmrRecordVersionEntity requireVersion(EmrRecordEntity record, long versionId) {
        EmrRecordVersionEntity version = versionMapper.selectById(versionId);
        if (version == null || !Objects.equals(version.getRecordId(), record.getId())) {
            throw new DomainExceptions.ResourceNotFoundException("病历版本不存在");
        }
        return version;
    }

    private StaffPort.DoctorBrief requireDoctor(AuthenticatedActor actor, Long departmentId) {
        StaffPort.DoctorIdentity identity;
        try {
            identity = staffPort.getDoctorByUser(actor.userId());
        } catch (DomainExceptions.ResourceNotFoundException ex) {
            throw new DomainExceptions.AccessDeniedForResourceException("当前账号没有可用的医生档案");
        }
        if (identity == null || identity.doctorId() == null || !"ACTIVE".equals(identity.status())) {
            throw new DomainExceptions.AccessDeniedForResourceException("医生未启用");
        }
        try {
            return staffPort.getDoctor(identity.doctorId(), departmentId == null ? null : Long.toString(departmentId));
        } catch (DomainExceptions.ResourceNotFoundException ex) {
            throw new DomainExceptions.AccessDeniedForResourceException("当前账号没有可用的医生档案");
        }
    }

    private static AuthenticatedActor requireHuman() {
        return ActorContext.requireStaff();
    }

    private static AuthenticatedActor requireReader() {
        return ActorContext.requireRole(
                RoleCode.RESIDENT, RoleCode.ATTENDING, RoleCode.CHIEF,
                RoleCode.NURSE, RoleCode.HEAD_NURSE, RoleCode.QC_OFFICER, RoleCode.ADMIN);
    }

    private String optionalArchiveType(String raw, AiToolCallEntity token) {
        if (raw != null && !raw.isBlank()) {
            return requiredFormat(raw, "归档格式不能为空");
        }
        if (token != null) {
            var args = ConfigJson.read(objectMapper, token.getRequestArgsJson());
            String bound = args == null ? "" : args.path("archiveType").asText("");
            if (!bound.isBlank()) {
                return requiredFormat(bound, "归档格式不能为空");
            }
        }
        return "JSON";
    }

    private static String requiredFormat(String raw, String emptyMessage) {
        if (raw == null || raw.isBlank()) {
            throw new DomainExceptions.ValidationException(emptyMessage);
        }
        String value = raw.trim().toUpperCase(Locale.ROOT);
        if (!Set.of("PDF", "JSON").contains(value)) {
            throw new DomainExceptions.ValidationException("格式只允许 JSON 或 PDF");
        }
        return value;
    }

    private String json(Object body) {
        try {
            return objectMapper.writeValueAsString(body);
        } catch (JsonProcessingException ex) {
            throw new DomainExceptions.ValidationException("请求体无法序列化");
        }
    }

    private void refresh() {
        sqlSession.flushStatements();
        sqlSession.clearCache();
    }

    private <T> T write(Supplier<T> action) {
        T result = transactionTemplate.execute(status -> action.get());
        if (result == null) {
            throw new IllegalStateException("写事务没有返回结果");
        }
        return result;
    }

    private static void insert(java.util.function.IntSupplier action, String duplicate) {
        int rows = PersistenceFailures.insert(action, duplicate);
        if (rows != 1) {
            throw new IllegalStateException("插入没有写入一行");
        }
    }

    private record Prepared(EmrRecordEntity record, EmrRecordVersionEntity version, long doctorId, String type) {
    }

    private record Claim(boolean held, long tokenId) {
    }

    private record ActivateOutcome(ArchiveResult result, boolean blocked) {
    }
}
