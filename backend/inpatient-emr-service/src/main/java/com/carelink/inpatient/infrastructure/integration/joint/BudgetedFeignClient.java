package com.carelink.inpatient.infrastructure.integration.joint;

import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.integration.OutboundCallBudget;
import feign.Client;
import feign.Request;
import feign.Response;

import java.io.IOException;
import java.util.concurrent.TimeUnit;

/**
 * Feign 出站收敛层：熔断快速失败 + 单请求总预算。
 * 每次尝试（含重试）先过熔断器，再查单请求总预算，并把连接/读超时收敛到
 * 剩余预算，串行多调用总耗时封顶而非各自吃满单次超时。
 * 委托默认 Client.Default（与 spring-cloud-openfeign 无 HttpClient 时一致）。
 *
 * <p>熔断统计口径：5xx 与 IO 异常（连接失败/超时）计失败；4xx（含 401）
 * 不计且响应原样返回，鉴权/业务错误不被熔断掩盖；2xx/3xx 计成功。
 * 熔断打开时抛 {@link DomainExceptions.ExternalServiceException}
 * （50010 / HTTP 424），非 RetryableException，重试器不会重试。</p>
 */
public class BudgetedFeignClient implements Client {

    static final String CIRCUIT_OPEN_MESSAGE = "外部服务暂时不可用（熔断保护），请稍后重试";

    private final Client delegate;
    private final FeignCircuitBreaker circuitBreaker;

    public BudgetedFeignClient() {
        this(new FeignCircuitBreaker(FeignCircuitBreaker.Config.defaults()));
    }

    public BudgetedFeignClient(FeignCircuitBreaker circuitBreaker) {
        this(new Client.Default(null, null), circuitBreaker);
    }

    BudgetedFeignClient(Client delegate) {
        this(delegate, new FeignCircuitBreaker(FeignCircuitBreaker.Config.defaults()));
    }

    public BudgetedFeignClient(Client delegate, FeignCircuitBreaker circuitBreaker) {
        this.delegate = delegate;
        this.circuitBreaker = circuitBreaker;
    }

    @Override
    public Response execute(Request request, Request.Options options) throws IOException {
        FeignCircuitBreaker.Permit permit = circuitBreaker.tryAcquire();
        if (permit == null) {
            throw new DomainExceptions.ExternalServiceException(CIRCUIT_OPEN_MESSAGE);
        }
        try {
            OutboundCallBudget.checkOrThrow("内部服务调用");
        } catch (RuntimeException budgetExhausted) {
            // 预算耗尽是本端约束，不是上游故障：不计熔断，释放探针名额。
            circuitBreaker.onIgnored(permit);
            throw budgetExhausted;
        }
        Request.Options capped = options;
        if (OutboundCallBudget.active()) {
            long connectMs = OutboundCallBudget.capTimeoutMs(
                    options.connectTimeout(), "内部服务调用");
            long readMs = OutboundCallBudget.capTimeoutMs(
                    options.readTimeout(), "内部服务调用");
            capped = new Request.Options(connectMs, TimeUnit.MILLISECONDS,
                    readMs, TimeUnit.MILLISECONDS, options.isFollowRedirects());
        }
        Response response;
        try {
            response = delegate.execute(request, capped);
        } catch (IOException ioFailure) {
            circuitBreaker.onFailure(permit);
            throw ioFailure;
        } catch (RuntimeException unexpected) {
            circuitBreaker.onFailure(permit);
            throw unexpected;
        }
        int status = response.status();
        if (status >= 500) {
            circuitBreaker.onFailure(permit);
        } else if (status >= 400) {
            circuitBreaker.onIgnored(permit);
        } else {
            circuitBreaker.onSuccess(permit);
        }
        return response;
    }

    FeignCircuitBreaker circuitBreaker() {
        return circuitBreaker;
    }
}
