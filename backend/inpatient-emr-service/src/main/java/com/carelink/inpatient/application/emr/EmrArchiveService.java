package com.carelink.inpatient.application.emr;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.carelink.inpatient.application.admission.AdmissionRules;
import com.carelink.inpatient.application.compensation.CompensationEnqueuer;
import com.carelink.inpatient.application.common.PersistenceFailures;
import com.carelink.inpatient.application.emr.EmrArchiveModels.ArchiveEmrRequest;
import com.carelink.inpatient.application.emr.EmrArchiveModels.ArchiveProposal;
import com.carelink.inpatient.application.emr.EmrArchiveModels.ArchiveResult;
import com.carelink.inpatient.application.emr.EmrArchiveModels.ExportEmrRequest;
import com.carelink.inpatient.application.emr.EmrArchiveModels.ExportResult;
import com.carelink.inpatient.application.emr.EmrExportStore.ExportFile;
import com.carelink.inpatient.application.port.EmrRecordRepository;
import com.carelink.inpatient.application.port.FilePort;
import com.carelink.inpatient.application.port.FilePort.FileUpload;
import com.carelink.inpatient.application.port.InpatientEncounterRepository;
import com.carelink.inpatient.application.port.OutpatientPort;
import com.carelink.inpatient.application.port.StaffPort;
import com.carelink.inpatient.application.port.WardRepository;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.idempotency.IdempotencyGuard;
import com.carelink.inpatient.infrastructure.persistence.entity.AiToolCallEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrArchiveEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrRecordEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrRecordVersionEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.AiToolCallMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrArchiveMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrEvidenceMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrRecordVersionMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrSignatureMapper;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.carelink.inpatient.infrastructure.security.WorkstationGuard;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.ibatis.session.SqlSession;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;

@Service
public class EmrArchiveService {

    private static final String PENDING = "PENDING_UPLOAD";
    private static final String ACTIVE = "ACTIVE";
    private static final String SUPERSEDED = "SUPERSEDED";
    private static final String COMMIT = "archive_emr_record";
    private static final String CLAIMED = "CLAIMED";
    private static final String TOKEN_MESSAGE = "确认令牌无效、过期或绑定对象不符";
    private final EmrArchiveTokenAndExportService tokenAndExportService;
    private final EmrArchiveMapper archiveMapper;
    private final EmrRecordRepository emrRecordRepository;
    private final EmrRecordVersionMapper versionMapper;
    private final AiToolCallMapper toolCallMapper;
    private final IdempotencyGuard idempotencyGuard;
    private final Clock clock;
    private CompensationEnqueuer compensationEnqueuer;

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
        this(new EmrArchiveTokenAndExportService(
                emrRecordRepository, versionMapper, signatureMapper, archiveMapper, evidenceMapper,
                toolCallMapper, encounterRepository, wardRepository, filePort, staffPort, outpatientPort,
                idempotencyGuard, exportStore, objectMapper, sqlSession, transactionManager, clock));
    }

    @Autowired
    public EmrArchiveService(EmrArchiveTokenAndExportService tokenAndExportService) {
        this.tokenAndExportService = tokenAndExportService;
        this.archiveMapper = tokenAndExportService.archiveMapper;
        this.emrRecordRepository = tokenAndExportService.emrRecordRepository;
        this.versionMapper = tokenAndExportService.versionMapper;
        this.toolCallMapper = tokenAndExportService.toolCallMapper;
        this.idempotencyGuard = tokenAndExportService.idempotencyGuard;
        this.clock = tokenAndExportService.clock;
    }

    @Autowired(required = false)
    public void setCompensationEnqueuer(CompensationEnqueuer compensationEnqueuer) {
        this.compensationEnqueuer = compensationEnqueuer;
    }

    public ArchiveProposal propose(String encounterId, String recordId, String versionId, String archiveType) {
        return tokenAndExportService.propose(encounterId, recordId, versionId, archiveType);
    }
    public ExportResult export(String recordId, String idempotencyKey, ExportEmrRequest command) {
        return tokenAndExportService.export(recordId, idempotencyKey, command);
    }
    public ExportFile download(String exportId) {
        return tokenAndExportService.download(exportId);
    }
    public ArchiveResult archive(String recordId, String idempotencyKey, ArchiveEmrRequest command) {
        return archive(recordId, idempotencyKey, command, true);
    }

    public ArchiveResult archive(String recordId, String idempotencyKey, ArchiveEmrRequest command, boolean auditUploadFailure) {
        AuthenticatedActor actor = EmrArchiveTokenAndExportService.requireHuman();
        if (command == null) {
            throw new DomainExceptions.ValidationException("请求体不能为空");
        }
        long record = EmrIds.parse(recordId, "病历编号");
        EmrRecordEntity current = tokenAndExportService.requireRecord(record);
        WorkstationGuard.assertEmrCategoryAllowed(actor, current.getEmrCategory());
        tokenAndExportService.assertArchiveRole(actor, current);
        return idempotencyGuard.execute(actor.userId(), "F-12:" + record, idempotencyKey, tokenAndExportService.json(command), () ->
                archiveAfterGuard(actor, record, command, auditUploadFailure));
    }

    public boolean recoverPendingArchive(long archiveId, long actorId) {
        EmrArchiveEntity archive = archiveMapper.selectById(archiveId);
        if (archive == null || !PENDING.equals(archive.getStatus())) {
            return true;
        }
        EmrRecordEntity record = tokenAndExportService.requireRecord(archive.getRecordId());
        EmrRecordVersionEntity version = tokenAndExportService.requireVersion(record, archive.getVersionId());
        if (EmrRules.VOID.equals(record.getStatus()) || staleAgainstActiveArchive(archive)) {
            tokenAndExportService.write(() -> {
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
        tokenAndExportService.assertHashAndSignature(record, version);
        String type = archive.getArchiveType() == null ? "PDF" : archive.getArchiveType();
        byte[] payload = tokenAndExportService.render(type, record, version, false);
        String fileName = archive.getArchiveNo() + ("PDF".equals(type) ? ".pdf" : ".json");
        String contentType = "PDF".equals(type) ? "application/pdf" : "application/json";
        AuthenticatedActor system = new AuthenticatedActor(
                Long.toString(actorId), "system-compensation",
                Set.of(RoleCode.ADMIN), Set.of(), null, "SYSTEM");
        org.springframework.security.core.Authentication prevAuth =
                org.springframework.security.core.context.SecurityContextHolder.getContext().getAuthentication();
        FilePort.FileMeta uploaded;
        try {
            org.springframework.security.core.context.SecurityContextHolder.getContext().setAuthentication(
                    new com.carelink.inpatient.infrastructure.security.ActorAuthenticationToken(system));
            uploaded = tokenAndExportService.upload(
                    new FileUpload(fileName, contentType, payload, FilePort.BIZ_EMR_ARCHIVE,
                            Long.toString(archive.getId())),
                    "EMR_ARCHIVE:" + archive.getId());
        } finally {
            org.springframework.security.core.context.SecurityContextHolder.getContext().setAuthentication(prevAuth);
        }
        long fileId = EmrArchiveTokenAndExportService.numericFileId(uploaded);
        tokenAndExportService.write(() -> activateRecovered(system, archiveId, type, fileId));
        return true;
    }

    private ArchiveResult archiveAfterGuard(
            AuthenticatedActor actor,
            long recordId,
            ArchiveEmrRequest command,
            boolean auditUploadFailure
    ) {
        long versionId = EmrIds.parse(command.versionId(), "版本编号");
        EmrRecordEntity record = tokenAndExportService.requireRecord(recordId);
        WorkstationGuard.assertEmrCategoryAllowed(actor, record.getEmrCategory());
        tokenAndExportService.assertArchiveRole(actor, record);
        tokenAndExportService.assertScope(actor, record);
        EmrRecordVersionEntity version = tokenAndExportService.requireVersion(record, versionId);
        AiToolCallEntity token = tokenAndExportService.locateToken(command.confirmationId());
        String type = tokenAndExportService.optionalArchiveType(command.archiveType(), token);
        if (!tokenAndExportService.tokenMatches(token, actor, record, version, type)) {
            tokenAndExportService.rejectToken(actor, record, command, version.getContentHash(), type);
        }
        Claim claim = tokenAndExportService.write(() -> tokenAndExportService.claimToken(actor, record, version, type, token.getId(), command));
        if (!claim.held()) {
            throw new DomainExceptions.ConfirmationRequiredException(TOKEN_MESSAGE);
        }
        boolean finished = false;
        try {
            Prepared prepared = tokenAndExportService.prepare(actor, record, versionId, type);
            EmrArchiveEntity pending = tokenAndExportService.write(() -> ensurePending(actor, prepared, recordId, versionId, type));
            byte[] payload = tokenAndExportService.render(type, prepared.record(), prepared.version(), false);
            String fileName = pending.getArchiveNo() + ("PDF".equals(type) ? ".pdf" : ".json");
            String contentType = "PDF".equals(type) ? "application/pdf" : "application/json";
            FilePort.FileMeta uploaded;
            try {
                uploaded = tokenAndExportService.upload(
                        new FileUpload(fileName, contentType, payload, FilePort.BIZ_EMR_ARCHIVE, Long.toString(pending.getId())),
                        "EMR_ARCHIVE:" + pending.getId()
                );
            } catch (RuntimeException ex) {
                if (auditUploadFailure) {
                    tokenAndExportService.auditToolFailure(actor, record, versionId, version.getContentHash(), type, "50010");
                }
                // 归档补偿：PENDING_UPLOAD 已落库，上传失败落补偿单，
                // 扫描以同幂等键重传并激活，不再等令牌过期后永久卡死。
                if (compensationEnqueuer != null) {
                    compensationEnqueuer.enqueueArchiveUpload(pending.getId(), EmrIds.actorId(actor));
                }
                throw ex;
            }
            long fileId = EmrArchiveTokenAndExportService.numericFileId(uploaded);
            ActivateOutcome outcome = tokenAndExportService.write(() -> activate(
                    actor, prepared.doctorId(), recordId, versionId, pending.getId(), claim.tokenId(), type, fileId, command));
            if (outcome.blocked()) {
                throw new DomainExceptions.ConfirmationRequiredException(TOKEN_MESSAGE);
            }
            finished = true;
            return outcome.result();
        } finally {
            if (!finished) {
                tokenAndExportService.releaseClaim(claim.tokenId());
            }
        }
    }

    private boolean staleAgainstActiveArchive(EmrArchiveEntity archive) {
        List<EmrArchiveEntity> active = archiveMapper.selectList(new LambdaQueryWrapper<EmrArchiveEntity>()
                .eq(EmrArchiveEntity::getRecordId, archive.getRecordId())
                .eq(EmrArchiveEntity::getStatus, ACTIVE));
        return active.stream().anyMatch(row -> !Objects.equals(row.getId(), archive.getId()));
    }

    private Boolean activateRecovered(AuthenticatedActor actor, long archiveId, String type, long fileId) {
        tokenAndExportService.refresh();
        EmrArchiveEntity archive = lockArchive(archiveId);
        if (!PENDING.equals(archive.getStatus())) {
            return Boolean.TRUE;
        }
        EmrRecordEntity record = tokenAndExportService.lockRecord(archive.getRecordId());
        EmrRecordVersionEntity version = tokenAndExportService.requireVersion(record, archive.getVersionId());
        tokenAndExportService.assertHashAndSignature(record, version);
        LocalDateTime now = AdmissionRules.utcNow(clock);
        long userId = EmrIds.actorId(actor);
        AiToolCallEntity commit = tokenAndExportService.newToolCall(actor, EmrArchiveTokenAndExportService.auditEncounter(record), COMMIT, "WRITE_COMMIT", "SUCCEEDED");
        commit.setRequestArgsJson(tokenAndExportService.binding(record, EmrIds.text(version.getId()), version.getContentHash(), type));
        commit.setResponseSummaryJson("{\"status\":\"SUCCEEDED\",\"recovered\":true}");
        commit.setFinishedAt(now);
        commit.setDurationMs(0);
        EmrArchiveTokenAndExportService.insert(() -> toolCallMapper.insert(commit), "归档工具调用已存在");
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

    private EmrArchiveEntity ensurePending(
            AuthenticatedActor actor,
            Prepared prepared,
            long recordId,
            long versionId,
            String type
    ) {
        tokenAndExportService.refresh();
        EmrRecordEntity locked = tokenAndExportService.lockRecord(recordId);
        WorkstationGuard.assertEmrCategoryAllowed(actor, locked.getEmrCategory());
        EmrRecordVersionEntity version = tokenAndExportService.requireVersion(locked, versionId);
        tokenAndExportService.assertSigned(locked, version);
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
        EmrArchiveTokenAndExportService.insert(() -> archiveMapper.insert(row), "归档号已存在");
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
        tokenAndExportService.refresh();
        AiToolCallEntity token = tokenAndExportService.lockToolCall(tokenId);
        EmrRecordEntity record = tokenAndExportService.lockRecord(recordId);
        WorkstationGuard.assertEmrCategoryAllowed(actor, record.getEmrCategory());
        EmrRecordVersionEntity version = tokenAndExportService.requireVersion(record, versionId);
        if (!tokenAndExportService.tokenHeld(token, actor, record, version, type, CLAIMED)) {
            tokenAndExportService.insertBlocked(actor, record, command, version.getContentHash(), type);
            return new ActivateOutcome(null, true);
        }
        tokenAndExportService.assertSigned(record, version);
        EmrArchiveEntity archive = lockArchive(archiveId);
        if (!PENDING.equals(archive.getStatus()) || !Objects.equals(archive.getRecordId(), recordId)
                || !Objects.equals(archive.getVersionId(), versionId)) {
            throw new DomainExceptions.StateConflictException("归档任务状态已变化");
        }
        LocalDateTime now = AdmissionRules.utcNow(clock);
        long userId = EmrIds.actorId(actor);
        AiToolCallEntity commit = tokenAndExportService.newToolCall(actor, EmrArchiveTokenAndExportService.auditEncounter(record), COMMIT, "WRITE_COMMIT", "SUCCEEDED");
        commit.setRequestArgsJson(tokenAndExportService.binding(record, EmrIds.text(versionId), version.getContentHash(), type));
        commit.setResponseSummaryJson("{\"status\":\"SUCCEEDED\"}");
        commit.setFinishedAt(now);
        commit.setDurationMs(0);
        EmrArchiveTokenAndExportService.insert(() -> toolCallMapper.insert(commit), "归档工具调用已存在");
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
        EmrArchiveTokenAndExportService.keepStoredJson(token);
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

    private EmrArchiveEntity lockArchive(long id) {
        List<EmrArchiveEntity> rows = archiveMapper.selectList(new LambdaQueryWrapper<EmrArchiveEntity>()
                .eq(EmrArchiveEntity::getId, id)
                .last("FOR UPDATE"));
        if (rows.isEmpty()) {
            throw new DomainExceptions.ResourceNotFoundException("归档记录不存在");
        }
        return rows.get(0);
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
    private record ActivateOutcome(ArchiveResult result, boolean blocked) {
    }
}
