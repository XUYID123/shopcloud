package org.spring.shopcart.controller;

import jakarta.servlet.http.HttpServletRequest;
import org.spring.shopcart.service.CartMaintenance;
import org.spring.shopcommon.exception.BusinessException;
import org.spring.shopcommon.exception.ErrorCode;
import org.spring.shopcommon.internalauth.InternalIdentity;
import org.spring.shopcommon.internalauth.InternalServiceEndpoint;
import org.spring.shopcommon.internalauth.ScopedServiceJwt;
import org.spring.shopcommon.result.Result;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.core.io.Resource;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.util.pattern.PathPatternParser;

import java.time.Clock;

@RestController
@ConditionalOnProperty(name = "shop.cart.retirement.enabled", havingValue = "true")
class CartRetirementController {
    static final String PATH = "/internal/v1/cart/retired-users/{userId}";
    private final CartMaintenance carts;

    CartRetirementController(CartMaintenance carts) { this.carts = carts; }

    @Bean
    static InternalServiceEndpoint retirementEndpoint(@Value("${shop.cart.retirement.public-key}") Resource key) throws Exception {
        var scope = new ScopedServiceJwt.Scope("shop-user", "shop-cart", "cart:retire:user");
        var verifier = new ScopedServiceJwt.Verifier(ScopedServiceJwt.publicKey(key), scope, Clock.systemUTC());
        return new InternalServiceEndpoint("PUT", PathPatternParser.defaultInstance.parse(PATH), verifier);
    }

    @PutMapping(PATH)
    Result<Void> retire(HttpServletRequest request, @PathVariable String userId) {
        if (!(request.getAttribute(InternalIdentity.ATTRIBUTE) instanceof InternalIdentity identity)
                || !"service".equals(identity.kind())) throw new BusinessException(ErrorCode.FORBIDDEN);
        carts.retire(CartController.parseSkuId(userId));
        return Result.success(null);
    }
}
