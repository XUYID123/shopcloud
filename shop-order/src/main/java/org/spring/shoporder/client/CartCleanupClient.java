package org.spring.shoporder.client;

import com.fasterxml.jackson.databind.ObjectMapper;
import feign.RequestInterceptor;
import feign.codec.Decoder;
import org.spring.shopcommon.checkout.CartDeduction;
import org.spring.shopcommon.result.Result;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.context.annotation.Bean;
import org.springframework.core.io.Resource;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;

@FeignClient(name = "shop-cart", contextId = "orderCartCleanup", url = "${shop.order.cleanup.cart-url:}",
        configuration = CartCleanupClient.Security.class)
public interface CartCleanupClient {
    @PutMapping(path = CartDeduction.PATH, consumes = "application/json")
    Result<Void> deduct(@PathVariable("fingerprint") String fingerprint, @RequestBody CartDeduction command);

    class Security extends OrderFeignSettings {
        @Bean
        RequestInterceptor cleanupCredential(@Value("${shop.order.cleanup.private-key}") Resource key) throws Exception {
            return credential(key, CartDeduction.SCOPE, false);
        }
        @Bean
        Decoder cleanupDecoder(ObjectMapper json) { return boundedDecoder(json, 4096); }
    }
}
