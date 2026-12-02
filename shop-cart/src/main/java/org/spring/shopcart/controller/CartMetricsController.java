package org.spring.shopcart.controller;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.spring.shopcart.repository.CartCacheInvalidationRepository;
import org.spring.shopcommon.internalauth.InternalServiceEndpoint;
import org.spring.shopcommon.internalauth.ScopedServiceJwt;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.core.io.Resource;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.util.pattern.PathPatternParser;

import java.time.Clock;
import java.util.concurrent.TimeUnit;

@RestController
@ConditionalOnProperty(name = "shop.cart.metrics.enabled", havingValue = "true")
class CartMetricsController {
    static final String PATH = "/internal/v1/cart/metrics";
    private final MeterRegistry meters;
    private final CartCacheInvalidationRepository invalidation;

    CartMetricsController(MeterRegistry meters, CartCacheInvalidationRepository invalidation) {
        this.meters = meters;
        this.invalidation = invalidation;
    }

    @Bean
    static InternalServiceEndpoint cartMetricsEndpoint(@Value("${shop.cart.metrics.public-key}") Resource key) throws Exception {
        var scope = new ScopedServiceJwt.Scope("shop-monitoring", "shop-cart", "cart:metrics:read");
        var verifier = new ScopedServiceJwt.Verifier(ScopedServiceJwt.publicKey(key), scope, Clock.systemUTC());
        return new InternalServiceEndpoint("GET", PathPatternParser.defaultInstance.parse(PATH), verifier);
    }

    @GetMapping(path = PATH, produces = "text/plain")
    String metrics() {
        var result = new StringBuilder();
        var pending = invalidation.queueStatus();
        result.append("cart_cache_pending ").append(pending.count()).append('\n');
        result.append("cart_cache_pending_oldest_seconds ").append(pending.oldestSeconds()).append('\n');
        for (var meter : meters.getMeters()) {
            if (!meter.getId().getName().startsWith("cart.")) continue;
            String name = meter.getId().getName().replace('.', '_');
            if (meter instanceof Counter counter) {
                result.append("# TYPE ").append(name).append("_total counter\n");
                result.append(name).append("_total ").append(counter.count()).append('\n');
            } else if (meter instanceof Timer timer) {
                result.append("# TYPE ").append(name).append("_seconds histogram\n");
                for (var bucket : timer.takeSnapshot().histogramCounts()) {
                    result.append(name).append("_seconds_bucket{le=\"").append(bucket.bucket(TimeUnit.SECONDS))
                            .append("\"} ").append((long) bucket.count()).append('\n');
                }
                result.append(name).append("_seconds_bucket{le=\"+Inf\"} ").append(timer.count()).append('\n');
                result.append(name).append("_seconds_count ").append(timer.count()).append('\n');
                result.append(name).append("_seconds_sum ").append(timer.totalTime(TimeUnit.SECONDS)).append('\n');
            }
        }
        return result.toString();
    }
}
