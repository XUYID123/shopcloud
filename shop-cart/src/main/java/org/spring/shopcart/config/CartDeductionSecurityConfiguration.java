package org.spring.shopcart.config;

import org.spring.shopcommon.checkout.CartDeduction;
import org.spring.shopcommon.internalauth.InternalServiceEndpoint;
import org.spring.shopcommon.internalauth.ScopedServiceJwt;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.Resource;
import org.springframework.web.util.pattern.PathPatternParser;

import java.time.Clock;

@Configuration(proxyBeanMethods = false)
class CartDeductionSecurityConfiguration {
    @Bean
    InternalServiceEndpoint deductionEndpoint(@Value("${shop.cart.cleanup.public-key}") Resource key) throws Exception {
        var verifier = new ScopedServiceJwt.Verifier(ScopedServiceJwt.publicKey(key), CartDeduction.SCOPE, Clock.systemUTC());
        return new InternalServiceEndpoint("PUT", PathPatternParser.defaultInstance.parse(CartDeduction.PATH), verifier);
    }
}
