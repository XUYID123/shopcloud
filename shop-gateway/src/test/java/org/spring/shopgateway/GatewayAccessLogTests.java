package org.spring.shopgateway;

import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.spring.shopgateway.config.ProtectionProperties;
import org.spring.shopgateway.error.GatewayErrorWebExceptionHandler;
import org.spring.shopgateway.web.ClientIpResolver;
import org.spring.shopgateway.web.GatewayRequestFilter;
import org.spring.shopgateway.web.GatewayResponses;
import org.spring.shopgateway.web.ProtectionLog;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.test.util.ReflectionTestUtils;
import reactor.core.publisher.Mono;

import java.net.ConnectException;
import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.cloud.gateway.support.ServerWebExchangeUtils.CLIENT_RESPONSE_ATTR;

class GatewayAccessLogTests {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Duration WAIT = Duration.ofSeconds(3);
    private final ch.qos.logback.classic.Logger logger = (ch.qos.logback.classic.Logger)
            LoggerFactory.getLogger("org.spring.shopgateway.web.GatewayAccessLog");
    private final ListAppender<ILoggingEvent> logs = new ListAppender<>() {
        @Override protected void append(ILoggingEvent event) {
            event.prepareForDeferredProcessing();
            super.append(event);
        }
    };

    @BeforeEach void start() { logs.start(); logger.addAppender(logs); }
    @AfterEach void end() { logger.detachAppender(logs); MDC.clear(); }

    @Test void normalAndRateLimitUseOneMaskedRecordWithTheFinalStatus() throws Exception {
        for (var status : List.of(HttpStatus.OK, HttpStatus.TOO_MANY_REQUESTS)) {
            logs.list.clear();
            filter().filter(exchange(), next -> {
                if (status == HttpStatus.TOO_MANY_REQUESTS) {
                    ProtectionLog.decision(next, new ProtectionLog.Check("test", "IP", "unknown", 1, 0L,
                            1L, "RATE_LIMITED", "OK", System.nanoTime()));
                }
                next.getResponse().setStatusCode(status);
                return next.getResponse().setComplete();
            }).block(WAIT);
            JsonNode event = event();
            assertThat(event.path("method").asText()).isEqualTo("GET");
            assertThat(event.path("status").asInt()).isEqualTo(status.value());
            assertThat(event.path("api").asText()).isEqualTo("GET /api/v1/products/{productId}");
            assertThat(event.path("phase").asText()).isEqualTo("complete");
            assertThat(event.path("test_tag").asText()).isEmpty();
            assertThat(event.path("outcome_bucket").asText())
                    .isEqualTo(status == HttpStatus.OK ? "allow" : "rate_limited");
            assertThat(logs.list.get(0).getMDCPropertyMap()).containsEntry("traceId", "gateway-access-test");
        }
    }

    @Test void outerErrorHandlerProducesOne503WithDownstreamError() throws Exception {
        var exchange = exchange();
        var errors = new GatewayErrorWebExceptionHandler(new GatewayResponses(JSON));
        filter().filter(exchange, next -> Mono.error(new ConnectException("secret")))
                .onErrorResume(error -> errors.handle(exchange, error)).block(WAIT);
        JsonNode event = event();
        assertThat(event.path("status").asInt()).isEqualTo(503);
        assertThat(event.path("code").asText()).isEqualTo("SERVICE_UNAVAILABLE");
        assertThat(event.path("outcome_bucket").asText()).isEqualTo("downstream_error");
        assertThat(event.path("phase").asText()).isEqualTo("headers");
    }

    @Test void forwarded4xxAnd5xxHaveDifferentOutcomeBucketsAndNoGuessedBusinessCode() throws Exception {
        for (var status : List.of(HttpStatus.CONFLICT, HttpStatus.BAD_GATEWAY)) {
            logs.list.clear();
            filter().filter(exchange(), next -> {
                next.getAttributes().put(CLIENT_RESPONSE_ATTR, new Object());
                next.getResponse().setStatusCode(status);
                return next.getResponse().setComplete();
            }).block(WAIT);
            JsonNode event = event();
            assertThat(event.path("status").asInt()).isEqualTo(status.value());
            assertThat(event.path("code").asText()).isEqualTo("-");
            assertThat(event.path("outcome_bucket").asText())
                    .isEqualTo(status == HttpStatus.CONFLICT ? "allow" : "downstream_error");
        }
    }

    @Test void aLocal403DoesNotBecomeARiskBlock() throws Exception {
        filter().filter(exchange(), next -> new GatewayResponses(JSON)
                .reject(next, HttpStatus.FORBIDDEN, "FORBIDDEN", "拒绝")).block(WAIT);
        JsonNode event = event();
        assertThat(event.path("code").asText()).isEqualTo("FORBIDDEN");
        assertThat(event.path("decision").asText()).isEqualTo("ERROR");
        assertThat(event.path("outcome_bucket").asText()).isEqualTo("gateway_error");
    }

    @Test void enabledTestTagIsLoggedAndRemovedFromTheDownstreamRequest() throws Exception {
        var filter = filter();
        ReflectionTestUtils.setField(filter, "testTagsEnabled", true);
        filter.filter(exchange(), next -> {
            assertThat(next.getRequest().getHeaders().getFirst("X-Test-Tag")).isNull();
            return next.getResponse().setComplete();
        }).block(WAIT);
        JsonNode event = event();
        assertThat(event.path("test_tag").asText()).isEqualTo("normal");
        assertThat(event.path("ts").asText()).matches(".*\\.\\d{3}Z");
    }

    private JsonNode event() throws Exception {
        assertThat(logs.list).hasSize(1);
        String message = logs.list.get(0).getFormattedMessage();
        assertThat(message).doesNotContain("secret");
        return JSON.readTree(message);
    }

    private MockServerWebExchange exchange() {
        return MockServerWebExchange.from(MockServerHttpRequest.get("/api/v1/products/1?password=secret")
                .header("X-Trace-Id", "gateway-access-test").header("Authorization", "Bearer secret")
                .header("Referer", "https://shop.test/?token=secret").header("X-Test-Tag", "normal"));
    }

    private GatewayRequestFilter filter() {
        return new GatewayRequestFilter(new ClientIpResolver(new ProtectionProperties(200, null, List.of())));
    }
}
