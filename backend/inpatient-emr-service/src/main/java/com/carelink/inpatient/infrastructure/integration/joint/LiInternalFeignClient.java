package com.carelink.inpatient.infrastructure.integration.joint;

import com.carelink.inpatient.infrastructure.integration.port.LiDrugPort;
import com.carelink.inpatient.infrastructure.integration.port.LiExamPort;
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
        configuration = JointFeignConfig.class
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
            @RequestParam("registrationId") String registrationId
    );

    @GetMapping("/internal/li/v1/lis-results")
    RemoteEnvelope<List<LiExamPort.LiLabResult>> listLisResults(
            @RequestParam("registrationId") String registrationId
    );

    @GetMapping("/internal/li/v1/exam-requests/{examRequestId}/result")
    RemoteEnvelope<LiExamPort.LiExamRequestResult> getExamRequestResult(
            @PathVariable("examRequestId") String examRequestId
    );

    @GetMapping("/internal/li/v1/exam-orders/{examOrderId}/diagnosis-advice")
    RemoteEnvelope<LiExamPort.LiDiagnosisAdvice> getDiagnosisAdvice(
            @PathVariable("examOrderId") String examOrderId
    );

    // ---- LI-DRUG-01~04 药品与用药安全 ----

    @GetMapping("/internal/li/v1/drugs")
    RemoteEnvelope<List<LiDrugPort.LiDrugItem>> listDrugs(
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
            @RequestBody LiDrugPort.InteractionCheckRequest request
    );
}
