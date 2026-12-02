package org.spring.shoporder.order;

import com.fasterxml.jackson.databind.ObjectMapper;
import feign.FeignException;
import org.junit.jupiter.api.Test;
import org.spring.shopcommon.checkout.CartDeduction;
import org.spring.shopcommon.checkout.ProductQuote;
import org.spring.shopcommon.result.Result;
import org.spring.shopcommon.trace.TraceContext;
import org.spring.shopmessaging.trade.TradeEvents;
import org.spring.shoporder.client.CartCleanupClient;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.cloud.openfeign.EnableFeignClients;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import javax.sql.DataSource;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.*;


@SpringBootTest
@ActiveProfiles("test")
class OrderCartCleanupIntegrationTests {
    private static final String TEST_CART_PORT = System.getenv("HARNESS_CART_HTTP_PORT");

    @org.springframework.test.context.DynamicPropertySource
    static void cartAddress(org.springframework.test.context.DynamicPropertyRegistry properties) {
        properties.add("shop.order.cleanup.cart-url", () -> "http://127.0.0.1:"
                + (TEST_CART_PORT == null ? 1 : Integer.parseInt(TEST_CART_PORT)));
    }

    @TestConfiguration
    @EnableFeignClients(clients = CartCleanupClient.class)
    static class Clients { }

    @Autowired JdbcClient jdbc;
    @Autowired OrderStore orders;
    @Autowired DataSource source;
    @Autowired ObjectMapper json;
    @Autowired PlatformTransactionManager transactions;
    @Autowired ObjectProvider<OrderPaymentLifecycle> payments;
    @Autowired CartCleanupClient remote;

    @Test void reservationSurvivesUnavailableCartAndLostAcknowledgement() throws Exception {
        String order = UUID.randomUUID().toString();
        String quote = UUID.randomUUID().toString();
        long userId = 924001;
        String trace = "cart-split-test";
        var product = new ProductQuote.Line("712", "1", "Flour", "Bag", 500L, 100L, 1L, 1L);
        String items = json.writeValueAsString(List.of(new OrderStore.QuotedItem(product, 2)));
        var events = new TradeEvents(json);
        var reserved = new TradeEvents.Reserved(order, "RESERVED", List.of(new TradeEvents.Batch("712", "1", "B1", 2)));
        var message = events.encode(TradeEvents.RESERVED, order, trace, reserved);
        try {
            jdbc.sql("""
                    INSERT INTO checkout_quote (quote_id,user_id,address_id,address_snapshot,item_snapshot,currency,
                    goods_amount_fen,freight_amount_fen,payable_amount_fen,total_weight_gram,price_hash,freight_rule_version,expires_at)
                    VALUES (?,?,1,'{}',?,'CNY',200,0,200,1000,?,'v1',CURRENT_TIMESTAMP)
                    """).params(quote, userId, items, "a".repeat(64)).update();
            orders.create(order, userId, order, "a".repeat(64),
                    new OrderStore.Quote(quote, 1, "{}", items, "CNY", 200, 0, 200, 1000, "", null, false));
            new OrderReservationResults(orders, events, source, payments).receive(TradeEvents.RESERVED, message);
            assertThat(orders.forResult(order).status()).isEqualTo("UNPAID");

            var calls = new AtomicInteger();
            var delivered = new AtomicReference<CartDeduction>();
            CartCleanupClient transport = (fingerprint, command) -> {
                assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
                assertThat(org.slf4j.MDC.get(TraceContext.MDC_KEY)).isEqualTo(trace);
                assertThat(command.fingerprint()).isEqualTo(fingerprint);
                int attempt = calls.incrementAndGet();
                var previous = delivered.getAndSet(command);
                if (previous != null) assertThat(command).isEqualTo(previous);
                if (TEST_CART_PORT != null) return remote.deduct(fingerprint, command);
                if (attempt == 1) throw new IllegalStateException("cart unavailable");
                if (attempt == 2) throw new IllegalStateException("ack lost after delivery");
                return Result.success(null);
            };
            var worker = new OrderCartCleanup(orders, transactions, transport);
            for (String error : List.of("cart unavailable", "ack lost after delivery")) {
                if (TEST_CART_PORT == null) {
                    assertThatThrownBy(worker::process).hasMessage(error);
                } else {
                    int expected = calls.get() == 0 ? 503 : 504;
                    assertThatThrownBy(worker::process).isInstanceOfSatisfying(FeignException.class,
                            failure -> assertThat(failure.status()).isEqualTo(expected));
                }
                assertThat(jdbc.sql("UPDATE order_cart_cleanup SET available_at=CURRENT_TIMESTAMP(3) WHERE order_no=? AND completed_at IS NULL")
                        .param(order).update()).isEqualTo(1);
            }
            worker.process();
            worker.process();
            assertThat(calls.get()).isEqualTo(3);
            assertThat(jdbc.sql("SELECT completed_at IS NOT NULL FROM order_cart_cleanup WHERE order_no=?")
                    .param(order).query(Boolean.class).single()).isTrue();
        } finally {
            jdbc.sql("DELETE FROM rocketmq_inbox WHERE event_id=?").param(message.eventId().toString()).update();
            jdbc.sql("DELETE FROM order_cart_cleanup WHERE order_no=?").param(order).update();
            jdbc.sql("DELETE FROM order_main WHERE order_no=?").param(order).update();
            jdbc.sql("DELETE FROM checkout_quote WHERE quote_id=?").param(quote).update();
        }
    }
}
