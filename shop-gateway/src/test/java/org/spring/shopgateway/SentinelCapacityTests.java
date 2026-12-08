package org.spring.shopgateway;

import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "gateway.protection.sentinel-qps=1", "gateway.protection.anti-abuse.enabled=false"
})
class SentinelCapacityTests {
    private static final HttpBackend BACKEND = new HttpBackend();
    @LocalServerPort private int port;

    @DynamicPropertySource
    static void instances(DynamicPropertyRegistry registry) {
        registry.add("spring.cloud.discovery.client.simple.instances.shop-user[0].uri", BACKEND::uri);
    }

    @AfterAll
    static void stopBackend() {
        BACKEND.close();
    }

    @Test
    void blockedResponsesAreLoggedOnceWithTheGlobalDecision() throws Exception {
        var logger = (ch.qos.logback.classic.Logger) LoggerFactory.getLogger("org.spring.shopgateway.web.GatewayAccessLog");
        var messages = new LinkedBlockingQueue<String>();
        var capture = new AppenderBase<ILoggingEvent>() {
            @Override protected void append(ILoggingEvent event) {
                messages.add(event.getFormattedMessage());
            }
        };
        capture.start();
        logger.addAppender(capture);
        try {
            var results = runBurst();
            var mapper = new ObjectMapper();
            int count = results.size();
            for (int index = 0; index < count; index++) {
                String message = messages.poll(5, TimeUnit.SECONDS);
                assertThat(message).isNotNull();
                var log = mapper.readTree(message);
                int status = log.path("status").asInt();
                assertThat(results.remove(log.path("trace_id").asText())).isEqualTo(status);
                if (status == 429) {
                    assertThat(log.path("decision").asText()).isEqualTo("RATE_LIMITED");
                    assertThat(log.path("outcome_bucket").asText()).isEqualTo("rate_limited");
                    assertThat(log.path("rule_id").asText()).isEqualTo("gateway.capacity");
                    assertThat(log.path("limit_dimension").asText()).isEqualTo("GLOBAL");
                }
            }
            assertThat(results).isEmpty();
            assertThat(messages).isEmpty();
        } finally {
            logger.detachAppender(capture);
            capture.stop();
        }
    }

    private Map<String, Integer> runBurst() throws Exception {
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
        var futures = new ArrayList<CompletableFuture<HttpResponse<String>>>();
        for (int i = 0; i < 20; i++) {
            String path = (i % 2 == 0 ? "" : "/shop-user") + "/api/v1/users/me";
            futures.add(client.sendAsync(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                    .timeout(Duration.ofSeconds(5)).GET().build(), HttpResponse.BodyHandlers.ofString()));
        }
        int admitted = 0;
        int blocked = 0;
        var results = new HashMap<String, Integer>();
        for (var future : futures) {
            HttpResponse<String> response = future.get();
            results.put(response.headers().firstValue("X-Trace-Id").orElseThrow(), response.statusCode());
            if (response.statusCode() == 429) {
                blocked++;
                var body = new ObjectMapper().readTree(response.body());
                assertThat(body.get("code").asText()).isEqualTo("RATE_LIMITED");
                assertThat(body.get("traceId").asText()).isNotBlank();
                assertThat(response.headers().firstValue("X-Request-Id")).contains(body.get("traceId").asText());
                assertThat(response.headers().firstValue("Retry-After")).contains("1");
            } else {
                assertThat(response.statusCode()).isEqualTo(200);
                admitted++;
            }
        }
        assertThat(blocked).isPositive();
        assertThat(admitted + blocked).isEqualTo(20);
        assertThat(BACKEND.calls.get()).isEqualTo(admitted);
        return results;
    }
}
