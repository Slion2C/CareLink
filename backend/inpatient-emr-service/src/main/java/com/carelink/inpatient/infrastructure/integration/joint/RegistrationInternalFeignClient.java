package com.carelink.inpatient.infrastructure.integration.joint;

import com.carelink.inpatient.application.port.OutpatientPort;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;

/**
 * R026、R035 + R020 签到、R021 完成就诊、R024 订单查询（均为余组内部版）。
 *
 * <p>余组私网入口仅暴露 {@code /internal/**}，R020/R021/R024 已上线内部版
 * {@code /internal/v1/registration/orders...}，以服务令牌 + {@code X-Actor-User-Id}
 * 判操作人（患者本人自助 / 接诊医生代签双通道，重复签到幂等 200）。
 * 调用失败时由 {@link JointOutpatientAdapter} 降级为本地队列状态，不阻断门诊流程。
 */
@FeignClient(
        name = "carelink-registration-internal",
        contextId = "registrationInternal",
        url = "${carelink.registration-base-url}",
        configuration = JointFeignConfig.class
)
public interface RegistrationInternalFeignClient {

    @GetMapping("/internal/v1/registration/orders/visit-valid")
    RemoteEnvelope<OutpatientPort.VisitValidity> visitValid(
            @RequestParam("registrationId") String registrationId,
            @RequestParam("patientId") String patientId,
            @RequestParam(value = "visitDate", required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate visitDate
    );

    @GetMapping("/internal/v1/registration/orders/{registrationId}/summary")
    RemoteEnvelope<OutpatientPort.RegistrationSummary> summary(
            @PathVariable("registrationId") String registrationId,
            @RequestParam("patientId") String patientId
    );

    /** R020 签到：仅 RESERVED → CHECKED_IN，返回 Order（含 queueNo、checkedInAt/checkInTime）。 */
    @PostMapping("/internal/v1/registration/orders/{id}/check-in")
    RemoteEnvelope<RegistrationOrderView> checkInOrder(
            @PathVariable("id") String registrationId,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @RequestHeader(value = "X-Actor-User-Id", required = false) String actorUserId,
            @RequestBody OperatorRequest request
    );

    /** R021 完成就诊：RESERVED/CHECKED_IN → VISITED，返回 Order。 */
    @PostMapping("/internal/v1/registration/orders/{id}/visit-complete")
    RemoteEnvelope<RegistrationOrderView> visitCompleteOrder(
            @PathVariable("id") String registrationId,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @RequestHeader(value = "X-Actor-User-Id", required = false) String actorUserId,
            @RequestBody OperatorRequest request
    );

    /** R024 订单查询：patientId/doctorId/visitDate 等过滤，返回 Page&lt;Order&gt;。 */
    @GetMapping("/internal/v1/registration/orders")
    RemoteEnvelope<RegistrationOrderPage> orders(
            @RequestParam(value = "patientId", required = false) String patientId,
            @RequestParam(value = "doctorId", required = false) String doctorId,
            @RequestParam(value = "visitDate", required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate visitDate,
            @RequestParam(value = "visitDateStart", required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate visitDateStart,
            @RequestParam(value = "visitDateEnd", required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate visitDateEnd,
            @RequestParam(value = "status", required = false) String status,
            @RequestParam(value = "page", required = false) Integer page,
            @RequestParam(value = "size", required = false) Integer size
    );

    /** R020/R021 请求体（余组旧稿 operatorId?/remark?；04 文档为无参，多传字段请余组忽略）。 */
    record OperatorRequest(String operatorId, String remark) {
    }

    /**
     * R020/R021/R024 返回的 Order/RegistrationVO 子集；两版文档字段名差异
     * （departmentId/deptId、checkedInAt/checkInTime、visitFinishedAt/visitFinishTime）双收。
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    record RegistrationOrderView(
            String registrationId,
            String patientId,
            String doctorId,
            String departmentId,
            String deptId,
            LocalDate visitDate,
            String startTime,
            String endTime,
            Integer queueNo,
            String status,
            OffsetDateTime checkedInAt,
            OffsetDateTime checkInTime,
            OffsetDateTime visitFinishedAt,
            OffsetDateTime visitFinishTime,
            String userId
    ) {
        public RegistrationOrderView(String registrationId, String patientId, String doctorId,
                                     String departmentId, String deptId, LocalDate visitDate,
                                     String startTime, String endTime, Integer queueNo, String status,
                                     OffsetDateTime checkedInAt, OffsetDateTime checkInTime,
                                     OffsetDateTime visitFinishedAt, OffsetDateTime visitFinishTime) {
            this(registrationId, patientId, doctorId, departmentId, deptId, visitDate, startTime,
                    endTime, queueNo, status, checkedInAt, checkInTime, visitFinishedAt, visitFinishTime, null);
        }

        public String effectiveDepartmentId() {
            return departmentId != null && !departmentId.isBlank() ? departmentId : deptId;
        }

        public OffsetDateTime effectiveCheckedInAt() {
            return checkedInAt != null ? checkedInAt : checkInTime;
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record RegistrationOrderPage(
            List<RegistrationOrderView> items,
            Integer page,
            Integer size,
            Long total
    ) {
    }
}
