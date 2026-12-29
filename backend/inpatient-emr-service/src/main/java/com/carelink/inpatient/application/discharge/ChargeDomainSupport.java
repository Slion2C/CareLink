package com.carelink.inpatient.application.discharge;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.carelink.inpatient.application.discharge.DischargeModels.ChargeItem;
import com.carelink.inpatient.application.discharge.DischargeModels.GenerateChargeRequest;
import com.carelink.inpatient.application.emr.ClinicalAccess;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.idempotency.IdempotencyGuard;
import com.carelink.inpatient.application.port.BillingPort;
import com.carelink.inpatient.application.port.NotificationPort;
import com.carelink.inpatient.application.port.StaffPort;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientChargeItemEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientDischargeEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientEncounterEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.WardEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.BedAssignmentMapper;
import com.carelink.inpatient.application.port.BedRepository;
import com.carelink.inpatient.infrastructure.persistence.mapper.CareLevelAssessmentMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.CareLevelMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.ExecutionTaskMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientChargeItemMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientDischargeMapper;
import com.carelink.inpatient.application.port.InpatientEncounterRepository;
import com.carelink.inpatient.infrastructure.persistence.mapper.RoomMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.RoomTypeMapper;
import com.carelink.inpatient.application.port.WardRepository;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.ibatis.session.SqlSession;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;

@Component
public class ChargeDomainSupport {

    private static final DateTimeFormatter BATCH_DAY = DateTimeFormatter.BASIC_ISO_DATE;

    final InpatientEncounterRepository encounterRepository;
    final InpatientDischargeMapper dischargeMapper;
    final InpatientChargeItemMapper chargeMapper;
    final WardRepository wardRepository;
    final BedAssignmentMapper assignmentMapper;
    final BedRepository bedRepository;
    final RoomMapper roomMapper;
    final RoomTypeMapper roomTypeMapper;
    final CareLevelMapper careLevelMapper;
    final CareLevelAssessmentMapper careLevelAssessmentMapper;
    final ExecutionTaskMapper taskMapper;
    final BillingPort billingPort;
    final NotificationPort notificationPort;
    final StaffPort staffPort;
    final IdempotencyGuard idempotencyGuard;
    final ObjectMapper objectMapper;
    final SqlSession sqlSession;
    final Clock clock;
    final InsuranceSplitService insuranceSplit;
    final TransactionTemplate transactionTemplate;

    public ChargeDomainSupport(
            InpatientEncounterRepository encounterRepository,
            InpatientDischargeMapper dischargeMapper,
            InpatientChargeItemMapper chargeMapper,
            WardRepository wardRepository,
            BedAssignmentMapper assignmentMapper,
            BedRepository bedRepository,
            RoomMapper roomMapper,
            RoomTypeMapper roomTypeMapper,
            CareLevelMapper careLevelMapper,
            CareLevelAssessmentMapper careLevelAssessmentMapper,
            ExecutionTaskMapper taskMapper,
            BillingPort billingPort,
            NotificationPort notificationPort,
            StaffPort staffPort,
            IdempotencyGuard idempotencyGuard,
            ObjectMapper objectMapper,
            SqlSession sqlSession,
            Clock clock,
            InsuranceSplitService insuranceSplit,
            PlatformTransactionManager transactionManager
    ) {
        this.encounterRepository = encounterRepository;
        this.dischargeMapper = dischargeMapper;
        this.chargeMapper = chargeMapper;
        this.wardRepository = wardRepository;
        this.assignmentMapper = assignmentMapper;
        this.bedRepository = bedRepository;
        this.roomMapper = roomMapper;
        this.roomTypeMapper = roomTypeMapper;
        this.careLevelMapper = careLevelMapper;
        this.careLevelAssessmentMapper = careLevelAssessmentMapper;
        this.taskMapper = taskMapper;
        this.billingPort = billingPort;
        this.notificationPort = notificationPort;
        this.staffPort = staffPort;
        this.idempotencyGuard = idempotencyGuard;
        this.objectMapper = objectMapper;
        this.sqlSession = sqlSession;
        this.clock = clock;
        this.insuranceSplit = insuranceSplit;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
    }

    InpatientEncounterEntity requireEncounter(String encounterId) {
        long id = parse(encounterId, "住院编号");
        InpatientEncounterEntity encounter = encounterRepository.selectById(id);
        if (encounter == null) {
            throw new DomainExceptions.ResourceNotFoundException("住院记录不存在");
        }
        return encounter;
    }

    InpatientEncounterEntity requireInHospital(String encounterId) {
        InpatientEncounterEntity encounter = requireEncounter(encounterId);
        if (!DischargeRules.inHospital(encounter.getStatus())) {
            throw new DomainExceptions.StateConflictException("只有在院患者可以办理费用");
        }
        return encounter;
    }

    void lockWard(long wardId) {
        wardRepository.selectOne(new LambdaQueryWrapper<WardEntity>()
                .eq(WardEntity::getId, wardId)
                .last("FOR UPDATE"));
    }

    <T> T callBilling(java.util.function.Supplier<T> call) {
        try {
            return call.get();
        } catch (com.carelink.inpatient.domain.exception.InpatientException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            throw new DomainExceptions.ExternalServiceException("公共缴费服务不可用", ex);
        }
    }

    InpatientEncounterEntity lockEncounter(long encounterId) {
        InpatientEncounterEntity encounter = encounterRepository.selectOne(new LambdaQueryWrapper<InpatientEncounterEntity>()
                .eq(InpatientEncounterEntity::getId, encounterId)
                .last("FOR UPDATE"));
        if (encounter == null) {
            throw new DomainExceptions.ResourceNotFoundException("住院记录不存在");
        }
        return encounter;
    }

    InpatientDischargeEntity lockDischarge(long encounterId) {
        return dischargeMapper.selectOne(new LambdaQueryWrapper<InpatientDischargeEntity>()
                .eq(InpatientDischargeEntity::getEncounterId, encounterId)
                .last("FOR UPDATE"));
    }

    InpatientDischargeEntity findDischarge(long encounterId) {
        return dischargeMapper.selectOne(new LambdaQueryWrapper<InpatientDischargeEntity>()
                .eq(InpatientDischargeEntity::getEncounterId, encounterId)
                .last("LIMIT 1"));
    }

    InpatientChargeItemEntity lockCharge(String chargeId) {
        InpatientChargeItemEntity row = chargeMapper.selectByIdForUpdate(parse(chargeId, "费用编号"));
        if (row == null) {
            throw new DomainExceptions.ResourceNotFoundException("费用项不存在");
        }
        return row;
    }

    void assertWard(AuthenticatedActor actor, InpatientEncounterEntity encounter) {
        WardEntity ward = encounter.getWardId() == null ? null : wardRepository.selectById(encounter.getWardId());
        String wardCode = ward == null ? null : ward.getWardCode();
        ClinicalAccess.assertWardOrResponsible(
                actor, encounter, wardCode, staffPort, "无权访问该病区的住院费用");
    }

    /** 费用只读入口（列表/账户）：护士病区级读放行，写入口仍走 assertWard。 */
    void assertWardRead(AuthenticatedActor actor, InpatientEncounterEntity encounter) {
        WardEntity ward = encounter.getWardId() == null ? null : wardRepository.selectById(encounter.getWardId());
        String wardCode = ward == null ? null : ward.getWardCode();
        ClinicalAccess.assertWardReadOrResponsible(
                actor, encounter, wardCode, staffPort, "无权访问该病区的住院费用");
    }

    void requireChargeMutable(InpatientEncounterEntity encounter, String action) {
        if (!DischargeRules.inHospital(encounter.getStatus())) {
            throw new DomainExceptions.StateConflictException(
                    "患者已出院，结算明细只读，不能" + action + "费用");
        }
    }

    void touch(InpatientChargeItemEntity row) {
        if (chargeMapper.updateById(row) != 1) {
            throw DomainExceptions.ConcurrencyConflictException.versionConflict("费用版本已变化");
        }
    }

    void touch(InpatientDischargeEntity row) {
        if (dischargeMapper.updateById(row) != 1) {
            throw DomainExceptions.ConcurrencyConflictException.versionConflict("出院流程版本已变化");
        }
    }

    ChargeItem toItem(InpatientChargeItemEntity row, String insuranceType) {
        // 存量拆分列为空时即时补算，保证旧数据展示与汇总口径一致（不写库）。
        InsuranceSplitService.Resolved resolved = insuranceSplit.resolve(row, insuranceType);
        InsuranceSplitService.Split split = resolved.split();
        return new ChargeItem(
                text(row.getId()),
                text(row.getEncounterId()),
                row.getChargeKey(),
                row.getSourceType(),
                text(row.getSourceId()),
                row.getItemCode(),
                row.getItemName(),
                row.getQuantity(),
                row.getUnit(),
                row.getUnitPrice(),
                row.getAmount(),
                row.getChargeDate(),
                row.getStatus(),
                row.getSettlementNo(),
                row.getPayOrderNo(),
                row.getVoidReason(),
                split.selfPayFlag(),
                split.reimbursableFlag(),
                row.getVersion(),
                resolved.category().name(),
                resolved.category().label(),
                split.selfPayAmount(),
                split.reimbursableAmount(),
                insuranceType,
                split.splitStatus(),
                split.splitRuleSource()
        );
    }

    String nextBatchNo() {
        String day = LocalDate.now(clock.withZone(DischargeRules.BUSINESS_ZONE)).format(BATCH_DAY);
        return "SET" + day + IdWorker.getIdStr();
    }

    LocalDateTime now() {
        return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
    }

    long actorId(AuthenticatedActor actor) {
        try {
            return Long.parseLong(actor.userId());
        } catch (NumberFormatException ex) {
            throw new DomainExceptions.ValidationException("操作者编号必须为数字");
        }
    }

    Long actorIdOrNull(AuthenticatedActor actor) {
        try {
            return Long.parseLong(actor.userId());
        } catch (RuntimeException ex) {
            return null;
        }
    }

    List<Long> parseIds(List<String> chargeIds) {
        if (chargeIds == null || chargeIds.isEmpty()) {
            return List.of();
        }
        List<Long> ids = new ArrayList<>();
        for (String chargeId : chargeIds) {
            ids.add(parse(chargeId, "费用编号"));
        }
        return ids;
    }

    long parse(String value, String label) {
        if (value == null || value.isBlank()) {
            throw new DomainExceptions.ValidationException(label + "不能为空");
        }
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException ex) {
            throw new DomainExceptions.ValidationException(label + "必须为数字");
        }
    }

    String json(Object body) {
        try {
            return objectMapper.writeValueAsString(body);
        } catch (JsonProcessingException ex) {
            throw new DomainExceptions.ValidationException("请求体无法序列化");
        }
    }

    static String text(Long id) {
        return id == null ? null : Long.toString(id);
    }
}
