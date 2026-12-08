package org.spring.shoporder.order;

public interface SeckillOrderCompensator {
    void markOrderTerminalInTx(String orderNo, String status, String failureCode);

    void compensateAfterCommit(String orderNo);
}
