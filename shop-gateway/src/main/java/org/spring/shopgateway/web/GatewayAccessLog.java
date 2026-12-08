package org.spring.shopgateway.web;

import org.spring.shopcommon.internalauth.InternalJwtProtocol;
import org.spring.shopcommon.logging.ResultCodeContext;
import org.spring.shopcommon.trace.TraceContext;
import org.spring.shopgateway.auth.InternalTokenRelayFilter;
import org.spring.shopgateway.auth.application.GatewayAccessService;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.util.pattern.PathPattern;
import org.springframework.web.util.pattern.PathPatternParser;
import reactor.core.publisher.SignalType;

import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

import static org.springframework.cloud.gateway.support.ServerWebExchangeUtils.CLIENT_RESPONSE_ATTR;
import static org.springframework.cloud.gateway.support.ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR;

/** Logs the final outcome once, including responses committed by the outer error handlers. */
final class GatewayAccessLog {
    private static final Pattern TEST_TAG = Pattern.compile("[a-z0-9_]{1,48}");
    private static final Pattern DEVICE_ID = Pattern.compile("[a-zA-Z0-9_-]{1,80}");
    private static final List<String> SCRIPT_AGENTS = List.of(
            "python-requests", "go-http-client", "curl", "wget", "python-urllib", "httpx", "aiohttp");
    private static final List<PathPattern> APIS = List.of(
            "/api/v1/cart/items", "/api/v1/cart/items/{skuId}", "/api/v1/cart/items/{skuId}/adjustments",
            "/api/v1/cart/guest-merge", "/api/v1/guest-cart/items", "/api/v1/guest-cart/items/{skuId}",
            "/api/v1/admin/carts/{userId}/items/{skuId}", "/api/v1/admin/carts/{userId}/rebuild",
            "/api/v1/auth/sessions", "/api/auth/login", "/api/auth/refresh", "/api/auth/logout",
            "/api/v1/users", "/api/v1/addresses", "/api/v1/addresses/{addressId}",
            "/api/v1/products", "/api/v1/products/crm-catalog", "/api/v1/products/crm-catalog/overview",
            "/api/v1/products/{productId}", "/api/v1/skus/{skuId}", "/api/v1/categories",
            "/api/v1/admin/inventory/batches", "/api/v1/admin/categories", "/api/v1/admin/products",
            "/api/v1/admin/products/{productId}/sale-status", "/api/v1/admin/skus")
            .stream().map(PathPatternParser.defaultInstance::parse).toList();

    private final AtomicBoolean written = new AtomicBoolean();
    private final long start = System.nanoTime();
    private final Instant received = Instant.now();
    private final String testTag;
    private volatile boolean failed;

    GatewayAccessLog(String testTag) {
        this.testTag = testTag != null && TEST_TAG.matcher(testTag).matches() ? testTag : "";
    }

    void failed() { failed = true; }

    void beforeCommit(ServerWebExchange exchange) {
        if (failed) finish(exchange, "ERROR_RESPONSE", "headers");
    }

    void terminated(ServerWebExchange exchange, SignalType signal) {
        if (signal != SignalType.ON_ERROR || exchange.getResponse().isCommitted()) {
            finish(exchange, signal == SignalType.CANCEL ? "CANCELLED" : failed ? "ERROR" : "COMPLETE", "complete");
        }
    }

    private void finish(ServerWebExchange exchange, String outcome, String phase) {
        if (!written.compareAndSet(false, true)) return;
        Route route = exchange.getAttribute(GATEWAY_ROUTE_ATTR);
        var headers = exchange.getRequest().getHeaders();
        String method = exchange.getRequest().getMethod().name();
        var path = GatewayRequestPath.resolve(exchange);
        String template = APIS.stream().filter(api -> api.matches(path)).findFirst()
                .map(PathPattern::getPatternString)
                .orElse(route == null ? "<unmatched>" : "<route:" + route.getId() + ">");
        var responseStatus = exchange.getResponse().getStatusCode();
        int status = responseStatus == null ? ("COMPLETE".equals(outcome) ? 200 : 0) : responseStatus.value();
        String code = ResultCodeContext.code(exchange.getAttribute(ResultCodeContext.ATTRIBUTE));
        boolean forwarded = exchange.getAttribute(CLIENT_RESPONSE_ATTR) != null;
        boolean downstreamError = forwarded ? status >= 500 || failed || "CANCELLED".equals(outcome)
                : "UPSTREAM_TIMEOUT".equals(code) || "SERVICE_UNAVAILABLE".equals(code);
        var check = ProtectionLog.lastCheck(exchange);
        String decision = check != null && "RATE_LIMITED".equals(check.decision()) && status == 429
                ? "RATE_LIMITED"
                : downstreamError || failed || status >= 400 && !forwarded || status == 0 ? "ERROR" : "ALLOW";
        String bucket = downstreamError ? "downstream_error" : "ERROR".equals(decision) ? "gateway_error"
                : "RATE_LIMITED".equals(decision) ? "rate_limited" : "allow";
        GatewayAccessService.Identity identity = exchange.getAttribute(InternalTokenRelayFilter.IDENTITY);
        String device = headers.getFirst("X-Device-Id");
        var event = ProtectionLog.event("gateway_access", "INFO", exchange);
        event.put("received_ts", ProtectionLog.timestamp(received));
        event.put("api", method + " " + template);
        event.put("method", method);
        event.put("status", status);
        event.put("code", code);
        event.put("service", route == null ? "" : route.getUri().getHost());
        event.put("ip", exchange.getAttributeOrDefault(GatewayRequestFilter.CLIENT_IP, "unknown"));
        event.put("ip_source", exchange.getAttributeOrDefault(GatewayRequestFilter.IP_SOURCE, "UNKNOWN"));
        event.put("user_id", identity == null || identity.userId() == null ? "" : InternalJwtProtocol.digest("user:" + identity.userId()));
        event.put("device_id", device != null && DEVICE_ID.matcher(device).matches()
                ? InternalJwtProtocol.digest("device:" + device) : "");
        event.put("user_agent", userAgent(headers.getFirst("User-Agent")));
        event.put("referer", nonBlank(headers.getFirst("Referer")) ? "present" : "");
        event.put("decision", decision);
        event.put("outcome_bucket", bucket);
        event.put("outcome", outcome);
        event.put("phase", phase);
        if (check == null) check = new ProtectionLog.Check("", "", "", 0, null, null, "", "", 0);
        check.fields(event);
        event.put("risk_rule", "");
        event.put("risk_score", null);
        event.put("challenge_result", "");
        event.put("limiter_latency_ms", ProtectionLog.totalMillis(exchange));
        event.put("gateway_latency_ms", ProtectionLog.millis(System.nanoTime() - start));
        event.put("downstream_latency_ms", exchange.getAttributeOrDefault(DownstreamTimingFilter.HEADERS_MS, 0.0));
        event.put("downstream_responded", forwarded);
        event.put("fallback", false);
        event.put("fallback_type", "");
        event.put("sampled", false);
        event.put("test_tag", testTag);
        try (var ignored = TraceContext.open(exchange.getAttribute(GatewayRequestFilter.TRACE_ID))) {
            ProtectionLog.access(event);
        }
    }

    private static boolean nonBlank(String value) {
        return value != null && !value.isBlank();
    }

    private static String userAgent(String value) {
        if (!nonBlank(value)) return "";
        String normalized = value.toLowerCase(Locale.ROOT);
        return SCRIPT_AGENTS.stream().filter(normalized::contains).findFirst().orElse("other");
    }
}
