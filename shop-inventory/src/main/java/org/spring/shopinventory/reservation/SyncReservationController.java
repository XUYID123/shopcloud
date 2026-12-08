package org.spring.shopinventory.reservation;

import jakarta.servlet.http.HttpServletRequest;
import org.spring.shopcommon.exception.BusinessException;
import org.spring.shopcommon.exception.ErrorCode;
import org.spring.shopcommon.internalauth.InternalIdentity;
import org.spring.shopcommon.internalauth.InternalServiceEndpoint;
import org.spring.shopcommon.internalauth.ScopedServiceJwt;
import org.spring.shopcommon.logging.BizLog;
import org.spring.shopcommon.result.Result;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.util.pattern.PathPatternParser;

import java.time.Clock;

@RestController
@ConditionalOnProperty(name = SyncReservationController.ENABLED, havingValue = "true")
public class SyncReservationController {
    static final String ENABLED = "shop.inventory.sync-reserve.enabled";
    static final String PATH = "/internal/v1/inventory/reservations";
    private final ReservationCommands commands;

    SyncReservationController(ReservationCommands commands) {
        this.commands = commands;
    }

    @PostMapping(path = PATH, consumes = "application/json")
    @BizLog(action = "INVENTORY_SYNC_RESERVE", bizId = "#requestBody.orderNo")
    public ResponseEntity<Result<ReservationViews.ReserveResult>> reserve(
            HttpServletRequest request,
            @RequestBody ReservationViews.ReserveRequest requestBody) {
        requireService(request);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(Result.success(commands.reserveSync(requestBody)));
    }

    private static void requireService(HttpServletRequest request) {
        if (!(request.getAttribute(InternalIdentity.ATTRIBUTE) instanceof InternalIdentity identity)
                || !"service".equals(identity.kind())) {
            throw new BusinessException(ErrorCode.FORBIDDEN);
        }
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnProperty(name = ENABLED, havingValue = "true")
    static class Security {
        @Bean
        InternalServiceEndpoint inventorySyncReserveEndpoint(
                @Value("${shop.inventory.sync-reserve.public-key-location:${shop.inventory.reservation-lookup.public-key-location}}") Resource key)
                throws Exception {
            var scope = new ScopedServiceJwt.Scope("shop-order", "shop-inventory", "order:inventory:reserve");
            var verifier = new ScopedServiceJwt.Verifier(ScopedServiceJwt.publicKey(key), scope, Clock.systemUTC());
            return new InternalServiceEndpoint("POST", PathPatternParser.defaultInstance.parse(PATH), verifier);
        }
    }
}
