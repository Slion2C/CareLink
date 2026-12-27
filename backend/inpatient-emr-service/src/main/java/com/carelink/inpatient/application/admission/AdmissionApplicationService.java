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
import com.carelink.inpatient.application.emr.ClinicalAccess;
import com.carelink.inpatient.application.common.DisplayNameResolver;
import com.carelink.inpatient.application.bed.BedModels.BedAssignment;
import com.carelink.inpatient.application.common.PersistenceFailures;
import com.carelink.inpatient.application.doctor.DoctorAssignmentService;
import com.carelink.inpatient.application.doctor.DoctorModels.DoctorAssignment;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.idempotency.IdempotencyGuard;
import com.carelink.inpatient.application.port.OutpatientPort;
import com.carelink.inpatient.application.port.PatientPort;
import com.carelink.inpatient.application.port.PatientPort.PatientAccessContext;
import com.carelink.inpatient.application.port.StaffPort;
import com.carelink.inpatient.infrastructure.persistence.entity.BedEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.CareLevelEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientApplicationEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientEncounterEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.RoomTypeEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.WardEntity;
import com.carelink.inpatient.application.port.BedRepository;
import com.carelink.inpatient.infrastructure.persistence.mapper.CareLevelMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientApplicationMapper;
import com.carelink.inpatient.application.port.InpatientEncounterRepository;
import com.carelink.inpatient.infrastructure.persistence.mapper.RoomTypeMapper;
import com.carelink.inpatient.application.port.WardRepository;
import com.carelink.inpatient.infrastructure.security.ActorContext;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.carelink.inpatient.application.common.PageResult;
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

    private final InpatientApplicationMapper applicationMapper;
    private final InpatientEncounterRepository encounterRepository;
    private final CareLevelMapper careLevelMapper;
    private final RoomTypeMapper roomTypeMapper;
    private final WardRepository wardRepository;
    private final BedRepository bedRepository;
    private final StaffPort staffPort;
    private final PatientPort patientPort;
    private final OutpatientPort outpatientPort;
    private final IdempotencyGuard idempotencyGuard;
    private final ObjectMapper objectMapper;
    private final SqlSession sqlSession;
    private final Clock clock;
    private final TransactionTemplate transactionTemplate;
    private final BedAllocationService bedAllocationService;
    private final DoctorAssignmentService doctorAssignmentService;
    private com.carelink.inpatient.application.common.AuditRecorder auditRecorder =
            com.carelink.inpatient.application.common.AuditRecorder.noop();
    private final AtomicInteger sequences = new AtomicInteger();
    private final String nodeToken;

    /** Spring 注入完整依赖（含申请接收时的床位预留/医生指派编排服务）。 */
    @Autowired
    public AdmissionApplicationService(
            InpatientApplicationMapper applicationMapper,
            InpatientEncounterRepository encounterRepository,
            CareLevelMapper careLevelMapper,
            RoomTypeMapper roomTypeMapper,
            WardRepository wardRepository,
            BedRepository bedRepository,
            StaffPort staffPort,
            PatientPort patientPort,
            OutpatientPort outpatientPort,
            IdempotencyGuard idempotencyGuard,
            ObjectMapper objectMapper,
            SqlSession sqlSession,
            Clock clock,
            PlatformTransactionManager transactionManager,
            BedAllocationService bedAllocationService,
            DoctorAssignmentService doctorAssignmentService
    ) {
        this.applicationMapper = applicationMapper;
        this.encounterRepository = encounterRepository;
        this.careLevelMapper = careLevelMapper;
        this.roomTypeMapper = roomTypeMapper;
        this.wardRepository = wardRepository;
        this.bedRepository = bedRepository;
        this.staffPort = staffPort;
        this.patientPort = patientPort;
        this.outpatientPort = outpatientPort;
        this.idempotencyGuard = idempotencyGuard;
        this.objectMapper = objectMapper;
        this.sqlSession = sqlSession;
        this.clock = clock;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.bedAllocationService = bedAllocationService;
        this.doctorAssignmentService = doctorAssignmentService;
        this.nodeToken = AdmissionRules.nodeToken(new SecureRandom());
    }

    /** 兼容既有单元测试直接构造（旧 accept 路径不依赖床位/医生编排服务）。 */
    public AdmissionApplicationService(
            InpatientApplicationMapper applicationMapper,
            InpatientEncounterRepository encounterRepository,
            CareLevelMapper careLevelMapper,
            RoomTypeMapper roomTypeMapper,
            WardRepository wardRepository,
            BedRepository bedRepository,
            StaffPort staffPort,
            PatientPort patientPort,
            OutpatientPort outpatientPort,
            IdempotencyGuard idempotencyGuard,
            ObjectMapper objectMapper,
            SqlSession sqlSession,
            Clock clock,
            PlatformTransactionManager transactionManager
    ) {
        this(applicationMapper, encounterRepository, careLevelMapper, roomTypeMapper, wardRepository, bedRepository,
                staffPort, patientPort, outpatientPort, idempotencyGuard, objectMapper, sqlSession, clock,
                transactionManager, null, null);
    }


    /** 关键写操作审计（可选注入：手动构造的单测可缺省，生产由 Spring 注入；审计失败不阻断主流程）。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setAuditRecorder(com.carelink.inpatient.application.common.AuditRecorder auditRecorder) {
        this.auditRecorder = auditRecorder;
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

    public PageResult<AdmissionApplicationView> list(
            String patientId,
            String status,
            String targetDepartmentId,
            String keyword,
            int page,
            int size
    ) {
        AuthenticatedActor actor = ActorContext.requireStaff();
        if (page < 1 || size < 1 || size > 100) {
            throw new DomainExceptions.ValidationException("分页参数必须满足 page>=1 且 1<=size<=100");
        }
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
        if (patient != null) {
            query.eq("patient_id", patient);
        }
        if (status != null && !status.isBlank()) {
            String normalized = status.trim();
            if (!AdmissionRules.APPLICATION_STATUSES.contains(normalized)) {
                throw new DomainExceptions.ValidationException("申请状态不在允许范围内");
            }
            query.eq("status", normalized);
        }
        if (department != null) {
            query.eq("target_department_id", department);
        }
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
        ClinicalAccess.assertApplicationRead(actor, application,
                ClinicalAccess.resolveDoctorId(actor, staffPort),
                actorWardDepartmentIds(actor), "无权查看该入院申请");
        return toView(application);
    }

    /**
     * 入院申请列表数据范围过滤（SQL 层）：管理员/质控不限；其余只看本人申请、
     * 本科室申请/拟收治、或本病区所属科室拟收治的申请，跨科室申请不出现在列表中。
     */
    private void applyApplicationReadScope(QueryWrapper<InpatientApplicationEntity> query, AuthenticatedActor actor) {
        if (actor.hasRole(RoleCode.ADMIN) || actor.hasRole(RoleCode.QC_OFFICER)) {
            return;
        }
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
                if (started) {
                    wrapper.or();
                }
                wrapper.eq("target_department_id", departmentId)
                        .or()
                        .eq("applicant_department_id", departmentId);
                started = true;
            }
            if (!wardDepartmentIds.isEmpty()) {
                if (started) {
                    wrapper.or();
                }
                wrapper.in("target_department_id", wardDepartmentIds);
                started = true;
            }
            if (!started) {
                wrapper.eq("id", -1L);
            }
        });
    }

    /** actor.wardIds（数字病区 ID 或病区编码）所属科室集合，供护士长按病区范围看拟收治申请。 */
    private java.util.Set<Long> actorWardDepartmentIds(AuthenticatedActor actor) {
        java.util.Set<Long> departmentIds = new java.util.LinkedHashSet<>();
        if (actor.wardIds().isEmpty() || wardRepository == null) {
            return departmentIds;
        }
        List<Long> numericIds = new ArrayList<>();
        List<String> codes = new ArrayList<>();
        for (String wardId : actor.wardIds()) {
            Long numeric = parseLongOrNull(wardId);
            if (numeric != null) {
                numericIds.add(numeric);
            } else if (wardId != null && !wardId.isBlank()) {
                codes.add(wardId.trim());
            }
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
                if (started) {
                    wrapper.or();
                }
                wrapper.in(WardEntity::getWardCode, codes);
            }
        });
        for (WardEntity ward : wardRepository.selectList(wardQuery)) {
            if (ward.getDepartmentId() != null) {
                departmentIds.add(ward.getDepartmentId());
            }
        }
        return departmentIds;
    }

    private static Long parseLongOrNull(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Long.valueOf(value.trim());
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    public AdmissionApplicationView submit(String applicationId, String idempotencyKey, VersionedActionCommand command) {
        AuthenticatedActor actor = ActorContext.requireRole(RoleCode.DOCTOR, RoleCode.RESIDENT, RoleCode.ATTENDING, RoleCode.CHIEF);
        long id = AdmissionRules.requiredId(applicationId, "申请单编号");
        if (command == null) {
            throw new DomainExceptions.ValidationException("version 必填且不能为负");
        }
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

    public AdmissionAcceptResult accept(String applicationId, String idempotencyKey, AcceptApplicationCommand command) {
        long id = AdmissionRules.requiredId(applicationId, "申请单编号");
        AcceptApplicationCommand safe = command == null ? new AcceptApplicationCommand(null, null, null) : command;
        // 新安置路径（预留床位/指派医生/推荐）允许 HEAD_NURSE 或 CHIEF（超限加床仅 CHIEF 可由 reserve 校验放行）；
        // 旧路径严格保持只允许 HEAD_NURSE。
        boolean placementPath = Boolean.TRUE.equals(safe.reserveBed())
                || AdmissionRules.blankToNull(safe.attendingDoctorId()) != null
                || AdmissionRules.blankToNull(safe.bedRecommendationId()) != null
                || AdmissionRules.blankToNull(safe.doctorRecommendationId()) != null
                || AdmissionRules.blankToNull(safe.residentDoctorId()) != null
                || AdmissionRules.blankToNull(safe.residentDoctorRecommendationId()) != null;
        AuthenticatedActor actor = placementPath
                ? ActorContext.requireRole(RoleCode.HEAD_NURSE, RoleCode.CHIEF)
                : ActorContext.requireRole(RoleCode.HEAD_NURSE);
        Long wardId = AdmissionRules.optionalId(safe.targetWardId(), "病区编号");
        Long bedId = AdmissionRules.optionalId(safe.preferredBedId(), "床位编号");
        Long attendingDoctorId = AdmissionRules.optionalId(safe.attendingDoctorId(), "医生编号");
        Long bedRecommendationId = AdmissionRules.optionalId(safe.bedRecommendationId(), "床位推荐编号");
        Long doctorRecommendationId = AdmissionRules.optionalId(safe.doctorRecommendationId(), "医生推荐编号");
        Long residentDoctorId = AdmissionRules.optionalId(safe.residentDoctorId(), "住院医师编号");
        Long residentDoctorRecommendationId = AdmissionRules.optionalId(
                safe.residentDoctorRecommendationId(), "住院医师推荐编号");
        boolean reserveBed = Boolean.TRUE.equals(safe.reserveBed());
        if (reserveBed) {
            if (bedId == null) {
                throw new DomainExceptions.ValidationException("预留床位必须同时指定有效床位（preferredBedId）");
            }
        }
        if (bedRecommendationId != null && (!reserveBed || bedId == null)) {
            throw new DomainExceptions.ValidationException("床位推荐编号必须与 reserveBed=true 及有效床位同时提供");
        }
        if (doctorRecommendationId != null && attendingDoctorId == null) {
            throw new DomainExceptions.ValidationException("医生推荐编号必须与 attendingDoctorId 同时提供");
        }
        if (residentDoctorRecommendationId != null && residentDoctorId == null) {
            throw new DomainExceptions.ValidationException("住院医师推荐编号必须与 residentDoctorId 同时提供");
        }
        if (residentDoctorId != null && residentDoctorId.equals(attendingDoctorId)) {
            throw new DomainExceptions.ValidationException("住院医师不能与主治医生为同一人");
        }
        return idempotencyGuard.execute(actor.userId(), "A-05:" + id, idempotencyKey, canonical(safe), () -> {
            if (!placementPath) {
                // 旧路径：行为完全不变（preferredBedId 仅用于校验/取病区，不锁床）
                InpatientApplicationEntity entity = requireApplication(id);
                requireStatus(entity, "SUBMITTED", "只有已提交的申请可以接收");
                requireNoActiveEncounter(entity.getPatientId(), null);
                assertNurseTargetWardScope(actor,
                        requirePlacement(entity.getTargetDepartmentId(), wardId, bedId),
                        entity.getTargetDepartmentId());
                AdmissionAcceptResult result = write(() -> acceptInTransaction(actor, entity, wardId, bedId));
                auditRecorder.record("ADMISSION_ACCEPT", "ENCOUNTER", result.encounterId());
                return result;
            }
            // 事务外预查（事务内 Feign 清零）：性别事实、主治/住院医师资格与默认住院医师
            // 均在外层事务前完成，事务内只用预查结果复核本地状态。
            InpatientApplicationEntity snapshot = requireApplication(id);
            Long targetDepartmentId = snapshot.getTargetDepartmentId();
            com.carelink.inpatient.application.bed.BedAllocationService.GenderFacts genderFacts =
                    reserveBed && bedAllocationService != null
                            ? bedAllocationService.precheckGenderForApplication(snapshot) : null;
            StaffPort.DoctorBrief attendingBrief = attendingDoctorId != null && doctorAssignmentService != null
                    ? doctorAssignmentService.requireActiveDoctorInDepartment(attendingDoctorId, targetDepartmentId)
                    : null;
            Long resolvedResidentDoctorId = residentDoctorId != null ? residentDoctorId
                    : doctorAssignmentService == null ? null
                            : doctorAssignmentService.defaultResidentDoctorId(snapshot, attendingDoctorId);
            StaffPort.DoctorBrief residentBrief = resolvedResidentDoctorId != null && doctorAssignmentService != null
                    ? doctorAssignmentService.requireActiveDoctorInDepartment(resolvedResidentDoctorId, targetDepartmentId)
                    : null;
            PlacementPrecheck precheck = new PlacementPrecheck(
                    targetDepartmentId, genderFacts, attendingBrief, resolvedResidentDoctorId, residentBrief);
            AdmissionAcceptResult result = write(() -> acceptWithPlacementInTransaction(
                    actor, id, wardId, bedId, attendingDoctorId, bedRecommendationId, doctorRecommendationId,
                    reserveBed, residentDoctorRecommendationId, precheck));
            auditRecorder.record("ADMISSION_ACCEPT", "ENCOUNTER", result.encounterId());
            return result;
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
        AuthenticatedActor actor = ActorContext.requireRole(
                RoleCode.RESIDENT, RoleCode.ATTENDING, RoleCode.CHIEF, RoleCode.HEAD_NURSE);
        long id = AdmissionRules.requiredId(applicationId, "申请单编号");
        String reason = reasonOf(command);
        AdmissionRules.optionalVersion(command.version());
        return idempotencyGuard.execute(actor.userId(), "A-07:" + id, idempotencyKey, canonical(command), () -> {
            InpatientApplicationEntity entity = requireApplication(id);
            requireCanceller(actor, entity);
            requireExpectedStatus(entity, command.expectedStatus());
            if (!AdmissionRules.CANCELLABLE.contains(entity.getStatus())) {
                throw new DomainExceptions.StateConflictException("当前状态不能取消");
            }
            requireOptionalVersion(entity, command.version());
            write(() -> cancelInTransaction(actor, entity, reason));
            return reload(id);
        });
    }

    private PreparedCreate prepareCreate(AuthenticatedActor actor, CreateApplicationCommand command) {
        StaffPort.DoctorIdentity identity = requireActiveDoctor(actor.userId());
        StaffPort.DoctorBrief doctor = staffPort.getDoctor(identity.doctorId(), command.applicantDepartmentId().trim());
        if (doctor == null || !"ACTIVE".equals(doctor.status())) {
            throw new DomainExceptions.AccessDeniedForResourceException("医生未启用");
        }
        StaffPort.DepartmentBrief department = staffPort.getDepartment(command.targetDepartmentId().trim());
        if (department == null || !department.enabled()) {
            throw new DomainExceptions.StateConflictException("拟收治科室未启用");
        }
        String registrationId = AdmissionRules.blankToNull(command.sourceRegistrationId());
        PatientPort.PatientBasic patient = patientPort.getPatientBasic(
                command.patientId().trim(),
                new PatientAccessContext(PatientAccessContext.PURPOSE_INPATIENT_APPLICATION, null, null, registrationId)
        );
        if (patient == null) {
            throw new DomainExceptions.ResourceNotFoundException("患者不存在");
        }
        if (registrationId != null) {
            outpatientPort.getRegistrationSummary(registrationId, command.patientId().trim());
        }
        requireActiveCareLevel(AdmissionRules.optionalId(command.expectedCareLevelId(), "护理级别编号"));
        requireActiveRoomType(AdmissionRules.optionalId(command.preferredRoomTypeId(), "房型编号"));
        InsuranceSnapshot insurance = AdmissionRules.insurance(command.insuranceType(), patient.insuranceType());
        return new PreparedCreate(AdmissionRules.requiredId(identity.doctorId(), "医生编号"), insurance);
    }

    private InpatientApplicationEntity insertApplication(
            AuthenticatedActor actor,
            CreateApplicationCommand command,
            PreparedCreate prepared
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
        AdmissionRules.insertRetryingNumber(
                () -> {
                    entity.setId(null);
                    entity.setApplyNo(AdmissionRules.applyNo(clock.instant(), nodeToken, sequences.incrementAndGet()));
                },
                () -> applicationMapper.insert(entity),
                entity::getApplyNo,
                "申请单号已存在",
                "申请单已存在"
        );
    }

    /**
     * 新接收路径（reserveBed=true 或传入医生/推荐字段）：同一事务内锁定申请→创建 PRE_ADMISSION encounter→
     * 预留床位→指派医生→更新申请 ACCEPTED；任一步失败整笔回滚，application 仍 SUBMITTED 且无残留记录。
     */
    /** 入院接收事务外预查结果：目标科室、性别事实、医生简报与已解析的住院医师。 */
    private record PlacementPrecheck(
            Long targetDepartmentId,
            com.carelink.inpatient.application.bed.BedAllocationService.GenderFacts genderFacts,
            StaffPort.DoctorBrief attendingBrief,
            Long resolvedResidentDoctorId,
            StaffPort.DoctorBrief residentBrief
    ) {
    }

    private AdmissionAcceptResult acceptWithPlacementInTransaction(
            AuthenticatedActor actor,
            long applicationId,
            Long wardId,
            Long bedId,
            Long attendingDoctorId,
            Long bedRecommendationId,
            Long doctorRecommendationId,
            boolean reserveBed,
            Long residentDoctorRecommendationId,
            PlacementPrecheck precheck
    ) {
        if (bedAllocationService == null || doctorAssignmentService == null) {
            throw new IllegalStateException("住院安置编排服务未配置");
        }
        sqlSession.clearCache();
        InpatientApplicationEntity application = applicationMapper.selectOne(
                new LambdaQueryWrapper<InpatientApplicationEntity>()
                        .eq(InpatientApplicationEntity::getId, applicationId)
                        .last("FOR UPDATE"));
        if (application == null) {
            throw new DomainExceptions.ResourceNotFoundException("住院申请不存在");
        }
        requireStatus(application, "SUBMITTED", "只有已提交的申请可以接收");
        if (!Objects.equals(application.getTargetDepartmentId(), precheck.targetDepartmentId())) {
            throw new DomainExceptions.StateConflictException("拟收治科室已变化，请刷新后重试");
        }
        requireNoActiveEncounter(application.getPatientId(), null);
        Long live = encounterRepository.selectCount(new LambdaQueryWrapper<InpatientEncounterEntity>()
                .eq(InpatientEncounterEntity::getApplicationId, application.getId())
                .ne(InpatientEncounterEntity::getStatus, "CANCELLED"));
        if (live != null && live > 0) {
            throw new DomainExceptions.StateConflictException("该申请已生成住院记录");
        }
        Long resolvedWardId = null;
        if (bedId != null || wardId != null) {
            resolvedWardId = requirePlacement(application.getTargetDepartmentId(), wardId, bedId);
            assertNurseTargetWardScope(actor, resolvedWardId, application.getTargetDepartmentId());
        }
        LocalDateTime now = AdmissionRules.utcNow(clock);
        Long actorId = AdmissionRules.actorId(actor);
        InpatientEncounterEntity encounter = new InpatientEncounterEntity();
        encounter.setVersion(0);
        encounter.setApplicationId(application.getId());
        encounter.setPatientId(application.getPatientId());
        encounter.setSourceVisitId(application.getSourceVisitId());
        encounter.setAdmittingDepartmentId(application.getTargetDepartmentId());
        encounter.setWardId(resolvedWardId);
        encounter.setCareLevelId(application.getExpectedCareLevelId());
        encounter.setAdmissionType(AdmissionRules.admissionType(application.getSourceType()));
        encounter.setAdmissionDiagnosisCode(application.getPreliminaryDiagnosisCode());
        encounter.setAdmissionDiagnosisName(application.getPreliminaryDiagnosisName());
        encounter.setStatus("PRE_ADMISSION");
        encounter.setInsuranceType(application.getInsuranceType());
        encounter.setSeverity(application.getSeverity() == null ? "STABLE" : application.getSeverity());
        encounter.setSourceRegistrationId(application.getSourceRegistrationId());
        encounter.setCreatedBy(actorId);
        encounter.setUpdatedBy(actorId);
        AdmissionRules.insertRetryingNumber(
                () -> {
                    encounter.setId(null);
                    encounter.setInpatientNo(AdmissionRules.inpatientNo(
                            clock.instant(), nodeToken, sequences.incrementAndGet()));
                },
                () -> encounterRepository.insert(encounter),
                encounter::getInpatientNo,
                "住院号已存在",
                "该申请已生成住院记录"
        );

        String finalWardId = AdmissionRules.text(resolvedWardId);
        String finalRoomId = null;
        String finalBedId = null;
        String bedAssignmentId = null;
        String doctorAssignmentId = null;
        if (reserveBed && bedId != null) {
            BedAssignment reservation = bedAllocationService.reserveForApplication(
                    encounter.getId(),
                    bedId,
                    AdmissionRules.text(bedRecommendationId),
                    application.getId(),
                    "入院接收预留床位",
                    precheck.genderFacts());
            finalWardId = firstNonBlank(reservation.wardId(), finalWardId);
            finalRoomId = reservation.roomId();
            finalBedId = reservation.bedId();
            bedAssignmentId = reservation.assignmentId();
        }
        if (attendingDoctorId != null) {
            DoctorAssignment assignment = doctorAssignmentService.assignForApplication(
                    encounter.getId(),
                    attendingDoctorId,
                    "ATTENDING",
                    AdmissionRules.text(doctorRecommendationId),
                    application.getId(),
                    actorId,
                    precheck.attendingBrief(),
                    precheck.targetDepartmentId());
            doctorAssignmentId = assignment.assignmentId();
        }
        // 分床/指派主治的同时指派住院医师：前端已选则用所选，未选默认本科室住院医师首选，
        // 使新患者进入住院医师管辖（病历盒子/助手可见），无本科室住院医师时不跨科凑人。
        Long resolvedResidentDoctorId = precheck.resolvedResidentDoctorId();
        String residentAssignmentId = null;
        if (resolvedResidentDoctorId != null) {
            DoctorAssignment residentAssignment = doctorAssignmentService.assignForApplication(
                    encounter.getId(),
                    resolvedResidentDoctorId,
                    "RESIDENT",
                    AdmissionRules.text(residentDoctorRecommendationId),
                    application.getId(),
                    actorId,
                    precheck.residentBrief(),
                    precheck.targetDepartmentId());
            residentAssignmentId = residentAssignment.assignmentId();
        }
        // D-11 状态机 SUBMITTED → ACCEPTED → WAIT_BED → ADMITTED：已预留床位为 ACCEPTED
        //（待正式入院），未预留床位落 WAIT_BED（待床位），正式入院时写 ADMITTED。
        String applicationStatus = bedAssignmentId != null ? "ACCEPTED" : "WAIT_BED";
        application.setStatus(applicationStatus);
        application.setCurrentEncounterId(encounter.getId());
        application.setAcceptedAt(now);
        application.setAcceptedBy(actorId);
        application.setUpdatedBy(actorId);
        touch(application);
        return new AdmissionAcceptResult(
                AdmissionRules.text(application.getId()),
                application.getApplyNo(),
                applicationStatus,
                encounter.getInpatientNo(),
                AdmissionRules.text(encounter.getId()),
                "PRE_ADMISSION",
                finalWardId,
                finalRoomId,
                finalBedId,
                bedAssignmentId,
                AdmissionRules.text(attendingDoctorId),
                doctorAssignmentId,
                AdmissionRules.text(resolvedResidentDoctorId),
                residentAssignmentId
        );
    }

    private static String firstNonBlank(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value;
    }

    private AdmissionAcceptResult acceptInTransaction(
            AuthenticatedActor actor,
            InpatientApplicationEntity application,
            Long wardId,
            Long bedId
    ) {
        sqlSession.clearCache();
        requireNoActiveEncounter(application.getPatientId(), null);
        Long live = encounterRepository.selectCount(new LambdaQueryWrapper<InpatientEncounterEntity>()
                .eq(InpatientEncounterEntity::getApplicationId, application.getId())
                .ne(InpatientEncounterEntity::getStatus, "CANCELLED"));
        if (live != null && live > 0) {
            throw new DomainExceptions.StateConflictException("该申请已生成住院记录");
        }
        Long resolvedWardId = requirePlacement(application.getTargetDepartmentId(), wardId, bedId);
        assertNurseTargetWardScope(actor, resolvedWardId, application.getTargetDepartmentId());
        LocalDateTime now = AdmissionRules.utcNow(clock);
        InpatientEncounterEntity encounter = new InpatientEncounterEntity();
        encounter.setVersion(0);
        encounter.setApplicationId(application.getId());
        encounter.setPatientId(application.getPatientId());
        encounter.setSourceVisitId(application.getSourceVisitId());
        encounter.setAdmittingDepartmentId(application.getTargetDepartmentId());
        encounter.setWardId(resolvedWardId);
        encounter.setCareLevelId(application.getExpectedCareLevelId());
        encounter.setAdmissionType(AdmissionRules.admissionType(application.getSourceType()));
        encounter.setAdmissionDiagnosisCode(application.getPreliminaryDiagnosisCode());
        encounter.setAdmissionDiagnosisName(application.getPreliminaryDiagnosisName());
        encounter.setStatus("PRE_ADMISSION");
        encounter.setInsuranceType(application.getInsuranceType());
        encounter.setSeverity(application.getSeverity() == null ? "STABLE" : application.getSeverity());
        encounter.setSourceRegistrationId(application.getSourceRegistrationId());
        Long actorId = AdmissionRules.actorId(actor);
        encounter.setCreatedBy(actorId);
        encounter.setUpdatedBy(actorId);
        AdmissionRules.insertRetryingNumber(
                () -> {
                    encounter.setId(null);
                    encounter.setInpatientNo(AdmissionRules.inpatientNo(
                            clock.instant(), nodeToken, sequences.incrementAndGet()));
                },
                () -> encounterRepository.insert(encounter),
                encounter::getInpatientNo,
                "住院号已存在",
                "该申请已生成住院记录"
        );
        // D-11 状态机 SUBMITTED → ACCEPTED → WAIT_BED → ADMITTED：已预留床位为 ACCEPTED
        //（待正式入院），未预留床位落 WAIT_BED（待床位），正式入院时写 ADMITTED。
        String applicationStatus = "WAIT_BED"; // 旧路径不锁床，接收后待床位
        application.setStatus(applicationStatus);
        application.setCurrentEncounterId(encounter.getId());
        application.setAcceptedAt(now);
        application.setAcceptedBy(actorId);
        application.setUpdatedBy(actorId);
        touch(application);
        return new AdmissionAcceptResult(
                AdmissionRules.text(application.getId()),
                application.getApplyNo(),
                applicationStatus,
                encounter.getInpatientNo(),
                AdmissionRules.text(encounter.getId()),
                "PRE_ADMISSION"
        );
    }

    private Boolean cancelInTransaction(
            AuthenticatedActor actor,
            InpatientApplicationEntity entity,
            String reason
    ) {
        entity.setStatus("CANCELLED");
        entity.setCancelledAt(AdmissionRules.utcNow(clock));
        entity.setCancelReason(reason);
        entity.setUpdatedBy(AdmissionRules.actorId(actor));
        touch(entity);
        if (entity.getCurrentEncounterId() != null) {
            sqlSession.clearCache();
            InpatientEncounterEntity encounter = encounterRepository.selectById(entity.getCurrentEncounterId());
            if (encounter == null) {
                throw new DomainExceptions.ResourceNotFoundException("关联住院记录不存在");
            }
            if (!Objects.equals(encounter.getApplicationId(), entity.getId())) {
                throw new DomainExceptions.StateConflictException("住院记录不属于该申请");
            }
            if (!"PRE_ADMISSION".equals(encounter.getStatus())) {
                throw new DomainExceptions.StateConflictException("住院记录已不是预住院，不能取消");
            }
            Long actorId = AdmissionRules.actorId(actor);
            // 取消已接收申请时同步释放预留床位并结束 ACTIVE 医生分配，避免床位/医生关系泄漏（同一事务）。
            if (bedAllocationService != null) {
                bedAllocationService.releaseForCancelledEncounter(encounter.getId(), actorId, "取消入院申请释放预留床位");
            }
            if (doctorAssignmentService != null) {
                doctorAssignmentService.endActiveAssignmentsForEncounter(
                        encounter.getId(), actorId, AdmissionRules.utcNow(clock));
            }
            sqlSession.clearCache();
            InpatientEncounterEntity current = encounterRepository.selectById(encounter.getId());
            if (current == null) {
                throw new DomainExceptions.ResourceNotFoundException("关联住院记录不存在");
            }
            if (!"PRE_ADMISSION".equals(current.getStatus())) {
                throw new DomainExceptions.StateConflictException("住院记录已不是预住院，不能取消");
            }
            current.setStatus("CANCELLED");
            current.setCloseReason(AdmissionRules.clip(reason, 255));
            current.setUpdatedBy(actorId);
            PersistenceFailures.update(() -> encounterRepository.updateById(current), "住院记录更新冲突");
        }
        return Boolean.TRUE;
    }

    private void requireNoActiveEncounter(Long patientId, Long excludeEncounterId) {
        ActiveEncounterGuard.requireNoActiveEncounter(
                encounterRepository, wardRepository, bedRepository, patientId, excludeEncounterId);
    }

    private void validateCreate(CreateApplicationCommand command) {
        if (command == null) {
            throw new DomainExceptions.ValidationException("申请内容不能为空");
        }
        AdmissionRules.requiredId(command.patientId(), "患者编号");
        AdmissionRules.oneOf(command.sourceType(), AdmissionRules.SOURCE_TYPES, "来源类型");
        AdmissionRules.requiredId(command.targetDepartmentId(), "拟收治科室编号");
        AdmissionRules.requiredId(command.applicantDepartmentId(), "申请科室编号");
        String reason = AdmissionRules.required(command.admissionReason(), "入院理由");
        if (reason.length() > 1000) {
            throw new DomainExceptions.ValidationException("入院理由不能超过 1000 字");
        }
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

    /** D-02 入院接收：护士长只能接收到本病区（目标病区由病区/床位解析）；主任不受限。
     *  未定病区（待床）时以拟收治科室判范围，护士长 wardIds 为空亦 fail-closed。 */
    private void assertNurseTargetWardScope(
            AuthenticatedActor actor, Long resolvedWardId, Long targetDepartmentId) {
        String wardCode = null;
        Long wardDepartmentId = targetDepartmentId;
        if (resolvedWardId != null) {
            WardEntity ward = wardRepository.selectById(resolvedWardId);
            if (ward != null) {
                wardCode = ward.getWardCode();
                wardDepartmentId = ward.getDepartmentId();
            }
        }
        ClinicalAccess.assertNurseWardScope(actor, resolvedWardId, wardCode, wardDepartmentId);
    }

    private Long requirePlacement(Long targetDepartmentId, Long wardId, Long bedId) {
        if (wardId != null) {
            WardEntity ward = wardRepository.selectById(wardId);
            if (ward == null) {
                throw new DomainExceptions.ResourceNotFoundException("病区不存在");
            }
            if (!"ACTIVE".equals(ward.getStatus())) {
                throw new DomainExceptions.StateConflictException("病区未启用");
            }
            if (!Objects.equals(ward.getDepartmentId(), targetDepartmentId)) {
                throw new DomainExceptions.StateConflictException("病区不属于拟收治科室");
            }
        }
        if (bedId == null) {
            return wardId;
        }
        BedEntity bed = bedRepository.selectById(bedId);
        if (bed == null) {
            throw new DomainExceptions.ResourceNotFoundException("床位不存在");
        }
        WardEntity bedWard = bed.getWardId() == null ? null : wardRepository.selectById(bed.getWardId());
        if (bedWard == null || !"ACTIVE".equals(bedWard.getStatus())
                || !Objects.equals(bedWard.getDepartmentId(), targetDepartmentId)) {
            throw new DomainExceptions.StateConflictException("床位所属病区不可用");
        }
        if (wardId != null && !Objects.equals(bed.getWardId(), wardId)) {
            throw new DomainExceptions.StateConflictException("床位不属于指定病区");
        }
        if (!"AVAILABLE".equals(bed.getStatus())) {
            throw new DomainExceptions.StateConflictException("床位不可用");
        }
        return wardId != null ? wardId : bed.getWardId();
    }

    private void requireActiveCareLevel(Long id) {
        if (id == null) {
            return;
        }
        CareLevelEntity level = careLevelMapper.selectById(id);
        if (level == null) {
            throw new DomainExceptions.ResourceNotFoundException("护理级别不存在");
        }
        if (!"ACTIVE".equals(level.getStatus())) {
            throw new DomainExceptions.StateConflictException("护理级别未启用");
        }
    }

    private void requireActiveRoomType(Long id) {
        if (id == null) {
            return;
        }
        RoomTypeEntity roomType = roomTypeMapper.selectById(id);
        if (roomType == null) {
            throw new DomainExceptions.ResourceNotFoundException("房型不存在");
        }
        if (!"ACTIVE".equals(roomType.getStatus())) {
            throw new DomainExceptions.StateConflictException("房型未启用");
        }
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
        if (identity.doctorId().equals(AdmissionRules.text(entity.getApplicantDoctorId()))) {
            return;
        }
        if (!(actor.hasRole(RoleCode.ATTENDING) || actor.hasRole(RoleCode.CHIEF))) {
            throw new DomainExceptions.AccessDeniedForResourceException("只有申请医生本人或同科室上级医生可以" + action);
        }
        try {
            staffPort.getDoctor(identity.doctorId(), AdmissionRules.text(entity.getApplicantDepartmentId()));
        } catch (DomainExceptions.ResourceNotFoundException | DomainExceptions.AccessDeniedForResourceException ex) {
            throw new DomainExceptions.AccessDeniedForResourceException("只有申请医生本人或同科室上级医生可以" + action);
        }
    }

    private void requireCanceller(AuthenticatedActor actor, InpatientApplicationEntity entity) {
        if (actor.hasRole(RoleCode.HEAD_NURSE)) {
            return;
        }
        requireApplicantOrSenior(actor, entity, "取消");
    }

    private void requireStatus(InpatientApplicationEntity entity, String expected, String message) {
        if (!expected.equals(entity.getStatus())) {
            throw new DomainExceptions.StateConflictException(message);
        }
    }

    private void requireExpectedStatus(InpatientApplicationEntity entity, String expectedStatus) {
        if (expectedStatus != null && !expectedStatus.isBlank() && !expectedStatus.trim().equals(entity.getStatus())) {
            throw new DomainExceptions.StateConflictException("申请状态与预期不一致");
        }
    }

    private void requireCurrentVersion(InpatientApplicationEntity entity, long version) {
        if (entity.getVersion() == null || entity.getVersion().longValue() != version) {
            throw DomainExceptions.ConcurrencyConflictException.versionConflict(PersistenceFailures.VERSION_CONFLICT_MESSAGE);
        }
    }

    private void requireOptionalVersion(InpatientApplicationEntity entity, Long version) {
        if (version != null) {
            requireCurrentVersion(entity, version);
        }
    }

    private InpatientApplicationEntity requireApplication(long id) {
        sqlSession.clearCache();
        InpatientApplicationEntity entity = applicationMapper.selectById(id);
        if (entity == null) {
            throw new DomainExceptions.ResourceNotFoundException("住院申请不存在");
        }
        return entity;
    }

    private void touch(InpatientApplicationEntity entity) {
        PersistenceFailures.update(() -> applicationMapper.updateById(entity), "住院申请更新冲突");
    }

    private AdmissionApplicationView reload(long id) {
        sqlSession.clearCache();
        InpatientApplicationEntity entity = applicationMapper.selectById(id);
        if (entity == null) {
            throw new DomainExceptions.ResourceNotFoundException("住院申请不存在");
        }
        return toView(entity);
    }

    private String reasonOf(ReasonCommand command) {
        if (command == null) {
            throw new DomainExceptions.ValidationException("原因不能为空");
        }
        return AdmissionRules.reason(command.reason());
    }

    private <T> T write(Supplier<T> action) {
        T result = transactionTemplate.execute(status -> action.get());
        if (result == null) {
            throw new IllegalStateException("写事务没有返回结果");
        }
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

    /** 批量补展示名称（患者/申请医生/拟收治科室/护理级别/房型）；解析失败保留 null，不阻断查询。 */
    private List<AdmissionApplicationView> toViews(List<InpatientApplicationEntity> rows) {
        DisplayNameResolver names = new DisplayNameResolver(staffPort, patientPort);
        Map<String, String> patients = names.patientNames(
                PatientAccessContext.PURPOSE_INPATIENT_APPLICATION,
                rows.stream().map(row -> new PatientPort.PatientBatchItem(
                        AdmissionRules.text(row.getPatientId()),
                        AdmissionRules.text(row.getSourceRegistrationId()),
                        null,
                        AdmissionRules.text(row.getId()))).toList());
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
        return rows.stream().map(entity -> new AdmissionApplicationView(
                AdmissionRules.text(entity.getId()),
                entity.getApplyNo(),
                AdmissionRules.text(entity.getPatientId()),
                AdmissionRules.text(entity.getSourceVisitId()),
                entity.getSourceType(),
                AdmissionRules.text(entity.getApplicantDoctorId()),
                AdmissionRules.text(entity.getApplicantDepartmentId()),
                AdmissionRules.text(entity.getTargetDepartmentId()),
                entity.getPreliminaryDiagnosisCode(),
                entity.getPreliminaryDiagnosisName(),
                entity.getAdmissionReason(),
                entity.getPriority(),
                AdmissionRules.text(entity.getExpectedCareLevelId()),
                AdmissionRules.text(entity.getPreferredRoomTypeId()),
                AdmissionRules.on(entity.getIsolationRequired()),
                entity.getIsolationType(),
                AdmissionRules.on(entity.getGreenChannel()),
                AdmissionRules.on(entity.getMissingInfoFlag()),
                entity.getSeverity(),
                entity.getInsuranceType(),
                AdmissionRules.on(entity.getInsuranceOverridden()),
                entity.getStatus(),
                AdmissionRules.text(entity.getCurrentEncounterId()),
                AdmissionRules.utc(entity.getSubmittedAt()),
                AdmissionRules.utc(entity.getAcceptedAt()),
                AdmissionRules.text(entity.getAcceptedBy()),
                entity.getRejectReason(),
                AdmissionRules.utc(entity.getRejectedAt()),
                entity.getCancelReason(),
                AdmissionRules.utc(entity.getCancelledAt()),
                AdmissionRules.text(entity.getSourceRegistrationId()),
                entity.getVersion() == null ? 0 : entity.getVersion(),
                AdmissionRules.utc(entity.getCreatedAt()),
                AdmissionRules.utc(entity.getUpdatedAt()),
                patients.get(AdmissionRules.text(entity.getPatientId())),
                doctors.get(AdmissionRules.text(entity.getApplicantDoctorId())),
                departments.get(AdmissionRules.text(entity.getTargetDepartmentId())),
                careLevels.get(entity.getExpectedCareLevelId()),
                roomTypes.get(entity.getPreferredRoomTypeId())
        )).toList();
    }

    private record PreparedCreate(long doctorId, InsuranceSnapshot insurance) {
    }
}
