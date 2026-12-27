package com.carelink.inpatient.application.emr;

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
import com.carelink.inpatient.application.port.EmrRecordRepository;
import com.carelink.inpatient.application.port.InpatientEncounterRepository;
import com.carelink.inpatient.application.port.OutpatientPort;
import com.carelink.inpatient.application.port.OutpatientPort.RegistrationSummary;
import com.carelink.inpatient.application.port.PatientPort;
import com.carelink.inpatient.application.port.StaffPort;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.config.EmrProperties;
import com.carelink.inpatient.infrastructure.idempotency.IdempotencyGuard;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrRecordEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrRecordVersionEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrTemplateEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientEncounterEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.ConsultationRecordMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrArchiveMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrConflictMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrRecordVersionMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrSignatureMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrTemplateMapper;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.carelink.inpatient.infrastructure.security.SecurityProperties;
import com.carelink.inpatient.infrastructure.security.WorkstationGuard;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.ibatis.session.SqlSession;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;

import java.time.Clock;
import java.time.LocalDate;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

@Service
public class EmrCommandService {

    private static final String DUPLICATE_RECORD = EmrReviewSignService.DUPLICATE_RECORD;

    private final EmrReviewSignService reviewSignService;
    private final OutpatientPort outpatientPort;
    private final EmrRecordRepository emrRecordRepository;
    private final EmrRecordVersionMapper versionMapper;
    private final EmrTemplateMapper templateMapper;
    private final InpatientEncounterRepository encounterRepository;
    private final StaffPort staffPort;
    private final IdempotencyGuard idempotencyGuard;
    private final ObjectMapper objectMapper;
    private final Clock clock;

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
        this(new EmrReviewSignService(
                        emrRecordRepository, versionMapper, signatureMapper, conflictMapper, archiveMapper,
                        templateMapper, encounterRepository, staffPort, patientPort, idempotencyGuard,
                        objectMapper, sqlSession, clock, transactionManager, emrProperties,
                        securityProperties, consultationMapper),
                outpatientPort);
    }

    @Autowired
    public EmrCommandService(EmrReviewSignService reviewSignService, OutpatientPort outpatientPort) {
        this.reviewSignService = reviewSignService;
        this.outpatientPort = outpatientPort;
        this.emrRecordRepository = reviewSignService.emrRecordRepository;
        this.versionMapper = reviewSignService.versionMapper;
        this.templateMapper = reviewSignService.templateMapper;
        this.encounterRepository = reviewSignService.encounterRepository;
        this.staffPort = reviewSignService.staffPort;
        this.idempotencyGuard = reviewSignService.idempotencyGuard;
        this.objectMapper = reviewSignService.objectMapper;
        this.clock = reviewSignService.clock;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setAuditRecorder(com.carelink.inpatient.application.common.AuditRecorder auditRecorder) {
        reviewSignService.setAuditRecorder(auditRecorder);
    }

    public EmrRecord submitReview(String recordId, String idempotencyKey, VersionedActionRequest command) {
        return reviewSignService.submitReview(recordId, idempotencyKey, command);
    }

    public EmrRecord withdrawReview(String recordId, String idempotencyKey, VersionedActionRequest command) {
        return reviewSignService.withdrawReview(recordId, idempotencyKey, command);
    }

    public SignResult sign(String recordId, String idempotencyKey, SignEmrRequest command) {
        return reviewSignService.sign(recordId, idempotencyKey, command);
    }

    public EmrRecord qcReturn(String recordId, String idempotencyKey, ReasonRequest command) {
        return reviewSignService.qcReturn(recordId, idempotencyKey, command);
    }

    public EmrConflict resolve(String conflictId, String idempotencyKey, ConflictResolveRequest command) {
        return reviewSignService.resolve(conflictId, idempotencyKey, command);
    }

    public ValidationResult validate(String recordId, ValidateEmrRequest request) {
        return reviewSignService.validate(recordId, request);
    }

    public EmrRecord createInpatient(String encounterId, String idempotencyKey, EmrRecordCreateRequest command) {
        AuthenticatedActor actor = EmrReviewSignService.requireWriter();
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
        return idempotencyGuard.execute(actor.userId(), "F-02:" + encounterKey, idempotencyKey, reviewSignService.canonical(command), () -> {
            reviewSignService.flush();
            InpatientEncounterEntity encounter = requireOpenEncounter(encounterKey);
            EmrTemplateEntity template = requireActiveTemplate(templateId, recordType);
            StaffPort.DoctorBrief doctor = reviewSignService.requireDoctor(actor, encounter.getAdmittingDepartmentId());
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
            return reviewSignService.write(() -> insertNew(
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
        AuthenticatedActor actor = EmrReviewSignService.requireWriter();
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
        return idempotencyGuard.execute(actor.userId(), "F-OP-02:" + registrationKey, idempotencyKey, reviewSignService.canonical(command), () -> {
            reviewSignService.flush();
            RegistrationSummary registration = outpatientPort.getRegistrationSummary(
                    Long.toString(registrationKey), Long.toString(patientId));
            EmrTemplateEntity template = requireActiveTemplate(templateId, recordType);
            long departmentId = EmrRules.parseId(registration.departmentId(), "挂号科室");
            StaffPort.DoctorBrief doctor = reviewSignService.requireDoctor(actor, departmentId);
            if (registration.doctorId() != null && !registration.doctorId().isBlank()
                    && !registration.doctorId().equals(doctor.doctorId())) {
                throw new DomainExceptions.AccessDeniedForResourceException("当前医生不是该挂号单的接诊医生");
            }
            return reviewSignService.write(() -> insertNew(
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
        AuthenticatedActor actor = EmrReviewSignService.requireWriter();
        if (command == null) {
            throw new DomainExceptions.ValidationException("请求体不能为空");
        }
        long id = EmrRules.parseId(recordId, "病历编号");
        if (command.baseVersionNo() == null || command.baseVersionNo() < 1) {
            throw new DomainExceptions.ValidationException("baseVersionNo 必须大于等于 1");
        }
        List<SectionInput> sections = requireSections(command.sections());
        String changeReason = EmrRules.limit(command.changeReason(), 500, "变更原因", false);
        return idempotencyGuard.execute(actor.userId(), "F-04:" + id, idempotencyKey, reviewSignService.canonical(command), () -> {
            reviewSignService.flush();
            EmrRecordEntity record = reviewSignService.requireRecord(id);
            WorkstationGuard.assertEmrCategoryAllowed(actor, record.getEmrCategory());
            reviewSignService.assertEditable(record);
            AuthorScope scope = reviewSignService.assertAuthorOrResponsible(actor, record);
            EmrRecordVersionEntity latest = reviewSignService.requireCurrent(record);
            if (!Objects.equals(latest.getVersionNo(), command.baseVersionNo())) {
                throw EmrReviewSignService.versionConflict();
            }
            return reviewSignService.write(() -> {
                reviewSignService.flush();
                EmrRecordEntity fresh = reviewSignService.requireRecord(id);
                WorkstationGuard.assertEmrCategoryAllowed(actor, fresh.getEmrCategory());
                reviewSignService.assertEditable(fresh);
                reviewSignService.assertAuthorOrResponsibleLocal(actor, fresh, scope);
                EmrRecordVersionEntity freshLatest = reviewSignService.requireCurrent(fresh);
                if (!Objects.equals(freshLatest.getVersionNo(), command.baseVersionNo())) {
                    throw EmrReviewSignService.versionConflict();
                }
                Stored stored = EmrDocuments.store(objectMapper, sections, freshLatest.getContentJson());
                EmrRecordVersionEntity created = reviewSignService.appendVersion(
                        fresh, freshLatest, stored, EmrRules.MANUAL_EDIT, changeReason, EmrRules.actorId(actor));
                fresh.setCurrentVersionId(created.getId());
                if (EmrRules.RETURNED_QC.equals(fresh.getReviewStage())) {
                    fresh.setStatus(EmrRules.DRAFT);
                    fresh.setReviewStage(EmrRules.RESIDENT_DRAFT);
                }
                fresh.setUpdatedBy(EmrRules.actorId(actor));
                reviewSignService.touch(fresh);
                return reviewSignService.saved(id);
            });
        });
    }

    public EmrRecord amend(String recordId, String idempotencyKey, AmendEmrRequest command) {
        AuthenticatedActor actor = EmrReviewSignService.requireWriter();
        if (command == null) {
            throw new DomainExceptions.ValidationException("请求体不能为空");
        }
        long id = EmrRules.parseId(recordId, "病历编号");
        if (command.baseVersionNo() == null || command.baseVersionNo() < 1) {
            throw new DomainExceptions.ValidationException("baseVersionNo 必须大于等于 1");
        }
        String changeReason = EmrRules.limit(command.changeReason(), 500, "修订原因", true);
        List<SectionInput> sections = requireSections(command.sections());
        return idempotencyGuard.execute(actor.userId(), "F-11:" + id, idempotencyKey, reviewSignService.canonical(command), () -> {
            reviewSignService.flush();
            EmrRecordEntity record = reviewSignService.requireRecord(id);
            WorkstationGuard.assertEmrCategoryAllowed(actor, record.getEmrCategory());
            reviewSignService.assertAmendable(record);
            AuthorScope scope = reviewSignService.assertAuthorOrResponsible(actor, record);
            EmrRecordVersionEntity latest = reviewSignService.requireCurrent(record);
            if (!Objects.equals(latest.getVersionNo(), command.baseVersionNo())) {
                throw EmrReviewSignService.versionConflict();
            }
            String stage = actor.hasRole(RoleCode.ATTENDING) || actor.hasRole(RoleCode.CHIEF)
                    ? EmrRules.ATTENDING_REVIEW : EmrRules.RESIDENT_DRAFT;
            return reviewSignService.write(() -> {
                reviewSignService.flush();
                EmrRecordEntity fresh = reviewSignService.requireRecord(id);
                WorkstationGuard.assertEmrCategoryAllowed(actor, fresh.getEmrCategory());
                reviewSignService.assertAmendable(fresh);
                reviewSignService.assertAuthorOrResponsibleLocal(actor, fresh, scope);
                EmrRecordVersionEntity freshLatest = reviewSignService.requireCurrent(fresh);
                if (!Objects.equals(freshLatest.getVersionNo(), command.baseVersionNo())) {
                    throw EmrReviewSignService.versionConflict();
                }
                Stored stored = EmrDocuments.store(objectMapper, sections, freshLatest.getContentJson());
                EmrRecordVersionEntity created = reviewSignService.appendVersion(
                        fresh, freshLatest, stored, EmrRules.AMENDMENT, changeReason, EmrRules.actorId(actor));
                fresh.setCurrentVersionId(created.getId());
                fresh.setStatus(EmrRules.DRAFT);
                fresh.setReviewStage(stage);
                fresh.setUpdatedBy(EmrRules.actorId(actor));
                reviewSignService.touch(fresh);
                return reviewSignService.saved(id);
            });
        });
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
        EmrReviewSignService.insertRow(() -> emrRecordRepository.insert(record), EmrReviewSignService.DUPLICATE_RECORD);
        EmrRecordVersionEntity version = reviewSignService.appendVersion(record, null, stored, EmrRules.MANUAL_EDIT, null, actorId);
        record.setCurrentVersionId(version.getId());
        reviewSignService.touch(record);
        return reviewSignService.saved(record.getId());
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
}
