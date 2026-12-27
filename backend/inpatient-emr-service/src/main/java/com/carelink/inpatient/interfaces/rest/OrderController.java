package com.carelink.inpatient.interfaces.rest;

import jakarta.validation.Valid;

import com.carelink.inpatient.application.common.PageResult;

import com.carelink.inpatient.application.order.OrderCommandService;
import com.carelink.inpatient.application.order.OrderModels.Order;
import com.carelink.inpatient.application.order.OrderModels.OrderCancelRequest;
import com.carelink.inpatient.application.order.OrderModels.OrderCreateRequest;
import com.carelink.inpatient.application.order.OrderModels.OrderStopRequest;
import com.carelink.inpatient.application.order.OrderModels.ReasonRequest;
import com.carelink.inpatient.application.order.OrderModels.SkinTestResultRequest;
import com.carelink.inpatient.application.order.OrderModels.VersionedActionRequest;
import com.carelink.inpatient.application.order.OrderQueryService;
import com.carelink.inpatient.infrastructure.security.TraceContext;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/inpatient/v1")
public class OrderController {

    private final OrderQueryService queries;
    private final OrderCommandService commands;

    public OrderController(OrderQueryService queries, OrderCommandService commands) {
        this.queries = queries;
        this.commands = commands;
    }

    @PostMapping("/encounters/{encounterId}/orders")
    public ResponseEntity<ApiResponse<Order>> create(
            @PathVariable String encounterId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody(required = false) OrderCreateRequest command
    ) {
        return created(commands.create(encounterId, idempotencyKey, command));
    }

    @GetMapping("/encounters/{encounterId}/orders")
    public ApiResponse<PageResult<Order>> list(
            @PathVariable String encounterId,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String orderType,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size
    ) {
        return ok(queries.list(encounterId, status, orderType, page, size));
    }

    @GetMapping("/orders/{orderId}")
    public ApiResponse<Order> get(@PathVariable String orderId) {
        return ok(queries.get(orderId));
    }

    @PostMapping("/orders/{orderId}/submit")
    public ApiResponse<Order> submit(
            @PathVariable String orderId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody(required = false) VersionedActionRequest command
    ) {
        return ok(commands.submit(orderId, idempotencyKey, command));
    }

    @PostMapping("/orders/{orderId}/verify")
    public ApiResponse<Order> verify(
            @PathVariable String orderId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody(required = false) VersionedActionRequest command
    ) {
        return ok(commands.verify(orderId, idempotencyKey, command));
    }

    /** D-03 皮试结果录入（护士）：NEGATIVE / POSITIVE，校对前录入并审计。 */
    @PostMapping("/orders/{orderId}/items/{itemId}/skin-test")
    public ApiResponse<Order> recordSkinTest(
            @PathVariable String orderId,
            @PathVariable String itemId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody(required = false) SkinTestResultRequest command
    ) {
        return ok(commands.recordSkinTest(orderId, itemId, idempotencyKey, command));
    }

    @PostMapping("/orders/{orderId}/reject")
    public ApiResponse<Order> reject(
            @PathVariable String orderId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody(required = false) ReasonRequest command
    ) {
        return ok(commands.reject(orderId, idempotencyKey, command));
    }

    @PostMapping("/orders/{orderId}/stop")
    public ApiResponse<Order> stop(
            @PathVariable String orderId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody(required = false) OrderStopRequest command
    ) {
        return ok(commands.stop(orderId, idempotencyKey, command));
    }

    @PostMapping("/orders/{orderId}/cancel")
    public ApiResponse<Order> cancel(
            @PathVariable String orderId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody(required = false) OrderCancelRequest command
    ) {
        return ok(commands.cancel(orderId, idempotencyKey, command));
    }

    private <T> ApiResponse<T> ok(T data) {
        return ApiResponse.ok(data, TraceContext.currentTraceId());
    }

    private <T> ResponseEntity<ApiResponse<T>> created(T data) {
        return ResponseEntity.status(HttpStatus.CREATED).body(ok(data));
    }
}
