package org.spring.shopcommon.checkout;

import org.spring.shopcommon.exception.BusinessException;
import org.spring.shopcommon.exception.ErrorCode;
import org.spring.shopcommon.internalauth.InternalJwtProtocol;
import org.spring.shopcommon.internalauth.ScopedServiceJwt;

import java.util.List;
import java.util.UUID;

/** Stable order identity and canonical purchase lines for retryable cart deductions. */
public record CartDeduction(UUID orderNo, String userId, List<PurchaseItems.Item> items) {
    public static final String PATH = "/internal/v1/cart/deductions/{fingerprint}";
    public static final ScopedServiceJwt.Scope SCOPE =
            new ScopedServiceJwt.Scope("shop-order", "shop-cart", "cart:deduct:purchased");

    public String fingerprint() {
        if (orderNo == null) throw new BusinessException(ErrorCode.VALIDATION_ERROR);
        var content = new StringBuilder().append(orderNo).append(':').append(PurchaseItems.positiveId(userId));
        PurchaseItems.validated(items).forEach((id, quantity) -> content.append('|').append(id).append(':').append(quantity));
        return InternalJwtProtocol.digest(content.toString());
    }
}
