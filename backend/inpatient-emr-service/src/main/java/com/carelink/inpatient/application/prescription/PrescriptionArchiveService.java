package com.carelink.inpatient.application.prescription;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.carelink.inpatient.application.common.ClinicalIds;
import com.carelink.inpatient.application.emr.EmrPdf;
import com.carelink.inpatient.application.emr.EmrTexts;
import com.carelink.inpatient.application.prescription.PrescriptionModels.ArchivePrescriptionEmrView;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.idempotency.IdempotencyGuard;
import com.carelink.inpatient.application.port.FilePort;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrArchiveEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrRecordEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrRecordVersionEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.PrescriptionEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrArchiveMapper;
import com.carelink.inpatient.application.port.EmrRecordRepository;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrRecordVersionMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.PrescriptionMapper;
import com.carelink.inpatient.infrastructure.security.ActorContext;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.locks.ReentrantLock;

@Service
public class PrescriptionArchiveService {

    private final PrescriptionDomainSupport support;
    private final PrescriptionMapper prescriptionMapper;
    private final EmrRecordRepository emrRecordRepository;
    private final EmrRecordVersionMapper emrVersionMapper;
    private final EmrArchiveMapper emrArchiveMapper;
    private final FilePort filePort;
    private final ObjectMapper objectMapper;
    private final IdempotencyGuard idempotencyGuard;
    private final TransactionTemplate transactionTemplate;

    public PrescriptionArchiveService(PrescriptionDomainSupport support) {
        this.support = support;
        this.prescriptionMapper = support.prescriptionMapper;
        this.emrRecordRepository = support.emrRecordRepository;
        this.emrVersionMapper = support.emrVersionMapper;
        this.emrArchiveMapper = support.emrArchiveMapper;
        this.filePort = support.filePort;
        this.objectMapper = support.objectMapper;
        this.idempotencyGuard = support.idempotencyGuard;
        this.transactionTemplate = support.transactionTemplate;
    }

    public ArchivePrescriptionEmrView archivePrescriptionEmr(String prescriptionId, String idempotencyKey) {
        AuthenticatedActor actor = ActorContext.requireRole(PrescriptionDomainSupport.DOCTOR_ROLES);
        String doctorId = support.requireCurrentDoctorId(actor);
        String body = "SH-RX-05|" + PrescriptionDomainSupport.safeTrim(prescriptionId);
        return idempotencyGuard.execute(actor.userId(), "SH-RX-05:" + PrescriptionDomainSupport.safeTrim(prescriptionId), idempotencyKey, body, () -> {
            long rxId = ClinicalIds.parsePositiveId(prescriptionId, "处方编号");
            PrescriptionEntity snapshot = prescriptionMapper.selectById(rxId);
            if (snapshot == null) {
                throw new DomainExceptions.ResourceNotFoundException("处方不存在");
            }
            support.assertPrescriptionDoctor(snapshot, doctorId);
            ReentrantLock lock = support.lockForRegistration(snapshot.getRegistrationId());
            lock.lock();
            try {
                return archivePrescriptionEmrLocked(actor, rxId, doctorId);
            } finally {
                lock.unlock();
            }
        });
    }

    private ArchivePrescriptionEmrView archivePrescriptionEmrLocked(
            AuthenticatedActor actor,
            long rxId,
            String doctorId
    ) {
        PrescriptionEntity rx = prescriptionMapper.selectById(rxId);
        if (rx == null) {
            throw new DomainExceptions.ResourceNotFoundException("处方不存在");
        }
        support.assertPrescriptionDoctor(rx, doctorId);
        String rxStatus = rx.getPharmacyStatus();
        if ("CANCELLED".equals(rxStatus) || "LEGACY".equals(rxStatus)) {
            throw new DomainExceptions.StateConflictException("已取消或已替换的处方不能归档病历");
        }
        EmrRecordEntity record = emrRecordRepository.selectOne(new LambdaQueryWrapper<EmrRecordEntity>()
                .eq(EmrRecordEntity::getRegistrationId, rx.getRegistrationId())
                .eq(EmrRecordEntity::getEmrCategory, "OUTPATIENT")
                .ne(EmrRecordEntity::getStatus, "VOID")
                .orderByDesc(EmrRecordEntity::getUpdatedAt)
                .orderByDesc(EmrRecordEntity::getId)
                .last("LIMIT 1"));
        if (record == null) {
            throw new DomainExceptions.ResourceNotFoundException("挂号下不存在可归档的门诊病历");
        }
        if (!"SIGNED".equals(record.getStatus()) && !"ARCHIVED".equals(record.getStatus())) {
            throw new DomainExceptions.StateConflictException("门诊病历未签名，不能归档");
        }
        Long versionId = record.getCurrentVersionId();
        if (versionId == null) {
            throw new DomainExceptions.StateConflictException("门诊病历缺少当前版本");
        }
        EmrRecordVersionEntity version = emrVersionMapper.selectById(versionId);
        if (version == null || !Objects.equals(version.getRecordId(), record.getId())) {
            throw new DomainExceptions.ResourceNotFoundException("病历版本不存在");
        }
        EmrArchiveEntity existingActive = emrArchiveMapper.selectOne(new LambdaQueryWrapper<EmrArchiveEntity>()
                .eq(EmrArchiveEntity::getRecordId, record.getId())
                .eq(EmrArchiveEntity::getVersionId, versionId)
                .eq(EmrArchiveEntity::getStatus, "ACTIVE")
                .orderByDesc(EmrArchiveEntity::getId)
                .last("LIMIT 1"));
        if (existingActive != null) {
            return archiveView(rx, record, existingActive);
        }
        long doctorKey = Long.parseLong(doctorId);
        EmrArchiveEntity pending = transactionTemplate.execute(status ->
                ensurePendingArchive(actor, rx, record, version, doctorKey));
        if (pending == null) {
            throw new IllegalStateException("归档准备事务返回为空");
        }
        FilePort.FileMeta uploaded = uploadArchive(record, version, pending);
        long fileId = numericFileId(uploaded);
        return transactionTemplate.execute(status ->
                activateArchive(actor, rx, record.getId(), versionId, pending.getId(), doctorKey, fileId));
    }

    private EmrArchiveEntity ensurePendingArchive(
            AuthenticatedActor actor,
            PrescriptionEntity rx,
            EmrRecordEntity record,
            EmrRecordVersionEntity version,
            long doctorId
    ) {
        EmrRecordEntity locked = lockRecord(record.getId());
        if (!Objects.equals(locked.getCurrentVersionId(), version.getId())) {
            throw new DomainExceptions.StateConflictException("门诊病历当前版本已变化，请刷新后重试");
        }
        if (!"SIGNED".equals(locked.getStatus()) && !"ARCHIVED".equals(locked.getStatus())) {
            throw new DomainExceptions.StateConflictException("门诊病历未签名，不能归档");
        }
        List<EmrArchiveEntity> pendingRows = emrArchiveMapper.selectList(new LambdaQueryWrapper<EmrArchiveEntity>()
                .eq(EmrArchiveEntity::getRecordId, record.getId())
                .eq(EmrArchiveEntity::getVersionId, version.getId())
                .eq(EmrArchiveEntity::getStatus, "PENDING_UPLOAD")
                .orderByDesc(EmrArchiveEntity::getId)
                .last("LIMIT 1"));
        if (!pendingRows.isEmpty()) {
            return pendingRows.get(0);
        }
        LocalDateTime now = support.now();
        Long actorId = PrescriptionDomainSupport.tryLong(actor.userId());
        EmrArchiveEntity row = new EmrArchiveEntity();
        row.setArchiveNo("AR" + IdWorker.getIdStr());
        row.setRecordId(record.getId());
        row.setVersionId(version.getId());
        row.setArchiveType("PDF");
        row.setContentHash(contentHashOf(version));
        row.setArchiveScope("SINGLE");
        row.setStatus("PENDING_UPLOAD");
        row.setArchivedBy(doctorId);
        row.setArchivedAt(now);
        row.setQcRevisionNotice(0);
        row.setCreatedBy(actorId);
        row.setUpdatedBy(actorId);
        row.setVersion(0);
        emrArchiveMapper.insert(row);
        return row;
    }

    private FilePort.FileMeta uploadArchive(EmrRecordEntity record, EmrRecordVersionEntity version, EmrArchiveEntity archive) {
        List<String> lines = new ArrayList<>();
        lines.add("recordId=" + record.getId());
        lines.add("versionId=" + version.getId());
        lines.add("hash=" + contentHashOf(version));
        lines.add("archiveType=PDF");
        List<EmrTexts.SectionView> sections;
        try {
            sections = EmrTexts.read(objectMapper, version.getContentJson());
        } catch (RuntimeException ex) {
            sections = List.of();
        }
        for (EmrTexts.SectionView section : sections) {
            lines.add("section " + section.code() + " " + section.title());
            lines.add(section.content() == null ? "" : section.content());
        }
        String title = record.getTitle() == null || record.getTitle().isBlank() ? "门诊病历" : record.getTitle();
        byte[] payload = EmrPdf.render(title, lines);
        FilePort.FileUpload upload = new FilePort.FileUpload(
                archive.getArchiveNo() + ".pdf",
                "application/pdf",
                payload,
                FilePort.BIZ_EMR_ARCHIVE,
                Long.toString(archive.getId())
        );
        try {
            return filePort.uploadFile(upload, "EMR_ARCHIVE:" + archive.getId());
        } catch (DomainExceptions.ExternalServiceException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            throw new DomainExceptions.ExternalServiceException("COM-12 文件服务暂不可用", ex);
        }
    }

    private ArchivePrescriptionEmrView activateArchive(
            AuthenticatedActor actor,
            PrescriptionEntity rx,
            long recordId,
            long versionId,
            long archiveId,
            long doctorId,
            long fileId
    ) {
        EmrRecordEntity record = lockRecord(recordId);
        if (!Objects.equals(record.getCurrentVersionId(), versionId)) {
            throw new DomainExceptions.StateConflictException("门诊病历当前版本已变化，不能激活归档");
        }
        if (!"SIGNED".equals(record.getStatus()) && !"ARCHIVED".equals(record.getStatus())) {
            throw new DomainExceptions.StateConflictException("门诊病历状态不可归档");
        }
        EmrArchiveEntity pending = lockArchive(archiveId);
        if (!"PENDING_UPLOAD".equals(pending.getStatus())
                || !Objects.equals(pending.getRecordId(), recordId)
                || !Objects.equals(pending.getVersionId(), versionId)) {
            throw new DomainExceptions.StateConflictException("归档任务状态已变化");
        }
        LocalDateTime now = support.now();
        Long actorId = PrescriptionDomainSupport.tryLong(actor.userId());
        List<EmrArchiveEntity> oldActives = emrArchiveMapper.selectList(new LambdaQueryWrapper<EmrArchiveEntity>()
                .eq(EmrArchiveEntity::getRecordId, recordId)
                .eq(EmrArchiveEntity::getStatus, "ACTIVE")
                .ne(EmrArchiveEntity::getId, archiveId));
        for (EmrArchiveEntity old : oldActives) {
            emrArchiveMapper.update(null, new LambdaUpdateWrapper<EmrArchiveEntity>()
                    .eq(EmrArchiveEntity::getId, old.getId())
                    .set(EmrArchiveEntity::getStatus, "SUPERSEDED")
                    .set(EmrArchiveEntity::getSupersededByArchiveId, archiveId)
                    .set(EmrArchiveEntity::getUpdatedBy, actorId)
                    .set(EmrArchiveEntity::getUpdatedAt, now));
        }
        int archiveUpdated = emrArchiveMapper.update(null, new LambdaUpdateWrapper<EmrArchiveEntity>()
                .eq(EmrArchiveEntity::getId, archiveId)
                .eq(EmrArchiveEntity::getStatus, "PENDING_UPLOAD")
                .set(EmrArchiveEntity::getStatus, "ACTIVE")
                .set(EmrArchiveEntity::getFileId, fileId)
                .set(EmrArchiveEntity::getArchivedBy, doctorId)
                .set(EmrArchiveEntity::getArchivedAt, now)
                .set(EmrArchiveEntity::getUpdatedBy, actorId)
                .set(EmrArchiveEntity::getUpdatedAt, now));
        if (archiveUpdated != 1) {
            throw new DomainExceptions.StateConflictException("归档任务状态已变化");
        }
        int recordVersion = record.getVersion() == null ? 0 : record.getVersion();
        int recordUpdated = emrRecordRepository.update(null, new LambdaUpdateWrapper<EmrRecordEntity>()
                .eq(EmrRecordEntity::getId, recordId)
                .eq(EmrRecordEntity::getVersion, recordVersion)
                .set(EmrRecordEntity::getStatus, "ARCHIVED")
                .set(EmrRecordEntity::getArchivedAt, now)
                .set(EmrRecordEntity::getUpdatedAt, now)
                .set(EmrRecordEntity::getVersion, recordVersion + 1));
        if (recordUpdated != 1) {
            throw DomainExceptions.ConcurrencyConflictException.versionConflict("病历状态冲突");
        }
        pending.setStatus("ACTIVE");
        pending.setFileId(fileId);
        pending.setArchivedBy(doctorId);
        pending.setArchivedAt(now);
        return archiveView(rx, record, pending);
    }

    private ArchivePrescriptionEmrView archiveView(
            PrescriptionEntity rx,
            EmrRecordEntity record,
            EmrArchiveEntity archive
    ) {
        return new ArchivePrescriptionEmrView(
                PrescriptionDomainSupport.idText(rx.getId()),
                PrescriptionDomainSupport.idText(rx.getRegistrationId()),
                PrescriptionDomainSupport.idText(record.getId()),
                archive.getVersionId() == null ? PrescriptionDomainSupport.idText(record.getCurrentVersionId()) : PrescriptionDomainSupport.idText(archive.getVersionId()),
                PrescriptionDomainSupport.idText(archive.getId()),
                archive.getArchiveNo(),
                archive.getFileId() == null ? null : Long.toString(archive.getFileId()),
                archive.getStatus(),
                PrescriptionDomainSupport.toOffset(archive.getArchivedAt())
        );
    }

    private EmrRecordEntity lockRecord(long recordId) {
        List<EmrRecordEntity> rows = emrRecordRepository.selectList(new LambdaQueryWrapper<EmrRecordEntity>()
                .eq(EmrRecordEntity::getId, recordId)
                .last("FOR UPDATE"));
        if (rows.isEmpty()) {
            throw new DomainExceptions.ResourceNotFoundException("病历不存在");
        }
        return rows.get(0);
    }

    private EmrArchiveEntity lockArchive(long archiveId) {
        List<EmrArchiveEntity> rows = emrArchiveMapper.selectList(new LambdaQueryWrapper<EmrArchiveEntity>()
                .eq(EmrArchiveEntity::getId, archiveId)
                .last("FOR UPDATE"));
        if (rows.isEmpty()) {
            throw new DomainExceptions.ResourceNotFoundException("归档记录不存在");
        }
        return rows.get(0);
    }

    private String contentHashOf(EmrRecordVersionEntity version) {
        String hash = version.getContentHash();
        if (hash != null && !hash.isBlank()) {
            return hash;
        }
        String raw = version.getContentJson();
        if (raw == null || raw.isBlank()) {
            raw = version.getPlainText() == null ? "" : version.getPlainText();
        }
        return EmrTexts.sha256(raw);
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
}
