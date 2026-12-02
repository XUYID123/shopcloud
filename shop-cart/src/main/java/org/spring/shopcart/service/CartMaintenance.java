package org.spring.shopcart.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.spring.shopcart.cache.CartCache;
import org.spring.shopcart.cache.CartCacheInvalidation;
import org.spring.shopcart.cache.CartDependencyGuard;
import org.spring.shopcart.repository.CartCacheInvalidationRepository;
import org.spring.shopcart.repository.CartOperationsRepository;
import org.spring.shopcart.repository.CartRepository;
import org.spring.shopcommon.exception.BusinessException;
import org.spring.shopcommon.exception.ErrorCode;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.HashSet;

@Service
public class CartMaintenance {
    private static final Logger log = LoggerFactory.getLogger(CartMaintenance.class);
    private final CartRepository carts;
    private final CartOperationsRepository operations;
    private final CartCacheInvalidationRepository pending;
    private final CartWrites writes;
    private final CartProductCatalog products;
    private final CartCache cache;
    private final CartCacheInvalidation invalidation;
    private final CartDependencyGuard metrics;
    private LocalDate samplingDay;
    private long lastSampled;

    CartMaintenance(CartRepository carts, CartOperationsRepository operations, CartCacheInvalidationRepository pending,
                    CartWrites writes, CartProductCatalog products, CartCache cache, CartCacheInvalidation invalidation, CartDependencyGuard metrics) {
        this.carts = carts;
        this.operations = operations;
        this.pending = pending;
        this.writes = writes;
        this.products = products;
        this.cache = cache;
        this.invalidation = invalidation;
        this.metrics = metrics;
    }

    public void rebuild(long actor, long userId, String ticket) {
        CartService.database(() -> writes.execute(userId, () -> {
            operations.audit(actor, userId, "REBUILD", null, null, null, ticket);
            invalidation.enqueue(userId);
            return null;
        }));
        if (!cache.evict(userId)) throw new BusinessException(ErrorCode.DEPENDENCY_UNAVAILABLE);
        cache.getOrLoad(userId, () -> CartService.database(() -> carts.list(userId)));
    }

    public void correct(long actor, long userId, long sku, int expected, int quantity, String ticket) {
        if (quantity > 0) products.requireAvailable(sku);
        CartService.database(() -> writes.execute(userId, () -> {
            int before = carts.quantity(userId, sku);
            if (before != expected) throw new BusinessException(ErrorCode.STATE_CONFLICT);
            if (before == 0 && quantity > 0 && carts.size(userId) >= CartService.SKU_LIMIT) {
                throw new BusinessException(ErrorCode.CART_LIMIT_EXCEEDED);
            }
            if (quantity == 0) carts.delete(userId, sku);
            else carts.put(userId, sku, quantity);
            operations.touchAfterWrite(userId);
            operations.audit(actor, userId, "CORRECTION", sku, before, quantity, ticket);
            invalidation.enqueue(userId);
            return null;
        }));
    }

    public void retire(long userId) {
        CartService.database(() -> writes.execute(userId, false, () -> {
            operations.audit(null, userId, "RETIRE", null, null, null, null);
            operations.retire(userId);
            carts.deleteOwner(userId);
            invalidation.enqueue(userId);
            return null;
        }));
    }

    @Scheduled(cron = "${shop.cart.maintenance.reconcile-cron:0 */10 * * * *}", zone = "UTC")
    public void reconcile() {
        LocalDate day = LocalDate.now(ZoneOffset.UTC);
        if (!day.equals(samplingDay)) {
            samplingDay = day;
            lastSampled = 0;
        }
        var sample = operations.sampleOwners(lastSampled, (int) Math.floorMod(day.toEpochDay(), 100));
        if (!sample.isEmpty()) lastSampled = sample.get(sample.size() - 1);
        for (var queued : pending.pending()) cache.evict(queued.userId());
        var owners = new HashSet<>(operations.recentOwners());
        owners.addAll(sample);
        int differences = 0;
        for (long userId : owners) {
            try {
                boolean differs = cache.differs(userId, carts.list(userId));
                metrics.count("cart.cache.reconcile.sampled");
                if (differs) {
                    metrics.count("cart.cache.reconcile.difference");
                    differences++;
                    cache.evict(userId);
                }
            } catch (CartDependencyGuard.Unavailable unavailable) {
                metrics.count("cart.cache.reconcile.unavailable");
                break;
            }
        }
        if (differences > 0) log.warn("event=CART_CACHE_RECONCILIATION differences={} samples={}", differences, owners.size());
    }

    @Scheduled(cron = "${shop.cart.maintenance.prune-cron:0 */5 * * * *}", zone = "UTC")
    public void pruneReceipts() {
        operations.pruneExpired();
    }

    @Scheduled(cron = "${shop.cart.maintenance.inactive-cron:0 0 3 * * *}", zone = "UTC")
    public void clearInactive() {
        for (long userId : operations.inactiveOwners()) {
            writes.executeExisting(userId, () -> {
                if (operations.isStillInactive(userId)) {
                    operations.audit(null, userId, "INACTIVE_CLEAR", null, null, null, null);
                    carts.deleteOwner(userId);
                    invalidation.enqueue(userId);
                }
                return null;
            });
        }
    }
}
