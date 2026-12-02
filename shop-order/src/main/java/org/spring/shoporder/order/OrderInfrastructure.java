package org.spring.shoporder.order;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.spring.shopmessaging.JdbcMessageOutbox;
import org.spring.shopmessaging.trade.TradeEvents;
import org.spring.shoporder.client.CartCleanupClient;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.cloud.openfeign.EnableFeignClients;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.transaction.PlatformTransactionManager;

import javax.sql.DataSource;

@EnableFeignClients(clients = CartCleanupClient.class)
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "shop.order.m3.enabled", havingValue = "true")
class OrderInfrastructure {
    @Bean
    TradeEvents orderTradeEvents(ObjectMapper json) { return new TradeEvents(json); }

    @Bean
    JdbcMessageOutbox orderOutbox(DataSource source) { return new JdbcMessageOutbox(source); }

    @Bean
    OrderCartCleanup orderCartCleanup(OrderStore store, PlatformTransactionManager manager, CartCleanupClient cart) {
        return new OrderCartCleanup(store, manager, cart);
    }
}
