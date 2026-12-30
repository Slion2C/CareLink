package com.carelink.inpatient.infrastructure.integration.joint;

import com.carelink.inpatient.application.port.FilePort;
import com.carelink.inpatient.application.port.NotificationPort;
import com.carelink.inpatient.application.port.PatientPort;
import com.carelink.inpatient.application.port.StaffPort;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.multipart.MultipartFile;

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

    // 余组登录与 /api/v1/auth/me 不在本客户端：私网入口仅暴露 /internal/**，
    // 认证走 YuAuthFeignClient 的独立地址（carelink.yu-auth-base-url）。

    /**
     * 统一登录跳转一次性 code 换 JWT（余组内部接口，私网 + 服务令牌由
     * JointFeignConfig 注入）。余组尚未实现时调用方容错统一中文报错；
     * code 单次使用、短过期，调用方不得记录 code 与返回 token。
     */
    @PostMapping("/internal/v1/auth/exchange")
    RemoteEnvelope<YuExchangeResult> exchangeAuthCode(@RequestBody YuExchangeRequest request);

    /** 工作台会话复核：X-Workspace-Token 直接填 token，无 Bearer 前缀。 */
    @GetMapping("/internal/v1/auth/me")
    RemoteEnvelope<YuWorkspaceUser> getWorkspaceMe(
            @RequestHeader("X-Workspace-Token") String workspaceToken);

    /** 工作台退出：注销本次余组登录会话。 */
    @PostMapping("/internal/v1/auth/logout")
    RemoteEnvelope<Object> logoutWorkspace(
            @RequestHeader("X-Workspace-Token") String workspaceToken);

    /** 换码请求：仅一次性 code，不带用户凭据。 */
    record YuExchangeRequest(String code) {
    }

    /** 换码结果（15 号文档）：token 为工作台专用 JWT，user 含绑定 target。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    record YuExchangeResult(String token, YuWorkspaceUser user) {
    }

    /** 工作台用户：userId 为账号 ID，target 为余组绑定的工作台。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    record YuWorkspaceUser(
            String userId,
            String username,
            String realName,
            List<String> roles,
            String target,
            String expiresAt,
            String status
    ) {
    }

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
            @RequestPart("file") MultipartFile file,
            @RequestParam("bizType") String bizType,
            @RequestParam("bizId") String bizId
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

}
