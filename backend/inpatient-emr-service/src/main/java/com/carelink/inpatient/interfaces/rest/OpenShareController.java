package com.carelink.inpatient.interfaces.rest;

import com.carelink.inpatient.application.config.ConfigModels.BedView;
import com.carelink.inpatient.application.emr.EmrModels.EmrRecord;
import com.carelink.inpatient.application.encounter.EncounterModels.Encounter;
import com.carelink.inpatient.application.encounter.EncounterModels.InpatientSummary;
import com.carelink.inpatient.application.nursing.NursingModels.NurseWorkload;
import com.carelink.inpatient.application.order.OrderModels.Order;
import com.carelink.inpatient.application.share.OpenShareService;
import com.carelink.inpatient.infrastructure.security.TraceContext;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 模块 J 对外只读共享（J-01～J-06），全部 GET，不写库。
 */
@RestController
@RequestMapping("/open/inpatient/v1")
public class OpenShareController {

    private final OpenShareService shares;

    public OpenShareController(OpenShareService shares) {
        this.shares = shares;
    }

    @GetMapping("/inpatients/{inpatientNo}/summary")
    public ApiResponse<InpatientSummary> summary(@PathVariable String inpatientNo) {
        return ok(shares.summary(inpatientNo));
    }

    @GetMapping("/inpatients/{inpatientNo}/status")
    public ApiResponse<Encounter> status(@PathVariable String inpatientNo) {
        return ok(shares.status(inpatientNo));
    }

    @GetMapping("/wards/{wardId}/bed-availability")
    public ApiResponse<List<BedView>> bedAvailability(
            @PathVariable String wardId,
            @RequestParam(required = false) String roomTypeId,
            @RequestParam(required = false) String careLevelId,
            @RequestParam(required = false) Boolean isolationRequired
    ) {
        return ok(shares.bedAvailability(wardId, roomTypeId, careLevelId, isolationRequired));
    }

    @GetMapping("/encounters/{encounterId}/active-orders")
    public ApiResponse<List<Order>> activeOrders(@PathVariable String encounterId) {
        return ok(shares.activeOrders(encounterId));
    }

    @GetMapping("/encounters/{encounterId}/emr-records")
    public ApiResponse<List<EmrRecord>> emrRecords(
            @PathVariable String encounterId,
            @RequestParam(required = false) String recordType,
            @RequestParam(required = false) String status
    ) {
        return ok(shares.emrRecords(encounterId, recordType, status));
    }

    @GetMapping("/wards/{wardId}/workload")
    public ApiResponse<List<NurseWorkload>> workload(
            @PathVariable String wardId,
            @RequestParam(required = false) String date,
            @RequestParam(required = false) String shiftCode
    ) {
        return ok(shares.workload(wardId, date, shiftCode));
    }

    private <T> ApiResponse<T> ok(T data) {
        return ApiResponse.ok(data, TraceContext.currentTraceId());
    }
}
