package com.carelink.inpatient.infrastructure.integration.joint;

import com.carelink.inpatient.application.port.LiDrugPort;
import com.carelink.inpatient.application.port.LiExamPort;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.carelink.inpatient.infrastructure.json.SharedObjectMapper;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;

import java.util.List;

/**
 * 李组检查/检验内部接口 /internal/li/v1（LI-CAT-01/02、LI-EXAM-01～05、LI-AI-01）。
 */
@FeignClient(
        name = "carelink-li-internal",
        contextId = "liInternal",
        url = "${carelink.li-base-url}",
        configuration = LiJointFeignConfig.class
)
public interface LiInternalFeignClient {

    @GetMapping("/internal/li/v1/medical-technologies")
    RemoteEnvelope<LiExamPort.PortPage<LiExamPort.MedicalTechItem>> listMedicalTechnologies(
            @RequestParam(value = "techType", required = false) String techType,
            @RequestParam(value = "keyword", required = false) String keyword,
            @RequestParam(value = "enabled", required = false) Boolean enabled,
            @RequestParam(value = "page", required = false) Integer page,
            @RequestParam(value = "size", required = false) Integer size
    );

    @GetMapping("/internal/li/v1/medical-technologies/{medicalTechnologyId}")
    RemoteEnvelope<LiExamPort.MedicalTechItem> getMedicalTechnology(
            @PathVariable("medicalTechnologyId") String medicalTechnologyId
    );

    @PostMapping("/internal/li/v1/exam-executions")
    RemoteEnvelope<LiExamPort.ExamExecutionPushResult> pushExamExecution(
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @RequestBody LiExamPort.ExamExecutionPushRequest request
    );

    @PostMapping("/internal/li/v1/exam-executions/{examOrderId}/cancel")
    RemoteEnvelope<LiExamPort.ExamExecutionCancelResult> cancelExamExecution(
            @PathVariable("examOrderId") String examOrderId,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @RequestBody LiExamPort.ExamExecutionCancelRequest request
    );

    @GetMapping("/internal/li/v1/exam-reports")
    RemoteEnvelope<List<LiExamPort.LiExamReport>> listExamReports(
            @RequestParam("registrationId") String registrationId,
            @RequestHeader(value = "X-CareLink-Grant", required = false) String grant
    );

    @GetMapping("/internal/li/v1/lis-results")
    RemoteEnvelope<List<LiExamPort.LiLabResult>> listLisResults(
            @RequestParam("registrationId") String registrationId,
            @RequestHeader(value = "X-CareLink-Grant", required = false) String grant
    );

    @GetMapping("/internal/li/v1/exam-requests/{examRequestId}/result")
    RemoteEnvelope<LiExamPort.LiExamRequestResult> getExamRequestResult(
            @PathVariable("examRequestId") String examRequestId,
            @RequestHeader(value = "X-CareLink-Grant", required = false) String grant
    );

    @GetMapping("/internal/li/v1/exam-orders/{examOrderId}/diagnosis-advice")
    RemoteEnvelope<LiExamPort.LiDiagnosisAdvice> getDiagnosisAdvice(
            @PathVariable("examOrderId") String examOrderId,
            @RequestHeader(value = "X-CareLink-Grant", required = false) String grant
    );

    // ---- LI-DRUG-01~04 药品与用药安全 ----

    @GetMapping("/internal/li/v1/drugs")
    RemoteEnvelope<DrugList> listDrugs(
            @RequestParam(value = "keyword", required = false) String keyword
    );

    @GetMapping("/internal/li/v1/drugs/{drugId}")
    RemoteEnvelope<LiDrugPort.LiDrugItem> getDrug(
            @PathVariable("drugId") String drugId
    );

    @PostMapping("/internal/li/v1/drugs/stock-check")
    RemoteEnvelope<LiDrugPort.StockCheckResult> checkStock(
            @RequestBody LiDrugPort.StockCheckRequest request
    );

    @PostMapping("/internal/li/v1/drugs/interaction-check")
    RemoteEnvelope<LiDrugPort.InteractionCheckResult> checkInteractions(
            @RequestBody LiInteractionCheckRequest request
    );

    /** LI-WS-08 处方助手（AI 审方意见）：李组工作站接口，沈组开方时一并调用展示。 */
    @PostMapping("/api/li/v1/pharmacy-reviews/ai")
    RemoteEnvelope<PrescriptionAssistantReply> prescriptionAssistant(
            @RequestBody LiPrescriptionAssistantRequest request
    );

    record LiPrescriptionAssistantRequest(List<LiDrugPort.AssistantItem> items) {
    }

    /** 助手返回宽容解析：意见文本字段名未定版，逐个候选匹配，嵌套一层也认。 */
    record PrescriptionAssistantReply(String message) {
        @JsonCreator
        public static PrescriptionAssistantReply fromJson(JsonNode node) {
            return new PrescriptionAssistantReply(extract(node));
        }

        private static String extract(JsonNode node) {
            if (node == null || node.isNull()) {
                return null;
            }
            if (node.isTextual()) {
                return blankToNull(node.asText());
            }
            for (String name : new String[] {"aiOpinion", "reviewOpinion", "opinion", "advice",
                    "suggestion", "message", "content", "remark", "result", "text"}) {
                JsonNode value = node.get(name);
                if (value != null && value.isTextual() && !value.asText().isBlank()) {
                    return value.asText().trim();
                }
            }
            for (String name : new String[] {"data", "review", "assistant"}) {
                String nested = extract(node.get(name));
                if (nested != null) {
                    return nested;
                }
            }
            return null;
        }

        private static String blankToNull(String raw) {
            return raw == null || raw.isBlank() ? null : raw.trim();
        }
    }

    /**
     * LI-DRUG-01 响应兼容（2026-12-28 联调实测）：李组真实返回
     * {@code data:{items:[...]}}，沈组旧契约是 {@code data:[...]}，两种形状都解析。
     */
    record DrugList(List<LiDrugPort.LiDrugItem> items) {

        public DrugList {
            items = items == null ? List.of() : items;
        }

        @JsonCreator
        public static DrugList fromJson(JsonNode node) throws JsonProcessingException {
            if (node == null || node.isNull()) {
                return new DrugList(List.of());
            }
            JsonNode array = node.isArray() ? node : firstArrayField(node, "items", "records", "list");
            if (array == null) {
                return new DrugList(List.of());
            }
            var mapper = SharedObjectMapper.INSTANCE;
            List<LiDrugPort.LiDrugItem> items = new java.util.ArrayList<>();
            for (JsonNode entry : array) {
                if (entry != null && !entry.isNull()) {
                    items.add(mapper.treeToValue(entry, LiDrugPort.LiDrugItem.class));
                }
            }
            return new DrugList(items);
        }

        private static JsonNode firstArrayField(JsonNode node, String... names) {
            for (String name : names) {
                JsonNode value = node.get(name);
                if (value != null && value.isArray()) {
                    return value;
                }
            }
            return null;
        }
    }

    /**
     * LI-DRUG-04 请求（2026-12-28 联调实测）：李组只认 {@code {drugIds:[...]}}，
     * 旧 {@code {items:[{drugId,drugName}]}} 直接 400。只发 drugIds（字符串传输，
     * 符合三组 ID 约定），不附带 drugName，避免李组严格校验未知字段。
     */
    record LiInteractionCheckRequest(List<String> drugIds) {
    }
}
