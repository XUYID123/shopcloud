package org.spring.shopcart.service;

import org.spring.shopcommon.exception.BusinessException;
import org.spring.shopcommon.exception.ErrorCode;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

final class CartRequestId {
    private CartRequestId() { }

    static String validate(String value) {
        if (value == null) return null;
        final UUID uuid;
        try {
            uuid = UUID.fromString(value);
        } catch (IllegalArgumentException invalid) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR);
        }
        if (!uuid.toString().equals(value) || uuid.version() != 7 || uuid.variant() != 2) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR);
        }
        Instant created = Instant.ofEpochMilli(uuid.getMostSignificantBits() >>> 16);
        Instant now = Instant.now();
        if (created.isAfter(now.plus(Duration.ofMinutes(5)))) throw new BusinessException(ErrorCode.VALIDATION_ERROR);
        if (created.isBefore(now.minus(Duration.ofHours(72)))) throw new BusinessException(ErrorCode.REQUEST_EXPIRED);
        return value;
    }
}
