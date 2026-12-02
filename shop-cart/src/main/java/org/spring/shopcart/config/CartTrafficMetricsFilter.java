package org.spring.shopcart.config;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.spring.shopcart.cache.CartDependencyGuard;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.time.Duration;

@Component
class CartTrafficMetricsFilter extends OncePerRequestFilter {
    private final CartDependencyGuard metrics;

    CartTrafficMetricsFilter(CartDependencyGuard metrics) { this.metrics = metrics; }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String path = request.getRequestURI();
        if (!path.startsWith("/api/v1/cart/") && !path.startsWith("/api/v1/guest-cart/")) {
            chain.doFilter(request, response);
            return;
        }
        String operation = switch (request.getMethod()) {
            case "GET" -> "read";
            case "PUT" -> "set";
            case "DELETE" -> "remove";
            case "POST" -> path.endsWith("/guest-merge") ? "merge" : "adjust";
            default -> "other";
        };
        long start = System.nanoTime();
        boolean failed = true;
        try {
            chain.doFilter(request, response);
            failed = response.getStatus() >= 500;
        } finally {
            metrics.record("cart.http." + operation, Duration.ofNanos(System.nanoTime() - start));
            if (failed) metrics.count("cart.http." + operation + ".failure");
        }
    }
}
