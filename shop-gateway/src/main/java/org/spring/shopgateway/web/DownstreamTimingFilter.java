package org.spring.shopgateway.web;

import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import static org.springframework.cloud.gateway.support.ServerWebExchangeUtils.CLIENT_RESPONSE_ATTR;

@Component
final class DownstreamTimingFilter implements GlobalFilter, Ordered {
    static final String HEADERS_MS = DownstreamTimingFilter.class.getName() + ".headersMs";

    @Override
    public int getOrder() {
        return Ordered.LOWEST_PRECEDENCE - 1;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        return Mono.defer(() -> {
            long start = System.nanoTime();
            return chain.filter(exchange).doOnSuccess(ignored -> {
                if (exchange.getAttribute(CLIENT_RESPONSE_ATTR) != null) {
                    exchange.getAttributes().put(HEADERS_MS, ProtectionLog.millis(System.nanoTime() - start));
                }
            });
        });
    }
}
