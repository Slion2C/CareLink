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
 * R026、R035（内部版）+ R020 签到、R021 完成就诊、R024 订单查询（余组已有 Web 版）。
 *
 * <p>R020/R021/R024 在三组 02/04 与余组预约挂号文档中只有 Web 路径
 * {@code /api/v1/registration/orders...}，无内部版；06 文档曾写内部路径但 10 文档注明
 * 未确认。沈组按已有 Web 路径调用以实现余组零新增接口，
 * <b>待余组确认服务身份调用</b>（鉴权头/可信上下文见变更说明 §3.1、§3.2 第 4 项）：
 * 未确认前调用失败时由 {@link JointOutpatientAdapter} 降级为本地队列状态，不阻断门诊流程。
 * R024 查询参数两版文档不一致（04：visitDate/departmentId；余组旧稿：visitDateStart/
 * visitDateEnd/deptId），此处同传两组参数，余组忽略未知参数即可。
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
    @PostMapping("/api/v1/registration/orders/{id}/check-in")
    RemoteEnvelope<RegistrationOrderView> checkInOrder(
            @PathVariable("id") String registrationId,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @RequestHeader(value = "X-Actor-User-Id", required = false) String actorUserId,
            @RequestBody OperatorRequest request
    );

    /** R021 完成就诊：RESERVED/CHECKED_IN → VISITED，返回 Order。 */
    @PostMapping("/api/v1/registration/orders/{id}/visit-complete")
    RemoteEnvelope<RegistrationOrderView> visitCompleteOrder(
            @PathVariable("id") String registrationId,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @RequestHeader(value = "X-Actor-User-Id", required = false) String actorUserId,
            @RequestBody OperatorRequest request
    );

    /** R024 订单查询：patientId/doctorId/visitDate 等过滤，返回 Page&lt;Order&gt;。 */
    @GetMapping("/api/v1/registration/orders")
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
            OffsetDateTime visitFinishTime
    ) {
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
