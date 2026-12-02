package org.spring.shopcart.controller;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.spring.shopcart.dto.CartQuantityInput;
import org.spring.shopcart.guest.GuestCartSession;
import org.spring.shopcart.guest.GuestCartStore;
import org.spring.shopcart.service.CartGuestMergeService;
import org.spring.shopcart.service.CartProductCatalog;
import org.spring.shopcart.vo.CartItem;
import org.spring.shopcommon.result.Result;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.CookieValue;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@ConditionalOnProperty(name = "shop.cart.guest.enabled", havingValue = "true")
class GuestCartController {
    private static final String ITEMS = "/api/v1/guest-cart/items";
    private final GuestCartSession sessions;
    private final GuestCartStore store;
    private final CartProductCatalog products;
    private final CartGuestMergeService merge;

    GuestCartController(GuestCartSession sessions, GuestCartStore store, CartProductCatalog products,
                        CartGuestMergeService merge) {
        this.sessions = sessions;
        this.store = store;
        this.products = products;
        this.merge = merge;
    }

    @GetMapping(ITEMS)
    ResponseEntity<Result<List<CartItem>>> list(@CookieValue(name = GuestCartSession.COOKIE, required = false) String cookie) {
        var rows = cookie == null ? List.<CartItem>of() : products.enrich(store.list(sessions.read(cookie)));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(Result.success(rows));
    }

    @PutMapping(path = ITEMS + "/{skuId}", consumes = "application/json")
    ResponseEntity<Result<CartItem>> put(@CookieValue(name = GuestCartSession.COOKIE, required = false) String cookie,
                @PathVariable String skuId, @Valid @RequestBody CartQuantityInput input) {
        var session = cookie == null ? sessions.issue() : sessions.read(cookie);
        long sku = CartController.parseSkuId(skuId);
        var metadata = products.requireAvailable(sku);
        store.change(session, sku, input.quantity());
        var response = ResponseEntity.ok().cacheControl(CacheControl.noStore());
        if (cookie == null) response.header(HttpHeaders.SET_COOKIE, sessions.cookie(session).toString());
        return response.body(Result.success(products.item(sku, input.quantity(), metadata, "UNKNOWN")));
    }

    @DeleteMapping(ITEMS + "/{skuId}")
    ResponseEntity<Result<Void>> remove(@CookieValue(name = GuestCartSession.COOKIE, required = false) String cookie,
                @PathVariable String skuId) {
        long sku = CartController.parseSkuId(skuId);
        if (cookie != null) store.change(sessions.read(cookie), sku, 0);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(Result.success(null));
    }

    @PostMapping("/api/v1/cart/guest-merge")
    ResponseEntity<Result<MergeResult>> merge(HttpServletRequest request,
                @CookieValue(name = GuestCartSession.COOKIE, required = false) String cookie) {
        int count = merge.merge(CartController.owner(request), sessions.read(cookie));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .header(HttpHeaders.SET_COOKIE, sessions.clearedCookie().toString())
                .body(Result.success(new MergeResult(count)));
    }

    record MergeResult(int mergedSkuCount) { }
}
