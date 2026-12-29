package com.carelink.inpatient.application.nursing;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.carelink.inpatient.application.common.WardAccessGuard;
import com.carelink.inpatient.application.nursing.NursingModels.ExecutionTask;
import com.carelink.inpatient.application.nursing.NursingModels.NurseWorkload;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.application.port.StaffPort;
import com.carelink.inpatient.infrastructure.persistence.entity.ExecutionTaskEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.WardEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.ExecutionTaskMapper;
import com.carelink.inpatient.application.port.WardRepository;
import com.carelink.inpatient.infrastructure.security.ActorContext;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.carelink.inpatient.application.common.PageResult;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.ibatis.session.SqlSession;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Service
public class NursingQueryService {

    private final ExecutionTaskMapper taskMapper;
    private com.carelink.inpatient.application.port.InpatientEncounterRepository encounterRepository;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setEncounterRepository(
            com.carelink.inpatient.application.port.InpatientEncounterRepository encounterRepository) {
        this.encounterRepository = encounterRepository;
    }

    /**
     * 护理列表/工作量数据范围：授权病区命中或护士病区级读本地 ACTIVE 病区时为全病区
     * （encounterIds=null）；未命中回落责任患者 + 指派给本人的任务（assignedNurseId），
     * 两者皆无拒绝。普通护士不再因非责任患者被整页 403，护士长可看全病区未分派任务并派工。
     */
    private record WardScope(java.util.Set<Long> encounterIds, Long assignedNurseId) {
        static WardScope fullWard() {
            return new WardScope(null, null);
        }

        boolean full() {
            return encounterIds == null;
        }
    }

    private WardScope wardScopeOrDeny(AuthenticatedActor actor, WardEntity ward) {
        if (WardAccessGuard.canReadLocalWard(actor, ward)) {
            return WardScope.fullWard();
        }
        Long selfNurse = com.carelink.inpatient.application.emr.ClinicalAccess
                .resolveNurseId(actor, staffPort);
        java.util.Set<Long> responsible = java.util.Set.of();
        if (encounterRepository != null) {
            java.util.List<com.carelink.inpatient.infrastructure.persistence.entity.InpatientEncounterEntity> encounters =
                    encounterRepository.selectList(new LambdaQueryWrapper<
                            com.carelink.inpatient.infrastructure.persistence.entity.InpatientEncounterEntity>()
                            .eq(com.carelink.inpatient.infrastructure.persistence.entity.InpatientEncounterEntity::getWardId,
                                    ward.getId()));
            responsible = com.carelink.inpatient.application.emr.ClinicalAccess
                    .responsibleEncounterIds(actor, encounters, staffPort);
        }
        boolean hasAssigned = selfNurse != null && taskMapper.selectCount(
                new LambdaQueryWrapper<ExecutionTaskEntity>()
                        .eq(ExecutionTaskEntity::getWardId, ward.getId())
                        .eq(ExecutionTaskEntity::getAssignedNurseId, selfNurse)) > 0;
        if (responsible.isEmpty() && !hasAssigned) {
            throw new DomainExceptions.AccessDeniedForResourceException("无权访问该病区");
        }
        return new WardScope(responsible, selfNurse);
    }
    private final WardRepository wardRepository;
    private final NursingWorkloadService workload;
    private final StaffPort staffPort;
    private final ObjectMapper objectMapper;
    private final SqlSession sqlSession;
    private final Clock clock;
    private final TransactionTemplate transactionTemplate;

    public NursingQueryService(
            ExecutionTaskMapper taskMapper,
            WardRepository wardRepository,
            NursingWorkloadService workload,
            StaffPort staffPort,
            ObjectMapper objectMapper,
            SqlSession sqlSession,
            Clock clock,
            PlatformTransactionManager transactionManager
    ) {
        this.taskMapper = taskMapper;
        this.wardRepository = wardRepository;
        this.workload = workload;
        this.staffPort = staffPort;
        this.objectMapper = objectMapper;
        this.sqlSession = sqlSession;
        this.clock = clock;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
    }

    public PageResult<ExecutionTask> list(
            String wardId,
            String date,
            String shiftCode,
            String status,
            String nurseId,
            int page,
            int size
    ) {
        AuthenticatedActor actor = ActorContext.requireRole(
                RoleCode.NURSE, RoleCode.HEAD_NURSE, RoleCode.QC_OFFICER);
        long wardKey = NursingRules.parseId(wardId, "病区编号");
        LocalDate day = NursingRules.dateOrToday(date, clock);
        String shift = NursingRules.optionalOneOf(shiftCode, NursingRules.SHIFTS, "班次");
        String taskStatus = NursingRules.optionalOneOf(status, NursingRules.TASK_STATUSES, "任务状态");
        int pageNo = NursingRules.page(page);
        int pageSize = NursingRules.size(size);
        sqlSession.flushStatements();
        sqlSession.clearCache();
        WardEntity ward = WardAccessGuard.requireWard(wardRepository, wardKey);
        WardScope scope = wardScopeOrDeny(actor, ward);
        // 病区级读（wardIds 未下发）普通护士看全病区任务（只读，执行仍限指派/责任）；
        // wardIds 非空的授权普通护士仍只看本人任务。
        Long selfNurse = com.carelink.inpatient.application.emr.ClinicalAccess
                .isNurseWardReader(actor) ? null : selfOnlyNurseId(actor);
        // 回落范围已按责任∪指派收敛，不再叠加本人过滤，
        // 否则责任患者的未分派/他人任务与指派任务会被双重过滤掉。
        Long nurse = scope.full() && selfNurse != null
                ? selfNurse : NursingRules.optionalNurseFilter(nurseId);
        if (!scope.full() && selfNurse != null) {
            nurse = null;
        }
        // DB 分页：状态权重（逾期→待执行→执行中→已完成沉底）+ 计划时间升序
        // 全部下推 SQL 排序分页，不再全量载入内存排序截页。
        LocalDateTime nowUtc = LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
        Page<ExecutionTaskEntity> result = taskMapper.selectPage(
                new Page<>(pageNo, pageSize), taskQuery(wardKey, day, shift, taskStatus, nurse, nowUtc, scope));
        Map<Long, String> names = new HashMap<>();
        List<ExecutionTask> items = new ArrayList<>();
        for (ExecutionTaskEntity entity : result.getRecords()) {
            items.add(NursingViews.task(entity, nurseName(entity.getAssignedNurseId(), names), objectMapper));
        }
        return PageResult.of(items, pageNo, pageSize, result.getTotal());
    }

    public List<NurseWorkload> workload(String wardId, String date, String shiftCode) {
        AuthenticatedActor actor = ActorContext.requireRole(
                RoleCode.NURSE, RoleCode.HEAD_NURSE, RoleCode.QC_OFFICER);
        long wardKey = NursingRules.parseId(wardId, "病区编号");
        LocalDate day = NursingRules.dateOrToday(date, clock);
        String shift = NursingRules.optionalOneOf(shiftCode, NursingRules.SHIFTS, "班次");
        sqlSession.flushStatements();
        sqlSession.clearCache();
        WardEntity ward = WardAccessGuard.requireWard(wardRepository, wardKey);
        WardScope scope = wardScopeOrDeny(actor, ward);
        Long selfNurse = com.carelink.inpatient.application.emr.ClinicalAccess
                .isNurseWardReader(actor) ? null : selfOnlyNurseId(actor);
        if (!scope.full() && selfNurse == null
                && !com.carelink.inpatient.application.emr.ClinicalAccess.isHeadNurseWardManager(actor)) {
            // 授权病区受限的护士长回落责任范围时只看本人工作量；
            // wardIds 未下发的护士长走全病区（scope.full），工作量不再收窄。
            selfNurse = scope.assignedNurseId();
        }
        // GET 只读：内存聚合不锁行重算、不落库；落库统计由任务写路径 refreshBucket 维护。
        List<NurseWorkload> rows = workload.preview(wardKey, day, shift);
        List<NurseWorkload> named = workload.withNurseNames(rows);
        if (selfNurse == null) {
            return named;
        }
        String selfNurseId = Long.toString(selfNurse);
        return named.stream()
                .filter(row -> selfNurseId.equals(row.nurseId()))
                .toList();
    }

    private Long selfOnlyNurseId(AuthenticatedActor actor) {
        if (!actor.hasRole(RoleCode.NURSE) || actor.hasRole(RoleCode.HEAD_NURSE)) {
            return null;
        }
        StaffPort.NurseIdentity identity;
        try {
            identity = staffPort.getNurseByUser(actor.userId());
        } catch (RuntimeException ex) {
            throw new DomainExceptions.AccessDeniedForResourceException("当前账号没有可用的护士档案");
        }
        if (identity == null || identity.nurseId() == null || identity.nurseId().isBlank()) {
            throw new DomainExceptions.AccessDeniedForResourceException("当前账号没有可用的护士档案");
        }
        return NursingRules.nurseKey(identity.nurseId());
    }

    private static QueryWrapper<ExecutionTaskEntity> taskQuery(
            long wardId,
            LocalDate day,
            String shift,
            String status,
            Long nurseId,
            LocalDateTime nowUtc,
            WardScope scope
    ) {
        // 状态权重与 NursingRules.taskOrderWeight 同口径：逾期开放任务 0，
        // 待执行 1，执行中 2，其余（已完成等）3 沉底；再计划时间、编号升序。
        String nowText = nowUtc.format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
        QueryWrapper<ExecutionTaskEntity> query = new QueryWrapper<ExecutionTaskEntity>()
                .eq("ward_id", wardId)
                .ge("planned_at", NursingRules.windowStart(day))
                .lt("planned_at", NursingRules.windowEnd(day))
                .orderByAsc("CASE WHEN status IN ('PENDING','ASSIGNED','DELAYED','IN_PROGRESS')"
                        + " AND planned_at < '" + nowText + "' THEN 0"
                        + " WHEN status IN ('PENDING','ASSIGNED','DELAYED') THEN 1"
                        + " WHEN status = 'IN_PROGRESS' THEN 2 ELSE 3 END")
                .orderByAsc("(CASE WHEN planned_at IS NULL THEN 1 ELSE 0 END), planned_at, id");
        if (shift != null) {
            query.eq("shift_code", shift);
        }
        if (status != null) {
            query.eq("status", status);
        }
        if (nurseId != null) {
            query.eq("assigned_nurse_id", nurseId);
        }
        if (scope != null && !scope.full()) {
            // 回落范围：责任患者任务 ∪ 指派给本人的任务
            java.util.Set<Long> encounterIds = scope.encounterIds();
            Long assignedNurseId = scope.assignedNurseId();
            query.and(wrapper -> {
                boolean started = false;
                if (encounterIds != null && !encounterIds.isEmpty()) {
                    wrapper.in("encounter_id", encounterIds);
                    started = true;
                }
                if (assignedNurseId != null) {
                    if (started) {
                        wrapper.or();
                    }
                    wrapper.eq("assigned_nurse_id", assignedNurseId);
                    started = true;
                }
                if (!started) {
                    wrapper.eq("id", -1L);
                }
            });
        }
        return query;
    }

    private String nurseName(Long nurseId, Map<Long, String> names) {
        if (nurseId == null) {
            return null;
        }
        if (names.containsKey(nurseId)) {
            return names.get(nurseId);
        }
        String name = null;
        try {
            StaffPort.NurseBrief nurse = staffPort.getNurse(Long.toString(nurseId));
            if (nurse != null && nurse.nurseName() != null && !nurse.nurseName().isBlank()) {
                name = nurse.nurseName();
            }
        } catch (RuntimeException ex) {
            name = null;
        }
        names.put(nurseId, name);
        return name;
    }
}
