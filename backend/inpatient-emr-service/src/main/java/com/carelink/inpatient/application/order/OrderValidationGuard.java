package com.carelink.inpatient.application.order;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.carelink.inpatient.application.ai.OrderDraftTextParser;
import com.carelink.inpatient.application.allergy.LocalAllergyLookup;
import com.carelink.inpatient.application.common.ConfigJson;
import com.carelink.inpatient.application.emr.ClinicalAccess;
import com.carelink.inpatient.application.order.OrderFrequencyPlanner.Slot;
import com.carelink.inpatient.application.order.OrderModels.OrderCreateRequest;
import com.carelink.inpatient.application.order.OrderModels.OrderItemInput;
import com.carelink.inpatient.application.order.OrderModels.ReasonRequest;
import com.carelink.inpatient.application.order.OrderViews.PreparedItem;
import com.carelink.inpatient.application.order.OrderViews.PreparedOrder;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.application.port.PatientPort;
import com.carelink.inpatient.application.port.PatientPort.AllergyProfile;
import com.carelink.inpatient.application.port.StaffPort;
import com.carelink.inpatient.infrastructure.persistence.entity.DoctorAssignmentEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientChargeItemEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientEncounterEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientOrderEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.OrderItemEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.WardEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.DoctorAssignmentMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientChargeItemMapper;
import com.carelink.inpatient.application.port.WardRepository;
import com.carelink.inpatient.infrastructure.security.ActorContext;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

@Component
public class OrderValidationGuard {

    private static final Logger log = LoggerFactory.getLogger(OrderValidationGuard.class);
    private final OrderAllergyChecker allergyChecker;
    private final InpatientChargeItemMapper chargeMapper;
    final ObjectMapper objectMapper;
    private final WardRepository wardRepository;
    private final DoctorAssignmentMapper doctorAssignmentMapper;
    final StaffPort staffPort;

    /** 事务内过敏复检走本地档案（见 LocalAllergyLookup#recheck）；手工构造的测试可为空，回退预检结论。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private LocalAllergyLookup localAllergies;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.carelink.inpatient.infrastructure.persistence.mapper.ExecutionTaskMapper taskMapper;

    public OrderValidationGuard(
            PatientPort patientPort,
            InpatientChargeItemMapper chargeMapper,
            ObjectMapper objectMapper,
            WardRepository wardRepository,
            DoctorAssignmentMapper doctorAssignmentMapper,
            StaffPort staffPort
    ) {
        this.allergyChecker = new OrderAllergyChecker(patientPort, () -> localAllergies);
        this.chargeMapper = chargeMapper;
        this.objectMapper = objectMapper;
        this.wardRepository = wardRepository;
        this.doctorAssignmentMapper = doctorAssignmentMapper;
        this.staffPort = staffPort;
    }

    static void assertVerifyableItems(List<OrderItemEntity> items) {
        java.util.Map<String, List<OrderItemEntity>> byName = new HashMap<>();
        for (OrderItemEntity item : items) {
            if (item.getItemName() == null || OrderRules.CANCELLED.equals(item.getStatus())) {
                continue;
            }
            String key = OrderDraftTextParser.normalizeItemName(item.getItemName());
            if (!key.isEmpty()) {
                byName.computeIfAbsent(key, k -> new ArrayList<>()).add(item);
            }
        }
        for (List<OrderItemEntity> group : byName.values()) {
            if (group.size() > 1 && group.stream().anyMatch(item ->
                    item.getUnitPrice() == null || item.getUnitPrice().signum() <= 0)) {
                throw new DomainExceptions.StateConflictException(
                        "医嘱含零价重复明细（" + group.get(0).getItemName()
                                + "），请驳回后删除重复草稿再校对，避免重复计费");
            }
        }
    }

    /** 事务外远程预检，返回过敏档案（无药品明细返回 null）供事务内本地复检回退使用。 */
    AllergyProfile assertAllergy(
            InpatientEncounterEntity encounter,
            InpatientOrderEntity order,
            List<OrderItemEntity> items,
            String confirmationReason
    ) {
        return allergyChecker.assertAllergy(encounter, order, items, confirmationReason);
    }

    /** 事务内本地复检：本地档案最新事实优先，无档案回退预检结论（不在事务内调远程 Port）。 */
    void assertAllergyLocal(
            InpatientEncounterEntity encounter,
            InpatientOrderEntity order,
            List<OrderItemEntity> items,
            String confirmationReason,
            AllergyProfile prechecked
    ) {
        allergyChecker.assertAllergyLocal(encounter, order, items, confirmationReason, prechecked);
    }

    PreparedOrder prepare(OrderCreateRequest command) {
        return new PreparedOrder(
                OrderRules.oneOf(command.orderType(), OrderRules.ORDER_TYPES, "医嘱类型"),
                OrderRules.oneOf(command.source(), OrderRules.SOURCES, "医嘱来源"),
                OrderRules.optionalId(command.relatedIntentId(), "来源意图编号"),
                command.startTime(),
                OrderRules.flag(command.debtBypassFlag()),
                OrderRules.flag(command.isVerbal()),
                Boolean.TRUE.equals(command.dryRun())
        );
    }

    List<PreparedItem> prepareItems(OrderCreateRequest command, PreparedOrder prepared) {
        if (command.items() == null || command.items().isEmpty()) {
            throw new DomainExceptions.ValidationException("医嘱明细不能为空");
        }
        List<PreparedItem> items = new ArrayList<>();
        for (OrderItemInput input : command.items()) {
            if (input == null) {
                throw new DomainExceptions.ValidationException("医嘱明细不能为空");
            }
            String detailJson = detailJson(input);
            List<Slot> slots = OrderFrequencyPlanner.split(
                    prepared.orderType(),
                    prepared.startTime(),
                    input.frequencyCode(),
                    input.durationDays()
            );
            items.add(PreparedItem.from(input, detailJson, ConfigJson.read(objectMapper, detailJson), slots, prepared.orderType()));
        }
        return List.copyOf(items);
    }

    String detailJson(OrderItemInput item) {
        boolean hasDetail = item.detail() != null && !item.detail().isNull();
        if (!hasDetail && item.sortNo() == null) {
            return null;
        }
        ObjectNode node = objectMapper.createObjectNode();
        if (hasDetail && item.detail().isObject()) {
            item.detail().fields().forEachRemaining(entry -> node.set(entry.getKey(), entry.getValue()));
        } else if (hasDetail) {
            node.set("detail", item.detail());
        }
        if (item.sortNo() != null) {
            node.put("sortNo", item.sortNo());
        }
        return ConfigJson.write(objectMapper, node);
    }

    void assertAuthorOrSenior(AuthenticatedActor actor, InpatientOrderEntity order, StaffPort.DoctorBrief doctor) {
        if (Objects.equals(order.getDoctorId(), Long.valueOf(doctor.doctorId()))) {
            return;
        }
        if (actor.hasRole(RoleCode.ATTENDING) || actor.hasRole(RoleCode.CHIEF)) {
            return;
        }
        throw new DomainExceptions.AccessDeniedForResourceException("只有开立医生本人或同科室主治、主任可以操作该医嘱");
    }

    static void assertStatus(InpatientOrderEntity order, String expected, String message) {
        if (!expected.equals(order.getStatus())) {
            throw new DomainExceptions.StateConflictException(message);
        }
    }

    static void assertStoppable(InpatientOrderEntity order) {
        if (!OrderRules.LONG.equals(order.getOrderType()) || !OrderRules.ACTIVE.equals(order.getStatus())) {
            throw new DomainExceptions.StateConflictException("只有执行中的长期医嘱可以停止");
        }
    }

    static void assertCancellable(InpatientOrderEntity order) {
        if (!OrderRules.CANCELLABLE.contains(order.getStatus())) {
            throw new DomainExceptions.StateConflictException("当前状态不能取消医嘱");
        }
    }

    static void assertRejectable(InpatientOrderEntity order, ReasonRequest command) {
        if (command.expectedStatus() != null && !command.expectedStatus().isBlank()
                && !command.expectedStatus().equals(order.getStatus())) {
            throw new DomainExceptions.StateConflictException("医嘱状态已变化");
        }
        assertStatus(order, OrderRules.PENDING_VERIFY, "只有待校对医嘱可以驳回");
        OrderRules.optionalMatch(order.getVersion(), command.version());
    }

    void assertNurseWardScope(AuthenticatedActor actor, InpatientEncounterEntity encounter) {
        assertNurseWardScope(actor, encounter, ClinicalAccess.resolveNurseId(actor, staffPort));
    }

    /**
     * 医嘱校对/驳回/皮试护士写范围：授权病区/科室命中放行；未命中时责任护士、
     * 指派任务护士、或 wardIds 未下发的护士长管理本地 ACTIVE 病区任一放行。
     * 普通非责任非指派护士仍拒绝，不放大到全院。
     */
    void assertNurseWardScope(AuthenticatedActor actor, InpatientEncounterEntity encounter, Long nurseId) {
        if (nurseId != null && nurseId.equals(encounter.getPrimaryNurseId())) {
            return;
        }
        if (nurseId != null && taskMapper != null && encounter.getId() != null) {
            Long assigned = taskMapper.selectCount(new LambdaQueryWrapper<
                    com.carelink.inpatient.infrastructure.persistence.entity.ExecutionTaskEntity>()
                    .eq(com.carelink.inpatient.infrastructure.persistence.entity.ExecutionTaskEntity::getEncounterId,
                            encounter.getId())
                    .eq(com.carelink.inpatient.infrastructure.persistence.entity.ExecutionTaskEntity::getAssignedNurseId,
                            nurseId));
            if (assigned != null && assigned > 0) {
                return;
            }
        }
        String wardCode = null;
        Long wardDepartmentId = encounter.getAdmittingDepartmentId();
        boolean localActiveWard = false;
        if (encounter.getWardId() != null && wardRepository != null) {
            WardEntity ward = wardRepository.selectById(encounter.getWardId());
            if (ward != null) {
                wardCode = ward.getWardCode();
                wardDepartmentId = ward.getDepartmentId();
                localActiveWard = "ACTIVE".equals(ward.getStatus());
            }
        }
        ClinicalAccess.assertNurseWardScope(actor, encounter.getWardId(), wardCode, wardDepartmentId,
                localActiveWard);
    }

    void assertDoctorOrderScope(
            AuthenticatedActor actor, InpatientEncounterEntity encounter, StaffPort.DoctorBrief doctor) {
        Long doctorId = null;
        try {
            doctorId = Long.valueOf(doctor.doctorId());
        } catch (RuntimeException ignored) {
            // 医生编号非数字时只按科室判断
        }
        if (doctorId != null && (doctorId.equals(encounter.getAttendingDoctorId())
                || doctorId.equals(encounter.getResidentDoctorId()))) {
            return;
        }
        Long departmentId = encounter.getAdmittingDepartmentId();
        if (departmentId != null && actor.departmentId() != null
                && Long.toString(departmentId).equals(actor.departmentId().trim())) {
            return;
        }
        if (departmentId != null && doctor.departments() != null && doctor.departments().stream()
                .anyMatch(d -> d != null && Long.toString(departmentId).equals(d.departmentId()))) {
            return;
        }
        if (doctorId != null && doctorAssignmentMapper != null) {
            Long active = doctorAssignmentMapper.selectCount(
                    new LambdaQueryWrapper<DoctorAssignmentEntity>()
                            .eq(DoctorAssignmentEntity::getEncounterId, encounter.getId())
                            .eq(DoctorAssignmentEntity::getDoctorId, doctorId)
                            .eq(DoctorAssignmentEntity::getStatus, "ACTIVE"));
            if (active != null && active > 0) {
                return;
            }
        }
        boolean departmentKnown = departmentId != null
                && ((actor.departmentId() != null && !actor.departmentId().isBlank())
                || (doctor.departments() != null && !doctor.departments().isEmpty()));
        if (departmentKnown) {
            throw new DomainExceptions.AccessDeniedForResourceException(
                    "当前医生不是该患者的责任医生，且不在收治科室，不能开立医嘱");
        }
    }

    StaffPort.DoctorBrief doctorOf(AuthenticatedActor actor, Long departmentId) {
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
            return staffPort.getDoctor(identity.doctorId(), null);
        } catch (DomainExceptions.ResourceNotFoundException ex) {
            throw new DomainExceptions.AccessDeniedForResourceException("当前账号没有可用的医生档案");
        }
    }

    StaffPort.NurseIdentity nurseOf(AuthenticatedActor actor) {
        try {
            return staffPort.getNurseByUser(actor.userId());
        } catch (DomainExceptions.ResourceNotFoundException ex) {
            throw new DomainExceptions.AccessDeniedForResourceException("当前账号没有可用的护士档案");
        }
    }

    PreparedOrder evaluateGates(
            AuthenticatedActor actor,
            InpatientEncounterEntity encounter,
            PreparedOrder prepared,
            OrderCreateRequest command
    ) {
        boolean stat = "STAT".equals(prepared.orderType());
        boolean preAdmission = OrderRules.PRE_ADMISSION.equals(encounter.getStatus());
        if (!OrderRules.IN_HOSPITAL.equals(encounter.getStatus()) && !preAdmission) {
            throw new DomainExceptions.StateConflictException("当前住院状态不能开立医嘱");
        }
        String debtReason = reasonText(command.debtBypassReason(), "欠费绕过理由");
        String emergencyReason = reasonText(command.emergencyReason(), "急诊抢救理由");
        boolean claimedDebtBypass = OrderRules.on(prepared.debtBypassFlag());
        boolean claimedVerbal = OrderRules.on(prepared.isVerbal());
        boolean debt = hasDebt(encounter.getId());
        boolean authorized = actor.hasRole(RoleCode.ATTENDING) || actor.hasRole(RoleCode.CHIEF);
        boolean rescueContext = "EMERGENCY".equals(encounter.getAdmissionType())
                || "CRITICAL".equals(encounter.getSeverity())
                || "SERIOUS".equals(encounter.getSeverity())
                || preAdmission;

        int debtBypass = 0;
        if (claimedDebtBypass && !debt) {
            throw new DomainExceptions.StateConflictException(
                    "患者无欠费事实（无已提交未结算费用），不能申请欠费绕过");
        }
        if (debt) {
            if (!stat) {
                throw new DomainExceptions.StateConflictException(
                        "患者存在欠费（已提交未结算费用），普通医嘱阻断；急抢救请开 STAT 医嘱并经主治/主任授权填写欠费绕过理由");
            }
            if (!authorized) {
                throw new DomainExceptions.AccessDeniedForResourceException(
                        "欠费绕过须由主治医师或主任医师授权开立");
            }
            if (debtReason == null) {
                throw new DomainExceptions.ValidationException("欠费绕过必须填写理由并审计");
            }
            debtBypass = 1;
        }
        if (preAdmission) {
            if (!stat) {
                throw new DomainExceptions.StateConflictException(
                        "预住院（正式入院前）不能开立普通医嘱；急诊抢救请开 STAT 医嘱并填写理由");
            }
            if (emergencyReason == null && debtReason == null) {
                throw new DomainExceptions.ValidationException("预住院急诊抢救医嘱必须填写理由并审计");
            }
        }
        int verbal = 0;
        if (claimedVerbal) {
            if (!stat || !rescueContext) {
                throw new DomainExceptions.StateConflictException(
                        "口头医嘱仅限急诊抢救 STAT 场景，当前场景不能标记口头医嘱");
            }
            if (emergencyReason == null && debtReason == null) {
                throw new DomainExceptions.ValidationException("口头抢救医嘱必须填写理由并审计");
            }
            verbal = 1;
        }
        String audit = auditReason(debtBypass == 1 ? debtReason : null,
                (preAdmission || verbal == 1) ? emergencyReason : null);
        if (audit != null) {
            log.warn("医嘱门禁例外审计 encounterId={} actor={} debtBypass={} verbal={} preAdmission={} reason={}",
                    encounter.getId(), actor.userId(), debtBypass, verbal, preAdmission, audit);
        }
        return prepared.withGates(debtBypass, verbal, audit);
    }

    boolean hasDebt(Long encounterId) {
        List<InpatientChargeItemEntity> submitted = chargeMapper.selectList(
                new LambdaQueryWrapper<InpatientChargeItemEntity>()
                        .eq(InpatientChargeItemEntity::getEncounterId, encounterId)
                        .eq(InpatientChargeItemEntity::getStatus, OrderRules.SUBMITTED));
        return submitted.stream().anyMatch(charge ->
                charge.getAmount() != null && charge.getAmount().signum() > 0);
    }

    static String reasonText(String raw, String label) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String text = raw.trim();
        if (text.length() > 200) {
            throw new DomainExceptions.ValidationException(label + "不能超过 200 字");
        }
        return text;
    }

    static String auditReason(String debtReason, String emergencyReason) {
        StringBuilder audit = new StringBuilder();
        if (debtReason != null) {
            audit.append("欠费绕过：").append(debtReason);
        }
        if (emergencyReason != null) {
            if (!audit.isEmpty()) {
                audit.append("；");
            }
            audit.append("急诊抢救：").append(emergencyReason);
        }
        return audit.isEmpty() ? null : audit.toString();
    }

    static void assertSkinTest(List<OrderItemEntity> items) {
        for (OrderItemEntity item : items) {
            if (OrderRules.CANCELLED.equals(item.getStatus())) {
                continue;
            }
            boolean required = OrderRules.on(item.getSkinTestRequired())
                    || OrderDrugCatalog.derive(item.getItemType(), item.getItemCode(), item.getItemName())
                            .skinTestRequired();
            if (!required) {
                continue;
            }
            String result = item.getSkinTestResult() == null
                    ? "" : item.getSkinTestResult().trim().toUpperCase(Locale.ROOT);
            if ("POSITIVE".equals(result)) {
                throw new DomainExceptions.StateConflictException(
                        "皮试阳性拦截：「" + item.getItemName() + "」皮试阳性，禁止校对通过，请驳回并更换药品");
            }
            if (!"NEGATIVE".equals(result)) {
                throw new DomainExceptions.StateConflictException(
                        "皮试待检拦截：「" + item.getItemName() + "」需皮试且结果未录入阴性，禁止校对通过");
            }
        }
    }

    static void assertSkinTestRecordable(InpatientOrderEntity order) {
        if (!OrderRules.DRAFT.equals(order.getStatus())
                && !OrderRules.PENDING_VERIFY.equals(order.getStatus())
                && !OrderRules.RETURNED.equals(order.getStatus())) {
            throw new DomainExceptions.StateConflictException("医嘱已校对或已结束，不能再录入或修改皮试结果");
        }
    }

    static void assertSkinTestItem(OrderItemEntity item) {
        boolean required = OrderRules.on(item.getSkinTestRequired())
                || OrderDrugCatalog.derive(item.getItemType(), item.getItemCode(), item.getItemName())
                        .skinTestRequired();
        if (!required || OrderRules.CANCELLED.equals(item.getStatus())) {
            throw new DomainExceptions.StateConflictException("该医嘱明细不需要皮试，不能录入皮试结果");
        }
    }

    static long numericNurseId(StaffPort.NurseIdentity nurse) {
        if (nurse == null || nurse.nurseId() == null || nurse.nurseId().isBlank()) {
            throw new DomainExceptions.AccessDeniedForResourceException("当前账号没有可用的护士档案");
        }
        try {
            return Long.parseLong(nurse.nurseId().trim());
        } catch (NumberFormatException ex) {
            throw new DomainExceptions.AccessDeniedForResourceException("护士档案编号无效");
        }
    }

    static AuthenticatedActor requireDoctor() {
        return ActorContext.requireRole(RoleCode.RESIDENT, RoleCode.ATTENDING, RoleCode.CHIEF);
    }

    static AuthenticatedActor requireNurseRole() {
        return ActorContext.requireRole(RoleCode.NURSE, RoleCode.HEAD_NURSE);
    }
}
