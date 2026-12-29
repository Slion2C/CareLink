package com.carelink.inpatient.application.emr;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.carelink.inpatient.application.allergy.LocalAllergyLookup;
import com.carelink.inpatient.application.common.PersistenceFailures;
import com.carelink.inpatient.application.emr.EmrDocuments.Stored;
import com.carelink.inpatient.application.emr.EmrModels.ConflictResolveRequest;
import com.carelink.inpatient.application.emr.EmrModels.EmrConflict;
import com.carelink.inpatient.application.emr.EmrModels.EmrRecord;
import com.carelink.inpatient.application.emr.EmrModels.ReasonRequest;
import com.carelink.inpatient.application.emr.EmrModels.SignEmrRequest;
import com.carelink.inpatient.application.emr.EmrModels.SignResult;
import com.carelink.inpatient.application.emr.EmrModels.ValidateEmrRequest;
import com.carelink.inpatient.application.emr.EmrModels.ValidationResult;
import com.carelink.inpatient.application.emr.EmrModels.VersionedActionRequest;
import com.carelink.inpatient.application.emr.EmrValidation.Draft;
import com.carelink.inpatient.application.emr.EmrValidation.Outcome;
import com.carelink.inpatient.application.port.EmrRecordRepository;
import com.carelink.inpatient.application.port.InpatientEncounterRepository;
import com.carelink.inpatient.application.port.PatientPort;
import com.carelink.inpatient.application.port.StaffPort;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.config.EmrProperties;
import com.carelink.inpatient.infrastructure.idempotency.IdempotencyGuard;
import com.carelink.inpatient.infrastructure.persistence.entity.ConsultationRecordEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrArchiveEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrConflictEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrRecordEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrRecordVersionEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrSignatureEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrTemplateEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientEncounterEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.ConsultationRecordMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrArchiveMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrConflictMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrRecordVersionMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrSignatureMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrTemplateMapper;
import com.carelink.inpatient.infrastructure.security.ActorContext;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.carelink.inpatient.infrastructure.security.SecurityProperties;
import com.carelink.inpatient.infrastructure.security.WorkstationGuard;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.ibatis.session.SqlSession;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.IntSupplier;
import java.util.function.Supplier;
@Service
public class EmrReviewSignService {
    static final String DUPLICATE_RECORD = "同一文书在该日期和序号下已存在";
    final EmrRecordRepository emrRecordRepository;
    final EmrRecordVersionMapper versionMapper;
    final EmrSignatureMapper signatureMapper;
    final EmrConflictMapper conflictMapper;
    final EmrArchiveMapper archiveMapper;
    final EmrTemplateMapper templateMapper;
    final InpatientEncounterRepository encounterRepository;
    final ConsultationRecordMapper consultationMapper;
    final StaffPort staffPort;
    final IdempotencyGuard idempotencyGuard;
    final ObjectMapper objectMapper;
    final SqlSession sqlSession;
    final Clock clock;
    final TransactionTemplate transactionTemplate;
    final EmrValidation validation;
    final byte[] signatureKey;
    private com.carelink.inpatient.application.common.AuditRecorder auditRecorder =
            com.carelink.inpatient.application.common.AuditRecorder.noop();
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private LocalAllergyLookup localAllergies;
    public EmrReviewSignService( EmrRecordRepository emrRecordRepository, EmrRecordVersionMapper versionMapper, EmrSignatureMapper signatureMapper, EmrConflictMapper conflictMapper, EmrArchiveMapper archiveMapper, EmrTemplateMapper templateMapper, InpatientEncounterRepository encounterRepository, StaffPort staffPort, PatientPort patientPort, IdempotencyGuard idempotencyGuard, ObjectMapper objectMapper, SqlSession sqlSession, Clock clock, PlatformTransactionManager transactionManager, EmrProperties emrProperties, SecurityProperties securityProperties, ConsultationRecordMapper consultationMapper
    ) {
        this.emrRecordRepository = emrRecordRepository;
        this.versionMapper = versionMapper;
        this.signatureMapper = signatureMapper;
        this.conflictMapper = conflictMapper;
        this.archiveMapper = archiveMapper;
        this.templateMapper = templateMapper;
        this.encounterRepository = encounterRepository;
        this.consultationMapper = consultationMapper;
        this.staffPort = staffPort;
        this.idempotencyGuard = idempotencyGuard;
        this.objectMapper = objectMapper;
        this.sqlSession = sqlSession;
        this.clock = clock;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.validation = new EmrValidation(patientPort, objectMapper, clock);
        this.signatureKey = EmrSignatureKeys.signingKey( emrProperties.getSignatureSecret(), securityProperties.getJwtSecret());
    }
    public void setAuditRecorder(com.carelink.inpatient.application.common.AuditRecorder auditRecorder) {
        this.auditRecorder = auditRecorder;
    }
    public EmrRecord submitReview(String recordId, String idempotencyKey, VersionedActionRequest command) {
        AuthenticatedActor actor = requireWriter();
        if (command == null) { throw new DomainExceptions.ValidationException("请求体不能为空"); }
        long id = EmrRules.parseId(recordId, "病历编号");
        if (command.version() == null) { throw new DomainExceptions.ValidationException("version 不能为空"); }
        return idempotencyGuard.execute(actor.userId(), "F-14:" + id, idempotencyKey, canonical(command), () -> {
            flush();
            EmrRecordEntity record = requireRecord(id);
            WorkstationGuard.assertEmrCategoryAllowed(actor, record.getEmrCategory());
            if (!EmrRules.DRAFT.equals(record.getStatus())) { throw new DomainExceptions.StateConflictException("只有草稿可以提交审签"); }
            AuthorScope scope = assertAuthorOrResponsible(actor, record);
            EmrRules.requireVersion(record.getVersion(), command.version());
            assertDraftVersion(requireCurrent(record));
            return write(() -> {
                flush();
                EmrRecordEntity fresh = requireRecord(id);
                WorkstationGuard.assertEmrCategoryAllowed(actor, fresh.getEmrCategory());
                if (!EmrRules.DRAFT.equals(fresh.getStatus())) { throw new DomainExceptions.StateConflictException("只有草稿可以提交审签"); }
                assertAuthorOrResponsibleLocal(actor, fresh, scope);
                EmrRules.requireVersion(fresh.getVersion(), command.version());
                assertDraftVersion(requireCurrent(fresh));
                fresh.setStatus(EmrRules.PENDING_SIGN);
                fresh.setReviewStage(EmrRules.ATTENDING_REVIEW);
                fresh.setUpdatedBy(EmrRules.actorId(actor));
                touch(fresh);
                return saved(id);
            });
        });
    }
    public EmrRecord withdrawReview(String recordId, String idempotencyKey, VersionedActionRequest command) {
        AuthenticatedActor actor = requireWriter();
        if (command == null) { throw new DomainExceptions.ValidationException("请求体不能为空"); }
        long id = EmrRules.parseId(recordId, "病历编号");
        if (command.version() == null) { throw new DomainExceptions.ValidationException("version 不能为空"); }
        return idempotencyGuard.execute(actor.userId(), "F-14W:" + id, idempotencyKey, canonical(command), () -> {
            flush();
            EmrRecordEntity record = requireRecord(id);
            WorkstationGuard.assertEmrCategoryAllowed(actor, record.getEmrCategory());
            long withdrawDoctorId = assertWithdrawable(actor, record);
            EmrRules.requireVersion(record.getVersion(), command.version());
            return write(() -> {
                flush();
                EmrRecordEntity fresh = requireRecord(id);
                WorkstationGuard.assertEmrCategoryAllowed(actor, fresh.getEmrCategory());
                assertWithdrawableLocal(fresh, withdrawDoctorId);
                EmrRules.requireVersion(fresh.getVersion(), command.version());
                fresh.setStatus(EmrRules.DRAFT);
                fresh.setReviewStage(EmrRules.RESIDENT_DRAFT);
                fresh.setUpdatedBy(EmrRules.actorId(actor));
                touch(fresh);
                return saved(id);
            });
        });
    }
    public SignResult sign(String recordId, String idempotencyKey, SignEmrRequest command) {
        AuthenticatedActor actor = requirePotentialSigner();
        if (command == null) { throw new DomainExceptions.ValidationException("请求体不能为空"); }
        if (!Boolean.TRUE.equals(command.reviewed()) || command.attestation() == null || command.attestation().isBlank()) { throw new DomainExceptions.ValidationException("签名前请确认已审阅并填写签名确认声明"); }
        String attestation = EmrRules.limit(command.attestation(), 500, "签名声明", true);
        long id = EmrRules.parseId(recordId, "病历编号");
        long requestedVersionId = EmrRules.parseId(command.versionId(), "版本编号");
        return idempotencyGuard.execute(actor.userId(), "F-10:" + id, idempotencyKey, canonical(command), () -> {
            flush();
            EmrRecordEntity record = requireRecord(id);
            WorkstationGuard.assertEmrCategoryAllowed(actor, record.getEmrCategory());
            assertCanSign(actor, record);
            if (terminal(record.getStatus())) { throw new DomainExceptions.StateConflictException("病历已签名、归档或作废，不能再次签名"); }
            if (!Objects.equals(record.getCurrentVersionId(), requestedVersionId)) { throw versionConflict(); }
            StaffPort.DoctorBrief doctor = requireDoctor(actor, record.getDepartmentId());
            long doctorId = EmrRules.parseId(doctor.doctorId(), "医生编号");
            assertSignDepartment(record, doctor, doctorId);
            assertSignState(actor, record, doctorId);
            EmrRecordVersionEntity version = requireCurrent(record);
            assertDraftVersion(version);
            EmrValidation.AllergyCheck allergyPrecheck = validation.fetchAllergy(record);
            Outcome outcome = inspect(record, version, allergyPrecheck);
            rejectSignOutcome(outcome, command.overrideReason());
            SignResult signResult = write(() -> {
                flush();
                EmrRecordEntity fresh = requireRecord(id);
                WorkstationGuard.assertEmrCategoryAllowed(actor, fresh.getEmrCategory());
                assertCanSign(actor, fresh);
                if (terminal(fresh.getStatus())) { throw new DomainExceptions.StateConflictException("病历已签名、归档或作废，不能再次签名"); }
                if (!Objects.equals(fresh.getCurrentVersionId(), requestedVersionId)) { throw versionConflict(); }
                assertSignDepartment(fresh, doctor, doctorId);
                assertSignState(actor, fresh, doctorId);
                EmrRecordVersionEntity freshVersion = requireCurrent(fresh);
                assertDraftVersion(freshVersion);
                rejectSignOutcome(inspectInTransaction(fresh, freshVersion, allergyPrecheck), command.overrideReason());
                LocalDateTime signedAt = LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC).truncatedTo(ChronoUnit.MILLIS);
                String signatureValue = hmac(freshVersion.getContentHash() + "\n" + doctorId + "\n" + signedAt);
                EmrSignatureEntity signature = new EmrSignatureEntity();
                signature.setRecordId(fresh.getId());
                signature.setVersionId(freshVersion.getId());
                signature.setSignerId(doctorId);
                signature.setSignerRole(signerRole(actor));
                signature.setSignerName(signerName(doctor));
                signature.setSignedAt(signedAt);
                signature.setContentHash(freshVersion.getContentHash());
                signature.setSignatureValue(signatureValue);
                signature.setAlgorithm("HMAC-SHA256");
                signature.setAttestation(attestation);
                signature.setStatus("VALID");
                signature.setCreatedBy(EmrRules.actorId(actor));
                insertRow(() -> signatureMapper.insert(signature), "该版本已由当前医生签名");
                freshVersion.setVersionStatus(EmrRules.SIGNED);
                PersistenceFailures.update(() -> versionMapper.updateById(freshVersion), "病历版本冲突");
                fresh.setStatus(EmrRules.SIGNED);
                fresh.setQcStatus(EmrRules.qcStatus(EmrRules.SIGNED, fresh.getDueAt(), signedAt));
                fresh.setReviewStage(EmrRules.SIGNED);
                fresh.setSignedAt(signedAt);
                fresh.setSignedBy(doctorId);
                fresh.setUpdatedBy(EmrRules.actorId(actor));
                touch(fresh);
                lockConsultationSigned(fresh.getId(), EmrRules.actorId(actor));
                return new SignResult( EmrRules.text(fresh.getId()), EmrRules.text(freshVersion.getId()), EmrRules.text(signature.getId()), EmrRules.SIGNED, signedAt.atOffset(ZoneOffset.UTC), freshVersion.getContentHash()
                );
            });
            auditRecorder.record("EMR_SIGN", "EMR_RECORD", id);
            return signResult;
        });
    }
    public EmrRecord qcReturn(String recordId, String idempotencyKey, ReasonRequest command) {
        AuthenticatedActor actor = ActorContext.requireRole(RoleCode.QC_OFFICER);
        if (command == null) { throw new DomainExceptions.ValidationException("请求体不能为空"); }
        long id = EmrRules.parseId(recordId, "病历编号");
        String reason = EmrRules.limit(command.reason(), 500, "退回原因", true);
        if (command.version() == null) { throw new DomainExceptions.ValidationException("version 不能为空"); }
        return idempotencyGuard.execute(actor.userId(), "F-15:" + id, idempotencyKey, canonical(command), () -> {
            flush();
            EmrRecordEntity record = requireRecord(id);
            WorkstationGuard.assertEmrCategoryAllowed(actor, record.getEmrCategory());
            assertReturnable(record, command.expectedStatus());
            EmrRules.requireVersion(record.getVersion(), command.version());
            return write(() -> {
                flush();
                EmrRecordEntity fresh = requireRecord(id);
                WorkstationGuard.assertEmrCategoryAllowed(actor, fresh.getEmrCategory());
                assertReturnable(fresh, command.expectedStatus());
                EmrRules.requireVersion(fresh.getVersion(), command.version());
                List<EmrArchiveEntity> archives = archiveMapper.selectList(new LambdaQueryWrapper<EmrArchiveEntity>()
                        .eq(EmrArchiveEntity::getRecordId, id)
                        .eq(EmrArchiveEntity::getStatus, "ACTIVE"));
                for (EmrArchiveEntity archive : archives) {
                    archive.setStatus("SUPERSEDED");
                    archive.setQcRevisionNotice(1);
                    archive.setUpdatedBy(EmrRules.actorId(actor));
                    PersistenceFailures.update(() -> archiveMapper.updateById(archive), "归档状态冲突");
                }
                // D-14 版本行置 SUPERSEDED + 签名失效同步：当前版本不再是有效签署版本，
                // VALID 签名全部 REVOKED，修订产生新版本后重新签名/归档。
                if (fresh.getCurrentVersionId() != null) {
                    EmrRecordVersionEntity current = versionMapper.selectById(fresh.getCurrentVersionId());
                    if (current != null && !"SUPERSEDED".equals(current.getVersionStatus())) {
                        current.setVersionStatus("SUPERSEDED");
                        PersistenceFailures.update(() -> versionMapper.updateById(current), "病历版本冲突");
                    }
                }
                for (EmrSignatureEntity signature : signatureMapper.selectList( new LambdaQueryWrapper<EmrSignatureEntity>()
                                .eq(EmrSignatureEntity::getRecordId, id)
                                .eq(EmrSignatureEntity::getStatus, "VALID"))) {
                    signature.setStatus("REVOKED");
                    PersistenceFailures.update(() -> signatureMapper.updateById(signature), "签名状态冲突");
                }
                fresh.setStatus(EmrRules.DRAFT);
                fresh.setSignedAt(null);
                fresh.setSignedBy(null);
                fresh.setArchivedAt(null);
                fresh.setQcStatus(EmrRules.qcStatus(EmrRules.DRAFT, fresh.getDueAt(), LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC)));
                fresh.setReviewStage(EmrRules.RETURNED_QC);
                fresh.setQcReturnReason(reason);
                fresh.setUpdatedBy(EmrRules.actorId(actor));
                touch(fresh);
                return saved(id);
            });
        });
    }
    public EmrConflict resolve(String conflictId, String idempotencyKey, ConflictResolveRequest command) {
        AuthenticatedActor actor = requireWriter();
        if (command == null || command.applySuggestedFix() == null) { throw new DomainExceptions.ValidationException("请求体不能为空"); }
        long id = EmrRules.parseId(conflictId, "冲突编号");
        if (command.version() == null) { throw new DomainExceptions.ValidationException("version 不能为空"); }
        if (!command.applySuggestedFix() && (command.note() == null || command.note().isBlank())) { throw new DomainExceptions.ValidationException("不采纳建议时必须填写医学理由"); }
        String note = EmrRules.limit(command.note(), 500, "处理说明", false);
        return idempotencyGuard.execute(actor.userId(), "F-17:" + id, idempotencyKey, canonical(command), () -> {
            flush();
            EmrConflictEntity conflict = requireConflict(id);
            if (EmrRules.resolved(conflict.getResolved())) { throw new DomainExceptions.StateConflictException("冲突已解决"); }
            EmrRecordEntity record = requireRecord(conflict.getRecordId());
            WorkstationGuard.assertEmrCategoryAllowed(actor, record.getEmrCategory());
            AuthorScope scope = command.applySuggestedFix()
                    ? assertAuthorOrResponsibleAfterEditable(actor, record) : null;
            EmrRules.requireVersion(record.getVersion(), command.version());
            StaffPort.DoctorBrief doctor = requireDoctor(actor, record.getDepartmentId());
            long doctorId = EmrRules.parseId(doctor.doctorId(), "医生编号");
            if (command.applySuggestedFix()) {
                EmrRecordVersionEntity current = requireCurrent(record);
                if (EmrDocuments.replace(objectMapper, current.getContentJson(), conflict.getSectionCode(), conflict.getWrongText(), conflict.getSuggestedFix()) == null) { throw new DomainExceptions.StateConflictException("建议替换未命中章节正文"); }
            }
            return write(() -> {
                flush();
                EmrConflictEntity freshConflict = requireConflict(id);
                if (EmrRules.resolved(freshConflict.getResolved())) { throw new DomainExceptions.StateConflictException("冲突已解决"); }
                EmrRecordEntity fresh = requireRecord(freshConflict.getRecordId());
                WorkstationGuard.assertEmrCategoryAllowed(actor, fresh.getEmrCategory());
                if (command.applySuggestedFix()) {
                    assertEditable(fresh);
                    assertAuthorOrResponsibleLocal(actor, fresh, scope);
                }
                EmrRules.requireVersion(fresh.getVersion(), command.version());
                if (command.applySuggestedFix()) {
                    EmrRecordVersionEntity current = requireCurrent(fresh);
                    Stored stored = EmrDocuments.replace( objectMapper, current.getContentJson(), freshConflict.getSectionCode(), freshConflict.getWrongText(), freshConflict.getSuggestedFix()
                    );
                    if (stored == null) { throw new DomainExceptions.StateConflictException("建议替换未命中章节正文"); }
                    String changeReason = note == null ? "采纳冲突建议" : note;
                    EmrRecordVersionEntity created = appendVersion( fresh, current, stored, EmrRules.MANUAL_EDIT, changeReason, EmrRules.actorId(actor));
                    fresh.setCurrentVersionId(created.getId());
                }
                freshConflict.setResolved(1);
                freshConflict.setResolvedBy(doctorId);
                freshConflict.setResolvedAt(LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC).truncatedTo(ChronoUnit.MILLIS));
                PersistenceFailures.update(() -> conflictMapper.updateById(freshConflict), "冲突已被并发修改");
                fresh.setUpdatedBy(EmrRules.actorId(actor));
                touch(fresh);
                flush();
                return EmrViews.conflict(requireConflict(id));
            });
        });
    }
    public ValidationResult validate(String recordId, ValidateEmrRequest request) {
        AuthenticatedActor actor = requireClinicalOrQc();
        long id = EmrRules.parseId(recordId, "病历编号");
        flush();
        EmrRecordEntity record = requireRecord(id);
        WorkstationGuard.assertEmrCategoryAllowed(actor, record.getEmrCategory());
        EmrRecordVersionEntity version = resolveVersion(record, request == null ? null : request.versionId());
        Outcome outcome = inspect(record, version);
        return new ValidationResult( EmrRules.text(record.getId()), EmrRules.text(version.getId()), outcome.valid(), outcome.blockingCount(), outcome.warningCount(), outcome.issues()
        );
    }
    long assertWithdrawable(AuthenticatedActor actor, EmrRecordEntity record) {
        StaffPort.DoctorBrief doctor = requireDoctor(actor, record.getDepartmentId());
        long doctorId = EmrRules.parseId(doctor.doctorId(), "医生编号");
        assertWithdrawableLocal(record, doctorId);
        return doctorId;
    }
    void assertWithdrawableLocal(EmrRecordEntity record, long doctorId) {
        if (!EmrRules.PENDING_SIGN.equals(record.getStatus())) { throw new DomainExceptions.StateConflictException("只有待审签病历可以撤回"); }
        if (!Objects.equals(record.getAuthorDoctorId(), doctorId)) { throw new DomainExceptions.AccessDeniedForResourceException("只有病历作者本人可以撤回审签"); }
    }
    void persistDrafts(EmrRecordEntity record, EmrRecordVersionEntity version, List<Draft> drafts) {
        if (drafts == null || drafts.isEmpty()) { return; }
        write(() -> {
            flush();
            persistDraftsLocked(record, version, drafts);
            return Boolean.TRUE;
        });
    }
    void persistDraftsLocked(EmrRecordEntity record, EmrRecordVersionEntity version, List<Draft> drafts) {
        if (drafts == null || drafts.isEmpty()) { return; }
        {
            List<EmrConflictEntity> existing = conflictsOf(version.getId());
            for (Draft draft : drafts) {
                boolean tracked = existing.stream().anyMatch(conflict ->
                        Objects.equals(draft.sectionCode(), conflict.getSectionCode()));
                if (tracked) { continue; }
                EmrConflictEntity row = new EmrConflictEntity();
                row.setRecordId(record.getId());
                row.setVersionId(version.getId());
                row.setSectionCode(EmrRules.clip(draft.sectionCode(), 64));
                row.setWrongText(draft.wrongText());
                row.setSourceLabel(EmrRules.ALLERGY_SOURCE);
                row.setActualFact(draft.actualFact());
                row.setSuggestedFix(draft.suggestedFix());
                row.setResolved(0);
                insertRow(() -> conflictMapper.insert(row), "冲突记录已存在");
            }
        }
    }
    void assertReturnable(EmrRecordEntity record, String expectedStatus) {
        if (expectedStatus != null && !expectedStatus.isBlank() && !expectedStatus.equals(record.getStatus())) { throw new DomainExceptions.StateConflictException("病历状态已变化"); }
        // D-14 质控退回限定已签/已归档：草稿/待审签走撤回或驳回，不走质控退回。
        if (!EmrRules.SIGNED.equals(record.getStatus()) && !EmrRules.ARCHIVED.equals(record.getStatus())) { throw new DomainExceptions.StateConflictException("只有已签名或已归档病历可以质控退回"); }
    }
    void assertCanSign(AuthenticatedActor actor, EmrRecordEntity record) {
        if (EmrRules.INPATIENT.equals(record.getEmrCategory())
                && !actor.hasRole(RoleCode.ATTENDING)
                && !actor.hasRole(RoleCode.CHIEF)) {
            throw new DomainExceptions.AccessDeniedForResourceException("住院医师不能签发住院病历");
        }
    }
    void assertSignState(AuthenticatedActor actor, EmrRecordEntity record, long doctorId) {
        String status = record.getStatus();
        if (EmrRules.INPATIENT.equals(record.getEmrCategory())) {
            if (EmrRules.PENDING_SIGN.equals(status)) { return; }
            if (EmrRules.DRAFT.equals(status) && Objects.equals(record.getAuthorDoctorId(), doctorId)
                    && (actor.hasRole(RoleCode.ATTENDING) || actor.hasRole(RoleCode.CHIEF))) {
                return;
            }
            throw new DomainExceptions.StateConflictException("住院病历须由作者本人直签，或先提交审签");
        }
        if (EmrRules.DRAFT.equals(status) || EmrRules.PENDING_SIGN.equals(status)) {
            if (!Objects.equals(record.getAuthorDoctorId(), doctorId)) { throw new DomainExceptions.AccessDeniedForResourceException("门诊病历须由接诊医生本人签名"); }
            return;
        }
        throw new DomainExceptions.StateConflictException("门诊病历当前状态不能签名");
    }
    static void assertDraftVersion(EmrRecordVersionEntity version) {
        if (!EmrRules.DRAFT.equals(version.getVersionStatus())) { throw new DomainExceptions.StateConflictException("当前版本不是草稿，请先保存或修订后再签名"); }
    }
    static void rejectSignOutcome(Outcome outcome, String overrideReason) {
        if (!outcome.valid()) { throw new DomainExceptions.StateConflictException("病历存在阻断性问题或未解决冲突，不能签名"); }
        if (outcome.warningCount() > 0 && (overrideReason == null || overrideReason.isBlank())) { throw new DomainExceptions.ValidationException("病历存在警告，签名前请填写放行说明"); }
    }
    boolean terminal(String status) {
        return EmrRules.SIGNED.equals(status) || EmrRules.ARCHIVED.equals(status) || EmrRules.VOID.equals(status);
    }
    StaffPort.DoctorBrief requireDoctor(AuthenticatedActor actor, Long departmentId) {
        // 档案核对不带病历科室过滤：医生不在病历科室时余组 COM-07 同样 404，
        // 会被误报「没有医生档案」；科室归属由 assertSignDepartment 按业务规则判定。
        return staffPort.requireActiveDoctorByUser(actor.userId());
    }

    /**
     * 签审科室门禁：签名医生须属病历科室；作者本人或该住院记录的责任主治/住院医师
     * 不受科室主数据口径差异阻断（本地病历科室与余组医生科室未对齐时仍可签审自己的病历），
     * 非本科室且无责任关系的医生不能跨科室签审。
     */
    public void assertSignDepartment(EmrRecordEntity record, StaffPort.DoctorBrief doctor, long doctorId) {
        Long departmentId = record.getDepartmentId();
        if (departmentId == null) { return; }
        String expected = Long.toString(departmentId);
        if (doctor.departments() != null && doctor.departments().stream()
                .anyMatch(department -> department != null && expected.equals(department.departmentId()))) {
            return;
        }
        if (Objects.equals(record.getAuthorDoctorId(), doctorId)
                || Objects.equals(record.getSignedBy(), doctorId)) {
            return;
        }
        if (record.getEncounterId() != null) {
            InpatientEncounterEntity encounter = encounterRepository.selectById(record.getEncounterId());
            if (encounter != null && (Objects.equals(encounter.getAttendingDoctorId(), doctorId)
                    || Objects.equals(encounter.getResidentDoctorId(), doctorId))) {
                return;
            }
        }
        throw new DomainExceptions.AccessDeniedForResourceException("非本科室医生不能签审该病历");
    }
    EmrRecordEntity requireRecord(long id) {
        EmrRecordEntity entity = emrRecordRepository.selectById(id);
        if (entity == null) { throw new DomainExceptions.ResourceNotFoundException("病历不存在"); }
        return entity;
    }
    EmrRecordVersionEntity requireCurrent(EmrRecordEntity record) {
        if (record.getCurrentVersionId() == null) { throw new IllegalStateException("病历缺少当前版本"); }
        EmrRecordVersionEntity version = versionMapper.selectById(record.getCurrentVersionId());
        if (version == null) { throw new IllegalStateException("病历当前版本不存在"); }
        return version;
    }
    EmrConflictEntity requireConflict(long id) {
        EmrConflictEntity entity = conflictMapper.selectById(id);
        if (entity == null) { throw new DomainExceptions.ResourceNotFoundException("冲突不存在"); }
        return entity;
    }
    List<EmrConflictEntity> conflictsOf(long versionId) {
        return conflictMapper.selectList(new LambdaQueryWrapper<EmrConflictEntity>()
                .eq(EmrConflictEntity::getVersionId, versionId));
    }
    EmrRecord saved(long id) {
        flush();
        return EmrViews.record(requireRecord(id), qcNotice(id, requireRecord(id).getReviewStage()));
    }
    boolean qcNotice(long recordId, String reviewStage) {
        if (EmrRules.RETURNED_QC.equals(reviewStage)) { return true; }
        Long count = archiveMapper.selectCount(new LambdaQueryWrapper<EmrArchiveEntity>()
                .eq(EmrArchiveEntity::getRecordId, recordId)
                .eq(EmrArchiveEntity::getQcRevisionNotice, 1));
        return count != null && count > 0;
    }
    void lockConsultationSigned(long recordId, long userId) {
        List<ConsultationRecordEntity> rows = consultationMapper.selectList(new LambdaQueryWrapper<ConsultationRecordEntity>()
                .eq(ConsultationRecordEntity::getEmrRecordId, recordId)
                .last("FOR UPDATE"));
        for (ConsultationRecordEntity row : rows) {
            if ("RECORD_SIGNED".equals(row.getStatus())) { continue; }
            row.setStatus("RECORD_SIGNED");
            row.setUpdatedBy(userId);
            PersistenceFailures.update(() -> consultationMapper.updateById(row), "问诊记录状态冲突");
        }
    }
    void touch(EmrRecordEntity record) {
        PersistenceFailures.update(() -> emrRecordRepository.updateById(record), DUPLICATE_RECORD);
    }
    static void insertRow(IntSupplier action, String duplicateMessage) {
        int rows = PersistenceFailures.insert(action, duplicateMessage);
        if (rows != 1) { throw new IllegalStateException("插入没有写入一行"); }
    }
    static AuthenticatedActor requireWriter() {
        return ActorContext.requireRole(RoleCode.DOCTOR, RoleCode.RESIDENT, RoleCode.ATTENDING, RoleCode.CHIEF);
    }
    static AuthenticatedActor requirePotentialSigner() {
        AuthenticatedActor actor = ActorContext.requireStaff();
        if (actor.hasRole(RoleCode.ADMIN) || actor.hasRole(RoleCode.NURSE)
                || actor.hasRole(RoleCode.HEAD_NURSE) || actor.hasRole(RoleCode.QC_OFFICER)) {
            throw new DomainExceptions.AccessDeniedForResourceException("当前角色不能签名");
        }
        if (!(actor.hasRole(RoleCode.DOCTOR) || actor.hasRole(RoleCode.RESIDENT) || actor.hasRole(RoleCode.ATTENDING) || actor.hasRole(RoleCode.CHIEF))) { throw new DomainExceptions.AccessDeniedForResourceException("当前角色不能签名"); }
        return actor;
    }
    public static AuthenticatedActor requireClinicalOrQc() {
        return ActorContext.requireRole(RoleCode.DOCTOR, RoleCode.RESIDENT, RoleCode.ATTENDING, RoleCode.CHIEF, RoleCode.NURSE, RoleCode.HEAD_NURSE, RoleCode.QC_OFFICER);
    }
    static String signerRole(AuthenticatedActor actor) {
        if (actor.hasRole(RoleCode.CHIEF)) { return "CHIEF"; }
        if (actor.hasRole(RoleCode.ATTENDING)) { return "ATTENDING"; }
        if (actor.hasRole(RoleCode.RESIDENT)) { return "RESIDENT"; }
        return "DOCTOR";
    }
    static String signerName(StaffPort.DoctorBrief doctor) {
        if (doctor.doctorName() == null || doctor.doctorName().isBlank()) { return "医生"; }
        String name = doctor.doctorName().trim();
        return name.length() <= 64 ? name : name.substring(0, 64);
    }
    static DomainExceptions.ConcurrencyConflictException versionConflict() {
        return DomainExceptions.ConcurrencyConflictException.versionConflict(PersistenceFailures.VERSION_CONFLICT_MESSAGE);
    }
    String canonical(Object body) {
        try {
            return objectMapper.writeValueAsString(body);
        } catch (JsonProcessingException ex) {
            throw new DomainExceptions.ValidationException("请求体无法序列化");
        }
    }
    void flush() {
        sqlSession.clearCache();
    }
    <T> T write(Supplier<T> action) {
        T result = transactionTemplate.execute(status -> action.get());
        if (result == null) { throw new IllegalStateException("写事务没有返回结果"); }
        return result;
    }
    void assertEditable(EmrRecordEntity record) {
        if (terminal(record.getStatus())) { throw new DomainExceptions.StateConflictException("已签名、归档或作废的病历不能原地保存，请走修订"); }
        // D-05：PENDING_SIGN 锁定编辑（质控退回 RETURNED_QC 除外），
        // 作者须先撤回审签回到草稿才能改，避免待签内容被悄悄替换。
        if (EmrRules.PENDING_SIGN.equals(record.getStatus())
                && !EmrRules.RETURNED_QC.equals(record.getReviewStage())) {
            throw new DomainExceptions.StateConflictException( "病历已提交审签并锁定编辑，作者撤回审签后才能修改");
        }
        boolean editable = EmrRules.DRAFT.equals(record.getStatus())
                || EmrRules.RETURNED_QC.equals(record.getReviewStage());
        if (!editable) { throw new DomainExceptions.StateConflictException("当前病历状态不能保存草稿"); }
    }
    AuthorScope assertAuthorOrResponsibleAfterEditable(AuthenticatedActor actor, EmrRecordEntity record) {
        assertEditable(record);
        return assertAuthorOrResponsible(actor, record);
    }
    AuthorScope assertAuthorOrResponsible(AuthenticatedActor actor, EmrRecordEntity record) {
        StaffPort.DoctorBrief doctor = requireDoctor(actor, record.getDepartmentId());
        long doctorId = EmrRules.parseId(doctor.doctorId(), "医生编号");
        AuthorScope scope = new AuthorScope(doctorId, record.getDepartmentId(), EmrPatientScope.departmentIds(actor, doctorId, staffPort));
        assertAuthorOrResponsibleLocal(actor, record, scope);
        return scope;
    }
    void assertAuthorOrResponsibleLocal(AuthenticatedActor actor, EmrRecordEntity record, AuthorScope scope) {
        if (!Objects.equals(record.getDepartmentId(), scope.departmentId())) { throw new DomainExceptions.StateConflictException("病历科室已变化，请刷新后重试"); }
        if (Objects.equals(record.getAuthorDoctorId(), scope.doctorId())) { return; }
        if (EmrRules.INPATIENT.equals(record.getEmrCategory()) && record.getEncounterId() != null) {
            InpatientEncounterEntity encounter = encounterRepository.selectById(record.getEncounterId());
            if (encounter != null
                    && (Objects.equals(encounter.getAttendingDoctorId(), scope.doctorId())
                            || Objects.equals(encounter.getResidentDoctorId(), scope.doctorId()))) {
                return;
            }
            if ((actor.hasRole(RoleCode.ATTENDING) || actor.hasRole(RoleCode.CHIEF))
                    && encounter != null
                    && encounter.getAdmittingDepartmentId() != null
                    && scope.departmentIds().contains(encounter.getAdmittingDepartmentId())) {
                return;
            }
        }
        throw new DomainExceptions.AccessDeniedForResourceException( "只有病历作者本人或责任医生可以保存该病历");
    }
    void assertAmendable(EmrRecordEntity record) {
        if (EmrRules.VOID.equals(record.getStatus())) { throw new DomainExceptions.StateConflictException("已作废病历不能修订"); }
        boolean allowed = EmrRules.SIGNED.equals(record.getStatus())
                || EmrRules.ARCHIVED.equals(record.getStatus())
                || EmrRules.RETURNED_QC.equals(record.getReviewStage());
        if (!allowed) { throw new DomainExceptions.StateConflictException("只有已签名、已归档或质控退回的病历可以修订"); }
    }
    String hmac(String material) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(signatureKey, "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(material.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("签名计算失败", ex);
        }
    }
    Outcome inspect(EmrRecordEntity record, EmrRecordVersionEntity version) {
        return inspect(record, version, validation.fetchAllergy(record));
    }
    Outcome inspect(EmrRecordEntity record, EmrRecordVersionEntity version, EmrValidation.AllergyCheck allergy) {
        EmrTemplateEntity template = templateMapper.selectById(record.getTemplateId());
        List<EmrConflictEntity> existing = conflictsOf(version.getId());
        Outcome outcome = validation.evaluate(record, version, template, existing, allergy);
        persistDrafts(record, version, outcome.drafts());
        return outcome;
    }
    /**
     * 签名事务内复检（事务内 Feign 清零）：过敏结论以本地档案最新事实为准，
     * 无本地档案回退事务外预检；章节/冲突/时限以本地最新行复核，草稿冲突同事务落库。
     */
    Outcome inspectInTransaction(EmrRecordEntity record, EmrRecordVersionEntity version, EmrValidation.AllergyCheck prechecked) {
        EmrValidation.AllergyCheck allergy = prechecked;
        if (localAllergies != null) {
            PatientPort.AllergyProfile local = localAllergies.lookup(EmrRules.text(record.getPatientId()));
            if (local != null) { allergy = new EmrValidation.AllergyCheck(local, false); }
        }
        EmrTemplateEntity template = templateMapper.selectById(record.getTemplateId());
        List<EmrConflictEntity> existing = conflictsOf(version.getId());
        Outcome outcome = validation.evaluate(record, version, template, existing, allergy);
        persistDraftsLocked(record, version, outcome.drafts());
        return outcome;
    }

    EmrRecordVersionEntity appendVersion(
            EmrRecordEntity record,
            EmrRecordVersionEntity previous,
            Stored stored,
            String source,
            String changeReason,
            long actorId
    ) {
        EmrRecordVersionEntity version = new EmrRecordVersionEntity();
        version.setRecordId(record.getId());
        version.setVersionNo(previous == null ? 1 : previous.getVersionNo() + 1);
        version.setContentJson(stored.json());
        version.setPlainText(stored.plain());
        version.setContentHash(stored.hash());
        version.setSource(source);
        version.setChangeReason(changeReason);
        version.setBasedOnVersionId(previous == null ? null : previous.getId());
        version.setVersionStatus(EmrRules.DRAFT);
        version.setDiffSegmentsJson(stored.diffJson());
        version.setCreatedBy(actorId);
        insertRow(() -> versionMapper.insert(version), "病历版本号冲突");
        return version;
    }

    private EmrRecordVersionEntity resolveVersion(EmrRecordEntity record, String versionId) {
        if (versionId == null || versionId.isBlank()) {
            return requireCurrent(record);
        }
        long id = EmrRules.parseId(versionId, "版本编号");
        EmrRecordVersionEntity version = versionMapper.selectById(id);
        if (version == null || !Objects.equals(version.getRecordId(), record.getId())) {
            throw new DomainExceptions.ResourceNotFoundException("病历版本不存在");
        }
        return version;
    }
}
record AuthorScope(long doctorId, Long departmentId, Set<Long> departmentIds) {
}
