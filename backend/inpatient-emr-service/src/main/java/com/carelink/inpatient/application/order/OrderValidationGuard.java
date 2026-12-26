package com.carelink.inpatient.application.order;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.carelink.inpatient.application.ai.OrderDraftTextParser;
import com.carelink.inpatient.application.allergy.AllergyCrossCheck;
import com.carelink.inpatient.application.allergy.AllergyStatusText;
import com.carelink.inpatient.application.config.ConfigJson;
import com.carelink.inpatient.application.emr.ClinicalAccess;
import com.carelink.inpatient.application.order.OrderFrequencyPlanner.Slot;
import com.carelink.inpatient.application.order.OrderModels.OrderCreateRequest;
import com.carelink.inpatient.application.order.OrderModels.OrderItemInput;
import com.carelink.inpatient.application.order.OrderModels.ReasonRequest;
import com.carelink.inpatient.application.order.OrderViews.PreparedItem;
import com.carelink.inpatient.application.order.OrderViews.PreparedOrder;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.integration.port.PatientPort;
import com.carelink.inpatient.infrastructure.integration.port.PatientPort.AllergyItem;
import com.carelink.inpatient.infrastructure.integration.port.PatientPort.AllergyProfile;
import com.carelink.inpatient.infrastructure.integration.port.PatientPort.PatientAccessContext;
import com.carelink.inpatient.infrastructure.integration.port.StaffPort;
import com.carelink.inpatient.infrastructure.persistence.entity.DoctorAssignmentEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientChargeItemEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientEncounterEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientOrderEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.OrderItemEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.WardEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.DoctorAssignmentMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientChargeItemMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.WardMapper;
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
import java.util.Set;

@Component
public class OrderValidationGuard {

    private static final Logger log = LoggerFactory.getLogger(OrderValidationGuard.class);
    private static final Set<String> IGNORED_ALLERGEN_STATUSES = Set.of(
            "EXCLUDED", "REFUTED", "INACTIVE", "REVOKED");

    private final PatientPort patientPort;
    private final InpatientChargeItemMapper chargeMapper;
    final ObjectMapper objectMapper;
    private final WardMapper wardMapper;
    private final DoctorAssignmentMapper doctorAssignmentMapper;
    final StaffPort staffPort;

    public OrderValidationGuard(
            PatientPort patientPort,
            InpatientChargeItemMapper chargeMapper,
            ObjectMapper objectMapper,
            WardMapper wardMapper,
            DoctorAssignmentMapper doctorAssignmentMapper,
            StaffPort staffPort
    ) {
        this.patientPort = patientPort;
        this.chargeMapper = chargeMapper;
        this.objectMapper = objectMapper;
        this.wardMapper = wardMapper;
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

    void assertAllergy(
            InpatientEncounterEntity encounter,
            InpatientOrderEntity order,
            List<OrderItemEntity> items,
            String confirmationReason
    ) {
        boolean drug = false;
        for (OrderItemEntity item : items) {
            if ("DRUG".equals(item.getItemType())) {
                drug = true;
                break;
            }
        }
        if (!drug) {
            return;
        }
        AllergyProfile profile = patientPort.getAllergies(
                OrderRules.text(encounter.getPatientId()),
                new PatientAccessContext(
                        PatientAccessContext.PURPOSE_INPATIENT_RECORD,
                        null,
                        OrderRules.text(encounter.getId()),
                        null
                )
        );
        if (profile == null) {
            throw new DomainExceptions.ExternalServiceException("过敏查询返回空响应");
        }
        // D-01/D-06：过敏结论以条目事实为准（AllergyStatusText.conclude）——
        // 状态非 HAS_ALLERGY 但有确诊条目仍拦截；状态异常/未知/仅待核按 UNKNOWN 拦截；
        // UNKNOWN 永不因欠费绕过（debtBypassFlag 与过敏门禁解耦）放行。
        AllergyStatusText.Conclusion conclusion = AllergyStatusText.conclude(
                profile.allergyStatus(),
                profile.items() == null ? List.of() : profile.items().stream()
                        .filter(java.util.Objects::nonNull)
                        .map(item -> new AllergyStatusText.Item(item.allergenName(), item.status()))
                        .toList());
        if (conclusion.state() == AllergyStatusText.ConclusionState.UNKNOWN_PENDING) {
            throw new DomainExceptions.StateConflictException("过敏史未核实，禁止发药");
        }
        if (conclusion.state() == AllergyStatusText.ConclusionState.VERIFIED_NO_ALLERGY) {
            return;
        }
        // 与 AI 预审共用过敏交叉规则（β-内酰胺交叉）：预审 HOLD 的医嘱校对同样拦截。
        // 重度+交叉硬拦截不可校对通过；中/轻/未分级警告，须传确认理由（comment）才放行。
        String warning = null;
        for (OrderItemEntity item : items) {
            if (!"DRUG".equals(item.getItemType()) || item.getItemName() == null) {
                continue;
            }
            for (AllergyItem allergen : profile.items()) {
                if (!blockingAllergen(allergen)) {
                    continue;
                }
                AllergyCrossCheck.Kind kind = AllergyCrossCheck.check(
                        item.getItemName(), allergen.allergenName());
                if (kind == AllergyCrossCheck.Kind.NONE
                        && item.getItemCode() != null) {
                    kind = AllergyCrossCheck.check(item.getItemCode(), allergen.allergenName());
                }
                if (kind == AllergyCrossCheck.Kind.NONE) {
                    continue;
                }
                String detail = "患者" + AllergyCrossCheck.severityLabel(allergen.severity())
                        + "过敏原「" + allergen.allergenName() + "」与医嘱药品「" + item.getItemName() + "」"
                        + (kind == AllergyCrossCheck.Kind.BETA_LACTAM_CROSS
                                ? "存在β-内酰胺类交叉过敏风险" : "直接冲突");
                if (AllergyCrossCheck.isSevere(allergen.severity())) {
                    throw new DomainExceptions.StateConflictException(
                            "过敏硬拦截：" + detail + "，禁止校对通过，请驳回并更换药品");
                }
                if (warning == null) {
                    warning = detail;
                }
            }
        }
        if (warning != null && (confirmationReason == null || confirmationReason.isBlank())) {
            throw new DomainExceptions.StateConflictException(
                    "过敏交叉警告：存在中/轻度过敏交叉风险（" + warning + "），如确认继续，请填写确认理由后重试");
        }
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
        String wardCode = null;
        Long wardDepartmentId = encounter.getAdmittingDepartmentId();
        if (encounter.getWardId() != null && wardMapper != null) {
            WardEntity ward = wardMapper.selectById(encounter.getWardId());
            if (ward != null) {
                wardCode = ward.getWardCode();
                wardDepartmentId = ward.getDepartmentId();
            }
        }
        ClinicalAccess.assertNurseWardScope(actor, encounter.getWardId(), wardCode, wardDepartmentId);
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
            return staffPort.getDoctor(identity.doctorId(), departmentId == null ? null : Long.toString(departmentId));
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

    static boolean blockingAllergen(AllergyItem item) {
        if (item == null || item.allergenName() == null || item.allergenName().isBlank()) {
            return false;
        }
        if (item.status() == null || item.status().isBlank()) {
            return true;
        }
        return !IGNORED_ALLERGEN_STATUSES.contains(item.status().trim().toUpperCase(Locale.ROOT));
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
