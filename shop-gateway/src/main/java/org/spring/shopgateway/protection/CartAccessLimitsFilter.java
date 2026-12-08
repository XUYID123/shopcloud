package org.spring.shopgateway.protection;

import org.spring.shopcommon.internalauth.InternalJwtProtocol;
import org.spring.shopgateway.auth.InternalTokenRelayFilter;
import org.spring.shopgateway.auth.application.GatewayAccessService;
import org.spring.shopgateway.web.GatewayRequestFilter;
import org.spring.shopgateway.config.ProtectionProperties;
import org.spring.shopgateway.web.GatewayResponses;
import org.spring.shopgateway.web.ProtectionLog;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.core.Ordered;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.List;

import static org.springframework.cloud.gateway.support.ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR;

@Component
@ConditionalOnProperty(prefix = "gateway.auth", name = "enabled", havingValue = "true", matchIfMissing = true)
public class CartAccessLimitsFilter implements GlobalFilter, Ordered {
    private static final RedisScript<List> BUCKET = RedisScript.of("""
            local now = redis.call('TIME')
            local millis = now[1] * 1000 + math.floor(now[2] / 1000)
            local old = redis.call('HMGET', KEYS[1], 'tokens', 'millis')
            local max = tonumber(ARGV[2]) * 1000
            local tokens = math.min(max, (tonumber(old[1]) or max)
                + math.max(0, millis - (tonumber(old[2]) or millis)) * tonumber(ARGV[1]))
            local allowed = 0
            if tokens >= 1000 then
                tokens = tokens - 1000
                allowed = 1
            end
            redis.call('HSET', KEYS[1], 'tokens', tokens, 'millis', millis)
            redis.call('PEXPIRE', KEYS[1], 15000)
            return {allowed, math.floor(tokens / 1000)}
            """, List.class);

    private final ReactiveStringRedisTemplate redis;
    private final GatewayResponses responses;
    private final String keyPrefix;

    public CartAccessLimitsFilter(@Qualifier("reactiveStringRedisTemplate") ReactiveStringRedisTemplate redis,
                                  GatewayResponses responses, ProtectionProperties properties) {
        this.redis = redis;
        this.responses = responses;
        this.keyPrefix = properties.antiAbuse().keyPrefix() + ":cart:";
    }

    @Override public int getOrder() { return -40; }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        Route route = exchange.getAttribute(GATEWAY_ROUTE_ATTR);
        if (route == null || !"shop-cart-api".equals(route.getId())) return chain.filter(exchange);
        GatewayAccessService.Identity identity = exchange.getAttribute(InternalTokenRelayFilter.IDENTITY);
        boolean guest = identity == null || identity.userId() == null;
        boolean read = HttpMethod.GET.equals(exchange.getRequest().getMethod());
        int rate = guest ? 3 : read ? 10 : 5;
        int capacity = guest ? 30 : read ? 20 : 10;
        String subject = guest ? exchange.getAttributeOrDefault(GatewayRequestFilter.CLIENT_IP, "unknown") : identity.userId();
        String category = guest ? "guest" : read ? "read" : "write";
        String key = keyPrefix + InternalJwtProtocol.digest(category + ":" + subject);
        String rule = "cart_" + category;
        String dimension = guest ? "IP" : "USER";
        String logKey = guest ? subject : InternalJwtProtocol.digest("user:" + subject);
        return Mono.defer(() -> {
            long started = System.nanoTime();
            return redis.execute(BUCKET, List.of(key), List.of(Integer.toString(rate), Integer.toString(capacity)))
                    .next().switchIfEmpty(Mono.error(new IllegalStateException("Empty cart limiter response")))
                    .timeout(Duration.ofMillis(80))
                    .map(values -> {
                        long allowed = ((Number) values.get(0)).longValue();
                        long remaining = ((Number) values.get(1)).longValue();
                        ProtectionLog.decision(exchange, new ProtectionLog.Check(rule, dimension, logKey, capacity,
                                remaining, null, allowed == 1 ? "ALLOW" : "RATE_LIMITED", "OK", started));
                        return allowed;
                    }).onErrorResume(error -> {
                        ProtectionLog.decision(exchange, new ProtectionLog.Check(rule, dimension, logKey, capacity,
                                null, null, "ERROR", ProtectionLog.failureResult(error), started));
                        return Mono.just(-1L);
                    });
        })
                .flatMap(result -> {
                    if (result == 1) return chain.filter(exchange);
                    if (result == 0) return responses.reject(exchange, HttpStatus.TOO_MANY_REQUESTS,
                            "CART_RATE_LIMITED", "购物车操作过于频繁", 1);
                    return responses.reject(exchange, HttpStatus.SERVICE_UNAVAILABLE,
                            "DEPENDENCY_UNAVAILABLE", "访问保护暂不可用", 1);
                });
    }
}
