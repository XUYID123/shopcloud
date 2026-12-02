package org.spring.shopcart.guest;

import org.spring.shopcommon.exception.BusinessException;
import org.spring.shopcommon.exception.ErrorCode;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseCookie;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.UUID;

@Component
@ConditionalOnProperty(name = "shop.cart.guest.enabled", havingValue = "true")
public class GuestCartSession {
    public static final String COOKIE = "__Host-shop-guest-cart";
    private static final Duration LIFETIME = Duration.ofDays(7);
    private final SecretKeySpec key;

    GuestCartSession(@Value("${shop.cart.guest.cookie-key}") String secret) {
        byte[] decoded = Base64.getDecoder().decode(secret);
        if (decoded.length < 32) throw new IllegalArgumentException("Guest cookie key requires 32 bytes");
        key = new SecretKeySpec(decoded, "HmacSHA256");
    }

    public Session issue() {
        return new Session(UUID.randomUUID().toString(), Instant.now().plus(LIFETIME).getEpochSecond());
    }

    public Session read(String value) {
        if (value == null || value.length() > 105) throw new BusinessException(ErrorCode.UNAUTHORIZED);
        String[] parts = value.split("\\.", -1);
        if (parts.length != 3 || !parts[0].matches("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")
                || !parts[1].matches("[0-9]{10}")) throw new BusinessException(ErrorCode.UNAUTHORIZED);
        String content = parts[0] + "." + parts[1];
        if (!MessageDigest.isEqual(sign(content).getBytes(StandardCharsets.US_ASCII),
                parts[2].getBytes(StandardCharsets.US_ASCII))) throw new BusinessException(ErrorCode.UNAUTHORIZED);
        long expires = Long.parseLong(parts[1]);
        if (expires <= Instant.now().getEpochSecond()) throw new BusinessException(ErrorCode.UNAUTHORIZED);
        return new Session(parts[0], expires);
    }

    public ResponseCookie cookie(Session session) {
        String content = session.id() + "." + session.expiresAt();
        return cookie(content + "." + sign(content), session.remainingSeconds());
    }

    public ResponseCookie clearedCookie() { return cookie("", 0); }

    private static ResponseCookie cookie(String value, long ttl) {
        return ResponseCookie.from(COOKIE, value).httpOnly(true).secure(true).sameSite("Lax")
                .path("/").maxAge(ttl).build();
    }

    private String sign(String input) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(key);
            return Base64.getUrlEncoder().withoutPadding().encodeToString(mac.doFinal(input.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException failure) {
            throw new IllegalStateException("Guest cookie signature unavailable", failure);
        }
    }

    public record Session(String id, long expiresAt) {
        public long remainingSeconds() {
            long remaining = expiresAt - Instant.now().getEpochSecond();
            if (remaining <= 0) throw new BusinessException(ErrorCode.UNAUTHORIZED);
            return remaining;
        }
    }
}
