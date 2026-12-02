package org.spring.shopcart.controller;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import org.spring.shopcart.service.CartMaintenance;
import org.spring.shopcommon.result.Result;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/admin/carts")
class CartMaintenanceController {
    private final CartMaintenance carts;

    CartMaintenanceController(CartMaintenance carts) { this.carts = carts; }

    @PostMapping(path = "/{userId}/rebuild", consumes = "application/json")
    Result<Void> rebuild(HttpServletRequest request, @PathVariable String userId, @Valid @RequestBody Rebuild input) {
        carts.rebuild(CartController.owner(request), CartController.parseSkuId(userId), input.ticket());
        return Result.success(null);
    }

    @PutMapping(path = "/{userId}/items/{skuId}", consumes = "application/json")
    Result<Void> correct(HttpServletRequest request, @PathVariable String userId, @PathVariable String skuId,
                         @Valid @RequestBody Correction input) {
        carts.correct(CartController.owner(request), CartController.parseSkuId(userId), CartController.parseSkuId(skuId),
                input.expectedQuantity(), input.quantity(), input.ticket());
        return Result.success(null);
    }

    record Rebuild(@NotNull @Pattern(regexp = "[A-Za-z0-9_-]{1,64}") String ticket) { }
    record Correction(@NotNull @Pattern(regexp = "[A-Za-z0-9_-]{1,64}") String ticket,
                      @NotNull @Min(0) @Max(100) Integer expectedQuantity,
                      @NotNull @Min(0) @Max(100) Integer quantity) { }
}
