package org.spring.shoporder.order;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.spring.shopcommon.checkout.CartDeduction;
import org.spring.shopcommon.checkout.PurchaseItems;
import org.spring.shopcommon.exception.BusinessException;
import org.spring.shopcommon.exception.ErrorCode;
import org.spring.shopcommon.trace.TraceContext;
import org.spring.shoporder.client.CartCleanupClient;

import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.UUID;

/** An auxiliary operation, independent of the inventory result transaction. */
public final class OrderCartCleanup {
    private static final Logger log = LoggerFactory.getLogger(OrderCartCleanup.class);
    private final OrderStore orders;
    private final CartCleanupClient cart;
    private final TransactionTemplate transactions;

    OrderCartCleanup(OrderStore orders, PlatformTransactionManager manager, CartCleanupClient cart) {
        this.orders = orders;
        this.cart = cart;
        transactions = new TransactionTemplate(manager);
        transactions.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    public void process() {
        var task = transactions.execute(status -> claim());
        if (task == null) return;
        try (var trace = TraceContext.open(task.traceId())) {
            var order = orders.forResult(task.orderNo());
            if (order == null || "FAILED".equals(order.status())) {
                throw new BusinessException(ErrorCode.STATE_CONFLICT);
            }
            var items = orders.items(order.itemSnapshot()).stream()
                    .map(line -> new PurchaseItems.Item(line.product().skuId(), line.quantity())).toList();
            var command = new CartDeduction(UUID.fromString(task.orderNo()), Long.toString(order.userId()), items);
            var result = cart.deduct(command.fingerprint(), command);
            if (result == null || !"OK".equals(result.getCode())) throw new BusinessException(ErrorCode.DEPENDENCY_UNAVAILABLE);
            orders.completeCartCleanup(task.orderNo());
        } catch (RuntimeException failure) {
            log.warn("event=CART_DEDUCTION_RETRY orderNo={} traceId={} cause={}",
                    task.orderNo(), task.traceId(), failure.getClass().getSimpleName());
            throw failure;
        }
    }

    private OrderStore.CartCleanupTask claim() {
        var task = orders.lockPendingCartCleanup();
        if (task == null) return null;
        String trace = TraceContext.isValid(task.traceId()) ? task.traceId() : TraceContext.newId();
        orders.deferCartCleanup(task.orderNo(), trace);
        return new OrderStore.CartCleanupTask(task.orderNo(), trace);
    }
}
