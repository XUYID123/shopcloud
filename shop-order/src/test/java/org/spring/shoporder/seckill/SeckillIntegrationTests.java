package org.spring.shoporder.seckill;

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
import org.spring.shopmessaging.MessageEvent;
import org.spring.shopmessaging.trade.TradeEvents;
import org.spring.shoporder.order.OrderInventoryReserveClient;
import org.spring.shoporder.order.OrderPaymentLifecycle;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.core.io.FileSystemResource;
import org.springframework.data.redis.core.StringRedisTemplate;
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
import java.security.interfaces.RSAPrivateKey;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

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
        "shop.order.seckill.enabled=true"
})
@ActiveProfiles("test")
class SeckillIntegrationTests {
    private static HttpServer stubServer;
    private static int stubPort;

    @LocalServerPort private int port;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;
    @Autowired private StringRedisTemplate redis;
    @Autowired private SeckillRedisStock redisStock;
    @Autowired private SeckillService seckillService;
    @Autowired private OrderPaymentLifecycle paymentLifecycle;
    @Autowired private TradeEvents events;

    private final HttpClient http = HttpClient.newHttpClient();
    private final List<String> campaigns = new ArrayList<>();
    private final List<Long> userIds = new ArrayList<>();

    @BeforeAll
    static void startStub() throws IOException {
        var mapper = new ObjectMapper();
        stubServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        stubPort = stubServer.getAddress().getPort();

        stubServer.createContext("/internal/v1/users/addresses/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            String addressId = path.substring(path.lastIndexOf('/') + 1);
            var payload = Result.success(new AddressStub(addressId, "秒杀买家", "13900002222", "310115", "世纪大道200号", true));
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
            // Catalog price is 5000 fen; seckill order must override it with campaign seckillPriceFen.
            var line = new ProductQuote.Line(skuId, "2001", "特惠高筋面粉", "5kg装", 5000L, 5000L, 1L, 1L);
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
            var result = new OrderInventoryReserveClient.ReserveResult(orderNo, "RESERVED",
                    List.of(new OrderInventoryReserveClient.ReservedBatch(skuId, "201", "B-SK-1", qty)), null);
            byte[] bytes = mapper.writeValueAsBytes(Result.success(result));
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });

        stubServer.start();
    }

    @AfterAll
    static void stopStub() {
        if (stubServer != null) stubServer.stop(0);
    }

    @DynamicPropertySource
    static void configureUrls(DynamicPropertyRegistry registry) {
        registry.add("shop.order.checkout.user-url", () -> "http://127.0.0.1:" + stubPort);
        registry.add("shop.order.checkout.product-url", () -> "http://127.0.0.1:" + stubPort);
        registry.add("shop.order.sync-reserve.inventory-url", () -> "http://127.0.0.1:" + stubPort);
    }

    @AfterEach
    void cleanup() {
        for (String campaignId : campaigns) {
            List<String> orderNos = jdbc.queryForList(
                    "SELECT order_no FROM seckill_request WHERE campaign_id=?", String.class, campaignId);
            for (String orderNo : orderNos) {
                jdbc.update("DELETE FROM order_cancellation WHERE order_no=?", orderNo);
                jdbc.update("DELETE FROM order_cart_cleanup WHERE order_no=?", orderNo);
                jdbc.update("DELETE FROM rocketmq_outbox WHERE JSON_UNQUOTE(JSON_EXTRACT(CONVERT(body USING utf8mb4),'$.aggregateId'))=?", orderNo);
                jdbc.update("DELETE FROM order_main WHERE order_no=?", orderNo);
                redis.delete(SeckillRedisStock.releaseMarkerKey(campaignId, orderNo));
            }
            jdbc.update("DELETE FROM seckill_request WHERE campaign_id=?", campaignId);
            jdbc.update("DELETE FROM seckill_campaign WHERE campaign_id=?", campaignId);
            redis.delete(SeckillRedisStock.stockKey(campaignId));
            redis.delete(SeckillRedisStock.usersKey(campaignId));
        }
        jdbc.update("DELETE FROM rocketmq_inbox WHERE consumer_group=?", TradeEvents.SECKILL_ORDER_GROUP);
        jdbc.update("DELETE FROM rocketmq_inbox WHERE consumer_group=?", TradeEvents.ORDER_PAYMENT_GROUP);
        for (Long uid : userIds) {
            jdbc.update("DELETE FROM user_order_quota WHERE user_id=?", uid);
        }
    }

    @Test
    void concurrentSeckillPreDeductionNeverOversellsAndEnforcesPerUserLimit() throws Exception {
        String campaignId = "cmp-" + UUID.randomUUID().toString().substring(0, 8);
        campaigns.add(campaignId);
        long adminId = nextUserId();
        createCampaign(adminId, campaignId, "8101", 990L, 5, 2);
        assertThat(redisStock.remainingStock(campaignId, 8101L)).isEqualTo(5L);

        int threads = 12;
        var startGate = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(threads);
        try {
            var futures = new ArrayList<java.util.concurrent.Future<Integer>>();
            for (int i = 0; i < threads; i++) {
                long uid = nextUserId();
                futures.add(pool.submit(() -> {
                    startGate.await(5, TimeUnit.SECONDS);
                    var resp = submitSeckill(uid, UUID.randomUUID().toString(), campaignId, "10", 1);
                    return resp.statusCode();
                }));
            }
            startGate.countDown();
            var codes = new ArrayList<Integer>();
            for (var f : futures) codes.add(f.get(15, TimeUnit.SECONDS));

            assertThat(codes.stream().filter(c -> c == 202).count()).isEqualTo(5);
            assertThat(codes.stream().filter(c -> c == 422).count()).isEqualTo(7);
            assertThat(redisStock.remainingStock(campaignId, 8101L)).isZero();
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM seckill_request WHERE campaign_id=?",
                    Integer.class, campaignId)).isEqualTo(5);
        } finally {
            pool.shutdownNow();
        }

        // Second campaign tests per-user limit enforcement in Lua
        String limitCampaign = "cmp-" + UUID.randomUUID().toString().substring(0, 8);
        campaigns.add(limitCampaign);
        createCampaign(adminId, limitCampaign, "8102", 880L, 10, 2);
        long buyer = nextUserId();
        assertThat(submitSeckill(buyer, UUID.randomUUID().toString(), limitCampaign, "10", 2).statusCode()).isEqualTo(202);
        assertThat(submitSeckill(buyer, UUID.randomUUID().toString(), limitCampaign, "10", 1).statusCode()).isEqualTo(409);
        assertThat(redisStock.remainingStock(limitCampaign, 8102L)).isEqualTo(8L);
    }

    @Test
    void asyncConsumeCreatesOrderReservesFefoAndOrderCloseIdempotentlyReleasesRedis() throws Exception {
        String campaignId = "cmp-" + UUID.randomUUID().toString().substring(0, 8);
        campaigns.add(campaignId);
        long adminId = nextUserId();
        long buyer = nextUserId();
        createCampaign(adminId, campaignId, "8201", 1200L, 3, 2);

        var submitResp = submitSeckill(buyer, UUID.randomUUID().toString(), campaignId, "10", 2);
        assertThat(submitResp.statusCode()).isEqualTo(202);
        JsonNode submitData = json.readTree(submitResp.body()).path("data");
        String requestId = submitData.path("requestId").asText();
        String orderNo = submitData.path("orderNo").asText();
        assertThat(redisStock.remainingStock(campaignId, 8201L)).isEqualTo(1L);

        // Deliver outbox SeckillOrderRequested twice (verifies Inbox idempotency)
        MessageEvent outboxEvent = loadOutboxEvent(orderNo, TradeEvents.SECKILL_ORDER);
        seckillService.receive(TradeEvents.SECKILL_ORDER, outboxEvent);
        seckillService.receive(TradeEvents.SECKILL_ORDER, outboxEvent);

        var orderRow = jdbc.queryForMap(
                "SELECT order_status,inventory_status,goods_amount_fen,seckill_campaign_id FROM order_main WHERE order_no=?",
                orderNo);
        assertThat(orderRow.get("order_status")).isEqualTo("UNPAID");
        assertThat(orderRow.get("inventory_status")).isEqualTo("RESERVED");
        assertThat(((Number) orderRow.get("goods_amount_fen")).longValue()).isEqualTo(2400L);
        assertThat(orderRow.get("seckill_campaign_id")).isEqualTo(campaignId);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM order_cart_cleanup WHERE order_no=?", Integer.class, orderNo))
                .isZero();
        assertThat(jdbc.queryForObject("SELECT status FROM seckill_request WHERE request_id=?", String.class, requestId))
                .isEqualTo("ORDER_CREATED");

        // Cancel order + simulate PAYMENT_CLOSED -> order CLOSED, Redis stock & user limit restored idempotently
        var cancelResp = cancelOrder(buyer, orderNo, UUID.randomUUID().toString());
        assertThat(cancelResp.statusCode()).isEqualTo(202);
        var closedMsg = events.encode(TradeEvents.PAYMENT_CLOSED, orderNo, "seckill-close-trace",
                new TradeEvents.PaymentClosed(orderNo, null, "CLOSED"));
        paymentLifecycle.receive(TradeEvents.PAYMENT_CLOSED, closedMsg);

        assertThat(jdbc.queryForObject("SELECT order_status FROM order_main WHERE order_no=?", String.class, orderNo))
                .isEqualTo("CLOSED");
        assertThat(jdbc.queryForObject("SELECT status FROM seckill_request WHERE request_id=?", String.class, requestId))
                .isEqualTo("CLOSED");
        assertThat(jdbc.queryForObject("SELECT redis_compensated FROM seckill_request WHERE request_id=?", Boolean.class, requestId))
                .isTrue();
        assertThat(redisStock.remainingStock(campaignId, 8201L)).isEqualTo(3L);

        // Idempotent duplicate release must NOT inflate stock beyond 3
        seckillService.compensateAfterCommit(orderNo);
        assertThat(redisStock.remainingStock(campaignId, 8201L)).isEqualTo(3L);

        // User limit was also restored, so the buyer can buy again
        assertThat(submitSeckill(buyer, UUID.randomUUID().toString(), campaignId, "10", 1).statusCode()).isEqualTo(202);
        assertThat(redisStock.remainingStock(campaignId, 8201L)).isEqualTo(2L);
    }

    @Test
    void orderLimitFailureCompensatesRedisAndMissingWarmupFailsClosed() throws Exception {
        String campaignId = "cmp-" + UUID.randomUUID().toString().substring(0, 8);
        campaigns.add(campaignId);
        long adminId = nextUserId();
        long buyer = nextUserId();
        createCampaign(adminId, campaignId, "8301", 1500L, 2, 2);

        // Pre-fill active order quota to 5 so async order creation fails with ORDER_LIMIT_EXCEEDED
        jdbc.update("INSERT INTO user_order_quota(user_id, active_count) VALUES (?, 5)", buyer);

        var submitResp = submitSeckill(buyer, UUID.randomUUID().toString(), campaignId, "10", 1);
        assertThat(submitResp.statusCode()).isEqualTo(202);
        String orderNo = json.readTree(submitResp.body()).path("data").path("orderNo").asText();
        assertThat(redisStock.remainingStock(campaignId, 8301L)).isEqualTo(1L);

        MessageEvent outboxEvent = loadOutboxEvent(orderNo, TradeEvents.SECKILL_ORDER);
        seckillService.receive(TradeEvents.SECKILL_ORDER, outboxEvent);

        assertThat(jdbc.queryForObject("SELECT status FROM seckill_request WHERE order_no=?", String.class, orderNo))
                .isEqualTo("FAILED");
        assertThat(jdbc.queryForObject("SELECT failure_code FROM seckill_request WHERE order_no=?", String.class, orderNo))
                .isEqualTo("ORDER_LIMIT_EXCEEDED");
        assertThat(jdbc.queryForObject("SELECT redis_compensated FROM seckill_request WHERE order_no=?", Boolean.class, orderNo))
                .isTrue();
        assertThat(redisStock.remainingStock(campaignId, 8301L)).isEqualTo(2L);

        // Fail closed (503) when Redis key is missing instead of bypassing to DB
        redis.delete(SeckillRedisStock.stockKey(campaignId));
        var failClosed = submitSeckill(nextUserId(), UUID.randomUUID().toString(), campaignId, "10", 1);
        assertThat(failClosed.statusCode()).isEqualTo(503);
    }

    private void createCampaign(long adminId, String campaignId, String skuId, long priceFen, int quota, int maxPerUser)
            throws Exception {
        String path = "/api/v1/admin/seckill/campaigns";
        String startsAt = OffsetDateTime.now(ZoneOffset.UTC).minusMinutes(5).toString();
        String endsAt = OffsetDateTime.now(ZoneOffset.UTC).plusHours(2).toString();
        String body = """
                {"campaignId":"%s","skuId":"%s","seckillPriceFen":%d,"totalQuota":%d,"maxPerUser":%d,"startsAt":"%s","endsAt":"%s"}
                """.formatted(campaignId, skuId, priceFen, quota, maxPerUser, startsAt, endsAt);
        var req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Content-Type", "application/json")
                .header(InternalJwtProtocol.HEADER, signUserJwt(adminId, "POST", path))
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        var resp = http.send(req, HttpResponse.BodyHandlers.ofString());
        assertThat(resp.statusCode()).isEqualTo(201);

        // The advertised Location must resolve to the campaign resource.
        String detailPath = "/api/v1/seckill/campaigns/" + campaignId;
        var detailReq = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + detailPath))
                .header(InternalJwtProtocol.HEADER, signUserJwt(adminId, "GET", detailPath))
                .GET()
                .build();
        var detail = http.send(detailReq, HttpResponse.BodyHandlers.ofString());
        assertThat(detail.statusCode()).isEqualTo(200);
        JsonNode detailData = json.readTree(detail.body()).path("data");
        assertThat(detailData.path("campaignId").asText()).isEqualTo(campaignId);
        assertThat(detailData.path("totalQuota").asInt()).isEqualTo(quota);
        assertThat(detailData.path("maxPerUser").asInt()).isEqualTo(maxPerUser);
    }

    private HttpResponse<String> submitSeckill(long userId, String key, String campaignId, String addressId, int qty)
            throws Exception {
        String path = "/api/v1/seckill/orders";
        String body = "{\"campaignId\":\"" + campaignId + "\",\"addressId\":\"" + addressId + "\",\"quantity\":" + qty + "}";
        var req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Content-Type", "application/json")
                .header("Idempotency-Key", key)
                .header(InternalJwtProtocol.HEADER, signUserJwt(userId, "POST", path))
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        return http.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> cancelOrder(long userId, String orderNo, String key) throws Exception {
        String path = "/api/v1/orders/" + orderNo + "/cancellations";
        var req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Content-Type", "application/json")
                .header("Idempotency-Key", key)
                .header(InternalJwtProtocol.HEADER, signUserJwt(userId, "POST", path))
                .POST(HttpRequest.BodyPublishers.ofString("{\"reason\":\"TEST_CANCEL\"}"))
                .build();
        return http.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private MessageEvent loadOutboxEvent(String orderNo, String tag) {
        return jdbc.queryForObject("""
                SELECT event_id, schema_version, trace_id, body FROM rocketmq_outbox
                WHERE tag=? AND JSON_UNQUOTE(JSON_EXTRACT(CONVERT(body USING utf8mb4),'$.aggregateId'))=?
                """, (rs, idx) -> new MessageEvent(
                UUID.fromString(rs.getString("event_id")),
                rs.getInt("schema_version"),
                rs.getString("trace_id"),
                rs.getBytes("body")), tag, orderNo);
    }

    private String signUserJwt(long uid, String method, String path) throws Exception {
        RSAPrivateKey key = ScopedServiceJwt.privateKey(new FileSystemResource("../infra/security/test-fixtures/internal-test-private.pem"));
        Instant now = Instant.now();
        return Jwts.builder()
                .header().type(InternalJwtProtocol.TYPE).and()
                .issuer(InternalJwtProtocol.ISSUER)
                .subject(Long.toString(uid))
                .audience().add("shop-order").and()
                .claim("userId", Long.toString(uid))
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

    private long nextUserId() {
        long id = ThreadLocalRandom.current().nextLong(10_000_000L, 90_000_000L);
        userIds.add(id);
        return id;
    }

    private record AddressStub(String addressId, String receiver, String phone, String regionCode, String detail, Boolean isDefault) { }
}
