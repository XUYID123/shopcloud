package org.spring.shopinventory.reservation;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.spring.shopcommon.internalauth.InternalJwtProtocol;
import org.spring.shopcommon.internalauth.ScopedServiceJwt;
import org.spring.shopmessaging.trade.TradeEvents;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.docker.compose.enabled=false",
        "spring.cloud.nacos.discovery.enabled=false",
        "shop.internal-auth.public-key-location=file:../infra/security/test-fixtures/internal-test-public.pem",
        "shop.inventory.signing-private-key-location=file:../infra/security/test-fixtures/internal-test-private.pem",
        "shop.inventory.reservation-lookup.enabled=true",
        "shop.inventory.reservation-lookup.public-key-location=file:../infra/security/test-fixtures/internal-test-public.pem",
        "shop.inventory.sync-reserve.enabled=true",
        "shop.inventory.sync-reserve.public-key-location=file:../infra/security/test-fixtures/internal-test-public.pem"
})
class SyncReservationIntegrationTests {
    @LocalServerPort private int port;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;
    @Autowired private ReservationCommands commands;
    @Autowired private ReservationQueries queries;
    @Autowired private TradeEvents events;

    private final HttpClient http = HttpClient.newHttpClient();
    private final long sku = ThreadLocalRandom.current().nextLong(100_000_000L, 900_000_000L);
    private final LocalDate today = LocalDate.now(ReservationCommands.BUSINESS_ZONE);
    private final List<String> orders = new ArrayList<>();

    @AfterEach
    void clean() {
        for (String order : orders) {
            jdbc.update("DELETE FROM rocketmq_outbox WHERE JSON_UNQUOTE(JSON_EXTRACT(CONVERT(body USING utf8mb4),'$.aggregateId'))=?", order);
            jdbc.update("DELETE FROM stock_ledger WHERE operation_no=?", order);
            jdbc.update("DELETE FROM reservation_item WHERE order_no=?", order);
            jdbc.update("DELETE FROM inventory_reservation WHERE order_no=?", order);
        }
        jdbc.update("DELETE FROM stock_batch WHERE sku_id IN (?,?)", sku, sku + 1);
        jdbc.update("DELETE FROM sku_stock WHERE sku_id IN (?,?)", sku, sku + 1);
    }

    @Test
    void httpSyncReserveEnforcesScopeFefoIdempotencyAndReleaseCompatibility() throws Exception {
        addStock(sku, 14);
        addBatch(sku, "early", 5, today.plusDays(2), "SELLABLE");
        addBatch(sku, "late", 9, today.plusDays(6), "SELLABLE");
        String order = newOrder();
        var items = List.of(new TradeEvents.Item(Long.toString(sku), 7));
        String hash = TradeEvents.requestHash(TradeEvents.WAREHOUSE, items);
        var reqBody = new ReservationViews.ReserveRequest(order, TradeEvents.WAREHOUSE,
                List.of(new ReservationViews.ReserveItem(Long.toString(sku), 7)), hash);

        // 1. Missing internal JWT -> 401
        var unauth = postReserve(reqBody, null);
        assertThat(unauth.statusCode()).isEqualTo(401);

        // 2. Wrong scope -> 401
        var wrongScope = new ScopedServiceJwt.Scope("shop-order", "shop-inventory", "order:inventory:read");
        assertThat(postReserve(reqBody, wrongScope).statusCode()).isEqualTo(401);

        // 3. Valid internal JWT -> 200 RESERVED with FEFO batches and NO outbox row
        var validScope = new ScopedServiceJwt.Scope("shop-order", "shop-inventory", "order:inventory:reserve");
        var first = postReserve(reqBody, validScope);
        assertThat(first.statusCode()).isEqualTo(200);
        JsonNode data = json.readTree(first.body()).path("data");
        assertThat(data.path("reservationState").asText()).isEqualTo("RESERVED");
        assertThat(data.path("allocations").size()).isEqualTo(2);
        assertThat(data.path("allocations").get(0).path("batchNo").asText()).isEqualTo("early");
        assertThat(data.path("allocations").get(0).path("quantity").asInt()).isEqualTo(5);
        assertThat(data.path("allocations").get(1).path("batchNo").asText()).isEqualTo("late");
        assertThat(data.path("allocations").get(1).path("quantity").asInt()).isEqualTo(2);
        assertThat(balance(sku, "available")).isEqualTo(7);
        assertThat(balance(sku, "reserved")).isEqualTo(7);
        assertThat(outboxCount(order)).isZero();

        // 4. Idempotent replay with same hash -> returns RESERVED without double deducting
        var replay = postReserve(reqBody, validScope);
        assertThat(replay.statusCode()).isEqualTo(200);
        assertThat(json.readTree(replay.body()).path("data").path("reservationState").asText()).isEqualTo("RESERVED");
        assertThat(balance(sku, "available")).isEqualTo(7);
        assertThat(balance(sku, "reserved")).isEqualTo(7);

        // 5. Same orderNo with different requestHash -> 409 IDEMPOTENCY_CONFLICT
        var tampered = new ReservationViews.ReserveRequest(order, TradeEvents.WAREHOUSE,
                List.of(new ReservationViews.ReserveItem(Long.toString(sku), 8)),
                TradeEvents.requestHash(TradeEvents.WAREHOUSE, List.of(new TradeEvents.Item(Long.toString(sku), 8))));
        assertThat(postReserve(tampered, validScope).statusCode()).isEqualTo(409);

        // 6. Async RELEASE fallback releases the synchronously reserved stock cleanly
        commands.receive(TradeEvents.RELEASE, events.encode(TradeEvents.RELEASE, order, "sync-fallback",
                new TradeEvents.Release(order, "RESERVE_TIMEOUT")));
        assertThat(queries.find(order).state()).isEqualTo("RELEASED");
        assertThat(balance(sku, "available")).isEqualTo(14);
        assertThat(balance(sku, "reserved")).isZero();
        assertThat(outboxCount(order)).isEqualTo(1);
    }

    @Test
    void concurrentSyncReserveNeverOversells() throws Exception {
        addStock(sku, 5);
        addBatch(sku, "race", 5, today.plusDays(4), "SELLABLE");
        int threads = 8;
        var startGate = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(threads);
        var validScope = new ScopedServiceJwt.Scope("shop-order", "shop-inventory", "order:inventory:reserve");
        try {
            var futures = new ArrayList<java.util.concurrent.Future<String>>();
            for (int i = 0; i < threads; i++) {
                String order = newOrder();
                futures.add(pool.submit(() -> {
                    startGate.await(5, TimeUnit.SECONDS);
                    var items = List.of(new TradeEvents.Item(Long.toString(sku), 2));
                    var req = new ReservationViews.ReserveRequest(order, TradeEvents.WAREHOUSE,
                            List.of(new ReservationViews.ReserveItem(Long.toString(sku), 2)),
                            TradeEvents.requestHash(TradeEvents.WAREHOUSE, items));
                    var resp = postReserve(req, validScope);
                    assertThat(resp.statusCode()).isEqualTo(200);
                    return json.readTree(resp.body()).path("data").path("reservationState").asText();
                }));
            }
            startGate.countDown();
            var states = new ArrayList<String>();
            for (var f : futures) {
                states.add(f.get(15, TimeUnit.SECONDS));
            }
            long reservedCount = states.stream().filter("RESERVED"::equals).count();
            long rejectedCount = states.stream().filter("REJECTED"::equals).count();
            assertThat(reservedCount).isEqualTo(2);
            assertThat(rejectedCount).isEqualTo(6);
            assertThat(balance(sku, "available")).isEqualTo(1);
            assertThat(balance(sku, "reserved")).isEqualTo(4);
        } finally {
            pool.shutdownNow();
        }
    }

    private HttpResponse<String> postReserve(ReservationViews.ReserveRequest body, ScopedServiceJwt.Scope scope) throws Exception {
        var builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + SyncReservationController.PATH))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)));
        if (scope != null) {
            var key = ScopedServiceJwt.privateKey(new FileSystemResource("../infra/security/test-fixtures/internal-test-private.pem"));
            String token = ScopedServiceJwt.sign(key, scope, "POST", SyncReservationController.PATH, Clock.systemUTC());
            builder.header(InternalJwtProtocol.HEADER, token);
        }
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private void addStock(long id, int available) {
        jdbc.update("INSERT INTO sku_stock(sku_id,warehouse_id,available) VALUES (?,'WH-SH-01',?)", id, available);
    }

    private void addBatch(long id, String number, int available, LocalDate deadline, String quality) {
        jdbc.update("""
                INSERT INTO stock_batch(sku_id,warehouse_id,batch_no,manufactured_on,expires_on,quality_status,initial_quantity,available)
                VALUES (?,'WH-SH-01',?,?,?,?,?,?)
                """, id, number, today.minusDays(3), deadline, quality, available, available);
    }

    private long balance(long skuId, String column) {
        return jdbc.queryForObject("SELECT " + column + " FROM sku_stock WHERE sku_id=? AND warehouse_id='WH-SH-01'", Long.class, skuId);
    }

    private int outboxCount(String order) {
        return jdbc.queryForObject("""
                SELECT COUNT(*) FROM rocketmq_outbox WHERE JSON_UNQUOTE(JSON_EXTRACT(CONVERT(body USING utf8mb4),'$.aggregateId'))=?
                """, Integer.class, order);
    }

    private String newOrder() {
        String order = UUID.randomUUID().toString();
        orders.add(order);
        return order;
    }
}
