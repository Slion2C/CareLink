package com.carelink.inpatient.application.admission;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.carelink.inpatient.application.admission.AdmissionModels.AcceptApplicationCommand;
import com.carelink.inpatient.application.admission.AdmissionModels.AdmissionAcceptResult;
import com.carelink.inpatient.application.admission.AdmissionModels.AdmissionApplicationView;
import com.carelink.inpatient.application.admission.AdmissionModels.CreateApplicationCommand;
import com.carelink.inpatient.application.admission.AdmissionModels.ReasonCommand;
import com.carelink.inpatient.application.admission.AdmissionModels.VersionedActionCommand;
import com.carelink.inpatient.application.admission.AdmissionRules.InsuranceSnapshot;
import com.carelink.inpatient.application.bed.BedAllocationService;
import com.carelink.inpatient.application.common.DisplayNameResolver;
import com.carelink.inpatient.application.common.PageResult;
import com.carelink.inpatient.application.common.PersistenceFailures;
import com.carelink.inpatient.application.doctor.DoctorAssignmentService;
import com.carelink.inpatient.application.emr.ClinicalAccess;
import com.carelink.inpatient.application.port.BedRepository;
import com.carelink.inpatient.application.port.InpatientEncounterRepository;
import com.carelink.inpatient.application.port.OutpatientPort;
import com.carelink.inpatient.application.port.PatientPort;
import com.carelink.inpatient.application.port.PatientPort.PatientAccessContext;
import com.carelink.inpatient.application.port.StaffPort;
import com.carelink.inpatient.application.port.WardRepository;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.idempotency.IdempotencyGuard;
import com.carelink.inpatient.infrastructure.persistence.entity.BedEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.CareLevelEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientApplicationEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientEncounterEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.RoomTypeEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.WardEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.CareLevelMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientApplicationMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.RoomTypeMapper;
import com.carelink.inpatient.infrastructure.security.ActorContext;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.ibatis.session.SqlSession;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
@Service
public class AdmissionApplicationService {
    private final AdmissionAcceptOrchestrator acceptOrchestrator;
    private final CareLevelMapper careLevelMapper;
    private final RoomTypeMapper roomTypeMapper;
    private final StaffPort staffPort;
    private final PatientPort patientPort;
    private final OutpatientPort outpatientPort;
    private final InpatientApplicationMapper applicationMapper;
    private final InpatientEncounterRepository encounterRepository;
    private final WardRepository wardRepository;
    private final BedRepository bedRepository;
    private final BedAllocationService bedAllocationService;
    private final DoctorAssignmentService doctorAssignmentService;
    private final IdempotencyGuard idempotencyGuard;
    private final ObjectMapper objectMapper;
    private final SqlSession sqlSession;
    private final Clock clock;
    private final TransactionTemplate transactionTemplate;
    private final AtomicInteger sequences = new AtomicInteger();
    private final String nodeToken;
    public AdmissionApplicationService( InpatientApplicationMapper applicationMapper, InpatientEncounterRepository encounterRepository, CareLevelMapper careLevelMapper, RoomTypeMapper roomTypeMapper, WardRepository wardRepository, BedRepository bedRepository, StaffPort staffPort, PatientPort patientPort, OutpatientPort outpatientPort, IdempotencyGuard idempotencyGuard, ObjectMapper objectMapper, SqlSession sqlSession, Clock clock, PlatformTransactionManager transactionManager
    ) {
        this(new AdmissionAcceptOrchestrator(applicationMapper, encounterRepository, wardRepository, bedRepository, null, null, idempotencyGuard, objectMapper, sqlSession, clock, transactionManager), careLevelMapper, roomTypeMapper, staffPort, patientPort, outpatientPort);
    }
    public AdmissionApplicationService( InpatientApplicationMapper applicationMapper, InpatientEncounterRepository encounterRepository, CareLevelMapper careLevelMapper, RoomTypeMapper roomTypeMapper, WardRepository wardRepository, BedRepository bedRepository, StaffPort staffPort, PatientPort patientPort, OutpatientPort outpatientPort, IdempotencyGuard idempotencyGuard, ObjectMapper objectMapper, SqlSession sqlSession, Clock clock, PlatformTransactionManager transactionManager, BedAllocationService bedAllocationService, DoctorAssignmentService doctorAssignmentService
    ) {
        this(new AdmissionAcceptOrchestrator(applicationMapper, encounterRepository, wardRepository, bedRepository, bedAllocationService, doctorAssignmentService, idempotencyGuard, objectMapper, sqlSession, clock, transactionManager), careLevelMapper, roomTypeMapper, staffPort, patientPort, outpatientPort);
    }
    @Autowired
    public AdmissionApplicationService( AdmissionAcceptOrchestrator acceptOrchestrator, CareLevelMapper careLevelMapper, RoomTypeMapper roomTypeMapper, StaffPort staffPort, PatientPort patientPort, OutpatientPort outpatientPort
    ) {
        this.acceptOrchestrator = acceptOrchestrator;
        this.careLevelMapper = careLevelMapper;
        this.roomTypeMapper = roomTypeMapper;
        this.staffPort = staffPort;
        this.patientPort = patientPort;
        this.outpatientPort = outpatientPort;
        this.applicationMapper = acceptOrchestrator.applicationMapper;
        this.encounterRepository = acceptOrchestrator.encounterRepository;
        this.wardRepository = acceptOrchestrator.wardRepository;
        this.bedRepository = acceptOrchestrator.bedRepository;
        this.bedAllocationService = acceptOrchestrator.bedAllocationService;
        this.doctorAssignmentService = acceptOrchestrator.doctorAssignmentService;
        this.idempotencyGuard = acceptOrchestrator.idempotencyGuard;
        this.objectMapper = acceptOrchestrator.objectMapper;
        this.sqlSession = acceptOrchestrator.sqlSession;
        this.clock = acceptOrchestrator.clock;
        this.transactionTemplate = acceptOrchestrator.transactionTemplate;
        this.nodeToken = AdmissionRules.nodeToken(new SecureRandom());
    }
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setAuditRecorder(com.carelink.inpatient.application.common.AuditRecorder auditRecorder) {
        acceptOrchestrator.setAuditRecorder(auditRecorder);
    }
    public AdmissionAcceptResult accept(String applicationId, String idempotencyKey, AcceptApplicationCommand command) {
        return acceptOrchestrator.accept(applicationId, idempotencyKey, command);
    }
    public AdmissionApplicationView create(String idempotencyKey, CreateApplicationCommand command) {
        // 门诊医生收住院：纯 DOCTOR 可创建入院申请，接收仍由护士长完成
        AuthenticatedActor actor = ActorContext.requireRole(RoleCode.DOCTOR, RoleCode.RESIDENT, RoleCode.ATTENDING, RoleCode.CHIEF);
        validateCreate(command);
        return idempotencyGuard.execute(actor.userId(), "A-01:" + command.patientId(), idempotencyKey, canonical(command), () -> {
            // 重复住院拦截：已在院/待出院/预住院患者不得新建入院申请（门诊收住院、助手预填提交同走此入口）
            requireNoActiveEncounter(AdmissionRules.requiredId(command.patientId(), "患者编号"), null);
            PreparedCreate prepared = prepareCreate(actor, command);
            InpatientApplicationEntity created = write(() -> {
                requireNoActiveEncounter(AdmissionRules.requiredId(command.patientId(), "患者编号"), null);
                return insertApplication(actor, command, prepared);
            });
            return toView(created);
        });
    }
    public PageResult<AdmissionApplicationView> list( String patientId, String status, String targetDepartmentId, String keyword, int page, int size
    ) {
        AuthenticatedActor actor = ActorContext.requireStaff();
        if (page < 1 || size < 1 || size > 100) { throw new DomainExceptions.ValidationException("分页参数必须满足 page>=1 且 1<=size<=100"); }
        Long patient = AdmissionRules.optionalId(patientId, "患者编号");
        Long department = AdmissionRules.optionalId(targetDepartmentId, "拟收治科室编号");
        // 入院申请队列排序（分页前在 SQL 内完成，紧急申请不会被分页截断）：
        // 待接收（SUBMITTED）优先 → 紧急度（绿色通道 → 急诊 priority/来源 → 加急 → 普通）
        // → 提交时间升序（未提交沉底）→ 创建时间升序 → 编号升序。
        // 与前端紧急播报 sortAdmissionApplications 同一规则，后端为准。
        // LambdaQueryWrapper 不支持表达式排序，此处用列名 QueryWrapper（列名与 DDL 一致）。
        QueryWrapper<InpatientApplicationEntity> query = new QueryWrapper<InpatientApplicationEntity>()
                .orderByAsc("CASE WHEN status = 'SUBMITTED' THEN 0 ELSE 1 END")
                .orderByAsc("CASE WHEN green_channel = 1 THEN 0"
                        + " WHEN priority = 'EMERGENCY' OR source_type = 'EMERGENCY' THEN 1"
                        + " WHEN priority = 'URGENT' THEN 2 ELSE 3 END")
                .orderByAsc("CASE WHEN submitted_at IS NULL THEN 1 ELSE 0 END")
                .orderByAsc("submitted_at", "created_at", "id");
        if (patient != null) { query.eq("patient_id", patient); }
        if (status != null && !status.isBlank()) {
            String normalized = status.trim();
            if (!AdmissionRules.APPLICATION_STATUSES.contains(normalized)) { throw new DomainExceptions.ValidationException("申请状态不在允许范围内"); }
            query.eq("status", normalized);
        }
        if (department != null) { query.eq("target_department_id", department); }
        if (keyword != null && !keyword.isBlank()) {
            String pattern = AdmissionRules.likePattern(keyword);
            query.and(nested -> nested
                    .apply("apply_no LIKE {0} ESCAPE '!'", pattern)
                    .or().apply("preliminary_diagnosis_name LIKE {0} ESCAPE '!'", pattern)
                    .or().apply("admission_reason LIKE {0} ESCAPE '!'", pattern));
        }
        applyApplicationReadScope(query, actor);
        Page<InpatientApplicationEntity> result = applicationMapper.selectPage(new Page<>(page, size), query);
        List<AdmissionApplicationView> items = toViews(result.getRecords());
        return PageResult.of(items, page, size, result.getTotal());
    }
    public AdmissionApplicationView get(String applicationId) {
        AuthenticatedActor actor = ActorContext.requireStaff();
        InpatientApplicationEntity application =
                requireApplication(AdmissionRules.requiredId(applicationId, "申请单编号"));
        ClinicalAccess.assertApplicationRead(actor, application, ClinicalAccess.resolveDoctorId(actor, staffPort), actorWardDepartmentIds(actor), "无权查看该入院申请");
        return toView(application);
    }
    private void applyApplicationReadScope(QueryWrapper<InpatientApplicationEntity> query, AuthenticatedActor actor) {
        if (actor.hasRole(RoleCode.ADMIN) || actor.hasRole(RoleCode.QC_OFFICER)) { return; }
        Long departmentId = parseLongOrNull(actor.departmentId());
        Long doctorId = ClinicalAccess.resolveDoctorId(actor, staffPort);
        java.util.Set<Long> wardDepartmentIds = actorWardDepartmentIds(actor);
        query.and(wrapper -> {
            boolean started = false;
            if (doctorId != null) {
                wrapper.eq("applicant_doctor_id", doctorId);
                started = true;
            }
            if (departmentId != null) {
                if (started) { wrapper.or(); }
                wrapper.eq("target_department_id", departmentId)
                        .or()
                        .eq("applicant_department_id", departmentId);
                started = true;
            }
            if (!wardDepartmentIds.isEmpty()) {
                if (started) { wrapper.or(); }
                wrapper.in("target_department_id", wardDepartmentIds);
                started = true;
            }
            if (!started) { wrapper.eq("id", -1L); }
        });
    }
    private java.util.Set<Long> actorWardDepartmentIds(AuthenticatedActor actor) {
        java.util.Set<Long> departmentIds = new java.util.LinkedHashSet<>();
        if (wardRepository == null) { return departmentIds; }
        if (ClinicalAccess.isNurseWardReader(actor)) {
            // 护士 wardIds 未下发：入院申请队列按本地 ACTIVE 病区所属科室病区级读放行（接收写仍限护士长），
            // 不因登录科室 201 与拟收治科室 1001 未对齐而恒不可见；不放大到无本地病区的科室。
            for (WardEntity ward : wardRepository.selectList(new LambdaQueryWrapper<WardEntity>()
                    .eq(WardEntity::getStatus, "ACTIVE")
                    .select(WardEntity::getDepartmentId))) {
                if (ward.getDepartmentId() != null) { departmentIds.add(ward.getDepartmentId()); }
            }
            return departmentIds;
        }
        if (actor.wardIds().isEmpty()) { return departmentIds; }
        List<Long> numericIds = new ArrayList<>();
        List<String> codes = new ArrayList<>();
        for (String wardId : actor.wardIds()) {
            Long numeric = parseLongOrNull(wardId);
            if (numeric != null) { numericIds.add(numeric); } else if (wardId != null && !wardId.isBlank()) { codes.add(wardId.trim()); }
        }
        LambdaQueryWrapper<WardEntity> wardQuery = new LambdaQueryWrapper<WardEntity>()
                .select(WardEntity::getDepartmentId);
        wardQuery.and(wrapper -> {
            boolean started = false;
            if (!numericIds.isEmpty()) {
                wrapper.in(WardEntity::getId, numericIds);
                started = true;
            }
            if (!codes.isEmpty()) {
                if (started) { wrapper.or(); }
                wrapper.in(WardEntity::getWardCode, codes);
            }
        });
        for (WardEntity ward : wardRepository.selectList(wardQuery)) {
            if (ward.getDepartmentId() != null) { departmentIds.add(ward.getDepartmentId()); }
        }
        return departmentIds;
    }
    private static Long parseLongOrNull(String value) {
        if (value == null || value.isBlank()) { return null; }
        try {
            return Long.valueOf(value.trim());
        } catch (NumberFormatException ex) {
            return null;
        }
    }
    public AdmissionApplicationView submit(String applicationId, String idempotencyKey, VersionedActionCommand command) {
        AuthenticatedActor actor = ActorContext.requireRole(RoleCode.DOCTOR, RoleCode.RESIDENT, RoleCode.ATTENDING, RoleCode.CHIEF);
        long id = AdmissionRules.requiredId(applicationId, "申请单编号");
        if (command == null) { throw new DomainExceptions.ValidationException("version 必填且不能为负"); }
        AdmissionRules.requireVersion(command.version());
        return idempotencyGuard.execute(actor.userId(), "A-04:" + id, idempotencyKey, canonical(command), () -> {
            InpatientApplicationEntity entity = requireApplication(id);
            requireApplicantOrSenior(actor, entity, "提交");
            requireStatus(entity, "DRAFT", "只有草稿可以提交");
            requireCurrentVersion(entity, command.version());
            // 草稿创建后患者可能已由其他入口收住院，提交时复核重复住院
            requireNoActiveEncounter(entity.getPatientId(), null);
            write(() -> {
                requireNoActiveEncounter(entity.getPatientId(), null);
                entity.setStatus("SUBMITTED");
                entity.setSubmittedAt(AdmissionRules.utcNow(clock));
                entity.setUpdatedBy(AdmissionRules.actorId(actor));
                touch(entity);
                return Boolean.TRUE;
            });
            return reload(id);
        });
    }
    public AdmissionApplicationView reject(String applicationId, String idempotencyKey, ReasonCommand command) {
        AuthenticatedActor actor = ActorContext.requireRole(RoleCode.HEAD_NURSE);
        long id = AdmissionRules.requiredId(applicationId, "申请单编号");
        String reason = reasonOf(command);
        AdmissionRules.optionalVersion(command.version());
        return idempotencyGuard.execute(actor.userId(), "A-06:" + id, idempotencyKey, canonical(command), () -> {
            InpatientApplicationEntity entity = requireApplication(id);
            requireExpectedStatus(entity, command.expectedStatus());
            requireStatus(entity, "SUBMITTED", "只有已提交的申请可以拒收");
            requireOptionalVersion(entity, command.version());
            write(() -> {
                entity.setStatus("REJECTED");
                entity.setRejectedAt(AdmissionRules.utcNow(clock));
                entity.setRejectReason(reason);
                entity.setUpdatedBy(AdmissionRules.actorId(actor));
                touch(entity);
                return Boolean.TRUE;
            });
            return reload(id);
        });
    }
    public AdmissionApplicationView cancel(String applicationId, String idempotencyKey, ReasonCommand command) {
        AuthenticatedActor actor = ActorContext.requireRole( RoleCode.RESIDENT, RoleCode.ATTENDING, RoleCode.CHIEF, RoleCode.HEAD_NURSE);
        long id = AdmissionRules.requiredId(applicationId, "申请单编号");
        String reason = reasonOf(command);
        AdmissionRules.optionalVersion(command.version());
        return idempotencyGuard.execute(actor.userId(), "A-07:" + id, idempotencyKey, canonical(command), () -> {
            InpatientApplicationEntity entity = requireApplication(id);
            requireCanceller(actor, entity);
            requireExpectedStatus(entity, command.expectedStatus());
            if (!AdmissionRules.CANCELLABLE.contains(entity.getStatus())) { throw new DomainExceptions.StateConflictException("当前状态不能取消"); }
            requireOptionalVersion(entity, command.version());
            write(() -> acceptOrchestrator.cancelInTransaction(actor, entity, reason));
            return reload(id);
        });
    }
    private PreparedCreate prepareCreate(AuthenticatedActor actor, CreateApplicationCommand command) {
        StaffPort.DoctorIdentity identity = requireActiveDoctor(actor.userId());
        StaffPort.DoctorBrief doctor = staffPort.getDoctor(identity.doctorId(), null);
        if (doctor == null || !"ACTIVE".equals(doctor.status())) { throw new DomainExceptions.AccessDeniedForResourceException("医生未启用"); }
        StaffPort.DepartmentBrief department = staffPort.getDepartment(command.targetDepartmentId().trim());
        if (department == null || !department.enabled()) { throw new DomainExceptions.StateConflictException("拟收治科室未启用"); }
        String registrationId = AdmissionRules.blankToNull(command.sourceRegistrationId());
        PatientPort.PatientBasic patient = patientPort.getPatientBasic( command.patientId().trim(), new PatientAccessContext(PatientAccessContext.PURPOSE_INPATIENT_APPLICATION, null, null, registrationId)
        );
        if (patient == null) { throw new DomainExceptions.ResourceNotFoundException("患者不存在"); }
        if (registrationId != null) { outpatientPort.getRegistrationSummary(registrationId, command.patientId().trim()); }
        requireActiveCareLevel(AdmissionRules.optionalId(command.expectedCareLevelId(), "护理级别编号"));
        requireActiveRoomType(AdmissionRules.optionalId(command.preferredRoomTypeId(), "房型编号"));
        InsuranceSnapshot insurance = AdmissionRules.insurance(command.insuranceType(), patient.insuranceType());
        return new PreparedCreate(AdmissionRules.requiredId(identity.doctorId(), "医生编号"), insurance);
    }
    private InpatientApplicationEntity insertApplication( AuthenticatedActor actor, CreateApplicationCommand command, PreparedCreate prepared
    ) {
        InpatientApplicationEntity entity = new InpatientApplicationEntity();
        entity.setVersion(0);
        entity.setPatientId(AdmissionRules.requiredId(command.patientId(), "患者编号"));
        entity.setSourceVisitId(AdmissionRules.optionalId(command.sourceVisitId(), "来源就诊编号"));
        entity.setSourceType(command.sourceType().trim());
        entity.setApplicantDoctorId(prepared.doctorId());
        entity.setApplicantDepartmentId(AdmissionRules.requiredId(command.applicantDepartmentId(), "申请科室编号"));
        entity.setTargetDepartmentId(AdmissionRules.requiredId(command.targetDepartmentId(), "拟收治科室编号"));
        entity.setPreliminaryDiagnosisCode(AdmissionRules.limit(command.preliminaryDiagnosisCode(), 32, "初步诊断编码"));
        entity.setPreliminaryDiagnosisName(AdmissionRules.limit(command.preliminaryDiagnosisName(), 255, "初步诊断名称"));
        entity.setAdmissionReason(command.admissionReason().trim());
        entity.setPriority(command.priority() == null || command.priority().isBlank() ? "NORMAL" : command.priority().trim());
        entity.setExpectedCareLevelId(AdmissionRules.optionalId(command.expectedCareLevelId(), "护理级别编号"));
        entity.setPreferredRoomTypeId(AdmissionRules.optionalId(command.preferredRoomTypeId(), "房型编号"));
        entity.setIsolationRequired(AdmissionRules.flag(command.isolationRequired()));
        entity.setIsolationType(AdmissionRules.limit(command.isolationType(), 16, "隔离类型"));
        entity.setStatus("DRAFT");
        entity.setGreenChannel(AdmissionRules.flag(command.greenChannel()));
        entity.setMissingInfoFlag(AdmissionRules.flag(command.missingInfoFlag()));
        entity.setSeverity(command.severity() == null || command.severity().isBlank() ? "STABLE" : command.severity().trim());
        entity.setInsuranceType(prepared.insurance().insuranceType());
        entity.setInsuranceOverridden(prepared.insurance().overridden() ? 1 : 0);
        entity.setSourceRegistrationId(AdmissionRules.optionalId(command.sourceRegistrationId(), "挂号单编号"));
        Long actorId = AdmissionRules.actorId(actor);
        entity.setCreatedBy(actorId);
        entity.setUpdatedBy(actorId);
        insertRetryingNumber(entity);
        return entity;
    }
    private void insertRetryingNumber(InpatientApplicationEntity entity) {
        AdmissionRules.insertRetryingNumber( () -> {
                    entity.setId(null);
                    entity.setApplyNo(AdmissionRules.applyNo(clock.instant(), nodeToken, sequences.incrementAndGet()));
                }, () -> applicationMapper.insert(entity), entity::getApplyNo, "申请单号已存在", "申请单已存在"
        );
    }
    private void validateCreate(CreateApplicationCommand command) {
        if (command == null) { throw new DomainExceptions.ValidationException("申请内容不能为空"); }
        AdmissionRules.requiredId(command.patientId(), "患者编号");
        AdmissionRules.oneOf(command.sourceType(), AdmissionRules.SOURCE_TYPES, "来源类型");
        AdmissionRules.requiredId(command.targetDepartmentId(), "拟收治科室编号");
        AdmissionRules.requiredId(command.applicantDepartmentId(), "申请科室编号");
        String reason = AdmissionRules.required(command.admissionReason(), "入院理由");
        if (reason.length() > 1000) { throw new DomainExceptions.ValidationException("入院理由不能超过 1000 字"); }
        AdmissionRules.optionalOneOf(command.priority(), AdmissionRules.PRIORITIES, "优先级");
        AdmissionRules.optionalOneOf(command.severity(), AdmissionRules.SEVERITIES, "病情等级");
        AdmissionRules.optionalOneOf(command.insuranceType(), AdmissionRules.INSURANCE_TYPES, "医保类型");
        AdmissionRules.optionalId(command.sourceVisitId(), "来源就诊编号");
        AdmissionRules.optionalId(command.sourceRegistrationId(), "挂号单编号");
        AdmissionRules.optionalId(command.expectedCareLevelId(), "护理级别编号");
        AdmissionRules.optionalId(command.preferredRoomTypeId(), "房型编号");
        AdmissionRules.limit(command.preliminaryDiagnosisCode(), 32, "初步诊断编码");
        AdmissionRules.limit(command.preliminaryDiagnosisName(), 255, "初步诊断名称");
        AdmissionRules.limit(command.isolationType(), 16, "隔离类型");
    }
    private void requireActiveCareLevel(Long id) {
        if (id == null) { return; }
        CareLevelEntity level = careLevelMapper.selectById(id);
        if (level == null) { throw new DomainExceptions.ResourceNotFoundException("护理级别不存在"); }
        if (!"ACTIVE".equals(level.getStatus())) { throw new DomainExceptions.StateConflictException("护理级别未启用"); }
    }
    private void requireActiveRoomType(Long id) {
        if (id == null) { return; }
        RoomTypeEntity roomType = roomTypeMapper.selectById(id);
        if (roomType == null) { throw new DomainExceptions.ResourceNotFoundException("房型不存在"); }
        if (!"ACTIVE".equals(roomType.getStatus())) { throw new DomainExceptions.StateConflictException("房型未启用"); }
    }
    private StaffPort.DoctorIdentity requireActiveDoctor(String userId) {
        StaffPort.DoctorIdentity identity;
        try {
            identity = staffPort.getDoctorByUser(userId);
        } catch (DomainExceptions.ResourceNotFoundException ex) {
            throw new DomainExceptions.AccessDeniedForResourceException("当前账号没有可用的医生档案");
        }
        if (identity == null || identity.doctorId() == null || identity.doctorId().isBlank()
                || !"ACTIVE".equals(identity.status())) {
            throw new DomainExceptions.AccessDeniedForResourceException("医生未启用");
        }
        return identity;
    }
    private void requireApplicantOrSenior(AuthenticatedActor actor, InpatientApplicationEntity entity, String action) {
        StaffPort.DoctorIdentity identity = requireActiveDoctor(actor.userId());
        if (identity.doctorId().equals(AdmissionRules.text(entity.getApplicantDoctorId()))) { return; }
        if (!(actor.hasRole(RoleCode.ATTENDING) || actor.hasRole(RoleCode.CHIEF))) { throw new DomainExceptions.AccessDeniedForResourceException("只有申请医生本人或同科室上级医生可以" + action); }
        boolean sameDepartment = actor.departmentId() != null
                && actor.departmentId().trim().equals(AdmissionRules.text(entity.getApplicantDepartmentId()));
        if (!sameDepartment && !actor.hasRole(RoleCode.CHIEF)) {
            try {
                staffPort.getDoctor(identity.doctorId(), AdmissionRules.text(entity.getApplicantDepartmentId()));
            } catch (DomainExceptions.ResourceNotFoundException | DomainExceptions.AccessDeniedForResourceException ex) {
                throw new DomainExceptions.AccessDeniedForResourceException("只有申请医生本人或同科室上级医生可以" + action);
            }
        }
    }
    private void requireCanceller(AuthenticatedActor actor, InpatientApplicationEntity entity) {
        if (actor.hasRole(RoleCode.HEAD_NURSE)) { return; }
        requireApplicantOrSenior(actor, entity, "取消");
    }
    private void requireStatus(InpatientApplicationEntity entity, String expected, String message) {
        if (!expected.equals(entity.getStatus())) { throw new DomainExceptions.StateConflictException(message); }
    }
    private void requireExpectedStatus(InpatientApplicationEntity entity, String expectedStatus) {
        if (expectedStatus != null && !expectedStatus.isBlank() && !expectedStatus.trim().equals(entity.getStatus())) { throw new DomainExceptions.StateConflictException("申请状态与预期不一致"); }
    }
    private void requireCurrentVersion(InpatientApplicationEntity entity, long version) {
        if (entity.getVersion() == null || entity.getVersion().longValue() != version) { throw DomainExceptions.ConcurrencyConflictException.versionConflict(PersistenceFailures.VERSION_CONFLICT_MESSAGE); }
    }
    private void requireOptionalVersion(InpatientApplicationEntity entity, Long version) {
        if (version != null) { requireCurrentVersion(entity, version); }
    }
    private InpatientApplicationEntity requireApplication(long id) {
        sqlSession.clearCache();
        InpatientApplicationEntity entity = applicationMapper.selectById(id);
        if (entity == null) { throw new DomainExceptions.ResourceNotFoundException("住院申请不存在"); }
        return entity;
    }
    private void requireNoActiveEncounter(Long patientId, Long excludeEncounterId) {
        ActiveEncounterGuard.requireNoActiveEncounter( encounterRepository, wardRepository, bedRepository, patientId, excludeEncounterId);
    }
    private void touch(InpatientApplicationEntity entity) {
        PersistenceFailures.update(() -> applicationMapper.updateById(entity), "住院申请更新冲突");
    }
    private AdmissionApplicationView reload(long id) {
        sqlSession.clearCache();
        InpatientApplicationEntity entity = applicationMapper.selectById(id);
        if (entity == null) { throw new DomainExceptions.ResourceNotFoundException("住院申请不存在"); }
        return toView(entity);
    }
    private String reasonOf(ReasonCommand command) {
        if (command == null) { throw new DomainExceptions.ValidationException("原因不能为空"); }
        return AdmissionRules.reason(command.reason());
    }
    private <T> T write(Supplier<T> action) {
        T result = transactionTemplate.execute(status -> action.get());
        if (result == null) { throw new IllegalStateException("写事务没有返回结果"); }
        return result;
    }
    private String canonical(Object body) {
        try {
            return objectMapper.writeValueAsString(body);
        } catch (JsonProcessingException ex) {
            throw new DomainExceptions.ValidationException("请求体无法序列化");
        }
    }
    private AdmissionApplicationView toView(InpatientApplicationEntity entity) {
        return toViews(List.of(entity)).get(0);
    }
    private List<AdmissionApplicationView> toViews(List<InpatientApplicationEntity> rows) {
        DisplayNameResolver names = new DisplayNameResolver(staffPort, patientPort);
        Map<String, String> patients = names.patientNames( PatientAccessContext.PURPOSE_INPATIENT_APPLICATION, rows.stream().map(row -> new PatientPort.PatientBatchItem( AdmissionRules.text(row.getPatientId()), AdmissionRules.text(row.getSourceRegistrationId()), AdmissionRules.text(row.getCurrentEncounterId()), AdmissionRules.text(row.getId()))).toList());
        Map<String, String> doctors = names.doctorNames(rows.stream()
                .map(row -> AdmissionRules.text(row.getApplicantDoctorId())).toList());
        Map<String, String> departments = names.departmentNames(rows.stream()
                .map(row -> AdmissionRules.text(row.getTargetDepartmentId())).toList());
        Map<Long, String> careLevels = new HashMap<>();
        List<Long> careIds = rows.stream().map(InpatientApplicationEntity::getExpectedCareLevelId)
                .filter(Objects::nonNull).distinct().toList();
        if (!careIds.isEmpty()) {
            try {
                for (CareLevelEntity level : careLevelMapper.selectBatchIds(careIds)) {
                    careLevels.put(level.getId(), level.getLevelName());
                }
            } catch (RuntimeException ignored) {
                // 名称解析失败保留 null。
            }
        }
        Map<Long, String> roomTypes = new HashMap<>();
        List<Long> roomIds = rows.stream().map(InpatientApplicationEntity::getPreferredRoomTypeId)
                .filter(Objects::nonNull).distinct().toList();
        if (!roomIds.isEmpty()) {
            try {
                for (RoomTypeEntity type : roomTypeMapper.selectBatchIds(roomIds)) {
                    roomTypes.put(type.getId(), type.getTypeName());
                }
            } catch (RuntimeException ignored) {
                // 名称解析失败保留 null。
            }
        }
        return rows.stream().map(entity -> new AdmissionApplicationView( AdmissionRules.text(entity.getId()), entity.getApplyNo(), AdmissionRules.text(entity.getPatientId()), AdmissionRules.text(entity.getSourceVisitId()), entity.getSourceType(), AdmissionRules.text(entity.getApplicantDoctorId()), AdmissionRules.text(entity.getApplicantDepartmentId()), AdmissionRules.text(entity.getTargetDepartmentId()), entity.getPreliminaryDiagnosisCode(), entity.getPreliminaryDiagnosisName(), entity.getAdmissionReason(), entity.getPriority(), AdmissionRules.text(entity.getExpectedCareLevelId()), AdmissionRules.text(entity.getPreferredRoomTypeId()), AdmissionRules.on(entity.getIsolationRequired()), entity.getIsolationType(), AdmissionRules.on(entity.getGreenChannel()), AdmissionRules.on(entity.getMissingInfoFlag()), entity.getSeverity(), entity.getInsuranceType(), AdmissionRules.on(entity.getInsuranceOverridden()), entity.getStatus(), AdmissionRules.text(entity.getCurrentEncounterId()), AdmissionRules.utc(entity.getSubmittedAt()), AdmissionRules.utc(entity.getAcceptedAt()), AdmissionRules.text(entity.getAcceptedBy()), entity.getRejectReason(), AdmissionRules.utc(entity.getRejectedAt()), entity.getCancelReason(), AdmissionRules.utc(entity.getCancelledAt()), AdmissionRules.text(entity.getSourceRegistrationId()), entity.getVersion() == null ? 0 : entity.getVersion(), AdmissionRules.utc(entity.getCreatedAt()), AdmissionRules.utc(entity.getUpdatedAt()), patients.get(AdmissionRules.text(entity.getPatientId())), doctors.get(AdmissionRules.text(entity.getApplicantDoctorId())), departments.get(AdmissionRules.text(entity.getTargetDepartmentId())), careLevels.get(entity.getExpectedCareLevelId()), roomTypes.get(entity.getPreferredRoomTypeId())
        )).toList();
    }
    private record PreparedCreate(long doctorId, InsuranceSnapshot insurance) {
    }
}
