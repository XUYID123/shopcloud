package org.spring.shopcart.service;

import org.spring.shopcart.cache.CartDependencyGuard;
import org.spring.shopcart.client.CartProductClient;
import org.spring.shopcart.repository.CartRepository.Entry;
import org.spring.shopcart.vo.CartItem;
import org.spring.shopcommon.exception.BusinessException;
import org.spring.shopcommon.exception.ErrorCode;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Component
public class CartProductCatalog {
    private final CartProductClient product;
    private final CartDependencyGuard guard;

    CartProductCatalog(CartProductClient product, CartDependencyGuard guard) {
        this.product = product;
        this.guard = guard;
    }

    public Map<String, CartProductClient.Sku> metadata(List<Long> ids) {
        try {
            return guard.product(() -> fetch(ids));
        } catch (CartDependencyGuard.Unavailable failure) {
            throw new BusinessException(ErrorCode.DEPENDENCY_UNAVAILABLE, failure);
        }
    }

    private Map<String, CartProductClient.Sku> fetch(List<Long> ids) {
        var response = product.find(ids);
        if (response == null || !"OK".equals(response.getCode()) || response.getData() == null) {
            throw new BusinessException(ErrorCode.DEPENDENCY_UNAVAILABLE);
        }
        Set<String> requested = Set.copyOf(ids.stream().map(Object::toString).toList());
        Map<String, CartProductClient.Sku> byId = new HashMap<>();
        for (var sku : response.getData()) {
            if (sku == null || sku.skuId() == null || !requested.contains(sku.skuId())
                    || sku.productName() == null || sku.specName() == null || sku.priceFen() == null || sku.priceFen() < 0
                    || sku.weightGram() == null || sku.weightGram() <= 0 || byId.putIfAbsent(sku.skuId(), sku) != null) {
                throw new BusinessException(ErrorCode.DEPENDENCY_UNAVAILABLE);
            }
        }
        return byId;
    }

    public CartProductClient.Sku requireAvailable(long skuId) {
        var sku = metadata(List.of(skuId)).get(Long.toString(skuId));
        if (sku == null) throw new BusinessException(ErrorCode.SKU_NOT_FOUND);
        return sku;
    }

    public List<CartItem> enrich(List<Entry> entries) {
        if (entries.isEmpty()) return List.of();
        final Map<String, CartProductClient.Sku> skus;
        try {
            skus = metadata(entries.stream().map(Entry::skuId).toList());
        } catch (BusinessException failure) {
            if (!ErrorCode.DEPENDENCY_UNAVAILABLE.name().equals(failure.getBusinessCode())) throw failure;
            guard.count("cart.product.degraded");
            return entries.stream().map(entry -> item(entry.skuId(), entry.quantity(), null, "UNKNOWN")).toList();
        }
        return entries.stream().map(entry -> item(entry.skuId(), entry.quantity(),
                skus.get(Long.toString(entry.skuId())), "UNAVAILABLE")).toList();
    }

    public CartItem item(long skuId, int quantity, CartProductClient.Sku sku, String missingState) {
        String id = Long.toString(skuId);
        return sku == null ? new CartItem(id, quantity, null, null, null, null, false, missingState)
                : new CartItem(id, quantity, sku.productName(), sku.specName(), sku.priceFen(), sku.weightGram(), true, "AVAILABLE");
    }
}
