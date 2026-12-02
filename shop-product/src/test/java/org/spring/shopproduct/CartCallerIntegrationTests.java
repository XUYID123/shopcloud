package org.spring.shopproduct;

import org.junit.jupiter.api.Test;
import org.spring.shopcommon.internalauth.InternalJwtProtocol;
import org.spring.shopcommon.internalauth.ScopedServiceJwt;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureTestRestTemplate;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.io.FileSystemResource;
import org.springframework.http.*;
import org.springframework.test.context.ActiveProfiles;

import java.time.Clock;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "shop.product.cart-lookup.enabled=true",
        "shop.product.cart-lookup.public-key-location=file:../infra/security/test-fixtures/internal-test-public.pem"})
@ActiveProfiles("test")
@AutoConfigureTestRestTemplate
class CartCallerIntegrationTests {
    @Autowired TestRestTemplate http;

    @Test void onlyCartCanReadCartMetadata() throws Exception {
        assertThat(request("shop-cart")).isEqualTo(HttpStatus.OK);
        assertThat(request("shop-order")).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    private HttpStatusCode request(String caller) throws Exception {
        String path = "/internal/v1/products/skus/cart-metadata";
        var key = ScopedServiceJwt.privateKey(new FileSystemResource("../infra/security/test-fixtures/internal-test-private.pem"));
        var scope = new ScopedServiceJwt.Scope(caller, "shop-product", "product:cart-metadata:read");
        var headers = new HttpHeaders();
        headers.set(InternalJwtProtocol.HEADER, ScopedServiceJwt.signWithQuery(key, scope, "GET", path, "skuId=1", Clock.systemUTC()));
        return http.exchange(path + "?skuId=1", HttpMethod.GET, new HttpEntity<>(headers), String.class).getStatusCode();
    }
}
