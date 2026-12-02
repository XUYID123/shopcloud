package org.spring.shopcart.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.spring.shopcart.cache.CartCacheInvalidation;
import org.spring.shopcart.guest.GuestCartSession;
import org.spring.shopcart.guest.GuestCartStore;
import org.spring.shopcart.repository.CartOperationsRepository;
import org.spring.shopcart.repository.CartRepository;
import org.spring.shopcart.repository.CartRepository.Entry;
import org.spring.shopcommon.exception.BusinessException;
import org.spring.shopcommon.exception.ErrorCode;
import org.spring.shopcommon.internalauth.InternalJwtProtocol;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.TreeMap;

@Service
@ConditionalOnProperty(name = "shop.cart.guest.enabled", havingValue = "true")
public class CartGuestMergeService {
    private static final Logger log = LoggerFactory.getLogger(CartGuestMergeService.class);
    private final GuestCartStore guests;
    private final CartRepository carts;
    private final CartOperationsRepository operations;
    private final CartProductCatalog products;
    private final CartWrites writes;
    private final CartCacheInvalidation invalidation;

    CartGuestMergeService(GuestCartStore guests, CartRepository carts, CartOperationsRepository operations,
                          CartProductCatalog products, CartWrites writes, CartCacheInvalidation invalidation) {
        this.guests = guests;
        this.carts = carts;
        this.operations = operations;
        this.products = products;
        this.writes = writes;
        this.invalidation = invalidation;
    }

    public int merge(long userId, GuestCartSession.Session session) {
        String id = InternalJwtProtocol.digest(session.id());
        var replay = CartService.database(() -> operations.guestReceipt(id));
        if (replay != null) {
            int count = replayFor(userId, replay);
            finish(session, userId, true, "");
            return count;
        }

        var frozen = guests.freeze(session, userId);
        var entries = frozen.entries();
        if (entries.isEmpty()) return 0;
        try {
            var skus = products.metadata(entries.stream().map(Entry::skuId).toList());
            if (skus.size() != entries.size()) throw new BusinessException(ErrorCode.SKU_NOT_FOUND);
            String fingerprint = InternalJwtProtocol.digest(entries.toString());
            int count = CartService.database(() -> writes.execute(userId,
                    () -> apply(userId, id, fingerprint, entries)));
            finish(session, userId, true, "");
            return count;
        } catch (DuplicateKeyException concurrent) {
            var saved = CartService.database(() -> operations.guestReceipt(id));
            if (saved == null) throw concurrent;
            int count = replayFor(userId, saved);
            finish(session, userId, true, "");
            return count;
        } catch (BusinessException failure) {
            if (failure.getCode() < 500) finish(session, userId, false, frozen.attempt());
            throw failure;
        }
    }

    private int apply(long userId, String id, String fingerprint, List<Entry> entries) {
        var replay = operations.guestReceipt(id);
        if (replay != null) return replayFor(userId, replay);

        var current = new TreeMap<Long, Integer>();
        carts.list(userId).forEach(entry -> current.put(entry.skuId(), entry.quantity()));
        var merged = new TreeMap<>(current);
        for (Entry entry : entries) {
            if (merged.merge(entry.skuId(), entry.quantity(), Integer::sum) > 100) {
                throw new BusinessException(ErrorCode.CART_QUANTITY_CONFLICT);
            }
        }
        if (merged.size() > CartService.SKU_LIMIT) throw new BusinessException(ErrorCode.CART_LIMIT_EXCEEDED);
        operations.recordGuestMerge(id, userId, fingerprint, entries.size());
        for (Entry entry : entries) {
            int result = merged.get(entry.skuId());
            carts.put(userId, entry.skuId(), result);
            operations.audit(userId, userId, "GUEST_MERGE", entry.skuId(), current.getOrDefault(entry.skuId(), 0),
                    result, id);
        }
        operations.touchAfterWrite(userId);
        invalidation.enqueue(userId);
        return entries.size();
    }

    private static int replayFor(long userId, CartOperationsRepository.GuestReceipt receipt) {
        if (receipt.userId() != userId) throw new BusinessException(ErrorCode.FORBIDDEN);
        return receipt.itemCount();
    }

    private void finish(GuestCartSession.Session session, long userId, boolean committed, String attempt) {
        try {
            guests.finish(session, userId, committed, attempt);
        } catch (BusinessException failure) {
            log.warn("event=GUEST_CART_CLEANUP_DEFERRED committed={} code={}", committed, failure.getBusinessCode());
        }
    }
}
