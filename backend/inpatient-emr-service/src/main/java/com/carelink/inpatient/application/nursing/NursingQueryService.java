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

    /** 病区未命中回落责任护士：返回本人责任住院编号集合，无责任关系拒绝。 */
    private java.util.Set<Long> responsibleOrDeny(AuthenticatedActor actor, WardEntity ward) {
        if (WardAccessGuard.canAccessWard(actor, ward)) {
            return null;
        }
        if (encounterRepository != null) {
            java.util.List<com.carelink.inpatient.infrastructure.persistence.entity.InpatientEncounterEntity> encounters =
                    encounterRepository.selectList(new LambdaQueryWrapper<
                            com.carelink.inpatient.infrastructure.persistence.entity.InpatientEncounterEntity>()
                            .eq(com.carelink.inpatient.infrastructure.persistence.entity.InpatientEncounterEntity::getWardId,
                                    ward.getId()));
            java.util.Set<Long> responsible = com.carelink.inpatient.application.emr.ClinicalAccess
                    .responsibleEncounterIds(actor, encounters, staffPort);
            if (!responsible.isEmpty()) {
                return responsible;
            }
        }
        throw new DomainExceptions.AccessDeniedForResourceException("无权访问该病区");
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
        java.util.Set<Long> responsible = responsibleOrDeny(actor, ward);
        Long selfNurse = selfOnlyNurseId(actor);
        Long nurse = selfNurse != null ? selfNurse : NursingRules.optionalNurseFilter(nurseId);
        // DB 分页：状态权重（逾期→待执行→执行中→已完成沉底）+ 计划时间升序
        // 全部下推 SQL 排序分页，不再全量载入内存排序截页。
        LocalDateTime nowUtc = LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
        Page<ExecutionTaskEntity> result = taskMapper.selectPage(
                new Page<>(pageNo, pageSize), taskQuery(wardKey, day, shift, taskStatus, nurse, nowUtc, responsible));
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
        java.util.Set<Long> responsible = responsibleOrDeny(actor, ward);
        Long selfNurse = selfOnlyNurseId(actor);
        if (responsible != null && selfNurse == null) {
            // 责任回落的护士长只看本人工作量
            Long resolved = com.carelink.inpatient.application.emr.ClinicalAccess
                    .resolveNurseId(actor, staffPort);
            selfNurse = resolved;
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
            java.util.Set<Long> encounterIds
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
        if (encounterIds != null) {
            query.in("encounter_id", encounterIds);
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
