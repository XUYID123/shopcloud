package org.spring.shoporder.order;

import com.fasterxml.jackson.databind.ObjectMapper;
import feign.RequestInterceptor;
import feign.codec.Decoder;
import org.spring.shopcommon.internalauth.ScopedServiceJwt;
import org.spring.shopcommon.result.Result;
import org.spring.shoporder.client.OrderFeignSettings;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.cloud.openfeign.EnableFeignClients;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.Resource;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;

/**
 * 取消订单的同步快路径：与下单的同步预占对称，用一次内部 RPC 换掉一次消息往返。
 * 调用失败不影响正确性，取消事务里写入的 PAYMENT_CLOSE 仍由 outbox 异步兜底。
 */
@FeignClient(name = "shop-pay", contextId = "orderPaymentClose",
        url = "${shop.order.sync-close.pay-url:}",
        configuration = OrderPaymentCloseClient.Security.class)
public interface OrderPaymentCloseClient {
    @PostMapping(value = "/internal/v1/payments/orders/{orderNo}/close", consumes = "application/json")
    Result<CloseResult> close(@PathVariable("orderNo") String orderNo, @RequestBody CloseRequest request);

    record CloseRequest(String userId, long amountFen, String currency) { }

    record CloseResult(String orderNo, String state, String paymentNo) { }

    class Security extends OrderFeignSettings {
        @Bean
        RequestInterceptor paymentCloseCredential(
                @Value("${shop.order.sync-close.pay-key-location}") Resource resource) throws Exception {
            var scope = new ScopedServiceJwt.Scope("shop-order", "shop-pay", "order:payment:close");
            return credential(resource, scope, false);
        }

        @Bean
        Decoder paymentCloseDecoder(ObjectMapper json) {
            return boundedDecoder(json, 8192);
        }
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnProperty(name = {"shop.order.m3.enabled", "shop.order.sync-close.enabled"}, havingValue = "true")
    @EnableFeignClients(clients = OrderPaymentCloseClient.class)
    class Module { }
}
