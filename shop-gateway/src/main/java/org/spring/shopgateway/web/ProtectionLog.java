package org.spring.shopgateway.web;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.Exceptions;

import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeoutException;

/** Per-request observations shared by the limiter and access logs. */
public final class ProtectionLog {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final DateTimeFormatter TIMESTAMP = new DateTimeFormatterBuilder().appendInstant(3).toFormatter();
    private static final Logger LOG = LoggerFactory.getLogger("gateway.protection.json");
    private static final Logger ACCESS = LoggerFactory.getLogger(GatewayAccessLog.class);
    private static final String ACTIVE = ProtectionLog.class.getName() + ".active";
    private static final String TOTAL_NS = ProtectionLog.class.getName() + ".totalNs";

    private ProtectionLog() { }

    public record Check(String rule, String dimension, String key, int threshold, Long remaining,
                        Long currentCount, String decision, String result, long started) {
        void fields(Map<String, Object> event) {
            event.put("rule_id", rule);
            event.put("limit_dimension", dimension);
            event.put("limit_threshold", threshold);
            event.put("limit_remaining", remaining);
            event.put("limiter_result", result);
        }
    }

    public static String failureResult(Throwable failure) {
        Throwable current = Exceptions.unwrap(failure);
        while (current != null) {
            if (current instanceof TimeoutException
                    || current instanceof io.lettuce.core.RedisCommandTimeoutException) return "TIMEOUT";
            if (current.getCause() == current) break;
            current = current.getCause();
        }
        return "ERROR";
    }

    public static void decision(ServerWebExchange exchange, Check check) {
        long elapsed = System.nanoTime() - check.started();
        exchange.getAttributes().put(ACTIVE, check);
        exchange.getAttributes().merge(TOTAL_NS, elapsed, (left, right) -> (long) left + (long) right);
        var event = event("rate_limit_decision", "INFO", exchange);
        check.fields(event);
        event.put("dimension_key", check.key());
        event.put("current_count", check.currentCount());
        event.put("decision", check.decision());
        event.put("limiter_latency_ms", millis(elapsed));
        write(LOG, event, false);
        if (!"OK".equals(check.result())) {
            var failure = event("gateway_component", "WARN", exchange);
            check.fields(failure);
            failure.put("event", "RATE_LIMIT_REDIS_FAILURE");
            failure.put("fallback", false);
            failure.put("fallback_type", "");
            failure.put("failure_policy", "FAIL_CLOSED");
            write(LOG, failure, true);
        }
    }

    public static void ruleLoadFailure(String rule, boolean refresh) {
        var event = event("gateway_component", "WARN", null);
        event.put("event", "RATE_LIMIT_RULE_LOAD_FAIL");
        event.put("rule_id", rule);
        event.put("phase", refresh ? "refresh" : "startup");
        write(LOG, event, true);
    }

    static Check lastCheck(ServerWebExchange exchange) {
        return exchange.getAttribute(ACTIVE);
    }

    static double totalMillis(ServerWebExchange exchange) {
        return millis(exchange.getAttributeOrDefault(TOTAL_NS, 0L));
    }

    static double millis(long nanos) {
        return Math.round(nanos / 1000.0) / 1000.0;
    }

    static String timestamp(Instant instant) {
        return TIMESTAMP.format(instant);
    }

    static Map<String, Object> event(String type, String level, ServerWebExchange exchange) {
        var event = new LinkedHashMap<String, Object>();
        event.put("ts", timestamp(Instant.now()));
        event.put("level", level);
        event.put("log_type", type);
        if (exchange != null) {
            event.put("trace_id", exchange.getAttribute(GatewayRequestFilter.TRACE_ID));
            event.put("attempt_id", exchange.getAttribute(GatewayRequestFilter.ATTEMPT_ID));
        }
        return event;
    }

    static void access(Map<String, Object> event) {
        write(ACCESS, event, false);
    }

    private static void write(Logger logger, Map<String, Object> event, boolean warning) {
        try {
            String json = JSON.writeValueAsString(event);
            if (warning) logger.warn(json);
            else logger.info(json);
        } catch (JsonProcessingException error) {
            LoggerFactory.getLogger(ProtectionLog.class).error("Gateway observation serialization failed");
        }
    }
}
