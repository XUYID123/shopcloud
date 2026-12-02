package org.spring.shopcart.cache;

import feign.FeignException;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.function.Supplier;

@Component
public class CartDependencyGuard {
    private final CircuitBreaker redisReads = breaker("cartRedisRead");
    private final CircuitBreaker redisWrites = breaker("cartRedisWrite");
    private final CircuitBreaker product = breaker("cartProduct");
    private final MeterRegistry meters;

    CartDependencyGuard(ObjectProvider<MeterRegistry> meters) {
        this.meters = meters.getIfAvailable();
    }

    public <T> T read(Supplier<T> operation) { return execute(redisReads, "cart.redis.read", operation); }
    public <T> T write(Supplier<T> operation) { return execute(redisWrites, "cart.redis.write", operation); }
    public <T> T product(Supplier<T> operation) { return execute(product, "cart.product.call", operation); }

    public void count(String name) {
        if (meters != null) meters.counter(name).increment();
    }

    public void record(String name, Duration elapsed) {
        if (meters != null) Timer.builder(name).serviceLevelObjectives(
                Duration.ofMillis(5), Duration.ofMillis(10), Duration.ofMillis(20), Duration.ofMillis(50),
                Duration.ofMillis(100), Duration.ofMillis(150), Duration.ofMillis(200), Duration.ofMillis(250),
                Duration.ofMillis(500), Duration.ofSeconds(1), Duration.ofSeconds(2)).register(meters).record(elapsed);
    }

    private <T> T execute(CircuitBreaker breaker, String metric, Supplier<T> operation) {
        long started = System.nanoTime();
        try {
            return breaker.executeSupplier(operation);
        } catch (CallNotPermittedException | DataAccessException | FeignException failure) {
            count(metric + ".failure");
            throw new Unavailable(failure);
        } finally {
            record(metric, Duration.ofNanos(System.nanoTime() - started));
        }
    }

    private static CircuitBreaker breaker(String name) {
        return CircuitBreaker.of(name, CircuitBreakerConfig.custom()
                .slidingWindowType(CircuitBreakerConfig.SlidingWindowType.TIME_BASED).slidingWindowSize(30)
                .minimumNumberOfCalls(20).failureRateThreshold(50)
                .waitDurationInOpenState(Duration.ofSeconds(10)).permittedNumberOfCallsInHalfOpenState(3).build());
    }

    public static final class Unavailable extends RuntimeException {
        public Unavailable(Throwable cause) { super(cause); }
    }
}
