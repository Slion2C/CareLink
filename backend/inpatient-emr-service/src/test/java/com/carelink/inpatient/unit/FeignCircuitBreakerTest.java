package com.carelink.inpatient.unit;

import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.integration.joint.BudgetedFeignClient;
import com.carelink.inpatient.infrastructure.integration.joint.FeignCircuitBreaker;
import feign.Client;
import feign.Request;
import feign.Response;
import feign.RetryableException;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.env.MockEnvironment;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * P2 Feign 熔断：滑动窗口失败率打开、半开探针、4xx 不计、
 * 打开快速失败 50010/424 且非 Retryable（不重试）。
 */
class FeignCircuitBreakerTest {

    private static FeignCircuitBreaker.Config config(int window, int min, double rate,
                                                      long openMs, int halfOpen) {
        return new FeignCircuitBreaker.Config(true, window, min, rate, openMs, halfOpen);
    }

    @Test
    void opensOnlyAfterMinimumCallsAndFailureRateThreshold() {
        AtomicLong now = new AtomicLong();
        FeignCircuitBreaker breaker = new FeignCircuitBreaker(
                config(10, 4, 50, 30_000, 1), now::get);
        // 3 次全失败但未达最小调用数 4：不打开
        for (int i = 0; i < 3; i++) {
            breaker.onFailure(breaker.tryAcquire());
        }
        assertThat(breaker.state()).isEqualTo(FeignCircuitBreaker.State.CLOSED);
        // 第 4 次成功：窗口 3/4=75% 失败率达阈值，打开
        breaker.onSuccess(breaker.tryAcquire());
        assertThat(breaker.state()).isEqualTo(FeignCircuitBreaker.State.OPEN);
        assertThat(breaker.tryAcquire()).isNull();
    }

    @Test
    void slidingWindowEvictsOldFailures() {
        AtomicLong now = new AtomicLong();
        FeignCircuitBreaker breaker = new FeignCircuitBreaker(
                config(4, 4, 60, 30_000, 1), now::get);
        breaker.onFailure(breaker.tryAcquire());
        breaker.onFailure(breaker.tryAcquire());
        breaker.onSuccess(breaker.tryAcquire());
        breaker.onSuccess(breaker.tryAcquire()); // 2/4=50% < 60%，不打开
        assertThat(breaker.state()).isEqualTo(FeignCircuitBreaker.State.CLOSED);
        breaker.onSuccess(breaker.tryAcquire()); // 窗口滑出最早失败，1/4
        breaker.onFailure(breaker.tryAcquire()); // 2/4=50%，仍不打开
        assertThat(breaker.state()).isEqualTo(FeignCircuitBreaker.State.CLOSED);
    }

    @Test
    void halfOpenProbeSuccessClosesAndFailureReopens() {
        AtomicLong now = new AtomicLong();
        FeignCircuitBreaker breaker = new FeignCircuitBreaker(
                config(4, 2, 50, 1_000, 1), now::get);
        breaker.onFailure(breaker.tryAcquire());
        breaker.onFailure(breaker.tryAcquire());
        assertThat(breaker.state()).isEqualTo(FeignCircuitBreaker.State.OPEN);

        now.addAndGet(999);
        assertThat(breaker.tryAcquire()).isNull(); // 打开时长未到
        now.addAndGet(1);
        FeignCircuitBreaker.Permit probe = breaker.tryAcquire();
        assertThat(probe).isNotNull();
        assertThat(probe.probe()).isTrue();
        assertThat(breaker.tryAcquire()).isNull(); // 探针名额 1，已满
        breaker.onFailure(probe); // 探针失败重新打开并重置计时
        assertThat(breaker.state()).isEqualTo(FeignCircuitBreaker.State.OPEN);
        assertThat(breaker.tryAcquire()).isNull();

        now.addAndGet(1_000);
        breaker.onSuccess(breaker.tryAcquire()); // 探针成功关闭并清窗口
        assertThat(breaker.state()).isEqualTo(FeignCircuitBreaker.State.CLOSED);
        breaker.onFailure(breaker.tryAcquire()); // 窗口已清，单次失败不打开
        assertThat(breaker.state()).isEqualTo(FeignCircuitBreaker.State.CLOSED);
    }

    @Test
    void ignoredProbeReleasesSlotWithoutStateChange() {
        AtomicLong now = new AtomicLong();
        FeignCircuitBreaker breaker = new FeignCircuitBreaker(
                config(4, 2, 50, 1_000, 1), now::get);
        breaker.onFailure(breaker.tryAcquire());
        breaker.onFailure(breaker.tryAcquire());
        now.addAndGet(1_000);
        FeignCircuitBreaker.Permit probe = breaker.tryAcquire();
        breaker.onIgnored(probe); // 探针遇 4xx：不计、不关闭、不重开
        assertThat(breaker.state()).isEqualTo(FeignCircuitBreaker.State.HALF_OPEN);
        assertThat(breaker.tryAcquire()).isNotNull(); // 名额已释放，可再探
    }

    @Test
    void disabledBreakerNeverOpens() {
        FeignCircuitBreaker breaker = new FeignCircuitBreaker(
                new FeignCircuitBreaker.Config(false, 2, 1, 1, 30_000, 1));
        for (int i = 0; i < 5; i++) {
            assertThat(breaker.tryAcquire()).isNotNull();
            breaker.onFailure(new FeignCircuitBreaker.Permit(false));
        }
        assertThat(breaker.state()).isEqualTo(FeignCircuitBreaker.State.CLOSED);
    }

    @Test
    void configFromEnvironmentWithDefaults() {
        MockEnvironment env = new MockEnvironment()
                .withProperty("carelink.integration.feign.circuit-breaker.minimum-number-of-calls", "2")
                .withProperty("carelink.integration.feign.circuit-breaker.failure-rate-threshold-percent", "50");
        FeignCircuitBreaker breaker = FeignCircuitBreaker.fromEnvironment(env);
        breaker.onFailure(breaker.tryAcquire());
        breaker.onFailure(breaker.tryAcquire());
        assertThat(breaker.state()).isEqualTo(FeignCircuitBreaker.State.OPEN);
    }

    @Test
    void clientFastFailsWithExternalServiceExceptionWhenOpen() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        Client delegate = (request, options) -> {
            calls.incrementAndGet();
            return response(request, 503);
        };
        BudgetedFeignClient client = new BudgetedFeignClient(delegate,
                new FeignCircuitBreaker(config(4, 2, 50, 30_000, 1)));
        client.execute(request(), options());
        client.execute(request(), options()); // 2 次 5xx 打开熔断
        assertThatThrownBy(() -> client.execute(request(), options()))
                .isInstanceOf(DomainExceptions.ExternalServiceException.class)
                .isNotInstanceOf(RetryableException.class)
                .hasMessage("外部服务暂时不可用（熔断保护），请稍后重试")
                .satisfies(ex -> {
                    var domain = (DomainExceptions.ExternalServiceException) ex;
                    assertThat(domain.getErrorCode().getCode()).isEqualTo(50010);
                    assertThat(domain.getErrorCode().getHttpStatus())
                            .isEqualTo(HttpStatus.FAILED_DEPENDENCY); // 424
                });
        assertThat(calls.get()).isEqualTo(2); // 快速失败未真正发出请求
    }

    @Test
    void clientCountsIoFailureButNot4xxIncluding401() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        Client unauthorized = (request, options) -> {
            calls.incrementAndGet();
            return response(request, 401);
        };
        FeignCircuitBreaker breaker = new FeignCircuitBreaker(config(4, 2, 50, 30_000, 1));
        BudgetedFeignClient client = new BudgetedFeignClient(unauthorized, breaker);
        for (int i = 0; i < 5; i++) {
            // 401 原样返回（交 ErrorDecoder 映射 ServiceAuthException），不计熔断
            assertThat(client.execute(request(), options()).status()).isEqualTo(401);
        }
        assertThat(breaker.state()).isEqualTo(FeignCircuitBreaker.State.CLOSED);
        assertThat(calls.get()).isEqualTo(5);

        Client ioFailure = (request, options) -> {
            throw new IOException("connect timeout");
        };
        FeignCircuitBreaker ioBreaker = new FeignCircuitBreaker(config(4, 2, 50, 30_000, 1));
        BudgetedFeignClient ioClient = new BudgetedFeignClient(ioFailure, ioBreaker);
        assertThatThrownBy(() -> ioClient.execute(request(), options()))
                .isInstanceOf(IOException.class); // IO 原样抛，交 Feign 重试机制
        assertThatThrownBy(() -> ioClient.execute(request(), options()))
                .isInstanceOf(IOException.class);
        assertThat(ioBreaker.state()).isEqualTo(FeignCircuitBreaker.State.OPEN);
        assertThatThrownBy(() -> ioClient.execute(request(), options()))
                .isInstanceOf(DomainExceptions.ExternalServiceException.class);
    }

    private static Request request() {
        return Request.create(Request.HttpMethod.GET,
                "http://common.internal/internal/v1/doctors/by-user/U1",
                Map.of(), null, StandardCharsets.UTF_8, null);
    }

    private static Request.Options options() {
        return new Request.Options();
    }

    private static Response response(Request request, int status) {
        return Response.builder()
                .status(status)
                .reason("test")
                .request(request)
                .headers(Map.of())
                .body(new byte[0])
                .build();
    }
}
