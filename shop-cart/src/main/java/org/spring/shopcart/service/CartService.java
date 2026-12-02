package org.spring.shopcart.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.spring.shopcart.cache.CartCache;
import org.spring.shopcart.cache.CartCacheInvalidation;
import org.spring.shopcart.repository.CartOperationsRepository;
import org.spring.shopcart.repository.CartRepository;
import org.spring.shopcart.vo.CartItem;
import org.spring.shopcommon.exception.BusinessException;
import org.spring.shopcommon.exception.ErrorCode;
import org.spring.shopcommon.internalauth.InternalJwtProtocol;
import org.spring.shopcommon.logging.BizLog;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.RecoverableDataAccessException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.TransactionTimedOutException;

import java.util.List;
import java.util.function.Supplier;

@Service
public class CartService {
    private static final Logger log = LoggerFactory.getLogger(CartService.class);
    static final int SKU_LIMIT = 20;
    private final CartRepository store;
    private final CartOperationsRepository operations;
    private final CartProductCatalog products;
    private final CartCache cache;
    private final CartCacheInvalidation invalidation;
    private final CartWrites writes;

    CartService(CartRepository store, CartOperationsRepository operations, CartProductCatalog products,
                CartCache cache, CartCacheInvalidation invalidation, CartWrites writes) {
        this.store = store;
        this.operations = operations;
        this.products = products;
        this.cache = cache;
        this.invalidation = invalidation;
        this.writes = writes;
    }

    public List<CartItem> list(long userId) {
        var rows = cache.getOrLoad(userId, () -> database(() -> store.list(userId)));
        if (!rows.isEmpty() && cache.shouldRecordRead(userId)) {
            try {
                operations.touchAfterRead(userId);
            } catch (org.springframework.dao.DataAccessException failure) {
                log.warn("event=CART_ACTIVITY_TOUCH_FAILED errorType={}", failure.getClass().getSimpleName());
            }
        }
        return products.enrich(rows);
    }

    @BizLog(action = "CART_SET_QUANTITY", bizId = "#p1")
    public CartItem put(long userId, long skuId, int quantity, String requestId) {
        var command = new Change("SET", skuId, quantity, CartRequestId.validate(requestId));
        Integer recorded = database(() -> replay(userId, command));
        var sku = recorded == null ? products.requireAvailable(skuId) : null;
        int saved = recorded == null ? database(() -> writes.execute(userId, () -> change(userId, command))) : recorded;
        if (sku == null) return products.enrich(List.of(new CartRepository.Entry(skuId, saved))).get(0);
        return products.item(skuId, saved, sku, "UNKNOWN");
    }

    @BizLog(action = "CART_ADJUST", bizId = "#p1")
    public Adjustment adjust(long userId, long skuId, int delta, String requestId) {
        if (requestId == null || delta == 0 || delta < -100 || delta > 100) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR);
        }
        var command = new Change("ADJUST", skuId, delta, CartRequestId.validate(requestId));
        Integer recorded = database(() -> replay(userId, command));
        if (recorded == null && delta > 0) {
            try {
                products.requireAvailable(skuId);
            } catch (BusinessException unavailable) {
                Integer committed = database(() -> replay(userId, command));
                if (committed == null) throw unavailable;
                return new Adjustment(Long.toString(skuId), committed, command.requestId());
            }
        }
        int saved = recorded == null ? database(() -> writes.execute(userId, () -> change(userId, command))) : recorded;
        return new Adjustment(Long.toString(skuId), saved, command.requestId());
    }

    @BizLog(action = "CART_REMOVE_ITEM", bizId = "#p1")
    public void delete(long userId, long skuId, String requestId) {
        var command = new Change("REMOVE", skuId, 0, CartRequestId.validate(requestId));
        database(() -> writes.execute(userId, () -> change(userId, command)));
    }

    private int change(long userId, Change command) {
        Integer recorded = replay(userId, command);
        if (recorded != null) return recorded;

        long sku = command.skuId();
        int before = store.quantity(userId, sku);
        int after = "ADJUST".equals(command.action()) ? before + command.quantity() : command.quantity();
        if (after < 0 || after > 100) throw new BusinessException(ErrorCode.CART_QUANTITY_CONFLICT);
        if (before == 0 && after > 0 && store.size(userId) >= SKU_LIMIT) {
            throw new BusinessException(ErrorCode.CART_LIMIT_EXCEEDED);
        }
        if (after != before) {
            if (after == 0) store.delete(userId, sku);
            else if ("ADJUST".equals(command.action()) && before > 0) store.adjust(userId, sku, command.quantity());
            else store.put(userId, sku, after);
            operations.audit(userId, userId, command.action(), sku, before, after, command.requestId());
            operations.touchAfterWrite(userId);
            invalidation.enqueue(userId);
        }
        if (command.requestId() != null) {
            operations.recordReceipt(userId, command.requestId(), command.fingerprint(), after);
        }
        return after;
    }

    private Integer replay(long userId, Change command) {
        if (command.requestId() == null) return null;
        var saved = operations.receipt(userId, command.requestId());
        if (saved == null) return null;
        if (!command.fingerprint().equals(saved.fingerprint())) throw new BusinessException(ErrorCode.IDEMPOTENCY_CONFLICT);
        return saved.quantity();
    }

    static <T> T database(Supplier<T> operation) {
        try {
            return operation.get();
        } catch (TransactionSystemException uncertain) {
            throw new BusinessException(ErrorCode.CART_COMMIT_UNKNOWN, uncertain);
        } catch (CannotCreateTransactionException | TransactionTimedOutException | TransientDataAccessException
                 | DataAccessResourceFailureException | RecoverableDataAccessException unavailable) {
            throw new BusinessException(ErrorCode.DEPENDENCY_UNAVAILABLE, unavailable);
        }
    }

    private record Change(String action, long skuId, int quantity, String requestId) {
        String fingerprint() { return InternalJwtProtocol.digest(action + ":" + skuId + ":" + quantity); }
    }
    public record Adjustment(String skuId, int quantity, String requestId) { }
}
