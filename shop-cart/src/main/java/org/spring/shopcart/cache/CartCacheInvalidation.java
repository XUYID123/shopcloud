package org.spring.shopcart.cache;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.spring.shopcart.repository.CartCacheInvalidationRepository;
import org.spring.shopcommon.trace.TraceContext;
import org.springframework.dao.DataAccessException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

@Component
public class CartCacheInvalidation {
    private static final Logger log = LoggerFactory.getLogger(CartCacheInvalidation.class);
    private final CartCacheInvalidationRepository tasks;
    private final CartCache cache;

    CartCacheInvalidation(CartCacheInvalidationRepository tasks, CartCache cache) {
        this.tasks = tasks;
        this.cache = cache;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void enqueue(long userId) {
        tasks.enqueue(userId, UUID.randomUUID().toString());
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                cache.evict(userId);
            }
        });
    }

    @Scheduled(fixedDelayString = "${shop.cart.cache.invalidation.poll-interval-ms:1000}")
    public void retryPending() {
        try {
            for (var task : tasks.pending()) {
                String trace = TraceContext.isValid(task.traceId()) ? task.traceId() : TraceContext.newId();
                try (var scope = TraceContext.open(trace)) {
                    if (cache.evict(task.userId())) {
                        tasks.acknowledge(task);
                    } else {
                        int seconds = task.attempts() >= 4 ? 30 : 1 << task.attempts();
                        tasks.defer(task, seconds + ThreadLocalRandom.current().nextInt(2));
                        return;
                    }
                }
            }
        } catch (DataAccessException failure) {
            log.warn("event=CART_CACHE_INVALIDATION_DB_UNAVAILABLE errorType={}", failure.getClass().getSimpleName());
        }
    }
}
