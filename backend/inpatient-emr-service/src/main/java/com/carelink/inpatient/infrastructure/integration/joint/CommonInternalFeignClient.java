package com.carelink.inpatient.infrastructure.integration.joint;

import com.carelink.inpatient.application.port.FilePort;
import com.carelink.inpatient.application.port.NotificationPort;
import com.carelink.inpatient.application.port.PatientPort;
import com.carelink.inpatient.application.port.StaffPort;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.core.io.Resource;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;

import java.util.List;

/**
 * COM-01～18（含 v2.0 COM-18 本人关系校验；原 COM-13 过敏查询已下线）。路径以三组联合设计为准。
 */
@FeignClient(
        name = "carelink-common-internal",
        contextId = "commonInternal",
        url = "${carelink.common-base-url}",
        configuration = JointFeignConfig.class
)
public interface CommonInternalFeignClient {

    @GetMapping("/internal/v1/users/{userId}")
    RemoteEnvelope<StaffPort.UserBrief> getUser(@PathVariable("userId") String userId);

    /** 余组实时登录账号资料（与余组 AuthController.me() 完全一致）。 */
    @GetMapping("/api/v1/auth/me")
    RemoteEnvelope<YuAuthAccount> getAuthMe(@RequestHeader("Authorization") String authorization);

    /**
     * 余组真实登录（AUTH-02）：账号密码换取余组 JWT。仅供沈组登录代理转发，
     * 调用方不得记录请求密码与返回 token，失败原文不得透传前端。
     */
    @PostMapping("/api/v1/auth/login")
    RemoteEnvelope<YuLoginResult> login(@RequestBody YuLoginRequest request);

    @GetMapping("/internal/v1/departments")
    RemoteEnvelope<DepartmentItems> listDepartments(
            @RequestParam(value = "enabled", required = false) Boolean enabled,
            @RequestParam(value = "keyword", required = false) String keyword
    );

    @GetMapping("/internal/v1/departments/{departmentId}")
    RemoteEnvelope<StaffPort.DepartmentBrief> getDepartment(@PathVariable("departmentId") String departmentId);

    @GetMapping("/internal/v1/doctors/{doctorId}")
    RemoteEnvelope<StaffPort.DoctorBrief> getDoctor(
            @PathVariable("doctorId") String doctorId,
            @RequestParam(value = "departmentId", required = false) String departmentId,
            @RequestParam(value = "roleCode", required = false) String roleCode,
            @RequestParam(value = "outpatientOnly", required = false) Boolean outpatientOnly
    );

    @PostMapping("/internal/v1/doctors/search")
    RemoteEnvelope<StaffPort.PortPage<StaffPort.DoctorBrief>> searchDoctors(@RequestBody StaffPort.DoctorSearchQuery query);

    @GetMapping("/internal/v1/doctors/by-user/{userId}")
    RemoteEnvelope<StaffPort.DoctorIdentity> getDoctorByUser(@PathVariable("userId") String userId);

    @GetMapping("/internal/v1/nurses/{nurseId}")
    RemoteEnvelope<StaffPort.NurseBrief> getNurse(@PathVariable("nurseId") String nurseId);

    @GetMapping("/internal/v1/nurses")
    RemoteEnvelope<StaffPort.PortPage<StaffPort.NurseBrief>> listNurses(
            @RequestParam(value = "departmentId", required = false) String departmentId,
            @RequestParam(value = "nurseType", required = false) String nurseType,
            @RequestParam(value = "status", required = false) String status,
            @RequestParam(value = "page", required = false) Integer page,
            @RequestParam(value = "size", required = false) Integer size
    );

    @GetMapping("/internal/v1/nurses/by-user/{userId}")
    RemoteEnvelope<StaffPort.NurseIdentity> getNurseByUser(@PathVariable("userId") String userId);

    @GetMapping("/internal/v1/patients/{patientId}/basic")
    RemoteEnvelope<PatientPort.PatientBasic> getPatientBasic(
            @PathVariable("patientId") String patientId,
            @RequestParam("purpose") String purpose,
            @RequestParam(value = "applicationId", required = false) String applicationId,
            @RequestParam(value = "encounterId", required = false) String encounterId,
            @RequestParam(value = "registrationId", required = false) String registrationId,
            @RequestHeader(value = "X-CareLink-Grant", required = false) String grant
    );

    default RemoteEnvelope<PatientPort.PatientBasic> getPatientBasic(
            String patientId, String purpose, String applicationId, String encounterId, String registrationId) {
        return getPatientBasic(patientId, purpose, applicationId, encounterId, registrationId, null);
    }

    @PostMapping("/internal/v1/patients/verify-access")
    RemoteEnvelope<PatientPort.AccessCheckResult> verifyAccess(
            @RequestBody PatientAccessRequest request,
            @RequestHeader(value = "X-CareLink-Grant", required = false) String grant
    );

    default RemoteEnvelope<PatientPort.AccessCheckResult> verifyAccess(PatientAccessRequest request) {
        return verifyAccess(request, null);
    }

    @PostMapping("/internal/v1/patients/batch")
    RemoteEnvelope<PatientBatchData> batchPatients(
            @RequestBody PatientBatchRequest request,
            @RequestHeader(value = "X-CareLink-Grant", required = false) String grant
    );

    default RemoteEnvelope<PatientBatchData> batchPatients(PatientBatchRequest request) {
        return batchPatients(request, null);
    }

    @GetMapping("/internal/v1/patients/{patientId}/self")
    RemoteEnvelope<PatientPort.SelfCheckResult> verifySelf(
            @PathVariable("patientId") String patientId,
            @RequestHeader("X-Actor-User-Id") String userId
    );

    @GetMapping("/internal/v1/files/{fileId}")
    RemoteEnvelope<FilePort.FileMeta> getFileMeta(
            @PathVariable("fileId") String fileId,
            @RequestParam("bizType") String bizType,
            @RequestParam("bizId") String bizId
    );

    @PostMapping(value = "/internal/v1/files", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    RemoteEnvelope<FilePort.FileMeta> uploadFile(
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @RequestPart("file") Resource file,
            @RequestPart("bizType") String bizType,
            @RequestPart("bizId") String bizId
    );

    @GetMapping("/internal/v1/files/{fileId}/download")
    feign.Response downloadFile(
            @PathVariable("fileId") String fileId,
            @RequestParam("bizType") String bizType,
            @RequestParam("bizId") String bizId
    );

    @PostMapping("/internal/v1/notifications")
    RemoteEnvelope<NotificationPort.NotificationBatchResult> sendNotification(
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @RequestBody NotificationRequest request
    );

    record DepartmentItems(List<StaffPort.DepartmentBrief> items) {
    }

    record PatientAccessRequest(
            String patientId,
            String purpose,
            String applicationId,
            String encounterId,
            String registrationId
    ) {
    }

    record PatientBatchRequest(String purpose, List<PatientPort.PatientBatchItem> items) {
    }

    record PatientBatchData(List<PatientPort.PatientBasic> items) {
    }

    record NotificationRequest(
            List<String> userIds,
            String templateCode,
            java.util.Map<String, String> params,
            String bizType,
            String bizId
    ) {
    }

    /** AUTH-02 登录请求：明文密码仅在本次转发内存中存在，不落日志。 */
    record YuLoginRequest(String username, String password) {
    }

    /** AUTH-02 登录结果：token 为余组 JWT，realName 可缺省，扩展字段忽略。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    record YuLoginResult(
            String token,
            String userId,
            String username,
            String realName,
            List<String> roles
    ) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record YuAuthAccount(
            String userId,
            String username,
            String realName,
            String status,
            List<String> roles
    ) {
    }
}
