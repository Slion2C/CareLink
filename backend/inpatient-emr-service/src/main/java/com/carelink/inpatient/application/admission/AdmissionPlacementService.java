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
import com.carelink.inpatient.infrastructure.persistence.mapper.BedMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientApplicationMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientEncounterMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.WardMapper;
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
    private final InpatientEncounterMapper encounterMapper;
    private final WardMapper wardMapper;
    private final BedMapper bedMapper;
    private final BedAllocationService bedAllocationService;
    private final DoctorAssignmentService doctorAssignmentService;
    private final IdempotencyGuard idempotencyGuard;
    private final ObjectMapper objectMapper;
    private final SqlSession sqlSession;
    private final TransactionTemplate transactionTemplate;

    public AdmissionPlacementService(
            InpatientApplicationMapper applicationMapper,
            InpatientEncounterMapper encounterMapper,
            WardMapper wardMapper,
            BedMapper bedMapper,
            BedAllocationService bedAllocationService,
            DoctorAssignmentService doctorAssignmentService,
            IdempotencyGuard idempotencyGuard,
            ObjectMapper objectMapper,
            SqlSession sqlSession,
            PlatformTransactionManager transactionManager
    ) {
        this.applicationMapper = applicationMapper;
        this.encounterMapper = encounterMapper;
        this.wardMapper = wardMapper;
        this.bedMapper = bedMapper;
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
        PlacementRecommendation result = transactionTemplate.execute(status -> {
            // 事务内行锁申请并复核 SUBMITTED，避免与并发 accept/cancel 产生过期推荐快照
            sqlSession.clearCache();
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
            // 重复住院拦截：患者已在院时接收弹窗打开即明确提示，不再生成安置推荐
            ActiveEncounterGuard.requireNoActiveEncounter(
                    encounterMapper, wardMapper, bedMapper, application.getPatientId(), null);
            BedRecommendation bed = bedAllocationService.recommendForApplication(
                    application, request.roomTypePreferenceId(), request.preferCostEfficient());
            DoctorAssignmentService.ApplicationRecommendation doctor =
                    doctorAssignmentService.recommendForApplication(
                            application, request.specialtyCode(), request.includeWorkload());
            boolean bedFull = bed.candidates() == null || bed.candidates().isEmpty();
            TemporaryBedOptions options = bedFull
                    ? bedAllocationService.temporaryBedOptions(application.getTargetDepartmentId())
                    : new TemporaryBedOptions(false, false);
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
        });
        if (result == null) {
            throw new IllegalStateException("安置推荐事务没有返回结果");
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
}
