package com.carelink.inpatient.infrastructure.integration.joint;

import com.carelink.inpatient.domain.exception.DomainExceptions;
import feign.Request;
import feign.RetryableException;
import feign.Retryer;

import java.util.Collection;
import java.util.Map;

/**
 * 有限重试：仅幂等请求（GET/HEAD/PUT/DELETE，或携带 Idempotency-Key 的写请求）
 * 在连接失败/超时/上游 502/503/504 时最多重试 {@code maxAttempts - 1} 次；
 * 非幂等写不重试，避免重复落单。重试耗尽或不可重试时统一映射为外部依赖不可用，
 * 不把 Feign 内部异常透传给调用方。
 */
public class JointFeignRetryer implements Retryer {

    private final int maxAttempts;
    private final long backoffMs;
    private int attempt = 1;

    public JointFeignRetryer(int maxAttempts, long backoffMs) {
        this.maxAttempts = Math.max(1, maxAttempts);
        this.backoffMs = Math.max(0, backoffMs);
    }

    @Override
    public void continueOrPropagate(RetryableException e) {
        if (!isIdempotent(e.request()) || attempt >= maxAttempts) {
            throw new DomainExceptions.ExternalServiceException(
                    "外部服务调用失败（已尝试 " + attempt + " 次）", e);
        }
        attempt++;
        if (backoffMs > 0) {
            try {
                Thread.sleep(backoffMs * (attempt - 1));
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new DomainExceptions.ExternalServiceException("外部服务调用被中断", interrupted);
            }
        }
    }

    @Override
    public Retryer clone() {
        return new JointFeignRetryer(maxAttempts, backoffMs);
    }

    static boolean isIdempotent(Request request) {
        if (request == null) {
            return false;
        }
        Request.HttpMethod method = request.httpMethod();
        if (method == Request.HttpMethod.GET || method == Request.HttpMethod.HEAD
                || method == Request.HttpMethod.PUT || method == Request.HttpMethod.DELETE) {
            return true;
        }
        Map<String, Collection<String>> headers = request.headers();
        if (headers == null) {
            return false;
        }
        for (Map.Entry<String, Collection<String>> entry : headers.entrySet()) {
            if ("Idempotency-Key".equalsIgnoreCase(entry.getKey())
                    && entry.getValue() != null
                    && entry.getValue().stream().anyMatch(v -> v != null && !v.isBlank())) {
                return true;
            }
        }
        return false;
    }
}
