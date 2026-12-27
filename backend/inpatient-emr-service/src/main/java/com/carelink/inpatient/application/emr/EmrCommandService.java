package com.carelink.inpatient.application.emr;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.carelink.inpatient.application.allergy.LocalAllergyLookup;
import com.carelink.inpatient.application.common.ConfigJson;
import com.carelink.inpatient.application.common.PersistenceFailures;
import com.carelink.inpatient.application.emr.EmrDocuments.Stored;
import com.carelink.inpatient.application.emr.EmrModels.AmendEmrRequest;
import com.carelink.inpatient.application.emr.EmrModels.ConflictResolveRequest;
import com.carelink.inpatient.application.emr.EmrModels.DraftSaveRequest;
import com.carelink.inpatient.application.emr.EmrModels.EmrConflict;
import com.carelink.inpatient.application.emr.EmrModels.EmrRecord;
import com.carelink.inpatient.application.emr.EmrModels.EmrRecordCreateRequest;
import com.carelink.inpatient.application.emr.EmrModels.OutpatientEmrCreateRequest;
import com.carelink.inpatient.application.emr.EmrModels.ReasonRequest;
import com.carelink.inpatient.application.emr.EmrModels.SectionInput;
import com.carelink.inpatient.application.emr.EmrModels.SignEmrRequest;
import com.carelink.inpatient.application.emr.EmrModels.SignResult;
import com.carelink.inpatient.application.emr.EmrModels.ValidateEmrRequest;
import com.carelink.inpatient.application.emr.EmrModels.ValidationResult;
import com.carelink.inpatient.application.emr.EmrModels.VersionedActionRequest;
import com.carelink.inpatient.application.emr.EmrValidation.Draft;
import com.carelink.inpatient.application.emr.EmrValidation.Outcome;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.idempotency.IdempotencyGuard;
import com.carelink.inpatient.application.port.OutpatientPort;
import com.carelink.inpatient.application.port.OutpatientPort.RegistrationSummary;
import com.carelink.inpatient.application.port.PatientPort;
import com.carelink.inpatient.application.port.StaffPort;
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
import com.carelink.inpatient.application.port.EmrRecordRepository;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrRecordVersionMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrSignatureMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrTemplateMapper;
import com.carelink.inpatient.infrastructure.config.EmrProperties;
import com.carelink.inpatient.application.port.InpatientEncounterRepository;
import com.carelink.inpatient.infrastructure.security.ActorContext;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.carelink.inpatient.infrastructure.security.SecurityProperties;
import com.carelink.inpatient.infrastructure.security.WorkstationGuard;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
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
import java.util.HexFormat;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.IntSupplier;
import java.util.function.Supplier;

@Service
public class EmrCommandService {

    private static final String DUPLICATE_RECORD = "同一文书在该日期和序号下已存在";

    private final EmrRecordRepository emrRecordRepository;
    private final EmrRecordVersionMapper versionMapper;
    private final EmrSignatureMapper signatureMapper;
    private final EmrConflictMapper conflictMapper;
    private final EmrArchiveMapper archiveMapper;
    private final EmrTemplateMapper templateMapper;
    private final InpatientEncounterRepository encounterRepository;
    private final ConsultationRecordMapper consultationMapper;
    private final StaffPort staffPort;
    private final OutpatientPort outpatientPort;
    private final IdempotencyGuard idempotencyGuard;
    private final ObjectMapper objectMapper;
    private final SqlSession sqlSession;
    private final Clock clock;
    private final TransactionTemplate transactionTemplate;
    private final EmrValidation validation;
    private final byte[] signatureKey;
    private com.carelink.inpatient.application.common.AuditRecorder auditRecorder =
            com.carelink.inpatient.application.common.AuditRecorder.noop();

    /** 签名事务内过敏复检走本地档案；手工构造的测试可为空，回退事务外预检结论。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private LocalAllergyLookup localAllergies;

    public EmrCommandService(
            EmrRecordRepository emrRecordRepository,
            EmrRecordVersionMapper versionMapper,
            EmrSignatureMapper signatureMapper,
            EmrConflictMapper conflictMapper,
            EmrArchiveMapper archiveMapper,
            EmrTemplateMapper templateMapper,
            InpatientEncounterRepository encounterRepository,
            StaffPort staffPort,
            PatientPort patientPort,
            OutpatientPort outpatientPort,
            IdempotencyGuard idempotencyGuard,
            ObjectMapper objectMapper,
            SqlSession sqlSession,
            Clock clock,
            PlatformTransactionManager transactionManager,
            EmrProperties emrProperties,
            SecurityProperties securityProperties,
            ConsultationRecordMapper consultationMapper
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
        this.outpatientPort = outpatientPort;
        this.idempotencyGuard = idempotencyGuard;
        this.objectMapper = objectMapper;
        this.sqlSession = sqlSession;
        this.clock = clock;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.validation = new EmrValidation(patientPort, objectMapper, clock);
        this.signatureKey = EmrSignatureKeys.signingKey(
                emrProperties.getSignatureSecret(),
                securityProperties.getJwtSecret()
        );
    }


    /** 关键写操作审计（可选注入：手动构造的单测可缺省，生产由 Spring 注入；审计失败不阻断主流程）。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setAuditRecorder(com.carelink.inpatient.application.common.AuditRecorder auditRecorder) {
        this.auditRecorder = auditRecorder;
    }

    public EmrRecord createInpatient(String encounterId, String idempotencyKey, EmrRecordCreateRequest command) {
        AuthenticatedActor actor = requireWriter();
        WorkstationGuard.assertEmrCategoryAllowed(actor, EmrRules.INPATIENT);
        if (command == null) {
            throw new DomainExceptions.ValidationException("请求体不能为空");
        }
        long encounterKey = EmrRules.parseId(encounterId, "住院记录编号");
        String recordType = oneOf(command.recordType(), EmrRules.INPATIENT_TYPES, "文书类型");
        LocalDate recordDate = requireDate(command.recordDate());
        int recordSeq = recordSeq(command.recordSeq());
        long templateId = EmrRules.parseId(command.templateId(), "模板编号");
        String creationSource = creationSource(command.creationSource());
        String title = EmrRules.limit(command.title(), 255, "病历标题", false);
        return idempotencyGuard.execute(actor.userId(), "F-02:" + encounterKey, idempotencyKey, canonical(command), () -> {
            flush();
            InpatientEncounterEntity encounter = requireOpenEncounter(encounterKey);
            EmrTemplateEntity template = requireActiveTemplate(templateId, recordType);
            StaffPort.DoctorBrief doctor = requireDoctor(actor, encounter.getAdmittingDepartmentId());
            // 新建病历患者选择权限校验：仅本人管辖或本科室在院患者可写，
            // 与病历盒子/助手同一口径（EmrPatientScope）；跨科室非管辖即使有科室授权也拒绝。
            Long authorDoctorId = EmrRules.parseId(doctor.doctorId(), "医生编号");
            if (!EmrPatientScope.doctorCanAccess(actor, authorDoctorId, encounter, staffPort)) {
                throw new DomainExceptions.AccessDeniedForResourceException(
                        "无权为该患者新建病历：仅可为本人管辖或本科室在院患者书写");
            }
            if (encounter.getPatientId() == null || encounter.getAdmittingDepartmentId() == null) {
                throw new DomainExceptions.StateConflictException("住院记录缺少患者或科室");
            }
            return write(() -> insertNew(
                    actor,
                    doctor,
                    template,
                    EmrRules.INPATIENT,
                    encounter.getId(),
                    null,
                    encounter.getPatientId(),
                    encounter.getAdmittingDepartmentId(),
                    recordType,
                    title,
                    recordDate,
                    recordSeq,
                    creationSource
            ));
        });
    }

    public EmrRecord createOutpatient(String registrationId, String idempotencyKey, OutpatientEmrCreateRequest command) {
        AuthenticatedActor actor = requireWriter();
        WorkstationGuard.assertEmrCategoryAllowed(actor, EmrRules.OUTPATIENT);
        if (command == null) {
            throw new DomainExceptions.ValidationException("请求体不能为空");
        }
        long registrationKey = EmrRules.parseId(registrationId, "挂号单编号");
        long patientId = EmrRules.parseId(command.patientId(), "患者编号");
        String recordType = oneOf(command.recordType(), EmrRules.OUTPATIENT_TYPES, "文书类型");
        LocalDate recordDate = requireDate(command.recordDate());
        int recordSeq = recordSeq(command.recordSeq());
        long templateId = EmrRules.parseId(command.templateId(), "模板编号");
        String creationSource = creationSource(command.creationSource());
        String title = EmrRules.limit(command.title(), 255, "病历标题", false);
        return idempotencyGuard.execute(actor.userId(), "F-OP-02:" + registrationKey, idempotencyKey, canonical(command), () -> {
            flush();
            RegistrationSummary registration = outpatientPort.getRegistrationSummary(
                    Long.toString(registrationKey), Long.toString(patientId));
            EmrTemplateEntity template = requireActiveTemplate(templateId, recordType);
            long departmentId = EmrRules.parseId(registration.departmentId(), "挂号科室");
            StaffPort.DoctorBrief doctor = requireDoctor(actor, departmentId);
            if (registration.doctorId() != null && !registration.doctorId().isBlank()
                    && !registration.doctorId().equals(doctor.doctorId())) {
                throw new DomainExceptions.AccessDeniedForResourceException("当前医生不是该挂号单的接诊医生");
            }
            return write(() -> insertNew(
                    actor,
                    doctor,
                    template,
                    EmrRules.OUTPATIENT,
                    null,
                    registrationKey,
                    patientId,
                    departmentId,
                    recordType,
                    title,
                    recordDate,
                    recordSeq,
                    creationSource
            ));
        });
    }

    public EmrRecord saveDraft(String recordId, String idempotencyKey, DraftSaveRequest command) {
        AuthenticatedActor actor = requireWriter();
        if (command == null) {
            throw new DomainExceptions.ValidationException("请求体不能为空");
        }
        long id = EmrRules.parseId(recordId, "病历编号");
        if (command.baseVersionNo() == null || command.baseVersionNo() < 1) {
            throw new DomainExceptions.ValidationException("baseVersionNo 必须大于等于 1");
        }
        List<SectionInput> sections = requireSections(command.sections());
        String changeReason = EmrRules.limit(command.changeReason(), 500, "变更原因", false);
        return idempotencyGuard.execute(actor.userId(), "F-04:" + id, idempotencyKey, canonical(command), () -> {
            flush();
            EmrRecordEntity record = requireRecord(id);
            WorkstationGuard.assertEmrCategoryAllowed(actor, record.getEmrCategory());
            assertEditable(record);
            AuthorScope scope = assertAuthorOrResponsible(actor, record);
            EmrRecordVersionEntity latest = requireCurrent(record);
            if (!Objects.equals(latest.getVersionNo(), command.baseVersionNo())) {
                throw versionConflict();
            }
            return write(() -> {
                flush();
                EmrRecordEntity fresh = requireRecord(id);
                WorkstationGuard.assertEmrCategoryAllowed(actor, fresh.getEmrCategory());
                assertEditable(fresh);
                assertAuthorOrResponsibleLocal(actor, fresh, scope);
                EmrRecordVersionEntity freshLatest = requireCurrent(fresh);
                if (!Objects.equals(freshLatest.getVersionNo(), command.baseVersionNo())) {
                    throw versionConflict();
                }
                Stored stored = EmrDocuments.store(objectMapper, sections, freshLatest.getContentJson());
                EmrRecordVersionEntity created = appendVersion(
                        fresh, freshLatest, stored, EmrRules.MANUAL_EDIT, changeReason, EmrRules.actorId(actor));
                fresh.setCurrentVersionId(created.getId());
                if (EmrRules.RETURNED_QC.equals(fresh.getReviewStage())) {
                    fresh.setStatus(EmrRules.DRAFT);
                    fresh.setReviewStage(EmrRules.RESIDENT_DRAFT);
                }
                fresh.setUpdatedBy(EmrRules.actorId(actor));
                touch(fresh);
                return saved(id);
            });
        });
    }

    public EmrRecord amend(String recordId, String idempotencyKey, AmendEmrRequest command) {
        AuthenticatedActor actor = requireWriter();
        if (command == null) {
            throw new DomainExceptions.ValidationException("请求体不能为空");
        }
        long id = EmrRules.parseId(recordId, "病历编号");
        if (command.baseVersionNo() == null || command.baseVersionNo() < 1) {
            throw new DomainExceptions.ValidationException("baseVersionNo 必须大于等于 1");
        }
        String changeReason = EmrRules.limit(command.changeReason(), 500, "修订原因", true);
        List<SectionInput> sections = requireSections(command.sections());
        return idempotencyGuard.execute(actor.userId(), "F-11:" + id, idempotencyKey, canonical(command), () -> {
            flush();
            EmrRecordEntity record = requireRecord(id);
            WorkstationGuard.assertEmrCategoryAllowed(actor, record.getEmrCategory());
            assertAmendable(record);
            AuthorScope scope = assertAuthorOrResponsible(actor, record);
            EmrRecordVersionEntity latest = requireCurrent(record);
            if (!Objects.equals(latest.getVersionNo(), command.baseVersionNo())) {
                throw versionConflict();
            }
            String stage = actor.hasRole(RoleCode.ATTENDING) || actor.hasRole(RoleCode.CHIEF)
                    ? EmrRules.ATTENDING_REVIEW : EmrRules.RESIDENT_DRAFT;
            return write(() -> {
                flush();
                EmrRecordEntity fresh = requireRecord(id);
                WorkstationGuard.assertEmrCategoryAllowed(actor, fresh.getEmrCategory());
                assertAmendable(fresh);
                assertAuthorOrResponsibleLocal(actor, fresh, scope);
                EmrRecordVersionEntity freshLatest = requireCurrent(fresh);
                if (!Objects.equals(freshLatest.getVersionNo(), command.baseVersionNo())) {
                    throw versionConflict();
                }
                Stored stored = EmrDocuments.store(objectMapper, sections, freshLatest.getContentJson());
                EmrRecordVersionEntity created = appendVersion(
                        fresh, freshLatest, stored, EmrRules.AMENDMENT, changeReason, EmrRules.actorId(actor));
                fresh.setCurrentVersionId(created.getId());
                fresh.setStatus(EmrRules.DRAFT);
                fresh.setReviewStage(stage);
                fresh.setUpdatedBy(EmrRules.actorId(actor));
                touch(fresh);
                return saved(id);
            });
        });
    }

    public EmrRecord submitReview(String recordId, String idempotencyKey, VersionedActionRequest command) {
        AuthenticatedActor actor = requireWriter();
        if (command == null) {
            throw new DomainExceptions.ValidationException("请求体不能为空");
        }
        long id = EmrRules.parseId(recordId, "病历编号");
        if (command.version() == null) {
            throw new DomainExceptions.ValidationException("version 不能为空");
        }
        return idempotencyGuard.execute(actor.userId(), "F-14:" + id, idempotencyKey, canonical(command), () -> {
            flush();
            EmrRecordEntity record = requireRecord(id);
            WorkstationGuard.assertEmrCategoryAllowed(actor, record.getEmrCategory());
            if (!EmrRules.DRAFT.equals(record.getStatus())) {
                throw new DomainExceptions.StateConflictException("只有草稿可以提交审签");
            }
            AuthorScope scope = assertAuthorOrResponsible(actor, record);
            EmrRules.requireVersion(record.getVersion(), command.version());
            assertDraftVersion(requireCurrent(record));
            return write(() -> {
                flush();
                EmrRecordEntity fresh = requireRecord(id);
                WorkstationGuard.assertEmrCategoryAllowed(actor, fresh.getEmrCategory());
                if (!EmrRules.DRAFT.equals(fresh.getStatus())) {
                    throw new DomainExceptions.StateConflictException("只有草稿可以提交审签");
                }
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

    /**
     * D-05 作者撤回审签：PENDING_SIGN 病历锁定编辑，仅作者本人可撤回为草稿后修改；
     * 他人（含责任主治）不能撤回，也不能在待签状态直接保存改动待签内容。
     */
    public EmrRecord withdrawReview(String recordId, String idempotencyKey, VersionedActionRequest command) {
        AuthenticatedActor actor = requireWriter();
        if (command == null) {
            throw new DomainExceptions.ValidationException("请求体不能为空");
        }
        long id = EmrRules.parseId(recordId, "病历编号");
        if (command.version() == null) {
            throw new DomainExceptions.ValidationException("version 不能为空");
        }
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

    private long assertWithdrawable(AuthenticatedActor actor, EmrRecordEntity record) {
        StaffPort.DoctorBrief doctor = requireDoctor(actor, record.getDepartmentId());
        long doctorId = EmrRules.parseId(doctor.doctorId(), "医生编号");
        assertWithdrawableLocal(record, doctorId);
        return doctorId;
    }

    /** 事务内本地复核：状态与作者关系以本地最新行判定，不再远程校验医生。 */
    private void assertWithdrawableLocal(EmrRecordEntity record, long doctorId) {
        if (!EmrRules.PENDING_SIGN.equals(record.getStatus())) {
            throw new DomainExceptions.StateConflictException("只有待审签病历可以撤回");
        }
        if (!Objects.equals(record.getAuthorDoctorId(), doctorId)) {
            throw new DomainExceptions.AccessDeniedForResourceException("只有病历作者本人可以撤回审签");
        }
    }

    public SignResult sign(String recordId, String idempotencyKey, SignEmrRequest command) {
        AuthenticatedActor actor = requirePotentialSigner();
        if (command == null) {
            throw new DomainExceptions.ValidationException("请求体不能为空");
        }
        if (!Boolean.TRUE.equals(command.reviewed()) || command.attestation() == null || command.attestation().isBlank()) {
            throw new DomainExceptions.ValidationException("签名前请确认已审阅并填写签名确认声明");
        }
        String attestation = EmrRules.limit(command.attestation(), 500, "签名声明", true);
        long id = EmrRules.parseId(recordId, "病历编号");
        long requestedVersionId = EmrRules.parseId(command.versionId(), "版本编号");
        return idempotencyGuard.execute(actor.userId(), "F-10:" + id, idempotencyKey, canonical(command), () -> {
            flush();
            EmrRecordEntity record = requireRecord(id);
            WorkstationGuard.assertEmrCategoryAllowed(actor, record.getEmrCategory());
            assertCanSign(actor, record);
            if (terminal(record.getStatus())) {
                throw new DomainExceptions.StateConflictException("病历已签名、归档或作废，不能再次签名");
            }
            if (!Objects.equals(record.getCurrentVersionId(), requestedVersionId)) {
                throw versionConflict();
            }
            StaffPort.DoctorBrief doctor = requireDoctor(actor, record.getDepartmentId());
            long doctorId = EmrRules.parseId(doctor.doctorId(), "医生编号");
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
                if (terminal(fresh.getStatus())) {
                    throw new DomainExceptions.StateConflictException("病历已签名、归档或作废，不能再次签名");
                }
                if (!Objects.equals(fresh.getCurrentVersionId(), requestedVersionId)) {
                    throw versionConflict();
                }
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
                return new SignResult(
                        EmrRules.text(fresh.getId()),
                        EmrRules.text(freshVersion.getId()),
                        EmrRules.text(signature.getId()),
                        EmrRules.SIGNED,
                        signedAt.atOffset(ZoneOffset.UTC),
                        freshVersion.getContentHash()
                );
            });
            auditRecorder.record("EMR_SIGN", "EMR_RECORD", id);
            return signResult;
        });
    }

    public EmrRecord qcReturn(String recordId, String idempotencyKey, ReasonRequest command) {
        AuthenticatedActor actor = ActorContext.requireRole(RoleCode.QC_OFFICER);
        if (command == null) {
            throw new DomainExceptions.ValidationException("请求体不能为空");
        }
        long id = EmrRules.parseId(recordId, "病历编号");
        String reason = EmrRules.limit(command.reason(), 500, "退回原因", true);
        if (command.version() == null) {
            throw new DomainExceptions.ValidationException("version 不能为空");
        }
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
                for (EmrSignatureEntity signature : signatureMapper.selectList(
                        new LambdaQueryWrapper<EmrSignatureEntity>()
                                .eq(EmrSignatureEntity::getRecordId, id)
                                .eq(EmrSignatureEntity::getStatus, "VALID"))) {
                    signature.setStatus("REVOKED");
                    PersistenceFailures.update(() -> signatureMapper.updateById(signature), "签名状态冲突");
                }
                fresh.setStatus(EmrRules.DRAFT);
                fresh.setSignedAt(null);
                fresh.setSignedBy(null);
                fresh.setArchivedAt(null);
                fresh.setQcStatus(EmrRules.qcStatus(EmrRules.DRAFT, fresh.getDueAt(),
                        LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC)));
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
        if (command == null || command.applySuggestedFix() == null) {
            throw new DomainExceptions.ValidationException("请求体不能为空");
        }
        long id = EmrRules.parseId(conflictId, "冲突编号");
        if (command.version() == null) {
            throw new DomainExceptions.ValidationException("version 不能为空");
        }
        if (!command.applySuggestedFix() && (command.note() == null || command.note().isBlank())) {
            throw new DomainExceptions.ValidationException("不采纳建议时必须填写医学理由");
        }
        String note = EmrRules.limit(command.note(), 500, "处理说明", false);
        return idempotencyGuard.execute(actor.userId(), "F-17:" + id, idempotencyKey, canonical(command), () -> {
            flush();
            EmrConflictEntity conflict = requireConflict(id);
            if (EmrRules.resolved(conflict.getResolved())) {
                throw new DomainExceptions.StateConflictException("冲突已解决");
            }
            EmrRecordEntity record = requireRecord(conflict.getRecordId());
            WorkstationGuard.assertEmrCategoryAllowed(actor, record.getEmrCategory());
            AuthorScope scope = command.applySuggestedFix()
                    ? assertAuthorOrResponsibleAfterEditable(actor, record) : null;
            EmrRules.requireVersion(record.getVersion(), command.version());
            StaffPort.DoctorBrief doctor = requireDoctor(actor, record.getDepartmentId());
            long doctorId = EmrRules.parseId(doctor.doctorId(), "医生编号");
            if (command.applySuggestedFix()) {
                EmrRecordVersionEntity current = requireCurrent(record);
                if (EmrDocuments.replace(objectMapper, current.getContentJson(), conflict.getSectionCode(),
                        conflict.getWrongText(), conflict.getSuggestedFix()) == null) {
                    throw new DomainExceptions.StateConflictException("建议替换未命中章节正文");
                }
            }
            return write(() -> {
                flush();
                EmrConflictEntity freshConflict = requireConflict(id);
                if (EmrRules.resolved(freshConflict.getResolved())) {
                    throw new DomainExceptions.StateConflictException("冲突已解决");
                }
                EmrRecordEntity fresh = requireRecord(freshConflict.getRecordId());
                WorkstationGuard.assertEmrCategoryAllowed(actor, fresh.getEmrCategory());
                if (command.applySuggestedFix()) {
                    assertEditable(fresh);
                    assertAuthorOrResponsibleLocal(actor, fresh, scope);
                }
                EmrRules.requireVersion(fresh.getVersion(), command.version());
                if (command.applySuggestedFix()) {
                    EmrRecordVersionEntity current = requireCurrent(fresh);
                    Stored stored = EmrDocuments.replace(
                            objectMapper,
                            current.getContentJson(),
                            freshConflict.getSectionCode(),
                            freshConflict.getWrongText(),
                            freshConflict.getSuggestedFix()
                    );
                    if (stored == null) {
                        throw new DomainExceptions.StateConflictException("建议替换未命中章节正文");
                    }
                    String changeReason = note == null ? "采纳冲突建议" : note;
                    EmrRecordVersionEntity created = appendVersion(
                            fresh, current, stored, EmrRules.MANUAL_EDIT, changeReason, EmrRules.actorId(actor));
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
        return new ValidationResult(
                EmrRules.text(record.getId()),
                EmrRules.text(version.getId()),
                outcome.valid(),
                outcome.blockingCount(),
                outcome.warningCount(),
                outcome.issues()
        );
    }

    private Outcome inspect(EmrRecordEntity record, EmrRecordVersionEntity version) {
        return inspect(record, version, validation.fetchAllergy(record));
    }

    private Outcome inspect(EmrRecordEntity record, EmrRecordVersionEntity version,
            EmrValidation.AllergyCheck allergy) {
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
    private Outcome inspectInTransaction(EmrRecordEntity record, EmrRecordVersionEntity version,
            EmrValidation.AllergyCheck prechecked) {
        EmrValidation.AllergyCheck allergy = prechecked;
        if (localAllergies != null) {
            PatientPort.AllergyProfile local = localAllergies.lookup(EmrRules.text(record.getPatientId()));
            if (local != null) {
                allergy = new EmrValidation.AllergyCheck(local, false);
            }
        }
        EmrTemplateEntity template = templateMapper.selectById(record.getTemplateId());
        List<EmrConflictEntity> existing = conflictsOf(version.getId());
        Outcome outcome = validation.evaluate(record, version, template, existing, allergy);
        persistDraftsLocked(record, version, outcome.drafts());
        return outcome;
    }

    private void persistDrafts(EmrRecordEntity record, EmrRecordVersionEntity version, List<Draft> drafts) {
        if (drafts == null || drafts.isEmpty()) {
            return;
        }
        write(() -> {
            flush();
            persistDraftsLocked(record, version, drafts);
            return Boolean.TRUE;
        });
    }

    private void persistDraftsLocked(EmrRecordEntity record, EmrRecordVersionEntity version, List<Draft> drafts) {
        if (drafts == null || drafts.isEmpty()) {
            return;
        }
        {
            List<EmrConflictEntity> existing = conflictsOf(version.getId());
            for (Draft draft : drafts) {
                boolean tracked = existing.stream().anyMatch(conflict ->
                        Objects.equals(draft.sectionCode(), conflict.getSectionCode()));
                if (tracked) {
                    continue;
                }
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

    private EmrRecord insertNew(
            AuthenticatedActor actor,
            StaffPort.DoctorBrief doctor,
            EmrTemplateEntity template,
            String category,
            Long encounterId,
            Long registrationId,
            long patientId,
            long departmentId,
            String recordType,
            String title,
            LocalDate recordDate,
            int recordSeq,
            String creationSource
    ) {
        long actorId = EmrRules.actorId(actor);
        long doctorId = EmrRules.parseId(doctor.doctorId(), "医生编号");
        JsonNode defaults = ConfigJson.read(objectMapper, template.getDefaultContentJson());
        Stored stored = EmrDocuments.initial(objectMapper, defaults);
        EmrRules.Due due = EmrRules.dueFor(recordType, clock.instant());
        EmrRecordEntity record = new EmrRecordEntity();
        record.setVersion(0);
        record.setRecordNo("EMR" + IdWorker.getIdStr());
        record.setEncounterId(encounterId);
        record.setRegistrationId(registrationId);
        record.setPatientId(patientId);
        record.setEmrCategory(category);
        record.setRecordType(recordType);
        record.setTitle(title == null ? template.getName() : title);
        record.setRecordDate(recordDate);
        record.setRecordSeq(recordSeq);
        record.setTemplateId(template.getId());
        record.setTemplateVersion(template.getTemplateVersion());
        record.setAuthorDoctorId(doctorId);
        record.setDepartmentId(departmentId);
        record.setStatus(EmrRules.DRAFT);
        record.setCreationSource(creationSource);
        record.setReviewStage(EmrRules.RESIDENT_DRAFT);
        record.setDueRule(due.rule());
        record.setDueAt(due.at());
        record.setQcStatus(EmrRules.ON_TIME);
        record.setCreatedBy(actorId);
        record.setUpdatedBy(actorId);
        insertRow(() -> emrRecordRepository.insert(record), DUPLICATE_RECORD);
        EmrRecordVersionEntity version = appendVersion(record, null, stored, EmrRules.MANUAL_EDIT, null, actorId);
        record.setCurrentVersionId(version.getId());
        touch(record);
        return saved(record.getId());
    }

    private EmrRecordVersionEntity appendVersion(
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

    private void assertEditable(EmrRecordEntity record) {
        if (terminal(record.getStatus())) {
            throw new DomainExceptions.StateConflictException("已签名、归档或作废的病历不能原地保存，请走修订");
        }
        // D-05：PENDING_SIGN 锁定编辑（质控退回 RETURNED_QC 除外），
        // 作者须先撤回审签回到草稿才能改，避免待签内容被悄悄替换。
        if (EmrRules.PENDING_SIGN.equals(record.getStatus())
                && !EmrRules.RETURNED_QC.equals(record.getReviewStage())) {
            throw new DomainExceptions.StateConflictException(
                    "病历已提交审签并锁定编辑，作者撤回审签后才能修改");
        }
        boolean editable = EmrRules.DRAFT.equals(record.getStatus())
                || EmrRules.RETURNED_QC.equals(record.getReviewStage());
        if (!editable) {
            throw new DomainExceptions.StateConflictException("当前病历状态不能保存草稿");
        }
    }

    /**
     * D-05 保存作者/责任关系校验：作者本人可保存；住院病历的责任医生
     * （encounter 主治/住院医师）及同科室主治/主任可保存；门诊病历仅接诊作者本人。
     * 无关医生即使同有书写角色也不能改他人病历。
     */
    /** 事务外预查的作者/责任范围：医生 id + 科室范围，事务内只用它复核本地关系。 */
    private record AuthorScope(long doctorId, Long departmentId, Set<Long> departmentIds) {
    }

    private AuthorScope assertAuthorOrResponsibleAfterEditable(AuthenticatedActor actor, EmrRecordEntity record) {
        assertEditable(record);
        return assertAuthorOrResponsible(actor, record);
    }

    private AuthorScope assertAuthorOrResponsible(AuthenticatedActor actor, EmrRecordEntity record) {
        StaffPort.DoctorBrief doctor = requireDoctor(actor, record.getDepartmentId());
        long doctorId = EmrRules.parseId(doctor.doctorId(), "医生编号");
        AuthorScope scope = new AuthorScope(doctorId, record.getDepartmentId(),
                EmrPatientScope.departmentIds(actor, doctorId, staffPort));
        assertAuthorOrResponsibleLocal(actor, record, scope);
        return scope;
    }

    /** 事务内本地复核（不调远程）：作者/责任医生/同科室主治主任关系以本地最新行判定。 */
    private void assertAuthorOrResponsibleLocal(AuthenticatedActor actor, EmrRecordEntity record, AuthorScope scope) {
        if (!Objects.equals(record.getDepartmentId(), scope.departmentId())) {
            throw new DomainExceptions.StateConflictException("病历科室已变化，请刷新后重试");
        }
        if (Objects.equals(record.getAuthorDoctorId(), scope.doctorId())) {
            return;
        }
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
        throw new DomainExceptions.AccessDeniedForResourceException(
                "只有病历作者本人或责任医生可以保存该病历");
    }

    private void assertAmendable(EmrRecordEntity record) {
        if (EmrRules.VOID.equals(record.getStatus())) {
            throw new DomainExceptions.StateConflictException("已作废病历不能修订");
        }
        boolean allowed = EmrRules.SIGNED.equals(record.getStatus())
                || EmrRules.ARCHIVED.equals(record.getStatus())
                || EmrRules.RETURNED_QC.equals(record.getReviewStage());
        if (!allowed) {
            throw new DomainExceptions.StateConflictException("只有已签名、已归档或质控退回的病历可以修订");
        }
    }

    private void assertReturnable(EmrRecordEntity record, String expectedStatus) {
        if (expectedStatus != null && !expectedStatus.isBlank() && !expectedStatus.equals(record.getStatus())) {
            throw new DomainExceptions.StateConflictException("病历状态已变化");
        }
        // D-14 质控退回限定已签/已归档：草稿/待审签走撤回或驳回，不走质控退回。
        if (!EmrRules.SIGNED.equals(record.getStatus()) && !EmrRules.ARCHIVED.equals(record.getStatus())) {
            throw new DomainExceptions.StateConflictException("只有已签名或已归档病历可以质控退回");
        }
    }

    private void assertCanSign(AuthenticatedActor actor, EmrRecordEntity record) {
        if (EmrRules.INPATIENT.equals(record.getEmrCategory())
                && !actor.hasRole(RoleCode.ATTENDING)
                && !actor.hasRole(RoleCode.CHIEF)) {
            throw new DomainExceptions.AccessDeniedForResourceException("住院医师不能签发住院病历");
        }
    }

    private void assertSignState(AuthenticatedActor actor, EmrRecordEntity record, long doctorId) {
        String status = record.getStatus();
        if (EmrRules.INPATIENT.equals(record.getEmrCategory())) {
            if (EmrRules.PENDING_SIGN.equals(status)) {
                return;
            }
            if (EmrRules.DRAFT.equals(status) && Objects.equals(record.getAuthorDoctorId(), doctorId)
                    && (actor.hasRole(RoleCode.ATTENDING) || actor.hasRole(RoleCode.CHIEF))) {
                return;
            }
            throw new DomainExceptions.StateConflictException("住院病历须由作者本人直签，或先提交审签");
        }
        if (EmrRules.DRAFT.equals(status) || EmrRules.PENDING_SIGN.equals(status)) {
            if (!Objects.equals(record.getAuthorDoctorId(), doctorId)) {
                throw new DomainExceptions.AccessDeniedForResourceException("门诊病历须由接诊医生本人签名");
            }
            return;
        }
        throw new DomainExceptions.StateConflictException("门诊病历当前状态不能签名");
    }

    private static void assertDraftVersion(EmrRecordVersionEntity version) {
        if (!EmrRules.DRAFT.equals(version.getVersionStatus())) {
            throw new DomainExceptions.StateConflictException("当前版本不是草稿，请先保存或修订后再签名");
        }
    }

    private static void rejectSignOutcome(Outcome outcome, String overrideReason) {
        if (!outcome.valid()) {
            throw new DomainExceptions.StateConflictException("病历存在阻断性问题或未解决冲突，不能签名");
        }
        if (outcome.warningCount() > 0 && (overrideReason == null || overrideReason.isBlank())) {
            throw new DomainExceptions.ValidationException("病历存在警告，签名前请填写放行说明");
        }
    }

    private boolean terminal(String status) {
        return EmrRules.SIGNED.equals(status) || EmrRules.ARCHIVED.equals(status) || EmrRules.VOID.equals(status);
    }

    private StaffPort.DoctorBrief requireDoctor(AuthenticatedActor actor, Long departmentId) {
        StaffPort.DoctorIdentity identity;
        try {
            identity = staffPort.getDoctorByUser(actor.userId());
        } catch (DomainExceptions.ResourceNotFoundException ex) {
            throw new DomainExceptions.AccessDeniedForResourceException("当前账号没有可用的医生档案");
        }
        if (identity == null || identity.doctorId() == null || identity.doctorId().isBlank()
                || !"ACTIVE".equals(identity.status())) {
            throw new DomainExceptions.AccessDeniedForResourceException("医生未启用");
        }
        try {
            return staffPort.getDoctor(identity.doctorId(), departmentId == null ? null : Long.toString(departmentId));
        } catch (DomainExceptions.ResourceNotFoundException ex) {
            throw new DomainExceptions.AccessDeniedForResourceException("当前账号没有可用的医生档案");
        }
    }

    private InpatientEncounterEntity requireOpenEncounter(long id) {
        InpatientEncounterEntity encounter = encounterRepository.selectById(id);
        if (encounter == null) {
            throw new DomainExceptions.ResourceNotFoundException("住院记录不存在");
        }
        if (!EmrRules.OPEN_ENCOUNTER.contains(encounter.getStatus())) {
            throw new DomainExceptions.StateConflictException("当前住院状态不能新建病历");
        }
        return encounter;
    }

    private EmrTemplateEntity requireActiveTemplate(long id, String recordType) {
        EmrTemplateEntity template = templateMapper.selectById(id);
        if (template == null) {
            throw new DomainExceptions.ResourceNotFoundException("病历模板不存在");
        }
        if (!"ACTIVE".equals(template.getStatus())) {
            throw new DomainExceptions.StateConflictException("模板未启用");
        }
        if (!recordType.equals(template.getRecordType())) {
            throw new DomainExceptions.ValidationException("模板文书类型与病历类型不一致");
        }
        if (template.getTemplateVersion() == null || template.getTemplateVersion().isBlank()) {
            throw new DomainExceptions.ValidationException("模板版本不能为空");
        }
        return template;
    }

    private EmrRecordEntity requireRecord(long id) {
        EmrRecordEntity entity = emrRecordRepository.selectById(id);
        if (entity == null) {
            throw new DomainExceptions.ResourceNotFoundException("病历不存在");
        }
        return entity;
    }

    private EmrRecordVersionEntity requireCurrent(EmrRecordEntity record) {
        if (record.getCurrentVersionId() == null) {
            throw new IllegalStateException("病历缺少当前版本");
        }
        EmrRecordVersionEntity version = versionMapper.selectById(record.getCurrentVersionId());
        if (version == null) {
            throw new IllegalStateException("病历当前版本不存在");
        }
        return version;
    }

    private EmrConflictEntity requireConflict(long id) {
        EmrConflictEntity entity = conflictMapper.selectById(id);
        if (entity == null) {
            throw new DomainExceptions.ResourceNotFoundException("冲突不存在");
        }
        return entity;
    }

    private List<EmrConflictEntity> conflictsOf(long versionId) {
        return conflictMapper.selectList(new LambdaQueryWrapper<EmrConflictEntity>()
                .eq(EmrConflictEntity::getVersionId, versionId));
    }

    private EmrRecord saved(long id) {
        flush();
        return EmrViews.record(requireRecord(id), qcNotice(id, requireRecord(id).getReviewStage()));
    }

    private boolean qcNotice(long recordId, String reviewStage) {
        if (EmrRules.RETURNED_QC.equals(reviewStage)) {
            return true;
        }
        Long count = archiveMapper.selectCount(new LambdaQueryWrapper<EmrArchiveEntity>()
                .eq(EmrArchiveEntity::getRecordId, recordId)
                .eq(EmrArchiveEntity::getQcRevisionNotice, 1));
        return count != null && count > 0;
    }

    private void lockConsultationSigned(long recordId, long userId) {
        List<ConsultationRecordEntity> rows = consultationMapper.selectList(new LambdaQueryWrapper<ConsultationRecordEntity>()
                .eq(ConsultationRecordEntity::getEmrRecordId, recordId)
                .last("FOR UPDATE"));
        for (ConsultationRecordEntity row : rows) {
            if ("RECORD_SIGNED".equals(row.getStatus())) {
                continue;
            }
            row.setStatus("RECORD_SIGNED");
            row.setUpdatedBy(userId);
            PersistenceFailures.update(() -> consultationMapper.updateById(row), "问诊记录状态冲突");
        }
    }

    private void touch(EmrRecordEntity record) {
        PersistenceFailures.update(() -> emrRecordRepository.updateById(record), DUPLICATE_RECORD);
    }

    private static void insertRow(IntSupplier action, String duplicateMessage) {
        int rows = PersistenceFailures.insert(action, duplicateMessage);
        if (rows != 1) {
            throw new IllegalStateException("插入没有写入一行");
        }
    }

    private static AuthenticatedActor requireWriter() {
        return ActorContext.requireRole(RoleCode.DOCTOR, RoleCode.RESIDENT, RoleCode.ATTENDING, RoleCode.CHIEF);
    }

    private static AuthenticatedActor requirePotentialSigner() {
        AuthenticatedActor actor = ActorContext.requireStaff();
        if (actor.hasRole(RoleCode.ADMIN) || actor.hasRole(RoleCode.NURSE)
                || actor.hasRole(RoleCode.HEAD_NURSE) || actor.hasRole(RoleCode.QC_OFFICER)) {
            throw new DomainExceptions.AccessDeniedForResourceException("当前角色不能签名");
        }
        if (!(actor.hasRole(RoleCode.DOCTOR) || actor.hasRole(RoleCode.RESIDENT) || actor.hasRole(RoleCode.ATTENDING) || actor.hasRole(RoleCode.CHIEF))) {
            throw new DomainExceptions.AccessDeniedForResourceException("当前角色不能签名");
        }
        return actor;
    }

    private static AuthenticatedActor requireClinicalOrQc() {
        return ActorContext.requireRole(
                RoleCode.RESIDENT, RoleCode.ATTENDING, RoleCode.CHIEF,
                RoleCode.NURSE, RoleCode.HEAD_NURSE, RoleCode.QC_OFFICER);
    }

    private static String signerRole(AuthenticatedActor actor) {
        if (actor.hasRole(RoleCode.CHIEF)) {
            return "CHIEF";
        }
        if (actor.hasRole(RoleCode.ATTENDING)) {
            return "ATTENDING";
        }
        if (actor.hasRole(RoleCode.RESIDENT)) {
            return "RESIDENT";
        }
        return "DOCTOR";
    }

    private static String signerName(StaffPort.DoctorBrief doctor) {
        if (doctor.doctorName() == null || doctor.doctorName().isBlank()) {
            return "医生";
        }
        String name = doctor.doctorName().trim();
        return name.length() <= 64 ? name : name.substring(0, 64);
    }

    private static DomainExceptions.ConcurrencyConflictException versionConflict() {
        return DomainExceptions.ConcurrencyConflictException.versionConflict(PersistenceFailures.VERSION_CONFLICT_MESSAGE);
    }

    private static String oneOf(String raw, Set<String> allowed, String label) {
        if (raw == null || raw.isBlank()) {
            throw new DomainExceptions.ValidationException(label + "不能为空");
        }
        String value = raw.trim();
        if (!allowed.contains(value)) {
            throw new DomainExceptions.ValidationException(label + "不在允许范围内");
        }
        return value;
    }

    private static LocalDate requireDate(LocalDate date) {
        if (date == null) {
            throw new DomainExceptions.ValidationException("病历日期不能为空");
        }
        return date;
    }

    private static int recordSeq(Integer raw) {
        if (raw == null) {
            return 1;
        }
        if (raw < 1) {
            throw new DomainExceptions.ValidationException("病历序号必须大于 0");
        }
        return raw;
    }

    private static String creationSource(String raw) {
        if (raw == null || raw.isBlank()) {
            return EmrRules.MANUAL;
        }
        String value = raw.trim();
        if (!EmrRules.CREATION_SOURCES.contains(value)) {
            throw new DomainExceptions.ValidationException("创建来源不在允许范围内");
        }
        return value;
    }

    private static List<SectionInput> requireSections(List<SectionInput> sections) {
        if (sections == null) {
            throw new DomainExceptions.ValidationException("章节不能为空");
        }
        Set<String> seen = new HashSet<>();
        for (SectionInput section : sections) {
            if (section == null || section.code() == null || section.code().isBlank()) {
                throw new DomainExceptions.ValidationException("章节编码不能为空");
            }
            if (!seen.add(section.code().trim())) {
                throw new DomainExceptions.ValidationException("章节编码重复");
            }
        }
        return sections;
    }

    private String hmac(String material) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(signatureKey, "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(material.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("签名计算失败", ex);
        }
    }

    private String canonical(Object body) {
        try {
            return objectMapper.writeValueAsString(body);
        } catch (JsonProcessingException ex) {
            throw new DomainExceptions.ValidationException("请求体无法序列化");
        }
    }

    private void flush() {
        sqlSession.clearCache();
    }

    private <T> T write(Supplier<T> action) {
        T result = transactionTemplate.execute(status -> action.get());
        if (result == null) {
            throw new IllegalStateException("写事务没有返回结果");
        }
        return result;
    }
}
