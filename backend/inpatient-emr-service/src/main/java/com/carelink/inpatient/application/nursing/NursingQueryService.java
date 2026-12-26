package com.carelink.inpatient.application.nursing;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.carelink.inpatient.application.nursing.NursingModels.ExecutionTask;
import com.carelink.inpatient.application.nursing.NursingModels.NurseWorkload;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.integration.port.StaffPort;
import com.carelink.inpatient.infrastructure.persistence.entity.ExecutionTaskEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.WardEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.ExecutionTaskMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.WardMapper;
import com.carelink.inpatient.infrastructure.security.ActorContext;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.carelink.inpatient.interfaces.rest.PageResult;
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
    private final WardMapper wardMapper;
    private final NursingWorkloadService workload;
    private final StaffPort staffPort;
    private final ObjectMapper objectMapper;
    private final SqlSession sqlSession;
    private final Clock clock;
    private final TransactionTemplate transactionTemplate;

    public NursingQueryService(
            ExecutionTaskMapper taskMapper,
            WardMapper wardMapper,
            NursingWorkloadService workload,
            StaffPort staffPort,
            ObjectMapper objectMapper,
            SqlSession sqlSession,
            Clock clock,
            PlatformTransactionManager transactionManager
    ) {
        this.taskMapper = taskMapper;
        this.wardMapper = wardMapper;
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
        WardEntity ward = requireWard(wardKey);
        assertWard(actor, ward);
        Long selfNurse = selfOnlyNurseId(actor);
        Long nurse = selfNurse != null ? selfNurse : NursingRules.optionalNurseFilter(nurseId);
        // 后端排序为准：状态权重（逾期→待执行→执行中→已完成沉底）+ 计划时间升序，
        // 再分页截取，保证第一页先看到待执行/逾期，已完成不占满首页。
        List<ExecutionTaskEntity> matched = new ArrayList<>(
                taskMapper.selectList(taskQuery(wardKey, day, shift, taskStatus, nurse)));
        matched.sort(NursingRules.taskOrder(LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC)));
        int from = (pageNo - 1) * pageSize;
        List<ExecutionTaskEntity> pageRows = from >= matched.size()
                ? List.of()
                : matched.subList(from, Math.min(from + pageSize, matched.size()));
        Map<Long, String> names = new HashMap<>();
        List<ExecutionTask> items = new ArrayList<>();
        for (ExecutionTaskEntity entity : pageRows) {
            items.add(NursingViews.task(entity, nurseName(entity.getAssignedNurseId(), names), objectMapper));
        }
        return PageResult.of(items, pageNo, pageSize, matched.size());
    }

    public List<NurseWorkload> workload(String wardId, String date, String shiftCode) {
        AuthenticatedActor actor = ActorContext.requireRole(
                RoleCode.NURSE, RoleCode.HEAD_NURSE, RoleCode.QC_OFFICER);
        long wardKey = NursingRules.parseId(wardId, "病区编号");
        LocalDate day = NursingRules.dateOrToday(date, clock);
        String shift = NursingRules.optionalOneOf(shiftCode, NursingRules.SHIFTS, "班次");
        sqlSession.flushStatements();
        sqlSession.clearCache();
        WardEntity ward = requireWard(wardKey);
        assertWard(actor, ward);
        Long selfNurse = selfOnlyNurseId(actor);
        Long actorId = NursingRules.actorId(actor);
        List<NurseWorkload> rows = transactionTemplate.execute(status -> workload.recompute(wardKey, day, shift, actorId));
        if (rows == null) {
            throw new IllegalStateException("工作量统计没有返回结果");
        }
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

    private static LambdaQueryWrapper<ExecutionTaskEntity> taskQuery(
            long wardId,
            LocalDate day,
            String shift,
            String status,
            Long nurseId
    ) {
        LambdaQueryWrapper<ExecutionTaskEntity> query = new LambdaQueryWrapper<ExecutionTaskEntity>()
                .eq(ExecutionTaskEntity::getWardId, wardId)
                .ge(ExecutionTaskEntity::getPlannedAt, NursingRules.windowStart(day))
                .lt(ExecutionTaskEntity::getPlannedAt, NursingRules.windowEnd(day))
                .orderByAsc(ExecutionTaskEntity::getPlannedAt)
                .orderByAsc(ExecutionTaskEntity::getId);
        if (shift != null) {
            query.eq(ExecutionTaskEntity::getShiftCode, shift);
        }
        if (status != null) {
            query.eq(ExecutionTaskEntity::getStatus, status);
        }
        if (nurseId != null) {
            query.eq(ExecutionTaskEntity::getAssignedNurseId, nurseId);
        }
        return query;
    }

    private WardEntity requireWard(long wardId) {
        WardEntity ward = wardMapper.selectById(wardId);
        if (ward == null) {
            throw new DomainExceptions.ResourceNotFoundException("病区不存在");
        }
        return ward;
    }

    private static void assertWard(AuthenticatedActor actor, WardEntity ward) {
        String id = Long.toString(ward.getId());
        if (!actor.canAccessWard(id) && !actor.canAccessWard(ward.getWardCode())) {
            throw new DomainExceptions.AccessDeniedForResourceException("无权访问该病区");
        }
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
