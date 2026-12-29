package com.carelink.inpatient.infrastructure.integration.joint;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;

import java.util.List;

/**
 * 余组账号认证客户端（AUTH-02 登录 + /api/v1/auth/me 实时复核）。
 *
 * <p>与余组业务客户端分离：业务接口走私网 {@code carelink.common-base-url}
 * （余组私网入口仅暴露 /internal/**），认证接口走独立配置
 * {@code carelink.yu-auth-base-url}（环境变量 CARELINK_YU_AUTH_BASE_URL），
 * 联调时填余组公网入口；未单独配置时回落 common 地址，兼容余组单入口部署。
 * 本客户端不携带服务令牌/内部密钥（见 {@link YuAuthFeignConfig}），
 * 避免内部凭据经公网入口外发。</p>
 */
@FeignClient(
        name = "carelink-yu-auth",
        contextId = "yuAuth",
        url = "${carelink.yu-auth-base-url}",
        configuration = YuAuthFeignConfig.class
)
public interface YuAuthFeignClient {

    /** 余组实时登录账号资料（与余组 AuthController.me() 完全一致）。 */
    @GetMapping("/api/v1/auth/me")
    RemoteEnvelope<YuAuthAccount> getAuthMe(@RequestHeader("Authorization") String authorization);

    /**
     * 余组真实登录（AUTH-02）：账号密码换取余组 JWT。仅供沈组登录代理转发，
     * 调用方不得记录请求密码与返回 token，失败原文不得透传前端。
     */
    @PostMapping("/api/v1/auth/login")
    RemoteEnvelope<YuLoginResult> login(@RequestBody YuLoginRequest request);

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
