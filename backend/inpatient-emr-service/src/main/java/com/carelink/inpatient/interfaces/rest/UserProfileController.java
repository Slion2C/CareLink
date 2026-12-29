package com.carelink.inpatient.interfaces.rest;

import com.carelink.inpatient.application.auth.UserProfileService;
import com.carelink.inpatient.application.auth.UserProfileService.UserProfileView;
import com.carelink.inpatient.infrastructure.security.TraceContext;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 当前登录人员个人资料端点（需认证；住院与门诊工作站共用）。
 */
@RestController
@RequestMapping("/api/inpatient/v1/auth")
public class UserProfileController {

    private final UserProfileService userProfileService;

    public UserProfileController(UserProfileService userProfileService) {
        this.userProfileService = userProfileService;
    }

    @GetMapping("/me")
    public ApiResponse<UserProfileView> currentProfile() {
        return ApiResponse.ok(userProfileService.currentProfile(), TraceContext.currentTraceId());
    }
}
