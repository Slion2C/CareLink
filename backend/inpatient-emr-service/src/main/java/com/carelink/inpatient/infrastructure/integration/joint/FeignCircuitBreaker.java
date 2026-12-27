package com.carelink.inpatient.infrastructure.integration.joint;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.env.Environment;

import java.util.function.LongSupplier;

/**
 * 自研轻量熔断器（零新依赖）：每个 Feign 客户端独立实例
 * （Spring Cloud OpenFeign 为每个客户端建子上下文，{@code Client} Bean 各一份），
 * 某个上游持续故障时只熔断该客户端，不拖垮其他内部服务调用。
 *
 * <p>状态机：CLOSED 滑动窗口统计失败率（窗口内调用数达到最小调用数且失败率
 * 达到阈值时打开）→ OPEN 快速失败 → 打开时长到期后 HALF_OPEN 放行有限探针，
 * 探针成功关闭并清窗口，探针失败重新打开并重置计时。
 * 4xx（含 401）不计入统计（{@link #onIgnored}）：业务/鉴权错误不是上游不可用，
 * 原样返回给调用方，不被熔断掩盖。</p>
 *
 * <p>配置前缀 {@code carelink.integration.feign.circuit-breaker.*}，见 application.yml。</p>
 */
public class FeignCircuitBreaker {

    private static final Logger log = LoggerFactory.getLogger(FeignCircuitBreaker.class);

    public enum State {CLOSED, OPEN, HALF_OPEN}

    /** 一次放行凭证；probe=true 表示半开探针，结果决定关闭还是重新打开。 */
    public record Permit(boolean probe) {
    }

    public record Config(
            boolean enabled,
            int slidingWindowSize,
            int minimumNumberOfCalls,
            double failureRateThresholdPercent,
            long waitDurationInOpenStateMs,
            int permittedCallsInHalfOpenState
    ) {
        public Config {
            slidingWindowSize = Math.max(1, slidingWindowSize);
            minimumNumberOfCalls = Math.max(1, Math.min(minimumNumberOfCalls, slidingWindowSize));
            failureRateThresholdPercent = Math.max(1, Math.min(100, failureRateThresholdPercent));
            waitDurationInOpenStateMs = Math.max(0, waitDurationInOpenStateMs);
            permittedCallsInHalfOpenState = Math.max(1, permittedCallsInHalfOpenState);
        }

        public static Config defaults() {
            return new Config(true, 20, 10, 50, 30_000, 3);
        }
    }

    private final Config config;
    private final LongSupplier clockMs;
    private final boolean[] window;
    private int windowIndex;
    private int windowCalls;
    private int windowFailures;
    private State state = State.CLOSED;
    private long openedAtMs;
    private int halfOpenInFlight;

    public FeignCircuitBreaker(Config config) {
        this(config, System::currentTimeMillis);
    }

    /** 时钟可注入，便于单测半开时机（生产用无参时钟构造）。 */
    public FeignCircuitBreaker(Config config, LongSupplier clockMs) {
        this.config = config;
        this.clockMs = clockMs;
        this.window = new boolean[config.slidingWindowSize()];
    }

    public static FeignCircuitBreaker fromEnvironment(Environment environment) {
        String prefix = "carelink.integration.feign.circuit-breaker.";
        Config defaults = Config.defaults();
        return new FeignCircuitBreaker(new Config(
                environment.getProperty(prefix + "enabled", Boolean.class, defaults.enabled()),
                environment.getProperty(prefix + "sliding-window-size", Integer.class,
                        defaults.slidingWindowSize()),
                environment.getProperty(prefix + "minimum-number-of-calls", Integer.class,
                        defaults.minimumNumberOfCalls()),
                environment.getProperty(prefix + "failure-rate-threshold-percent", Double.class,
                        defaults.failureRateThresholdPercent()),
                environment.getProperty(prefix + "wait-duration-in-open-state-ms", Long.class,
                        defaults.waitDurationInOpenStateMs()),
                environment.getProperty(prefix + "permitted-calls-in-half-open-state", Integer.class,
                        defaults.permittedCallsInHalfOpenState())));
    }

    /**
     * 尝试放行一次调用。返回 null 表示熔断打开（或半开探针名额已满），
     * 调用方应快速失败，不要真正发出请求。
     */
    public synchronized Permit tryAcquire() {
        if (!config.enabled()) {
            return new Permit(false);
        }
        switch (state) {
            case CLOSED -> {
                return new Permit(false);
            }
            case OPEN -> {
                if (clockMs.getAsLong() - openedAtMs < config.waitDurationInOpenStateMs()) {
                    return null;
                }
                state = State.HALF_OPEN;
                halfOpenInFlight = 0;
                log.info("Feign 熔断进入半开，放行探针调用");
                return acquireProbe();
            }
            case HALF_OPEN -> {
                return acquireProbe();
            }
            default -> throw new IllegalStateException("未知熔断状态 " + state);
        }
    }

    private Permit acquireProbe() {
        if (halfOpenInFlight >= config.permittedCallsInHalfOpenState()) {
            return null;
        }
        halfOpenInFlight++;
        return new Permit(true);
    }

    public synchronized void onSuccess(Permit permit) {
        if (!config.enabled() || permit == null) {
            return;
        }
        if (permit.probe()) {
            close();
            return;
        }
        record(false);
        evaluate();
    }

    public synchronized void onFailure(Permit permit) {
        if (!config.enabled() || permit == null) {
            return;
        }
        if (permit.probe()) {
            open();
            return;
        }
        record(true);
        evaluate();
    }

    /** 4xx 等不计入统计的结果：仅释放半开探针名额，状态不变（上游在响应，下一次仍可探针）。 */
    public synchronized void onIgnored(Permit permit) {
        if (permit != null && permit.probe() && state == State.HALF_OPEN) {
            halfOpenInFlight = Math.max(0, halfOpenInFlight - 1);
        }
    }

    private void record(boolean failure) {
        if (windowCalls == window.length) {
            if (window[windowIndex]) {
                windowFailures--;
            }
        } else {
            windowCalls++;
        }
        window[windowIndex] = failure;
        if (failure) {
            windowFailures++;
        }
        windowIndex = (windowIndex + 1) % window.length;
    }

    private void evaluate() {
        if (state != State.CLOSED || windowCalls < config.minimumNumberOfCalls()) {
            return;
        }
        double rate = windowFailures * 100.0 / windowCalls;
        if (rate >= config.failureRateThresholdPercent()) {
            log.warn("Feign 熔断打开：窗口 {} 次调用失败 {} 次（{}%），{}ms 内快速失败",
                    windowCalls, windowFailures, Math.round(rate),
                    config.waitDurationInOpenStateMs());
            open();
        }
    }

    private void open() {
        state = State.OPEN;
        openedAtMs = clockMs.getAsLong();
        halfOpenInFlight = 0;
    }

    private void close() {
        state = State.CLOSED;
        halfOpenInFlight = 0;
        windowIndex = 0;
        windowCalls = 0;
        windowFailures = 0;
        log.info("Feign 熔断关闭，恢复正常调用");
    }

    public synchronized State state() {
        return state;
    }

    Config config() {
        return config;
    }
}
