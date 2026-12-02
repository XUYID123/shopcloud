package org.spring.shopcart.service;

import org.spring.shopcart.cache.CartDependencyGuard;
import org.spring.shopcart.repository.CartOperationsRepository;
import org.spring.shopcart.repository.CartRepository;
import org.spring.shopcommon.exception.BusinessException;
import org.spring.shopcommon.exception.ErrorCode;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.SQLException;
import java.time.Duration;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;

@Component
public class CartWrites {
    private final CartRepository carts;
    private final CartOperationsRepository operations;
    private final CartDependencyGuard metrics;
    private final TransactionTemplate transaction;

    CartWrites(CartRepository carts, CartOperationsRepository operations, CartDependencyGuard metrics,
               PlatformTransactionManager manager) {
        this.carts = carts;
        this.operations = operations;
        this.metrics = metrics;
        transaction = new TransactionTemplate(manager);
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        transaction.setTimeout(1);
    }

    public <T> T execute(long userId, Supplier<T> action) {
        return execute(userId, true, action);
    }

    <T> T execute(long userId, boolean requireActive, Supplier<T> action) {
        return execute(userId, requireActive, true, action);
    }

    <T> T executeExisting(long userId, Supplier<T> action) {
        return execute(userId, false, false, action);
    }

    private <T> T execute(long userId, boolean requireActive, boolean createOwner, Supplier<T> action) {
        long started = System.nanoTime();
        for (int attempt = 0; ; attempt++) {
            try {
                return transaction.execute(status -> {
                    long lockStarted = System.nanoTime();
                    try {
                        if (createOwner) carts.lockOrCreateOwner(userId);
                        else if (!carts.lockOwner(userId)) return null;
                    } finally {
                        metrics.record("cart.db.owner.lock", Duration.ofNanos(System.nanoTime() - lockStarted));
                    }
                    if (requireActive && operations.isRetired(userId)) throw new BusinessException(ErrorCode.FORBIDDEN);
                    return action.get();
                });
            } catch (TransientDataAccessException contention) {
                if (!isLockFailure(contention)) throw contention;
                metrics.count("cart.db.lock.failure");
                if (attempt != 0 || Duration.ofNanos(System.nanoTime() - started).toMillis() >= 700) {
                    throw new BusinessException(ErrorCode.DEPENDENCY_UNAVAILABLE, contention);
                }
                try {
                    Thread.sleep(ThreadLocalRandom.current().nextInt(30, 81));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new BusinessException(ErrorCode.DEPENDENCY_UNAVAILABLE, interrupted);
                }
            }
        }
    }

    private static boolean isLockFailure(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLException sql && (sql.getErrorCode() == 1205 || sql.getErrorCode() == 1213)) return true;
        }
        return false;
    }
}
