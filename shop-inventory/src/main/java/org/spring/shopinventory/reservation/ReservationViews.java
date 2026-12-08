package org.spring.shopinventory.reservation;

import java.time.LocalDate;
import java.util.List;

public final class ReservationViews {
    private ReservationViews() { }

    public record ReserveItem(String skuId, int quantity) { }
    public record ReserveRequest(String orderNo, String warehouseId, List<ReserveItem> items, String requestHash) { }
    public record ReservedBatch(String skuId, String batchId, String batchNo, int quantity) { }
    public record ReserveResult(String orderNo, String reservationState, List<ReservedBatch> allocations, String failureCode) { }

    public record BatchAllocation(String skuId, String batchId, String batchNo, int quantity,
                                  LocalDate expiresOn, String qualityStatus) { }
    public record Reservation(String orderNo, String state, List<BatchAllocation> allocations, String failureCode) { }
    public record Allocation(String orderNo, String reservationState, boolean shippable,
                             List<BatchAllocation> allocations) { }
}
