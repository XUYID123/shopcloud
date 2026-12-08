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
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;

import java.util.List;

@FeignClient(name = "shop-inventory", contextId = "orderInventoryReserve",
        url = "${shop.order.sync-reserve.inventory-url:${shop.order.m5.inventory-url:}}",
        configuration = OrderInventoryReserveClient.Security.class)
public interface OrderInventoryReserveClient {
    @PostMapping(value = "/internal/v1/inventory/reservations", consumes = "application/json")
    Result<ReserveResult> reserve(@RequestBody ReserveRequest request);

    record ReserveItem(String skuId, int quantity) { }
    record ReserveRequest(String orderNo, String warehouseId, List<ReserveItem> items, String requestHash) { }
    record ReservedBatch(String skuId, String batchId, String batchNo, int quantity) { }
    record ReserveResult(String orderNo, String reservationState, List<ReservedBatch> allocations, String failureCode) { }

    class Security extends OrderFeignSettings {
        @Bean
        RequestInterceptor inventoryReserveCredential(
                @Value("${shop.order.sync-reserve.inventory-key-location:${shop.order.m5.inventory-key-location}}") Resource resource)
                throws Exception {
            var scope = new ScopedServiceJwt.Scope("shop-order", "shop-inventory", "order:inventory:reserve");
            return credential(resource, scope, false);
        }

        @Bean
        Decoder inventoryReserveDecoder(ObjectMapper json) {
            return boundedDecoder(json, 1024 * 1024);
        }
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnProperty(name = {"shop.order.m3.enabled", "shop.order.sync-reserve.enabled"}, havingValue = "true")
    @EnableFeignClients(clients = OrderInventoryReserveClient.class)
    class Module { }
}
