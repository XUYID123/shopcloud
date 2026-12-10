package org.spring.shoppay.payment;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(properties = {
        "shop.pay.enabled=true",
        "shop.pay.mock.secret=0123456789abcdef0123456789abcdef",
        "shop.pay.mock.merchant=flour-dev",
        "shop.pay.channel.mode=ASYNC",
        "shop.pay.channel.confirm-delay-ms=600000",
        "shop.pay.order-private-key=file:../infra/security/test-fixtures/internal-test-private.pem",
        "shop.pay.reconciliation.public-key=file:../infra/security/test-fixtures/internal-test-public.pem",
        "shop.pay.sync-close.public-key=file:../infra/security/test-fixtures/internal-test-public.pem",
        "shop.pay.rocketmq.enabled=false",
        "spring.flyway.enabled=true"
})
@ActiveProfiles("test")
class ChannelCloseIntegrationTests {
    @Autowired private PaymentService payments;
    @Autowired private JdbcTemplate jdbc;

    private final List<String> createdOrders = new ArrayList<>();

    @AfterEach
    void cleanup() {
        for (String orderNo : createdOrders) {
            jdbc.update("DELETE FROM rocketmq_outbox WHERE JSON_UNQUOTE(JSON_EXTRACT(CONVERT(body USING utf8mb4),'$.aggregateId'))=?", orderNo);
            jdbc.update("DELETE FROM payment_session WHERE order_no=?", orderNo);
            jdbc.update("DELETE FROM payment_control WHERE order_no=?", orderNo);
        }
    }

    @Test
    void asyncChannelKeepsClosePendingUntilTheChannelConfirms() {
        String orderNo = "99" + UUID.randomUUID().toString().replace("-", "").substring(0, 18);
        createdOrders.add(orderNo);

        var requested = payments.closeByOrder(orderNo, "12345", 5000L, "CNY");
        assertThat(requested.state()).isEqualTo("CLOSING");
        assertThat(controlState(orderNo)).isEqualTo("OPEN");
        assertThat(closeRequested(orderNo)).isTrue();
        assertThat(outboxCount(orderNo)).isZero();

        // 模拟渠道延迟确认：把请求时间拨到确认阈值之前
        jdbc.update("UPDATE payment_control SET close_requested_at=TIMESTAMPADD(MINUTE,-11,CURRENT_TIMESTAMP(3)) WHERE order_no=?", orderNo);
        payments.confirmChannelCloses();

        assertThat(controlState(orderNo)).isEqualTo("CLOSED");
        assertThat(outboxCount(orderNo)).isEqualTo(1);

        var replay = payments.closeByOrder(orderNo, "12345", 5000L, "CNY");
        assertThat(replay.state()).isEqualTo("CLOSED");
        assertThat(outboxCount(orderNo)).isEqualTo(1);
    }

    private String controlState(String orderNo) {
        return jdbc.queryForObject("SELECT state FROM payment_control WHERE order_no=?", String.class, orderNo);
    }

    private boolean closeRequested(String orderNo) {
        Boolean value = jdbc.queryForObject("SELECT close_requested FROM payment_control WHERE order_no=?", Boolean.class, orderNo);
        return Boolean.TRUE.equals(value);
    }

    private int outboxCount(String orderNo) {
        return jdbc.queryForObject("""
                SELECT COUNT(*) FROM rocketmq_outbox
                WHERE tag=? AND JSON_UNQUOTE(JSON_EXTRACT(CONVERT(body USING utf8mb4),'$.aggregateId'))=?
                """, Integer.class, org.spring.shopmessaging.trade.TradeEvents.PAYMENT_CLOSED, orderNo);
    }
}
