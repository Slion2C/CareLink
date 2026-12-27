package com.carelink.inpatient.application.ai;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.carelink.inpatient.application.ai.AiModels.ToolExecuteRequest;
import com.carelink.inpatient.application.allergy.AllergyStatusText;
import com.carelink.inpatient.application.common.ClinicalIds;
import com.carelink.inpatient.application.emr.EmrRecordOrdering;
import com.carelink.inpatient.application.emr.EmrRedactor;
import com.carelink.inpatient.application.nursing.CareLevelAssessmentService;
import com.carelink.inpatient.application.safety.CriticalValueOrdering;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.application.port.*;
import com.carelink.inpatient.application.port.PatientPort.PatientAccessContext;
import com.carelink.inpatient.infrastructure.persistence.entity.*;
import com.carelink.inpatient.infrastructure.persistence.mapper.*;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import org.springframework.stereotype.Component;

import java.time.*;
import java.util.*;

@Component
public class AiClinicalContextToolHandler {

    private final AiToolAuditSupport auditSupport;
    private final AiEmrHistoryToolHandler emrHistoryHandler;
    private final WardRepository wardRepository;
    private final RoomMapper roomMapper;
    private final BedRepository bedRepository;
    private final InpatientOrderMapper orderMapper;
    private final OrderItemMapper orderItemMapper;
    private final OrderExecutionPlanMapper planMapper;
    private final EmrRecordRepository emrRecordRepository;
    private final EmrRecordVersionMapper versionMapper;
    private final CriticalValueAlertMapper criticalValueAlertMapper;
    private final CareLevelMapper careLevelMapper;
    private final CareLevelAssessmentMapper careLevelAssessmentMapper;
    private final PatientPort patientPort;
    private final OutpatientPort outpatientPort;
    private final StaffPort staffPort;
    private final DiagnosticPort diagnosticPort;
    private final Clock clock;

    public AiClinicalContextToolHandler(
            AiToolAuditSupport auditSupport,
            AiEmrHistoryToolHandler emrHistoryHandler,
            WardRepository wardRepository,
            RoomMapper roomMapper,
            BedRepository bedRepository,
            InpatientOrderMapper orderMapper,
            OrderItemMapper orderItemMapper,
            OrderExecutionPlanMapper planMapper,
            EmrRecordRepository emrRecordRepository,
            EmrRecordVersionMapper versionMapper,
            CriticalValueAlertMapper criticalValueAlertMapper,
            CareLevelMapper careLevelMapper,
            CareLevelAssessmentMapper careLevelAssessmentMapper,
            PatientPort patientPort,
            OutpatientPort outpatientPort,
            StaffPort staffPort,
            DiagnosticPort diagnosticPort,
            Clock clock
    ) {
        this.auditSupport = auditSupport;
        this.emrHistoryHandler = emrHistoryHandler;
        this.wardRepository = wardRepository;
        this.roomMapper = roomMapper;
        this.bedRepository = bedRepository;
        this.orderMapper = orderMapper;
        this.orderItemMapper = orderItemMapper;
        this.planMapper = planMapper;
        this.emrRecordRepository = emrRecordRepository;
        this.versionMapper = versionMapper;
        this.criticalValueAlertMapper = criticalValueAlertMapper;
        this.careLevelMapper = careLevelMapper;
        this.careLevelAssessmentMapper = careLevelAssessmentMapper;
        this.patientPort = patientPort;
        this.outpatientPort = outpatientPort;
        this.staffPort = staffPort;
        this.diagnosticPort = diagnosticPort;
        this.clock = clock;
    }

    public Map<String, Object> patientContext(AuthenticatedActor actor, ToolExecuteRequest command) {
        InpatientEncounterEntity encounter = auditSupport.scoped(actor, AiToolAuditSupport.encounterId(command, command.args()));
        String patientId = ClinicalIds.text(encounter.getPatientId());
        PatientAccessContext access = new PatientAccessContext(
                PatientAccessContext.PURPOSE_INPATIENT_RECORD, null, ClinicalIds.text(encounter.getId()), null);
        PatientPort.PatientBasic patient;
        try {
            patient = patientPort.getPatientBasic(patientId, access);
        } catch (DomainExceptions.ExternalServiceException ex) {
            // 外部患者服务降级：基本信息未知，但住院上下文仍可返回
            patient = new PatientPort.PatientBasic(patientId, null, null, null, null, null, null, null);
        }
        PatientPort.AllergyProfile allergies;
        boolean allergyDegraded = false;
        try {
            allergies = patientPort.getAllergies(patientId, access);
        } catch (DomainExceptions.ExternalServiceException ex) {
            // 过敏查询降级：标记 UNKNOWN 待核实，不能视为无过敏，也不能整包失败
            allergies = new PatientPort.AllergyProfile("UNKNOWN", List.of());
            allergyDegraded = true;
        }
        List<String> secrets = List.of(patient.patientName() == null ? "" : patient.patientName());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("encounterId", ClinicalIds.text(encounter.getId()));
        body.put("patientId", patientId);
        body.put("gender", patient.gender());
        body.put("age", patient.age());
        body.put("allergyStatus", allergies.allergyStatus());
        List<Map<String, String>> items = new ArrayList<>();
        for (PatientPort.AllergyItem item : allergies.items()) {
            Map<String, String> row = new LinkedHashMap<>();
            row.put("allergen", EmrRedactor.redact(item.allergenName(), secrets));
            row.put("severity", item.severity());
            row.put("status", item.status());
            row.put("statusLabel", AllergyStatusText.label(item.status()));
            items.add(row);
        }
        body.put("allergies", items);
        body.put("allergyDegraded", allergyDegraded);
        // 过敏三态结论唯一来源：与 patient_info 渲染/既往史过敏事实共用同一判定，
        // 状态码与明细不一致时以明细为准（降级强制未知待核实）。
        var allergyConclusion = AllergyStatusText.conclude(
                allergyDegraded ? "UNKNOWN" : allergies.allergyStatus(),
                allergies.items().stream()
                        .map(item -> new AllergyStatusText.Item(item.allergenName(), item.status()))
                        .toList());
        body.put("allergyConclusion", allergyConclusion.headline());
        body.put("allergyConclusionState", allergyConclusion.state().name());
        body.put("departmentId", ClinicalIds.text(encounter.getAdmittingDepartmentId()));
        body.put("inpatientNo", AiToolAuditSupport.redactOrNull(encounter.getInpatientNo(), secrets));
        body.put("status", encounter.getStatus());
        body.put("admissionDiagnosisCode", encounter.getAdmissionDiagnosisCode());
        body.put("admissionDiagnosisName", AiToolAuditSupport.redactOrNull(encounter.getAdmissionDiagnosisName(), secrets));
        body.put("admissionTime", encounter.getAdmissionTime() == null
                ? null
                : encounter.getAdmissionTime().atOffset(java.time.ZoneOffset.UTC).toString());
        WardEntity ward = encounter.getWardId() == null ? null : wardRepository.selectById(encounter.getWardId());
        body.put("wardId", ClinicalIds.text(encounter.getWardId()));
        body.put("wardCode", ward == null ? null : ward.getWardCode());
        body.put("wardName", ward == null ? null : AiToolAuditSupport.redactOrNull(ward.getWardName(), secrets));
        RoomEntity room = encounter.getRoomId() == null ? null : roomMapper.selectById(encounter.getRoomId());
        body.put("roomId", ClinicalIds.text(encounter.getRoomId()));
        body.put("roomNo", room == null ? null : AiToolAuditSupport.redactOrNull(room.getRoomNo(), secrets));
        BedEntity bed = encounter.getBedId() == null ? null : bedRepository.selectById(encounter.getBedId());
        body.put("bedId", ClinicalIds.text(encounter.getBedId()));
        body.put("bedCode", bed == null ? null : AiToolAuditSupport.redactOrNull(bed.getBedNo(), secrets));
        body.put("bedStatus", bed == null ? null : bed.getStatus());
        body.put("attendingDoctorId", ClinicalIds.text(encounter.getAttendingDoctorId()));
        body.put("primaryNurseId", ClinicalIds.text(encounter.getPrimaryNurseId()));
        // 主管医护姓名供助手回答展示（内部编号不进回答）；解析失败返回 null 不阻断
        body.put("attendingDoctorName", attendingDoctorName(encounter));
        body.put("primaryNurseName", primaryNurseName(encounter));
        body.put("careLevel", careLevelContext(encounter));
        body.put("clinicalOverview", clinicalOverview(actor, encounter, secrets));
        return body;
    }

    /** 主管医生姓名经 StaffPort 医生档案解析（doctorId + 科室），失败返回 null 不阻断。 */
    private String attendingDoctorName(InpatientEncounterEntity encounter) {
        if (encounter.getAttendingDoctorId() == null) {
            return null;
        }
        try {
            StaffPort.DoctorBrief doctor = staffPort.getDoctor(
                    ClinicalIds.text(encounter.getAttendingDoctorId()),
                    ClinicalIds.text(encounter.getAdmittingDepartmentId()));
            return doctor == null || doctor.doctorName() == null || doctor.doctorName().isBlank()
                    ? null : doctor.doctorName();
        } catch (RuntimeException ex) {
            return null;
        }
    }

    /** 责任护士姓名经 StaffPort 护士档案解析（nurseId），失败返回 null 不阻断。 */
    private String primaryNurseName(InpatientEncounterEntity encounter) {
        if (encounter.getPrimaryNurseId() == null) {
            return null;
        }
        try {
            StaffPort.NurseBrief nurse = staffPort.getNurse(ClinicalIds.text(encounter.getPrimaryNurseId()));
            return nurse == null || nurse.nurseName() == null || nurse.nurseName().isBlank()
                    ? null : nurse.nurseName();
        } catch (RuntimeException ex) {
            return null;
        }
    }

    /**
     * 护理级别/分期：当前级别取已生效最新评估（复用 CareLevelAssessmentService
     * latestEffectiveOnOrBefore 同口径，effectiveDate 不晚于业务日期），未来评估只在
     * pendingEffective 中标注待生效、绝不当当前级别；无已生效评估时回退 encounter
     * 当前级别并以 assessed=false 注明未评估分期，不虚构分期/生效日期/评估人。
     * 调用方已做 scoped 病区权限校验。
     */
    private Map<String, Object> careLevelContext(InpatientEncounterEntity encounter) {
        Map<String, Object> careLevel = new LinkedHashMap<>();
        List<CareLevelAssessmentEntity> history = careLevelAssessmentMapper.selectList(
                new LambdaQueryWrapper<CareLevelAssessmentEntity>()
                        .eq(CareLevelAssessmentEntity::getEncounterId, encounter.getId())
                        .orderByDesc(CareLevelAssessmentEntity::getEffectiveDate)
                        .orderByDesc(CareLevelAssessmentEntity::getAssessedAt)
                        .orderByDesc(CareLevelAssessmentEntity::getId));
        LocalDate today = LocalDate.now(clock.withZone(CareLevelAssessmentService.BUSINESS_ZONE));
        CareLevelAssessmentEntity latest =
                CareLevelAssessmentService.latestEffectiveOnOrBefore(history, today);
        CareLevelAssessmentEntity pending =
                CareLevelAssessmentService.nextPending(history, today);
        if (latest != null) {
            careLevel.put("assessed", true);
            careLevel.put("careLevelId", ClinicalIds.text(latest.getCareLevelId()));
            careLevel.put("careLevelName", careLevelName(latest.getCareLevelId()));
            careLevel.put("stage", latest.getStage());
            careLevel.put("stageLabel", careStageLabel(latest.getStage()));
            careLevel.put("effectiveDate",
                    latest.getEffectiveDate() == null ? null : latest.getEffectiveDate().toString());
            careLevel.put("assessorId", ClinicalIds.text(latest.getAssessorId()));
            careLevel.put("assessorName", assessorName(latest.getAssessorId()));
        } else {
            careLevel.put("assessed", false);
            careLevel.put("careLevelId", ClinicalIds.text(encounter.getCareLevelId()));
            careLevel.put("careLevelName", careLevelName(encounter.getCareLevelId()));
            careLevel.put("stage", null);
            careLevel.put("stageLabel", null);
            careLevel.put("effectiveDate", null);
            careLevel.put("assessorId", null);
            careLevel.put("assessorName", null);
        }
        if (pending != null) {
            Map<String, Object> pendingEffective = new LinkedHashMap<>();
            pendingEffective.put("careLevelName", careLevelName(pending.getCareLevelId()));
            pendingEffective.put("stageLabel", careStageLabel(pending.getStage()));
            pendingEffective.put("effectiveDate",
                    pending.getEffectiveDate() == null ? null : pending.getEffectiveDate().toString());
            pendingEffective.put("note", "待生效，尚未变更当前护理级别");
            careLevel.put("pendingEffective", pendingEffective);
        }
        return careLevel;
    }

    private String careLevelName(Long careLevelId) {
        if (careLevelId == null) {
            return null;
        }
        CareLevelEntity level = careLevelMapper.selectById(careLevelId);
        return level == null ? null : level.getLevelName();
    }

    /** 分期中文与前端 labels 一致：EARLY 初期 / PROGRESSIVE 进展期 / LATE 晚期。 */
    private static String careStageLabel(String stage) {
        if (stage == null) {
            return null;
        }
        return switch (stage.trim().toUpperCase(Locale.ROOT)) {
            case "EARLY" -> "初期";
            case "PROGRESSIVE" -> "进展期";
            case "LATE" -> "晚期";
            default -> null;
        };
    }

    /** 评估人姓名经 StaffPort 护士档案解析（userId -> nurseId -> 姓名），失败返回 null 不阻断。 */
    private String assessorName(Long assessorUserId) {
        if (assessorUserId == null) {
            return null;
        }
        try {
            StaffPort.NurseIdentity identity = staffPort.getNurseByUser(Long.toString(assessorUserId));
            if (identity == null || identity.nurseId() == null) {
                return null;
            }
            StaffPort.NurseBrief nurse = staffPort.getNurse(identity.nurseId());
            return nurse == null || nurse.nurseName() == null || nurse.nurseName().isBlank()
                    ? null : nurse.nurseName();
        } catch (RuntimeException ex) {
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> clinicalOverview(
            AuthenticatedActor actor,
            InpatientEncounterEntity encounter,
            List<String> secrets
    ) {
        Map<String, Object> overview = new LinkedHashMap<>();
        String encounterText = ClinicalIds.text(encounter.getId());
        Map<String, Object> overviewArgs = new LinkedHashMap<>();
        overviewArgs.put("encounterId", encounterText);
        ToolExecuteRequest overviewCommand = new ToolExecuteRequest(encounterText, overviewArgs, null);

        List<EmrRecordEntity> records;
        try {
            QueryWrapper<EmrRecordEntity> recordQuery = new QueryWrapper<EmrRecordEntity>()
                    .eq("encounter_id", encounter.getId())
                    .ne("status", "VOID");
            if (encounter.getPatientId() != null) {
                recordQuery.eq("patient_id", encounter.getPatientId());
            }
            // 最近病历/最新病历与病历书同序：同日出院小结在入院记录之前。
            EmrRecordOrdering.applyOrder(recordQuery).last("LIMIT 5");
            records = emrRecordRepository.selectList(recordQuery);
        } catch (RuntimeException ex) {
            records = List.of();
        }

        Map<String, Object> vitalSigns = new LinkedHashMap<>();
        vitalSigns.put("available", false);
        vitalSigns.put("text", null);
        vitalSigns.put("recordTitle", null);
        vitalSigns.put("recordDate", null);
        vitalSigns.put("source", "EMR_PHYSICAL_EXAM");
        vitalSigns.put("note", "当前住院病历未记录生命体征/体格检查");
        boolean vitalFound = false;

        Map<String, Object> latestRecord = null;
        List<Map<String, Object>> recentRecords = new ArrayList<>();
        for (int index = 0; index < records.size(); index++) {
            EmrRecordEntity record = records.get(index);
            EmrRecordVersionEntity version = null;
            try {
                if (record.getCurrentVersionId() != null) {
                    version = versionMapper.selectById(record.getCurrentVersionId());
                }
                if (version == null) {
                    version = versionMapper.selectOne(new LambdaQueryWrapper<EmrRecordVersionEntity>()
                            .eq(EmrRecordVersionEntity::getRecordId, record.getId())
                            .orderByDesc(EmrRecordVersionEntity::getVersionNo)
                            .last("LIMIT 1"));
                }
            } catch (RuntimeException ignored) {
                version = null;
            }
            Map<String, String> rawSections = emrHistoryHandler.structuredSections(version, secrets);
            Map<String, String> sections = new LinkedHashMap<>();
            for (Map.Entry<String, String> entry : rawSections.entrySet()) {
                sections.put(entry.getKey(), AiToolAuditSupport.clip(EmrRedactor.redact(entry.getValue(), secrets), 300));
            }
            String title = AiToolAuditSupport.redactOrNull(record.getTitle(), secrets);
            String titleText = title == null ? "" : title;
            String dateText = record.getRecordDate() == null ? null : record.getRecordDate().toString();
            String rawSummary = version != null && version.getPlainText() != null && !version.getPlainText().isBlank()
                    ? version.getPlainText()
                    : record.getTitle();
            String summary = AiToolAuditSupport.clip(EmrRedactor.redact(rawSummary == null ? "" : rawSummary, secrets), 220);

            Map<String, Object> recent = new LinkedHashMap<>();
            recent.put("recordId", ClinicalIds.text(record.getId()));
            recent.put("recordType", record.getRecordType());
            recent.put("title", titleText);
            recent.put("recordDate", dateText);
            recent.put("recordSeq", record.getRecordSeq());
            recent.put("status", record.getStatus());
            recent.put("summary", summary);
            recentRecords.add(recent);

            if (index == 0) {
                latestRecord = new LinkedHashMap<>();
                latestRecord.put("recordId", ClinicalIds.text(record.getId()));
                latestRecord.put("recordType", record.getRecordType());
                latestRecord.put("title", titleText);
                latestRecord.put("recordDate", dateText);
                latestRecord.put("status", record.getStatus());
                latestRecord.put("sections", sections);
            }
            if (!vitalFound) {
                for (Map.Entry<String, String> entry : sections.entrySet()) {
                    String normalized = AiToolAuditSupport.normalizeAlias(entry.getKey());
                    if (normalized.contains("physicalexam")
                            || normalized.contains("vitalsigns")
                            || normalized.contains("生命体征")
                            || normalized.contains("体格检查")) {
                        Map<String, Object> vital = new LinkedHashMap<>();
                        vital.put("available", true);
                        vital.put("text", AiToolAuditSupport.clip(EmrRedactor.redact(entry.getValue(), secrets), 500));
                        vital.put("recordTitle", titleText);
                        vital.put("recordDate", dateText);
                        vital.put("source", "EMR_PHYSICAL_EXAM");
                        vital.put("note", "来源于病历体格检查文本，非实时床旁监护数据");
                        vitalSigns = vital;
                        vitalFound = true;
                        break;
                    }
                }
            }
        }
        overview.put("vitalSigns", vitalSigns);
        overview.put("latestRecord", latestRecord);
        overview.put("recentRecords", recentRecords);

        List<Map<String, Object>> activeOrderRows = new ArrayList<>();
        try {
            Map<String, Object> active = activeOrders(actor, overviewCommand);
            Object ordersObject = active.get("orders");
            if (ordersObject instanceof List<?> list) {
                for (Object item : list) {
                    if (!(item instanceof Map<?, ?> map)) {
                        continue;
                    }
                    Map<String, Object> orderCopy = new LinkedHashMap<>();
                    orderCopy.put("orderId", map.get("orderId"));
                    orderCopy.put("orderType", map.get("orderType"));
                    List<String> redactedItems = new ArrayList<>();
                    Object itemsObject = map.get("items");
                    if (itemsObject instanceof List<?> rawItems) {
                        for (Object rawItem : rawItems) {
                            if (rawItem != null) {
                                redactedItems.add(EmrRedactor.redact(String.valueOf(rawItem), secrets));
                            }
                        }
                    }
                    orderCopy.put("items", redactedItems);
                    orderCopy.put("executionPlans", map.get("executionPlans"));
                    activeOrderRows.add(orderCopy);
                }
            }
        } catch (RuntimeException ignored) {
            activeOrderRows = new ArrayList<>();
        }
        overview.put("activeOrders", activeOrderRows);

        List<Map<String, Object>> medications = new ArrayList<>();
        try {
            List<InpatientOrderEntity> activeOrders = orderMapper.selectList(
                    new LambdaQueryWrapper<InpatientOrderEntity>()
                            .eq(InpatientOrderEntity::getEncounterId, encounter.getId())
                            .eq(InpatientOrderEntity::getStatus, "ACTIVE"));
            for (InpatientOrderEntity order : activeOrders) {
                List<OrderItemEntity> items = orderItemMapper.selectList(
                        new LambdaQueryWrapper<OrderItemEntity>()
                                .eq(OrderItemEntity::getOrderId, order.getId())
                                .eq(OrderItemEntity::getItemType, "DRUG"));
                for (OrderItemEntity item : items) {
                    String itemStatus = item.getStatus();
                    if (itemStatus != null && !itemStatus.isBlank() && !"ACTIVE".equalsIgnoreCase(itemStatus)) {
                        continue;
                    }
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("orderType", order.getOrderType());
                    row.put("itemName", AiToolAuditSupport.redactOrNull(item.getItemName(), secrets));
                    row.put("dosage", AiToolAuditSupport.redactOrNull(item.getDosage(), secrets));
                    row.put("dosageUnit", item.getDosageUnit());
                    row.put("frequencyCode", item.getFrequencyCode());
                    row.put("routeCode", item.getRouteCode());
                    medications.add(row);
                }
            }
        } catch (RuntimeException ignored) {
            medications = new ArrayList<>();
        }
        overview.put("medications", medications);

        Map<String, Object> diagnostics = new LinkedHashMap<>();
        try {
            Map<String, Object> rawDiagnostics = diagnostics(actor, overviewCommand);
            diagnostics.put("labs", redactedDiagnosticRows(rawDiagnostics.get("labs"), secrets));
            diagnostics.put("exams", redactedDiagnosticRows(rawDiagnostics.get("exams"), secrets));
            diagnostics.put("note", rawDiagnostics.get("note"));
        } catch (RuntimeException ignored) {
            diagnostics.put("labs", List.of());
            diagnostics.put("exams", List.of());
            diagnostics.put("note", "结果未标注为已核实，不能作为已确认检验结果");
        }
        overview.put("diagnostics", diagnostics);
        overview.put("criticalValues", queryCriticalValues(encounter.getId(), secrets));
        return overview;
    }

    private static List<Map<String, Object>> redactedDiagnosticRows(Object rawRows, List<String> secrets) {
        List<Map<String, Object>> rows = new ArrayList<>();
        if (!(rawRows instanceof List<?> list)) {
            return rows;
        }
        for (Object raw : list) {
            if (!(raw instanceof Map<?, ?> map)) {
                continue;
            }
            Map<String, Object> copy = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                String key = String.valueOf(entry.getKey());
                Object value = entry.getValue();
                if (("itemName".equals(key) || "sourceLabel".equals(key)) && value instanceof String textValue) {
                    value = EmrRedactor.redact(textValue, secrets);
                }
                copy.put(key, value);
            }
            rows.add(copy);
        }
        return rows;
    }

    private List<Map<String, Object>> queryCriticalValues(long encounterId, List<String> secrets) {
        List<Map<String, Object>> criticalValues = new ArrayList<>();
        try {
            // 与危急值队列同序（升级/超时未签收优先、已签收沉底），先全量排序再截 5 条，
            // 不能按上报倒序 LIMIT，否则超时告警会被新上报挤出。
            List<CriticalValueAlertEntity> alerts = new ArrayList<>(criticalValueAlertMapper.selectList(
                    new LambdaQueryWrapper<CriticalValueAlertEntity>()
                            .eq(CriticalValueAlertEntity::getEncounterId, encounterId)));
            CriticalValueOrdering.sortQueue(alerts,
                    LocalDateTime.ofInstant(clock.instant(), java.time.ZoneOffset.UTC));
            if (alerts.size() > 5) {
                alerts = new ArrayList<>(alerts.subList(0, 5));
            }
            for (CriticalValueAlertEntity alert : alerts) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("alertNo", alert.getAlertNo());
                row.put("sourceType", alert.getSourceType());
                row.put("itemName", AiToolAuditSupport.redactOrNull(alert.getItemName(), secrets));
                row.put("valueText", AiToolAuditSupport.redactOrNull(alert.getValueText(), secrets));
                row.put("refRange", AiToolAuditSupport.redactOrNull(alert.getRefRange(), secrets));
                row.put("status", alert.getStatus());
                row.put("reportedAt", alert.getReportedAt() == null
                        ? null
                        : alert.getReportedAt().atOffset(java.time.ZoneOffset.UTC).toString());
                row.put("deadlineAt", alert.getDeadlineAt() == null
                        ? null
                        : alert.getDeadlineAt().atOffset(java.time.ZoneOffset.UTC).toString());
                row.put("escalated", alert.getEscalated() != null && alert.getEscalated() != 0);
                criticalValues.add(row);
            }
        } catch (RuntimeException ignored) {
            criticalValues = new ArrayList<>();
        }
        return criticalValues;
    }


    public Map<String, Object> outpatientHistory(AuthenticatedActor actor, ToolExecuteRequest command) {
        InpatientEncounterEntity encounter = auditSupport.scoped(actor, AiToolAuditSupport.encounterId(command, command.args()));
        if (encounter.getSourceRegistrationId() == null) {
            return Map.of("called", false, "items", List.of());
        }
        OutpatientPort.RegistrationSummary summary = outpatientPort.getRegistrationSummary(
                ClinicalIds.text(encounter.getSourceRegistrationId()), ClinicalIds.text(encounter.getPatientId()));
        return Map.of(
                "called", true,
                "registrationId", summary.registrationId(),
                "status", summary.status(),
                "departmentId", summary.departmentId()
        );
    }

    public Map<String, Object> activeOrders(AuthenticatedActor actor, ToolExecuteRequest command) {
        long encounterId = AiToolAuditSupport.encounterId(command, command.args());
        auditSupport.scoped(actor, encounterId);
        List<InpatientOrderEntity> orders = orderMapper.selectList(new LambdaQueryWrapper<InpatientOrderEntity>()
                .eq(InpatientOrderEntity::getEncounterId, encounterId)
                .eq(InpatientOrderEntity::getStatus, "ACTIVE"));
        List<Map<String, Object>> rows = new ArrayList<>();
        for (InpatientOrderEntity order : orders) {
            List<String> names = orderItemMapper.selectList(new LambdaQueryWrapper<OrderItemEntity>()
                            .eq(OrderItemEntity::getOrderId, order.getId())).stream()
                    .map(OrderItemEntity::getItemName)
                    .toList();
            List<OrderExecutionPlanEntity> plans = planMapper.selectList(new LambdaQueryWrapper<OrderExecutionPlanEntity>()
                    .eq(OrderExecutionPlanEntity::getOrderId, order.getId()));
            Map<String, Integer> byStatus = new LinkedHashMap<>();
            for (OrderExecutionPlanEntity plan : plans) {
                String status = plan.getStatus() == null || plan.getStatus().isBlank() ? "UNKNOWN" : plan.getStatus();
                byStatus.merge(status, 1, Integer::sum);
            }
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("orderId", ClinicalIds.text(order.getId()));
            row.put("orderType", order.getOrderType());
            row.put("items", names);
            row.put("executionPlans", Map.of("total", plans.size(), "byStatus", byStatus));
            rows.add(row);
        }
        return Map.of("orders", rows);
    }

    public Map<String, Object> diagnostics(AuthenticatedActor actor, ToolExecuteRequest command) {
        long encounterId = AiToolAuditSupport.encounterId(command, command.args());
        auditSupport.scoped(actor, encounterId);
        String id = Long.toString(encounterId);
        List<Map<String, Object>> labs = new ArrayList<>();
        for (DiagnosticPort.LabResult lab : diagnosticPort.getLabResults(id)) {
            labs.add(Map.of(
                    "itemName", lab.itemName(),
                    "sourceLabel", lab.sourceLabel(),
                    "verified", lab.verified()
            ));
        }
        List<Map<String, Object>> exams = new ArrayList<>();
        for (DiagnosticPort.ExamReport exam : diagnosticPort.getExamReports(id)) {
            exams.add(Map.of(
                    "itemName", exam.itemName() == null ? "" : exam.itemName(),
                    "sourceLabel", exam.sourceLabel(),
                    "verified", exam.verified()
            ));
        }
        List<String> secrets;
        try {
            secrets = auditSupport.secretNames(encounterId);
        } catch (RuntimeException ignored) {
            secrets = List.of();
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("labs", labs);
        body.put("exams", exams);
        body.put("note", "结果未标注为已核实，不能作为已确认检验结果");
        body.put("criticalValues", queryCriticalValues(encounterId, secrets));
        return body;
    }


    public Map<String, Object> beds(AuthenticatedActor actor, ToolExecuteRequest command) {
        InpatientEncounterEntity encounter = auditSupport.scoped(actor, AiToolAuditSupport.encounterId(command, command.args()));
        List<WardEntity> wards = new ArrayList<>();
        if (encounter.getWardId() != null) {
            WardEntity ward = wardRepository.selectById(encounter.getWardId());
            if (ward != null) {
                wards.add(ward);
            }
        } else if (encounter.getAdmittingDepartmentId() != null) {
            wards.addAll(wardRepository.selectList(new LambdaQueryWrapper<WardEntity>()
                    .eq(WardEntity::getDepartmentId, encounter.getAdmittingDepartmentId())
                    .eq(WardEntity::getStatus, "ACTIVE")));
        }
        List<Map<String, Object>> candidates = new ArrayList<>();
        for (WardEntity ward : wards) {
            List<BedEntity> beds = bedRepository.selectList(new LambdaQueryWrapper<BedEntity>()
                    .eq(BedEntity::getWardId, ward.getId())
                    .eq(BedEntity::getStatus, "AVAILABLE"));
            for (BedEntity bed : beds) {
                if (bed.getLocked() != null && bed.getLocked() == 1) {
                    continue;
                }
                if (bed.getCurrentEncounterId() != null) {
                    continue;
                }
                candidates.add(Map.of(
                        "bedId", ClinicalIds.text(bed.getId()),
                        "bedNo", bed.getBedNo(),
                        "wardCode", ward.getWardCode(),
                        "score", 1,
                        "reasons", List.of("空床且未锁定")
                ));
            }
        }
        return Map.of("candidates", candidates, "mutated", false);
    }
}
