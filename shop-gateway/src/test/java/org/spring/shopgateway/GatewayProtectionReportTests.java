package org.spring.shopgateway;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.spring.shopcommon.auth.UserPermissionSnapshot;
import org.spring.shopgateway.auth.AuthTestSupport;
import org.spring.shopgateway.auth.RbacModels;
import org.spring.shopgateway.auth.RbacRedisPublisher;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/** Local-only HTTP fixtures. Enabled explicitly because the full schedule takes about thirteen minutes. */
@EnabledIfEnvironmentVariable(named = "GATEWAY_REPORT_DIR", matches = ".+")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "server.address=127.0.0.1", "gateway.auth.enabled=true",
        "gateway.auth.cache-ttl=5m", "gateway.observability.test-tags-enabled=true",
        "gateway.protection.trusted-proxies[0]=127.0.0.1",
        "gateway.sentinel.nacos-rules-enabled=false"
})
class GatewayProtectionReportTests {
    private static final String CART = "/api/v1/cart/items/1";
    private static final String PERMISSION = "cart:write:own";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Path OUTPUT = Path.of(System.getenv("GATEWAY_REPORT_DIR")).toAbsolutePath();
    private static final JsonNode PRIOR = previousRun();
    private static final String RUN = PRIOR == null ? "protection-" + UUID.randomUUID().toString().substring(0, 12)
            : PRIOR.path("run_id").asText();
    private static final HttpBackend BACKEND = new HttpBackend();
    private static final RedisProcess SECURITY = new RedisProcess("limit");
    private static final RedisProcess RBAC = new RedisProcess("rbac");

    @LocalServerPort private int port;
    @Autowired private RbacRedisPublisher publisher;
    private final HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(5)).build();
    private final Map<String, String> tokens = new HashMap<>();
    private final List<Scenario> scenarios = new ArrayList<>();

    record Actor(String id, String ip, String device) { }
    record Planned(long offsetNanos, Actor actor, String tag) { }
    record Scenario(String name, String plan, String start, String end, int sent) { }
    record ClientEvent(String scenario, String trace_id, int sequence, String send_ts, String test_tag,
                       String fixture_user, String fixture_ip, Integer status, boolean retry_after,
                       String response_trace, String error) { }

    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry registry) throws Exception {
        Files.createDirectories(OUTPUT);
        SECURITY.start();
        RBAC.start();
        registry.add("logging.file.path", OUTPUT::toString);
        registry.add("spring.data.redis.host", () -> "127.0.0.1");
        registry.add("spring.data.redis.port", SECURITY::port);
        registry.add("spring.data.redis.password", () -> "");
        registry.add("gateway.business-redis.host", () -> "127.0.0.1");
        registry.add("gateway.business-redis.port", RBAC::port);
        registry.add("gateway.business-redis.password", () -> "");
        registry.add("gateway.auth.public-key-location", () -> AuthTestSupport.PUBLIC_KEY);
        registry.add("gateway.auth.issuer", () -> AuthTestSupport.ISSUER);
        registry.add("gateway.auth.audience", () -> AuthTestSupport.AUDIENCE);
        registry.add("gateway.protection.anti-abuse.key-prefix", () -> RUN);
        registry.add("spring.cloud.discovery.client.simple.instances.shop-user[0].uri", BACKEND::uri);
        registry.add("spring.cloud.discovery.client.simple.instances.shop-cart[0].uri", BACKEND::uri);
    }

    @AfterAll
    static void close() {
        BACKEND.close();
        SECURITY.stop();
        RBAC.stop();
    }

    @Test
    void collectScenarioEvidence() throws Exception {
        var rule = new RbacModels.Rule("fixture-cart", new RbacModels.Endpoint(
                Set.of("PUT"), List.of("/api/v1/cart/items/{skuId}")), Set.of("shop-cart-api"),
                Set.of(PERMISSION), RbacModels.Match.ALL);
        publisher.publishRules(null, new RbacModels.RuleSet("fixture", List.of(rule))).block(Duration.ofSeconds(10));

        var normal = actors(10, 10, 1, true);
        var oneUser = actors(1, 30, 2, true);
        var sharedIp = actors(50, 100, 3, true);
        var independent = actors(100, 200, 4, false);
        var scripted = actors(1, 310, 5, true);
        var outage = actors(1, 320, 7, true);
        var burst = actors(1, 330, 8, true);
        var mixedNormal = actors(10, 340, 9, true);
        var mixedBrush = actors(1, 360, 10, true);
        var warm = actors(1, 999, 11, true).get(0);
        var measured = List.of(normal, oneUser, sharedIp, independent, scripted, outage, burst, mixedNormal, mixedBrush);
        for (var group : measured) {
            for (var actor : group) prepare(actor);
        }
        prepare(warm);
        seed(warm);
        var warmResult = send("warm", new Planned(0, warm, ""), 0).get(15, TimeUnit.SECONDS);
        assertThat(warmResult.status()).as("fixture warmup").isEqualTo(200);

        if (PRIOR == null) {
            run("T1", "10 用户 × 10 次/分钟 × 3 分钟，共用 1 个 IP", paced(normal, 10, 180, "normal"), 180);
            run("T2", "1 用户 × 300 次/分钟 × 2 分钟", paced(oneUser, 300, 120, "brush_user_limit"), 120);
            run("T3", "1 IP × 50 用户 × 20 次/分钟 × 1 分钟", paced(sharedIp, 20, 60, "brush_ip_limit"), 60);
            run("T4", "100 个独立 IP 和用户一一对应，每用户 50 次/分钟 × 1 分钟",
                    paced(independent, 50, 60, "brush_distributed"), 60);
            run("T5", "1 用户每 100 ms 一次，共 500 次，python-requests UA，无 Referer",
                    paced(scripted, 600, 50, "brush_bot_feature"), 50);
            run("T6", "当前无验证码挑战和回验入口", List.of(), 0);
            SECURITY.stop();
            try {
                run("T7", "只停止本次创建的限流 Redis，1 用户 × 300 次/分钟 × 2 分钟",
                        paced(outage, 300, 120, "fallback_redis_down"), 120);
            } finally {
                SECURITY.start();
            }
            awaitRecovery(warm);
        } else {
            for (var scenario : PRIOR.path("scenarios")) scenarios.add(JSON.treeToValue(scenario, Scenario.class));
        }
        run("T8", "同一用户同时提交 200 次，购物车写入突发容量 10",
                java.util.Collections.nCopies(200, new Planned(0, burst.get(0), "burst")), 1);
        var mixed = paced(mixedNormal, 10, 180, "normal");
        mixed.addAll(paced(mixedBrush, 300, 180, "brush_user_limit"));
        run("T9", "10 个正常用户各 10 次/分钟，加 1 个用户 300 次/分钟，共 3 分钟",
                mixed, 180);
    }

    private void awaitRecovery(Actor warm) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
        int probe = 1;
        while (System.nanoTime() < deadline) {
            var response = send("recovery", new Planned(0, warm, ""), -probe++).get(15, TimeUnit.SECONDS);
            if (Integer.valueOf(200).equals(response.status())) return;
            Thread.sleep(500);
        }
        throw new IllegalStateException("Isolated limit Redis did not recover within 60 seconds");
    }

    private static JsonNode previousRun() {
        if (!Boolean.parseBoolean(System.getenv("GATEWAY_REPORT_RESUME_AFTER_T7"))) return null;
        try {
            var previous = JSON.readTree(OUTPUT.resolve("scenarios.json").toFile());
            var saved = previous.path("scenarios");
            if (saved.size() != 7 || !saved.get(6).path("name").asText().equals("T7")) {
                throw new IllegalStateException("Resume requires completed records through T7");
            }
            return previous;
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
    }

    private void prepare(Actor actor) {
        BACKEND.grants.put(actor.id(), new UserPermissionSnapshot(actor.id(), true, Set.of(PERMISSION)));
        tokens.put(actor.id(), AuthTestSupport.token(actor.id(), AuthTestSupport.ISSUER, AuthTestSupport.AUDIENCE,
                Instant.now().plusSeconds(3600), Map.of(), AuthTestSupport.KEYS));
    }

    private void seed(Actor actor) {
        publisher.publishUser(null, new RbacModels.UserGrant(actor.id(), "fixture", true, Set.of(PERMISSION)))
                .block(Duration.ofSeconds(5));
    }

    private static List<Actor> actors(int count, int firstUser, int subnet, boolean sharedIp) {
        var actors = new ArrayList<Actor>();
        for (int index = 0; index < count; index++) {
            actors.add(new Actor(Integer.toString(firstUser + index), "198.18." + subnet + "." + (sharedIp ? 1 : index + 1),
                    "fixture-" + subnet + "-" + index / 5));
        }
        return actors;
    }

    private static ArrayList<Planned> paced(List<Actor> actors, int perMinute, int seconds, String tag) {
        var requests = new ArrayList<Planned>();
        int repetitions = seconds * perMinute / 60;
        long interval = Duration.ofMinutes(1).toNanos() / perMinute;
        for (int index = 0; index < actors.size(); index++) {
            for (int previous = 0; previous < repetitions; previous++) {
                requests.add(new Planned(previous * interval + interval * index / actors.size(), actors.get(index), tag));
            }
        }
        return requests;
    }

    private void run(String name, String plan, List<Planned> requests, int seconds) throws Exception {
        var ordered = requests.stream().sorted(Comparator.comparingLong(Planned::offsetNanos)).toList();
        ordered.stream().map(Planned::actor).distinct().forEach(this::seed);
        var responses = new ArrayList<CompletableFuture<ClientEvent>>();
        Instant start = Instant.now();
        long started = System.nanoTime();
        int sequenceBase = scenarios.stream().mapToInt(Scenario::sent).sum();
        for (int index = 0; index < ordered.size(); index++) {
            Planned request = ordered.get(index);
            waitUntil(started + request.offsetNanos());
            responses.add(send(name, request, sequenceBase + index + 1));
        }
        try (var writer = Files.newBufferedWriter(OUTPUT.resolve(name + "-client.jsonl"))) {
            for (var response : responses) {
                writer.write(JSON.writeValueAsString(response.get(20, TimeUnit.SECONDS)));
                writer.newLine();
            }
        }
        waitUntil(started + TimeUnit.SECONDS.toNanos(seconds));
        scenarios.add(new Scenario(name, plan, start.toString(), Instant.now().toString(), ordered.size()));
        JSON.writerWithDefaultPrettyPrinter().writeValue(OUTPUT.resolve("scenarios.json").toFile(),
                Map.of("run_id", RUN, "scenarios", scenarios, "resumed_after_t7", PRIOR != null));
    }

    private CompletableFuture<ClientEvent> send(String scenario, Planned planned, int sequence) {
        Actor actor = planned.actor();
        String trace = RUN + (sequence > 0 ? "-" : "-fixture-") + sequence;
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + CART))
                .timeout(Duration.ofSeconds(10))
                .header("Authorization", "Bearer " + tokens.get(actor.id()))
                .header("X-Forwarded-For", actor.ip())
                .header("X-Device-Id", actor.device())
                .header("X-Trace-Id", trace)
                .header("Content-Type", "application/json");
        if (!planned.tag().isEmpty()) request.header("X-Test-Tag", planned.tag());
        if ("T5".equals(scenario)) request.header("User-Agent", "python-requests/2.31");
        else request.header("User-Agent", "GatewayReport/1").header("Referer", "http://shop.test/products/1");
        String sent = Instant.now().toString();
        return client.sendAsync(request.PUT(HttpRequest.BodyPublishers.ofString("{\"quantity\":1}")).build(),
                HttpResponse.BodyHandlers.discarding()).handle((response, failure) -> new ClientEvent(
                scenario, trace, sequence, sent, planned.tag(), actor.id(), actor.ip(),
                response == null ? null : response.statusCode(), response != null && response.headers().firstValue("Retry-After").isPresent(),
                response == null ? "" : response.headers().firstValue("X-Trace-Id").orElse(""),
                failure == null ? "" : failure.getClass().getSimpleName()));
    }

    private static void waitUntil(long deadline) throws InterruptedException {
        long remaining = deadline - System.nanoTime();
        if (remaining > 0) TimeUnit.NANOSECONDS.sleep(remaining);
    }

    private static final class RedisProcess {
        private final String name;
        private final int port;
        private Process process;

        RedisProcess(String name) {
            this.name = name;
            try (var socket = new ServerSocket()) {
                socket.bind(new InetSocketAddress("127.0.0.1", 0));
                port = socket.getLocalPort();
            } catch (IOException error) {
                throw new IllegalStateException(error);
            }
        }

        int port() { return port; }

        void start() throws IOException, InterruptedException {
            String executable = System.getenv().getOrDefault("GATEWAY_REPORT_REDIS", "redis-server");
            process = new ProcessBuilder(executable, "--bind", "127.0.0.1", "--port", Integer.toString(port),
                    "--save", "", "--appendonly", "no")
                    .directory(OUTPUT.toFile()).redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.appendTo(OUTPUT.resolve("redis-" + name + ".log").toFile())).start();
            for (int check = 0; check < 100 && process.isAlive(); check++) {
                try (var socket = new Socket()) {
                    socket.connect(new InetSocketAddress("127.0.0.1", port), 100);
                    return;
                } catch (IOException wait) {
                    Thread.sleep(50);
                }
            }
            throw new IOException("Isolated Redis did not start: " + name);
        }

        void stop() {
            if (process == null) return;
            process.destroyForcibly();
            process.onExit().join();
        }
    }
}
