package com.carelink.inpatient.interfaces.rest;

import com.carelink.inpatient.application.exam.ExamModels.ExamExecutionRequest;
import com.carelink.inpatient.application.exam.ExamModels.ExamRequestView;
import com.carelink.inpatient.application.exam.ExamService;
import com.carelink.inpatient.application.prescription.PrescriptionModels.PharmacyStatusRequest;
import com.carelink.inpatient.application.prescription.PrescriptionModels.PrescriptionView;
import com.carelink.inpatient.application.prescription.PrescriptionService;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.config.DemoMockScenarioRunner;
import com.carelink.inpatient.infrastructure.integration.port.BillingPort;
import com.carelink.inpatient.infrastructure.integration.port.OutpatientPort;
import com.carelink.inpatient.infrastructure.integration.port.StaffPort;
import com.carelink.inpatient.infrastructure.integration.stub.StubBillingPort;
import com.carelink.inpatient.infrastructure.integration.stub.StubOutpatientPort;
import com.carelink.inpatient.infrastructure.persistence.entity.ExamRequestEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.ExamRequestMapper;
import com.carelink.inpatient.infrastructure.security.ActorAuthenticationToken;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.carelink.inpatient.infrastructure.security.TraceContext;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;

/**
 * 仅本地演示 + local-stub 模式装配的虚拟联调端点，路由位于 /demo-auth/mock/**，
 * 不计入 151 个正式业务端点，生产与 joint 模式零暴露。
 */
@RestController
@RequestMapping("/api/inpatient/v1/demo-auth/mock")
@ConditionalOnProperty(name = "carelink.security.demo-auth-enabled", havingValue = "true")
@ConditionalOnExpression("'${carelink.integration.mode:local-stub}' == 'local-stub'")
public class DemoMockSandboxController {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final Set<String> PHARMACY_TARGETS = Set.of(
            "CHECKED_IN", "CALLED", "REVIEWED", "WAIT_PAY", "DISPENSED", "REJECTED", "RETURNED");
    private static final List<String> PHARMACY_PATH = List.of(
            "CHECKED_IN", "CALLED", "REVIEWED", "WAIT_PAY", "DISPENSED");
    private static final Set<String> TERMINAL_PHARMACY_STATUSES = Set.of(
            "LEGACY", "CANCELLED", "DISPENSED", "REJECTED", "RETURNED");

    private final StubOutpatientPort stubOutpatientPort;
    private final StubBillingPort stubBillingPort;
    private final StaffPort staffPort;
    private final ExamService examService;
    private final PrescriptionService prescriptionService;
    private final ExamRequestMapper examRequestMapper;
    private final DemoMockScenarioRunner scenarioRunner;
    private final ObjectMapper objectMapper;

    public DemoMockSandboxController(
            StubOutpatientPort stubOutpatientPort,
            StubBillingPort stubBillingPort,
            StaffPort staffPort,
            ExamService examService,
            PrescriptionService prescriptionService,
            ExamRequestMapper examRequestMapper,
            ObjectProvider<DemoMockScenarioRunner> scenarioRunnerProvider,
            ObjectMapper objectMapper
    ) {
        this.stubOutpatientPort = stubOutpatientPort;
        this.stubBillingPort = stubBillingPort;
        this.staffPort = staffPort;
        this.examService = examService;
        this.prescriptionService = prescriptionService;
        this.examRequestMapper = examRequestMapper;
        this.scenarioRunner = scenarioRunnerProvider.getIfAvailable();
        this.objectMapper = objectMapper;
    }

    @GetMapping("/scenarios")
    public ApiResponse<MockScenarioView> scenarios() {
        return ok(buildScenarios());
    }

    @PostMapping("/outpatient-visits/simulate-arrival")
    public ApiResponse<OutpatientPort.OutpatientCheckInView> simulateArrival(
            @RequestBody(required = false) SimulateArrivalCommand command
    ) {
        String doctorId = textOrDefault(command == null ? null : command.doctorId(), "3001");
        String departmentId = textOrDefault(command == null ? null : command.departmentId(), "1001");
        String patientId = textOrDefault(command == null ? null : command.patientId(), "10001");
        LocalDate visitDate = command != null && command.visitDate() != null
                ? command.visitDate() : LocalDate.now(SHANGHAI);
        boolean autoCheckIn = command == null || command.autoCheckIn() == null || command.autoCheckIn();
        return ok(stubOutpatientPort.simulatePatientArrival(
                doctorId, departmentId, patientId, visitDate, autoCheckIn));
    }

    @PostMapping("/outpatient-visits/{registrationId}/complete")
    public ApiResponse<OutpatientPort.OutpatientCallView> completeOutpatientVisit(
            @PathVariable String registrationId,
            @RequestBody(required = false) CompleteVisitCommand command
    ) {
        String doctorId = resolveCompleteDoctorId(command);
        return ok(stubOutpatientPort.completeVisit(registrationId, doctorId));
    }

    private String resolveCompleteDoctorId(CompleteVisitCommand command) {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication != null && authentication.getPrincipal() instanceof AuthenticatedActor actor
                && actor.isStaff()) {
            StaffPort.DoctorIdentity identity;
            try {
                identity = staffPort.getDoctorByUser(actor.userId());
            } catch (DomainExceptions.ResourceNotFoundException
                     | DomainExceptions.AccessDeniedForResourceException ex) {
                throw new DomainExceptions.AccessDeniedForResourceException("当前账号没有可用的医生档案");
            } catch (DomainExceptions.ExternalServiceException ex) {
                throw ex;
            } catch (RuntimeException ex) {
                throw new DomainExceptions.AccessDeniedForResourceException("当前账号没有可用的医生档案");
            }
            if (identity == null || !notBlank(identity.doctorId())) {
                throw new DomainExceptions.AccessDeniedForResourceException("当前账号没有可用的医生档案");
            }
            return identity.doctorId().trim();
        }
        return command == null ? null : trimToNull(command.doctorId());
    }

    @PostMapping("/pay-orders/{payOrderNo}/pay")
    public ApiResponse<BillingPort.PayOrderStatusView> payOrder(@PathVariable String payOrderNo) {
        stubBillingPort.markPaid(payOrderNo);
        return ok(stubBillingPort.queryPayOrder(payOrderNo));
    }

    @PostMapping("/exam-requests/{examRequestId}/complete")
    public ApiResponse<ExamRequestView> completeExamRequest(
            @PathVariable String examRequestId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody(required = false) ExamCompleteCommand command
    ) {
        long requestId = parseLong(examRequestId, "检查分项编号");
        ExamRequestEntity existing = examRequestMapper.selectById(requestId);
        if (existing == null) {
            throw new DomainExceptions.ResourceNotFoundException("检查分项不存在: " + examRequestId);
        }
        if ("DONE".equals(existing.getExamState())) {
            return ok(toExamRequestView(existing));
        }
        String examResult = command != null && notBlank(command.examResult())
                ? command.examResult().trim()
                : "模拟检查完成：结果已回写（演示数据）";
        String resultFileId = command != null && notBlank(command.resultFileId())
                ? command.resultFileId().trim()
                : "990001";
        ExamExecutionRequest request = new ExamExecutionRequest(
                "DONE",
                command == null ? null : trimToNull(command.equipmentId()),
                command == null ? null : trimToNull(command.assignReason()),
                examResult,
                resultFileId,
                command == null ? null : trimToNull(command.finishTime()),
                command == null ? null : trimToNull(command.executorDoctorId())
        );
        String key = notBlank(idempotencyKey)
                ? clip(idempotencyKey.trim(), 64)
                : clip("mock-exam-" + requestId + "-DONE", 64);
        ExamRequestView view = withServiceActor(
                Set.of("shen.exam:write"),
                () -> examService.internalExecution(Long.toString(requestId), key, request));
        return ok(view);
    }

    @PostMapping("/prescriptions/{prescriptionNo}/pharmacy-event")
    public ApiResponse<PrescriptionView> pharmacyEvent(
            @PathVariable String prescriptionNo,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody(required = false) PharmacyEventCommand command
    ) {
        if (command == null || !notBlank(command.pharmacyStatus())) {
            throw new DomainExceptions.ValidationException("pharmacyStatus 不能为空");
        }
        String target = command.pharmacyStatus().trim().toUpperCase();
        if (!PHARMACY_TARGETS.contains(target)) {
            throw new DomainExceptions.ValidationException("不支持的药房目标状态: " + target);
        }
        PrescriptionView result = withServiceActor(Set.of("shen.rx:read", "shen.rx:write"), () -> {
            PrescriptionView currentView = prescriptionService.internalGetPrescription(prescriptionNo);
            String current = currentView.pharmacyStatus();
            if (target.equals(current)) {
                return currentView;
            }
            if (current == null || TERMINAL_PHARMACY_STATUSES.contains(current)) {
                throw new DomainExceptions.StateConflictException("处方已处于终态，禁止继续推进: " + current);
            }
            if ("RETURNED".equals(target) || "REJECTED".equals(target)) {
                if ("CONFIRMED".equals(current)) {
                    currentView = applyPharmacyStep(
                            prescriptionNo, currentView, "CHECKED_IN", idempotencyKey, command);
                    current = "CHECKED_IN";
                }
                if (!List.of("CHECKED_IN", "CALLED", "REVIEWED", "WAIT_PAY").contains(current)) {
                    throw new DomainExceptions.StateConflictException(
                            "当前处方状态不可推进到 " + target + ": " + current);
                }
                return applyPharmacyStep(prescriptionNo, currentView, target, idempotencyKey, command);
            }
            if ("CONFIRMED".equals(current)) {
                currentView = applyPharmacyStep(
                        prescriptionNo, currentView, "CHECKED_IN", idempotencyKey, command);
                current = "CHECKED_IN";
            }
            int currentIndex = PHARMACY_PATH.indexOf(current);
            int targetIndex = PHARMACY_PATH.indexOf(target);
            if (currentIndex < 0 || targetIndex < 0) {
                throw new DomainExceptions.StateConflictException(
                        "当前处方状态不可推进到 " + target + ": " + current);
            }
            if (targetIndex < currentIndex) {
                throw new DomainExceptions.StateConflictException(
                        "当前处方状态已超过目标状态: " + current + " -> " + target);
            }
            PrescriptionView latest = currentView;
            for (int index = currentIndex + 1; index <= targetIndex; index++) {
                latest = applyPharmacyStep(
                        prescriptionNo, latest, PHARMACY_PATH.get(index), idempotencyKey, command);
            }
            return latest;
        });
        return ok(result);
    }

    @PostMapping("/reset")
    public ApiResponse<MockScenarioView> reset() {
        if (scenarioRunner != null) {
            scenarioRunner.resetDemoQueue();
        } else {
            stubOutpatientPort.seedLocalDemoQueue(LocalDate.now(SHANGHAI));
        }
        return ok(buildScenarios());
    }

    private PrescriptionView applyPharmacyStep(
            String prescriptionNo,
            PrescriptionView current,
            String step,
            String idempotencyKey,
            PharmacyEventCommand command
    ) {
        String payOrderNo = null;
        String payStatus = null;
        String payerUserId = null;
        String reviewResult = null;
        String returnReason = null;
        JsonNode shortages = null;
        if ("DISPENSED".equals(step)) {
            payStatus = notBlank(command.payStatus()) ? command.payStatus().trim() : "PAID";
            payOrderNo = notBlank(command.payOrderNo())
                    ? clip(command.payOrderNo().trim(), 32)
                    : clip("MOCKPAY-" + prescriptionNo, 32);
            payerUserId = current.patientId();
        }
        if ("REVIEWED".equals(step)) {
            reviewResult = notBlank(command.reviewResult()) ? command.reviewResult().trim() : "PASS";
        }
        if ("RETURNED".equals(step) || "REJECTED".equals(step)) {
            if (notBlank(command.returnReason())) {
                returnReason = command.returnReason().trim();
            } else {
                returnReason = "RETURNED".equals(step) ? "演示模拟缺药退回" : "演示模拟药师驳回";
            }
            if (command.shortages() != null && command.shortages().isArray()) {
                shortages = command.shortages();
            } else if ("RETURNED".equals(step)) {
                shortages = defaultShortages(current);
            }
        }
        String key = clip(
                (notBlank(idempotencyKey) ? idempotencyKey.trim() : "mock-rx-" + prescriptionNo)
                        + "-" + step.toLowerCase(),
                64);
        PharmacyStatusRequest request = new PharmacyStatusRequest(
                step,
                payOrderNo,
                payStatus,
                payerUserId,
                null,
                shortages,
                null,
                null,
                reviewResult,
                null,
                returnReason,
                null,
                null
        );
        return prescriptionService.updatePharmacyStatus(prescriptionNo, key, request);
    }

    private JsonNode defaultShortages(PrescriptionView current) {
        ArrayNode array = objectMapper.createArrayNode();
        ObjectNode row = array.addObject();
        if (current.items() != null && !current.items().isEmpty()) {
            row.put("drugId", current.items().get(0).drugId());
            row.put("drugName", current.items().get(0).drugName());
            row.put("required", current.items().get(0).drugNumber());
        } else {
            row.put("drugId", "5");
            row.put("drugName", "演示药品");
        }
        row.put("available", 0);
        row.put("reason", "演示模拟缺药");
        return array;
    }

    private MockScenarioView buildScenarios() {
        LocalDate today = LocalDate.now(SHANGHAI);
        List<QueueScenario> queue = stubOutpatientPort.listAllEntriesForDate(today).stream()
                .map(item -> new QueueScenario(
                        item.registrationId(),
                        item.patientId(),
                        item.doctorId(),
                        item.departmentId(),
                        item.visitDate() == null ? null : item.visitDate().toString(),
                        item.queueNo(),
                        item.status(),
                        allergyStatusOf(item.patientId()),
                        allergyLabelOf(item.patientId())
                ))
                .toList();
        List<PatientHint> hints = List.of(
                new PatientHint("10001", "NONE_KNOWN", "无已知过敏（已核实）"),
                new PatientHint("10002", "UNKNOWN", "过敏史未核实（红线警示）"),
                new PatientHint("10005", "HAS_ALLERGY", "青霉素重度过敏 + 头孢克洛待核实")
        );
        List<QuickExam> exams = List.of(
                new QuickExam("21", "血常规", "INSPECTION"),
                new QuickExam("35", "胸部 CT", "CHECK"),
                new QuickExam("36", "心电图", "CHECK")
        );
        List<QuickDrug> drugs = List.of(
                new QuickDrug("5", "阿莫西林胶囊"),
                new QuickDrug("6", "布洛芬缓释胶囊"),
                new QuickDrug("7", "头孢克肟胶囊"),
                new QuickDrug("8", "左氧氟沙星片"),
                new QuickDrug("9", "奥司他韦胶囊")
        );
        return new MockScenarioView(queue, hints, exams, drugs);
    }

    private static String allergyStatusOf(String patientId) {
        return switch (patientId == null ? "" : patientId) {
            case "10001" -> "NONE_KNOWN";
            case "10002" -> "UNKNOWN";
            case "10005" -> "HAS_ALLERGY";
            default -> null;
        };
    }

    private static String allergyLabelOf(String patientId) {
        return switch (patientId == null ? "" : patientId) {
            case "10001" -> "无已知过敏（已核实）";
            case "10002" -> "过敏史未核实（红线警示）";
            case "10005" -> "青霉素重度过敏 + 头孢克洛待核实";
            default -> "未加载过敏档案";
        };
    }

    private static ExamRequestView toExamRequestView(ExamRequestEntity row) {
        return new ExamRequestView(
                Long.toString(row.getId()),
                idText(row.getMedicalTechnologyId()),
                row.getExamType(),
                row.getRequestInfo(),
                row.getItemName(),
                row.getItemPrice(),
                row.getQuantity(),
                row.getExamState(),
                row.getCheckInStatus(),
                idText(row.getEquipmentId()),
                row.getAssignReason(),
                row.getExamResult(),
                idText(row.getResultFileId()),
                toOffset(row.getFinishTime()),
                idText(row.getExecutorDoctorId())
        );
    }

    private static OffsetDateTime toOffset(LocalDateTime time) {
        return time == null ? null : time.atOffset(ZoneOffset.UTC);
    }

    private static String idText(Long id) {
        return id == null ? null : Long.toString(id);
    }

    private static long parseLong(String raw, String label) {
        if (raw == null || raw.isBlank()) {
            throw new DomainExceptions.ValidationException(label + "不能为空");
        }
        try {
            long value = Long.parseLong(raw.trim());
            if (value <= 0) {
                throw new NumberFormatException("non-positive");
            }
            return value;
        } catch (NumberFormatException ex) {
            throw new DomainExceptions.ValidationException(label + "格式错误");
        }
    }

    private static String textOrDefault(String raw, String fallback) {
        return notBlank(raw) ? raw.trim() : fallback;
    }

    private static String trimToNull(String raw) {
        return notBlank(raw) ? raw.trim() : null;
    }

    private static boolean notBlank(String value) {
        return value != null && !value.isBlank();
    }

    private static String clip(String value, int max) {
        if (value == null) {
            return "";
        }
        return value.length() <= max ? value : value.substring(0, max);
    }

    /**
     * 临时切换内部服务身份并在 finally 中还原原 SecurityContext，回调异常也不污染线程上下文。
     */
    public static <T> T withServiceActor(Set<String> scopes, Supplier<T> action) {
        Authentication previous = SecurityContextHolder.getContext().getAuthentication();
        try {
            AuthenticatedActor actor = new AuthenticatedActor(
                    "90003",
                    "mock_sandbox",
                    Set.of(RoleCode.ADMIN),
                    Set.of(),
                    "1001",
                    "MOCK_SANDBOX",
                    scopes == null ? Set.of() : scopes,
                    null
            );
            SecurityContextHolder.getContext().setAuthentication(new ActorAuthenticationToken(actor));
            return action.get();
        } finally {
            if (previous == null) {
                SecurityContextHolder.clearContext();
            } else {
                SecurityContextHolder.getContext().setAuthentication(previous);
            }
        }
    }

    private <T> ApiResponse<T> ok(T data) {
        return ApiResponse.ok(data, TraceContext.currentTraceId());
    }

    public record SimulateArrivalCommand(
            String doctorId,
            String departmentId,
            String patientId,
            LocalDate visitDate,
            Boolean autoCheckIn
    ) {
    }

    public record CompleteVisitCommand(String doctorId) {
    }

    public record ExamCompleteCommand(
            String examResult,
            String resultFileId,
            String equipmentId,
            String assignReason,
            String finishTime,
            String executorDoctorId
    ) {
    }

    public record PharmacyEventCommand(
            String pharmacyStatus,
            String returnReason,
            JsonNode shortages,
            String payStatus,
            String payOrderNo,
            String reviewResult,
            String reviewRemark
    ) {
    }

    public record MockScenarioView(
            List<QueueScenario> outpatientQueue,
            List<PatientHint> patientHints,
            List<QuickExam> quickExams,
            List<QuickDrug> quickDrugs
    ) {
    }

    public record QueueScenario(
            String registrationId,
            String patientId,
            String doctorId,
            String departmentId,
            String visitDate,
            Integer queueNo,
            String status,
            String allergyStatus,
            String allergyLabel
    ) {
    }

    public record PatientHint(String patientId, String allergyStatus, String label) {
    }

    public record QuickExam(String id, String name, String examType) {
    }

    public record QuickDrug(String id, String name) {
    }
}
