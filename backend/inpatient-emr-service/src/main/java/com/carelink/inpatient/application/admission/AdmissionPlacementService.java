package com.carelink.inpatient.application.admission;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.carelink.inpatient.application.admission.AdmissionModels.PlacementRecommendation;
import com.carelink.inpatient.application.admission.AdmissionModels.PlacementRecommendationRequest;
import com.carelink.inpatient.application.admission.AdmissionModels.TemporaryBedOptions;
import com.carelink.inpatient.application.bed.BedAllocationService;
import com.carelink.inpatient.application.bed.BedModels.BedRecommendation;
import com.carelink.inpatient.application.doctor.DoctorAssignmentService;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.idempotency.IdempotencyGuard;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientApplicationEntity;
import com.carelink.inpatient.application.port.BedRepository;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientApplicationMapper;
import com.carelink.inpatient.application.port.InpatientEncounterRepository;
import com.carelink.inpatient.application.port.WardRepository;
import com.carelink.inpatient.infrastructure.security.ActorContext;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.ibatis.session.SqlSession;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 申请级安置推荐（Phase 1 Issue #20）：对 SUBMITTED 申请同时生成床位与医生推荐快照。
 * 只写 ai_recommendation(application_id, encounter_id=null)，不占用床位、不写医生指派、不改变申请业务状态。
 */
@Service
public class AdmissionPlacementService {

    private final InpatientApplicationMapper applicationMapper;
    private final InpatientEncounterRepository encounterRepository;
    private final WardRepository wardRepository;
    private final BedRepository bedRepository;
    private final BedAllocationService bedAllocationService;
    private final DoctorAssignmentService doctorAssignmentService;
    private final IdempotencyGuard idempotencyGuard;
    private final ObjectMapper objectMapper;
    private final SqlSession sqlSession;
    private final TransactionTemplate transactionTemplate;

    public AdmissionPlacementService(
            InpatientApplicationMapper applicationMapper,
            InpatientEncounterRepository encounterRepository,
            WardRepository wardRepository,
            BedRepository bedRepository,
            BedAllocationService bedAllocationService,
            DoctorAssignmentService doctorAssignmentService,
            IdempotencyGuard idempotencyGuard,
            ObjectMapper objectMapper,
            SqlSession sqlSession,
            PlatformTransactionManager transactionManager
    ) {
        this.applicationMapper = applicationMapper;
        this.encounterRepository = encounterRepository;
        this.wardRepository = wardRepository;
        this.bedRepository = bedRepository;
        this.bedAllocationService = bedAllocationService;
        this.doctorAssignmentService = doctorAssignmentService;
        this.idempotencyGuard = idempotencyGuard;
        this.objectMapper = objectMapper;
        this.sqlSession = sqlSession;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
    }

    public PlacementRecommendation recommend(
            String applicationId,
            String idempotencyKey,
            PlacementRecommendationRequest command
    ) {
        AuthenticatedActor actor = ActorContext.requireRole(RoleCode.HEAD_NURSE, RoleCode.CHIEF);
        long id = AdmissionRules.requiredId(applicationId, "申请单编号");
        PlacementRecommendationRequest safe = command == null
                ? new PlacementRecommendationRequest(null, null, null, null)
                : command;
        AdmissionRules.optionalId(safe.roomTypePreferenceId(), "房型编号");
        AdmissionRules.limit(safe.specialtyCode(), 64, "专科编码");
        if (idempotencyKey != null && !idempotencyKey.isBlank()) {
            return idempotencyGuard.execute(actor.userId(), "A-08:" + id, idempotencyKey,
                    canonical(safe), () -> recommendInternal(id, safe));
        }
        return recommendInternal(id, safe);
    }

    private PlacementRecommendation recommendInternal(long applicationId, PlacementRecommendationRequest request) {
        // 事务内 Feign 清零：短事务1 锁申请行复核 SUBMITTED + 无在院并快照申请字段；
        // 床/医生推荐（远程评分/AI 重排，自身落快照走独立短事务）在事务外执行；
        // 短事务2 重新锁行复核，状态变化则拒绝返回过期推荐（已落推荐快照随过期失效，
        // 且接收时按申请状态拦截，不会被采纳）。
        InpatientApplicationEntity application = transactionTemplate.execute(status -> {
            sqlSession.clearCache();
            InpatientApplicationEntity locked = lockSubmittedApplication(applicationId);
            ActiveEncounterGuard.requireNoActiveEncounter(
                    encounterRepository, wardRepository, bedRepository, locked.getPatientId(), null);
            return locked;
        });
        BedRecommendation bed = bedAllocationService.recommendForApplication(
                application, request.roomTypePreferenceId(), request.preferCostEfficient());
        DoctorAssignmentService.ApplicationRecommendation doctor =
                doctorAssignmentService.recommendForApplication(
                        application, request.specialtyCode(), request.includeWorkload());
        boolean bedFull = bed.candidates() == null || bed.candidates().isEmpty();
        TemporaryBedOptions options = bedFull
                ? bedAllocationService.temporaryBedOptions(application.getTargetDepartmentId())
                : new TemporaryBedOptions(false, false);
        transactionTemplate.executeWithoutResult(status -> {
            sqlSession.clearCache();
            InpatientApplicationEntity locked = lockSubmittedApplication(applicationId);
            ActiveEncounterGuard.requireNoActiveEncounter(
                    encounterRepository, wardRepository, bedRepository, locked.getPatientId(), null);
        });
        String engine = "HYBRID".equalsIgnoreCase(doctor.engine()) ? "HYBRID" : "RULE";
        return new PlacementRecommendation(
                AdmissionRules.text(application.getId()),
                bed.recommendationId(),
                doctor.recommendation().recommendationId(),
                engine,
                bed.candidates(),
                doctor.recommendation().candidates(),
                bedFull,
                options,
                bed.expiresAt(),
                bed.generatedAt(),
                doctor.residentRecommendation() == null
                        ? null : doctor.residentRecommendation().recommendationId(),
                doctor.residentRecommendation() == null
                        ? java.util.List.of() : doctor.residentRecommendation().candidates()
        );
    }

    private InpatientApplicationEntity lockSubmittedApplication(long applicationId) {
        InpatientApplicationEntity application = applicationMapper.selectOne(
                new LambdaQueryWrapper<InpatientApplicationEntity>()
                        .eq(InpatientApplicationEntity::getId, applicationId)
                        .last("FOR UPDATE"));
        if (application == null) {
            throw new DomainExceptions.ResourceNotFoundException("住院申请不存在");
        }
        if (!"SUBMITTED".equals(application.getStatus())) {
            throw new DomainExceptions.StateConflictException("只有已提交的申请可以生成安置推荐");
        }
        return application;
    }

    private String canonical(Object body) {
        try {
            return objectMapper.writeValueAsString(body);
        } catch (JsonProcessingException ex) {
            throw new DomainExceptions.ValidationException("请求体无法序列化");
        }
    }
}
