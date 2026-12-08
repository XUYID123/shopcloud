package org.spring.shoporder.order;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.jsonwebtoken.Jwts;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.spring.shopcommon.checkout.ProductQuote;
import org.spring.shopcommon.internalauth.InternalJwtProtocol;
import org.spring.shopcommon.internalauth.ScopedServiceJwt;
import org.spring.shopcommon.result.Result;
import org.spring.shopmessaging.trade.TradeEvents;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.interfaces.RSAPrivateKey;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "shop.order.checkout.enabled=true",
        "shop.order.checkout.region-codes=310115",
        "shop.order.checkout.address-key-location=file:../infra/security/test-fixtures/internal-test-private.pem",
        "shop.order.checkout.product-key-location=file:../infra/security/test-fixtures/internal-test-private.pem",
        "shop.order.m3.enabled=true",
        "shop.order.m4.enabled=true",
        "shop.order.m4.payment-context.public-key=file:../infra/security/test-fixtures/internal-test-public.pem",
        "shop.order.sync-reserve.enabled=true",
        "shop.order.sync-reserve.inventory-key-location=file:../infra/security/test-fixtures/internal-test-private.pem",
        "shop.order.seckill.enabled=false"
})
@ActiveProfiles("test")
class SyncReserveOrderIntegrationTests {
    private static HttpServer stubServer;
    private static int stubPort;
    private static final AtomicReference<String> inventoryBehavior = new AtomicReference<>("RESERVE");

    @LocalServerPort private int port;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;
    @Autowired private OrderPaymentLifecycle paymentLifecycle;
    @Autowired private TradeEvents events;

    private final HttpClient http = HttpClient.newHttpClient();
    private final long userId = ThreadLocalRandom.current().nextLong(10_000_000L, 90_000_000L);
    private final List<String> createdOrders = new ArrayList<>();
    private final List<String> createdQuotes = new ArrayList<>();

    @BeforeAll
    static void startStubServer() throws IOException {
        var mapper = new ObjectMapper();
        stubServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        stubPort = stubServer.getAddress().getPort();

        stubServer.createContext("/internal/v1/users/addresses/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            String addressId = path.substring(path.lastIndexOf('/') + 1);
            var payload = Result.success(new AddressStub(addressId, "测试用户", "13800001111", "310115", "张江路100号", true));
            byte[] bytes = mapper.writeValueAsBytes(payload);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });

        stubServer.createContext("/internal/v1/products/quotes", exchange -> {
            byte[] body = exchange.getRequestBody().readAllBytes();
            JsonNode req = mapper.readTree(body);
            String skuId = req.path("items").get(0).path("skuId").asText();
            var line = new ProductQuote.Line(skuId, "1001", "全麦面粉", "5kg袋装", 5000L, 3200L, 1L, 1L);
            byte[] bytes = mapper.writeValueAsBytes(Result.success(new ProductQuote(List.of(line))));
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });

        stubServer.createContext("/internal/v1/inventory/reservations", exchange -> {
            byte[] body = exchange.getRequestBody().readAllBytes();
            JsonNode req = mapper.readTree(body);
            String orderNo = req.path("orderNo").asText();
            String skuId = req.path("items").get(0).path("skuId").asText();
            int qty = req.path("items").get(0).path("quantity").asInt();

            String mode = inventoryBehavior.get();
            if ("FAIL_503".equals(mode)) {
                byte[] err = "{\"code\":\"DEPENDENCY_UNAVAILABLE\",\"message\":\"busy\"}".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(503, err.length);
                exchange.getResponseBody().write(err);
                exchange.close();
                return;
            }
            if ("TIMEOUT".equals(mode)) {
                try { Thread.sleep(1500); } catch (InterruptedException ignored) { }
            }
            OrderInventoryReserveClient.ReserveResult result = "REJECT".equals(mode)
                    ? new OrderInventoryReserveClient.ReserveResult(orderNo, "REJECTED", List.of(), "STOCK_NOT_ENOUGH")
                    : new OrderInventoryReserveClient.ReserveResult(orderNo, "RESERVED",
                            List.of(new OrderInventoryReserveClient.ReservedBatch(skuId, "101", "B-FEFO-1", qty)), null);
            byte[] bytes = mapper.writeValueAsBytes(Result.success(result));
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });

        stubServer.start();
    }

    @AfterAll
    static void stopStubServer() {
        if (stubServer != null) stubServer.stop(0);
    }

    @DynamicPropertySource
    static void registerUrls(DynamicPropertyRegistry registry) {
        registry.add("shop.order.checkout.user-url", () -> "http://127.0.0.1:" + stubPort);
        registry.add("shop.order.checkout.product-url", () -> "http://127.0.0.1:" + stubPort);
        registry.add("shop.order.sync-reserve.inventory-url", () -> "http://127.0.0.1:" + stubPort);
    }

    @AfterEach
    void cleanup() {
        inventoryBehavior.set("RESERVE");
        for (String orderNo : createdOrders) {
            jdbc.update("DELETE FROM order_cart_cleanup WHERE order_no=?", orderNo);
            jdbc.update("DELETE FROM rocketmq_outbox WHERE JSON_UNQUOTE(JSON_EXTRACT(CONVERT(body USING utf8mb4),'$.aggregateId'))=?", orderNo);
            jdbc.update("DELETE FROM rocketmq_inbox WHERE event_id IN (SELECT event_id FROM rocketmq_outbox)");
            jdbc.update("DELETE FROM order_main WHERE order_no=?", orderNo);
        }
        for (String quoteId : createdQuotes) {
            jdbc.update("DELETE FROM checkout_quote WHERE quote_id=?", quoteId);
        }
        jdbc.update("DELETE FROM user_order_quota WHERE user_id=?", userId);
    }

    @Test
    void syncReserveSuccessMovesDirectlyToUnpaidAndSkipsAsyncReserveMessage() throws Exception {
        inventoryBehavior.set("RESERVE");
        String quoteId = createQuote("7001", 2);
        var resp = createOrder(quoteId, UUID.randomUUID().toString());
        assertThat(resp.statusCode()).isEqualTo(200);

        JsonNode order = json.readTree(resp.body()).path("data");
        String orderNo = order.path("orderNo").asText();
        createdOrders.add(orderNo);

        assertThat(order.path("orderStatus").asText()).isEqualTo("UNPAID");
        assertThat(order.path("inventoryStatus").asText()).isEqualTo("RESERVED");
        assertThat(order.path("expiresAt").isNull()).isFalse();
        assertThat(activeQuota()).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM order_cart_cleanup WHERE order_no=?", Integer.class, orderNo))
                .isEqualTo(1);
        assertThat(outboxCount(orderNo, TradeEvents.RESERVE)).isZero();
    }

    @Test
    void syncReserveRejectionMarksFailedAndReturnsQuota() throws Exception {
        inventoryBehavior.set("REJECT");
        String quoteId = createQuote("7002", 3);
        var resp = createOrder(quoteId, UUID.randomUUID().toString());
        assertThat(resp.statusCode()).isEqualTo(200);

        JsonNode order = json.readTree(resp.body()).path("data");
        String orderNo = order.path("orderNo").asText();
        createdOrders.add(orderNo);

        assertThat(order.path("orderStatus").asText()).isEqualTo("FAILED");
        assertThat(order.path("inventoryStatus").asText()).isEqualTo("REJECTED");
        assertThat(order.path("failureCode").asText()).isEqualTo("STOCK_NOT_ENOUGH");
        assertThat(activeQuota()).isZero();
    }

    @Test
    void syncReserveTimeoutEntersClosingAndCompletesViaPaymentCloseAndReleaseFallback() throws Exception {
        inventoryBehavior.set("FAIL_503");
        String quoteId = createQuote("7003", 1);
        var resp = createOrder(quoteId, UUID.randomUUID().toString());
        assertThat(resp.statusCode()).isEqualTo(202);

        JsonNode order = json.readTree(resp.body()).path("data");
        String orderNo = order.path("orderNo").asText();
        createdOrders.add(orderNo);

        assertThat(order.path("orderStatus").asText()).isEqualTo("CLOSING");
        assertThat(outboxCount(orderNo, TradeEvents.PAYMENT_CLOSE)).isEqualTo(1);
        assertThat(activeQuota()).isEqualTo(1);

        // Simulate shop-pay confirming channel closed -> order completes CLOSED, returns quota, enqueues RELEASE
        var closedMsg = events.encode(TradeEvents.PAYMENT_CLOSED, orderNo, "sync-timeout-trace",
                new TradeEvents.PaymentClosed(orderNo, null, "CLOSED"));
        try {
            paymentLifecycle.receive(TradeEvents.PAYMENT_CLOSED, closedMsg);
            String finalStatus = jdbc.queryForObject("SELECT order_status FROM order_main WHERE order_no=?", String.class, orderNo);
            assertThat(finalStatus).isEqualTo("CLOSED");
            assertThat(activeQuota()).isZero();
            assertThat(outboxCount(orderNo, TradeEvents.RELEASE)).isEqualTo(1);
        } finally {
            jdbc.update("DELETE FROM rocketmq_inbox WHERE event_id=?", closedMsg.eventId().toString());
        }
    }

    private String createQuote(String skuId, int qty) throws Exception {
        String path = "/api/v1/checkout/quotes";
        String body = "{\"addressId\":\"10\",\"items\":[{\"skuId\":\"" + skuId + "\",\"quantity\":" + qty + "}]}";
        var req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Content-Type", "application/json")
                .header(InternalJwtProtocol.HEADER, signUserJwt("POST", path))
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        var resp = http.send(req, HttpResponse.BodyHandlers.ofString());
        assertThat(resp.statusCode()).isEqualTo(201);
        String quoteId = json.readTree(resp.body()).path("data").path("quoteId").asText();
        createdQuotes.add(quoteId);
        return quoteId;
    }

    private HttpResponse<String> createOrder(String quoteId, String idempotencyKey) throws Exception {
        String path = "/api/v1/orders";
        String body = "{\"quoteId\":\"" + quoteId + "\"}";
        var req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Content-Type", "application/json")
                .header("Idempotency-Key", idempotencyKey)
                .header(InternalJwtProtocol.HEADER, signUserJwt("POST", path))
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        return http.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private String signUserJwt(String method, String path) throws Exception {
        RSAPrivateKey key = ScopedServiceJwt.privateKey(new FileSystemResource("../infra/security/test-fixtures/internal-test-private.pem"));
        Instant now = Instant.now();
        return Jwts.builder()
                .header().type(InternalJwtProtocol.TYPE).and()
                .issuer(InternalJwtProtocol.ISSUER)
                .subject(Long.toString(userId))
                .audience().add("shop-order").and()
                .claim("userId", Long.toString(userId))
                .claim("kind", "user")
                .claim("permissionsDigest", InternalJwtProtocol.permissionsDigest(List.of("order:create")))
                .claim("method", method)
                .claim("path", path)
                .claim("queryHash", InternalJwtProtocol.digest(""))
                .id(UUID.randomUUID().toString())
                .issuedAt(Date.from(now))
                .expiration(Date.from(now.plusSeconds(45)))
                .signWith(key, Jwts.SIG.RS256)
                .compact();
    }

    private int activeQuota() {
        Integer v = jdbc.queryForObject("SELECT active_count FROM user_order_quota WHERE user_id=?", Integer.class, userId);
        return v == null ? 0 : v;
    }

    private int outboxCount(String orderNo, String tag) {
        return jdbc.queryForObject("""
                SELECT COUNT(*) FROM rocketmq_outbox
                WHERE tag=? AND JSON_UNQUOTE(JSON_EXTRACT(CONVERT(body USING utf8mb4),'$.aggregateId'))=?
                """, Integer.class, tag, orderNo);
    }

    private record AddressStub(String addressId, String receiver, String phone, String regionCode, String detail, Boolean isDefault) { }
}
