package org.spring.shopcart.service;

import org.spring.shopcart.cache.CartCacheInvalidation;
import org.spring.shopcart.repository.CartRepository;
import org.spring.shopcart.repository.CartOperationsRepository;
import org.spring.shopcommon.checkout.CartDeduction;
import org.spring.shopcommon.exception.BusinessException;
import org.spring.shopcommon.exception.ErrorCode;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

@Service
public class CartDeductionService {
    private final CartRepository carts;
    private final CartOperationsRepository operations;
    private final CartCacheInvalidation invalidation;
    private final CartWrites writes;

    CartDeductionService(CartRepository carts, CartOperationsRepository operations,
                         CartCacheInvalidation invalidation, CartWrites writes) {
        this.carts = carts;
        this.operations = operations;
        this.invalidation = invalidation;
        this.writes = writes;
    }

    public void apply(CartDeduction command, String fingerprint) {
        long user = Long.parseLong(command.userId());
        CartService.database(() -> writes.execute(user, false, () -> {
            if (operations.isRetired(user)) {
                carts.deleteOwner(user);
                return null;
            }
            String order = command.orderNo().toString();
            try {
                carts.insertDeduction(order, fingerprint);
            } catch (DuplicateKeyException replay) {
                if (!fingerprint.equals(carts.deductionFingerprint(order))) {
                    throw new BusinessException(ErrorCode.IDEMPOTENCY_CONFLICT);
                }
                if (!operations.hasActivity(user)) carts.deleteOwner(user);
                return null;
            }
            boolean changed = false;
            for (var item : command.items()) {
                long sku = Long.parseLong(item.skuId());
                int before = carts.quantity(user, sku);
                if (before > 0) {
                    carts.deductQuantity(user, sku, item.quantity());
                    operations.audit(null, user, "ORDER_DEDUCT", sku, before, Math.max(0, before - item.quantity()), order);
                    changed = true;
                }
            }
            if (changed) {
                operations.touchAfterWrite(user);
                invalidation.enqueue(user);
            } else if (!operations.hasActivity(user)) {
                carts.deleteOwner(user);
            }
            return null;
        }));
    }
}
