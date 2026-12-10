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
        "shop.order.sync-close.enabled=true",
        "shop.order.sync-close.pay-key-location=file:../infra/security/test-fixtures/internal-test-private.pem",
        "shop.order.seckill.enabled=false"
})
@ActiveProfiles("test")
class SyncCloseOrderIntegrationTests {
    private static HttpServer stubServer;
    private static int stubPort;
    private static final AtomicReference<String> closeBehavior = new AtomicReference<>("CLOSED");

    @LocalServerPort private int port;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;
    @Autowired private OrderPaymentLifecycle paymentLifecycle;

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
            write(exchange, mapper.writeValueAsBytes(payload));
        });

        stubServer.createContext("/internal/v1/products/quotes", exchange -> {
            JsonNode req = mapper.readTree(exchange.getRequestBody().readAllBytes());
            String skuId = req.path("items").get(0).path("skuId").asText();
            var line = new ProductQuote.Line(skuId, "1001", "全麦面粉", "5kg袋装", 5000L, 3200L, 1L, 1L);
            write(exchange, mapper.writeValueAsBytes(Result.success(new ProductQuote(List.of(line)))));
        });

        stubServer.createContext("/internal/v1/inventory/reservations", exchange -> {
            JsonNode req = mapper.readTree(exchange.getRequestBody().readAllBytes());
            String orderNo = req.path("orderNo").asText();
            String skuId = req.path("items").get(0).path("skuId").asText();
            int qty = req.path("items").get(0).path("quantity").asInt();
            var result = new OrderInventoryReserveClient.ReserveResult(orderNo, "RESERVED",
                    List.of(new OrderInventoryReserveClient.ReservedBatch(skuId, "101", "B-FEFO-1", qty)), null);
            write(exchange, mapper.writeValueAsBytes(Result.success(result)));
        });

        stubServer.createContext("/internal/v1/payments/orders/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            if (!path.endsWith("/close")) {
                exchange.sendResponseHeaders(404, -1);
                exchange.close();
                return;
            }
            String orderNo = path.substring("/internal/v1/payments/orders/".length(), path.length() - "/close".length());
            String mode = closeBehavior.get();
            if ("FAIL_503".equals(mode)) {
                byte[] err = "{\"code\":\"DEPENDENCY_UNAVAILABLE\",\"message\":\"busy\"}".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(503, err.length);
                exchange.getResponseBody().write(err);
                exchange.close();
                return;
            }
            var result = new OrderPaymentCloseClient.CloseResult(orderNo, mode, "pay-" + orderNo);
            write(exchange, mapper.writeValueAsBytes(Result.success(result)));
        });

        stubServer.start();
    }

    private static void write(com.sun.net.httpserver.HttpExchange exchange, byte[] bytes) throws IOException {
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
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
        registry.add("shop.order.sync-close.pay-url", () -> "http://127.0.0.1:" + stubPort);
    }

    @AfterEach
    void cleanup() {
        closeBehavior.set("CLOSED");
        for (String orderNo : createdOrders) {
            jdbc.update("DELETE FROM order_cancellation WHERE order_no=?", orderNo);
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
    void syncCloseClosesOrderInTheSameRequest() throws Exception {
        closeBehavior.set("CLOSED");
        String orderNo = unpaidOrder("7101");

        var resp = cancel(orderNo, UUID.randomUUID().toString());
        assertThat(resp.statusCode()).isEqualTo(200);

        JsonNode data = json.readTree(resp.body()).path("data");
        assertThat(data.path("status").asText()).isEqualTo("SUCCEEDED");
        assertThat(data.path("completedAt").isNull()).isFalse();

        assertThat(orderStatus(orderNo)).isEqualTo("CLOSED");
        assertThat(inventoryStatus(orderNo)).isEqualTo("RELEASE_PENDING");
        assertThat(activeQuota()).isZero();
        assertThat(outboxCount(orderNo, TradeEvents.RELEASE)).isEqualTo(1);
    }

    @Test
    void syncCloseFallsBackToOutboxWhenPaymentServiceIsUnavailable() throws Exception {
        closeBehavior.set("FAIL_503");
        String orderNo = unpaidOrder("7102");

        var resp = cancel(orderNo, UUID.randomUUID().toString());
        assertThat(resp.statusCode()).isEqualTo(202);

        JsonNode data = json.readTree(resp.body()).path("data");
        assertThat(data.path("status").asText()).isEqualTo("PENDING");

        assertThat(orderStatus(orderNo)).isEqualTo("CLOSING");
        assertThat(activeQuota()).isEqualTo(1);
        assertThat(outboxCount(orderNo, TradeEvents.PAYMENT_CLOSE)).isEqualTo(1);
    }

    @Test
    void syncCloseKeepsClosingWhenChannelAlreadyCharged() throws Exception {
        closeBehavior.set("PAID");
        String orderNo = unpaidOrder("7103");

        var resp = cancel(orderNo, UUID.randomUUID().toString());
        assertThat(resp.statusCode()).isEqualTo(202);

        JsonNode data = json.readTree(resp.body()).path("data");
        assertThat(data.path("status").asText()).isEqualTo("PENDING");
        assertThat(orderStatus(orderNo)).isEqualTo("CLOSING");
    }

    @Test
    void repeatedCancelReturnsTheSameRequestWithoutClosingTwice() throws Exception {
        closeBehavior.set("CLOSED");
        String orderNo = unpaidOrder("7104");
        String key = UUID.randomUUID().toString();

        var first = cancel(orderNo, key);
        var second = cancel(orderNo, key);
        assertThat(first.statusCode()).isEqualTo(200);
        assertThat(second.statusCode()).isEqualTo(200);

        String firstNo = json.readTree(first.body()).path("data").path("cancellationNo").asText();
        String secondNo = json.readTree(second.body()).path("data").path("cancellationNo").asText();
        assertThat(secondNo).isEqualTo(firstNo);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM order_cancellation WHERE order_no=?", Integer.class, orderNo))
                .isEqualTo(1);
        assertThat(outboxCount(orderNo, TradeEvents.RELEASE)).isEqualTo(1);
    }

    @Test
    void syncCloseKeepsClosingWhenChannelIsStillProcessing() throws Exception {
        closeBehavior.set("CLOSING");
        String orderNo = unpaidOrder("7106");

        var resp = cancel(orderNo, UUID.randomUUID().toString());
        assertThat(resp.statusCode()).isEqualTo(202);

        JsonNode data = json.readTree(resp.body()).path("data");
        assertThat(data.path("status").asText()).isEqualTo("PENDING");
        assertThat(orderStatus(orderNo)).isEqualTo("CLOSING");
        assertThat(activeQuota()).isEqualTo(1);
        assertThat(outboxCount(orderNo, TradeEvents.PAYMENT_CLOSE)).isEqualTo(1);
    }

    @Test
    void resendCloseRepublishesPaymentCloseForStuckOrders() throws Exception {
        closeBehavior.set("FAIL_503");
        String orderNo = unpaidOrder("7105");
        assertThat(cancel(orderNo, UUID.randomUUID().toString()).statusCode()).isEqualTo(202);
        assertThat(outboxCount(orderNo, TradeEvents.PAYMENT_CLOSE)).isEqualTo(1);
        assertThat(closeAttempts(orderNo)).isZero();

        // 模拟关闭请求发出后已超过 60 秒仍没有回执
        jdbc.update("UPDATE order_main SET close_requested_at=TIMESTAMPADD(SECOND,-120,CURRENT_TIMESTAMP(3)) WHERE order_no=?", orderNo);

        paymentLifecycle.resendClose();

        assertThat(outboxCount(orderNo, TradeEvents.PAYMENT_CLOSE)).isEqualTo(2);
        assertThat(closeAttempts(orderNo)).isEqualTo(1);

        // 刚重发过，时间戳已刷新，下一轮扫描不会重复投递
        paymentLifecycle.resendClose();
        assertThat(outboxCount(orderNo, TradeEvents.PAYMENT_CLOSE)).isEqualTo(2);
        assertThat(closeAttempts(orderNo)).isEqualTo(1);
    }

    private String unpaidOrder(String skuId) throws Exception {
        String quoteId = createQuote(skuId, 1);
        String path = "/api/v1/orders";
        String body = "{\"quoteId\":\"" + quoteId + "\"}";
        var req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Content-Type", "application/json")
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .header(InternalJwtProtocol.HEADER, signUserJwt("POST", path))
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        var resp = http.send(req, HttpResponse.BodyHandlers.ofString());
        assertThat(resp.statusCode()).isEqualTo(200);
        String orderNo = json.readTree(resp.body()).path("data").path("orderNo").asText();
        createdOrders.add(orderNo);
        assertThat(orderStatus(orderNo)).isEqualTo("UNPAID");
        return orderNo;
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

    private HttpResponse<String> cancel(String orderNo, String key) throws Exception {
        String path = "/api/v1/orders/" + orderNo + "/cancellations";
        var req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Content-Type", "application/json")
                .header("Idempotency-Key", key)
                .header(InternalJwtProtocol.HEADER, signUserJwt("POST", path))
                .POST(HttpRequest.BodyPublishers.ofString("{\"reason\":\"用户取消\"}"))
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

    private String orderStatus(String orderNo) {
        return jdbc.queryForObject("SELECT order_status FROM order_main WHERE order_no=?", String.class, orderNo);
    }

    private String inventoryStatus(String orderNo) {
        return jdbc.queryForObject("SELECT inventory_status FROM order_main WHERE order_no=?", String.class, orderNo);
    }

    private int activeQuota() {
        Integer v = jdbc.queryForObject("SELECT active_count FROM user_order_quota WHERE user_id=?", Integer.class, userId);
        return v == null ? 0 : v;
    }

    private int closeAttempts(String orderNo) {
        Integer v = jdbc.queryForObject("SELECT close_attempts FROM order_main WHERE order_no=?", Integer.class, orderNo);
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
