package org.spring.shopcart.cache;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.spring.shopcart.repository.CartRepository.Entry;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Supplier;

@Component
public class CartCache {
    private static final Logger log = LoggerFactory.getLogger(CartCache.class);
    private static final Duration LEASE = Duration.ofSeconds(2);
    private static final RedisScript<List> READ = RedisScript.of("""
            local items = redis.call('HGETALL', KEYS[1])
            if #items > 0 then return items end
            if redis.call('EXISTS', KEYS[2]) == 1 then return {'empty'} end
            return {}
            """, List.class);
    private static final RedisScript<Long> BEGIN = RedisScript.of("""
            if redis.call('GET', KEYS[1]) ~= ARGV[1] then return 0 end
            redis.call('PSETEX', KEYS[2], ARGV[2], ARGV[1])
            return 1
            """, Long.class);
    private static final RedisScript<Long> FILL = RedisScript.of("""
            if redis.call('GET', KEYS[1]) ~= ARGV[1]
                or redis.call('GET', KEYS[2]) ~= ARGV[1] then return 0 end
            if #ARGV == 2 then
                redis.call('DEL', KEYS[3])
                redis.call('PSETEX', KEYS[4], ARGV[2], '1')
            else
                redis.call('DEL', KEYS[3], KEYS[4])
                redis.call('HSET', KEYS[3], unpack(ARGV, 3))
                redis.call('PEXPIRE', KEYS[3], ARGV[2])
            end
            return 1
            """, Long.class);
    private static final RedisScript<Long> RELEASE = RedisScript.of("""
            if redis.call('GET', KEYS[1]) == ARGV[1] then
                return redis.call('DEL', KEYS[1], KEYS[2])
            end
            return 0
            """, Long.class);
    private static final RedisScript<Long> EVICT = RedisScript.of("return redis.call('DEL', unpack(KEYS))", Long.class);

    private final StringRedisTemplate redis;
    private final CartDependencyGuard guard;

    CartCache(@Qualifier("stringRedisTemplate") StringRedisTemplate redis, CartDependencyGuard guard) {
        this.redis = redis;
        this.guard = guard;
    }

    public List<Entry> getOrLoad(long userId, Supplier<List<Entry>> query) {
        Keys keys = new Keys("cart:{" + userId + "}");
        List<Entry> entries;
        String token = UUID.randomUUID().toString();
        try {
            entries = read(keys);
            if (entries != null) return entries;
            if (!guard.read(() -> redis.opsForValue().setIfAbsent(keys.lock(), token, LEASE))) {
                entries = waitForFill(keys);
                return entries != null ? entries : fallback(query);
            }
        } catch (CartDependencyGuard.Unavailable cacheFailure) {
            return fallback(query);
        }

        try {
            try {
                entries = read(keys);
                if (entries != null) return entries;
                if (!Long.valueOf(1).equals(guard.read(() -> redis.execute(BEGIN,
                        List.of(keys.lock(), keys.load()), token, Long.toString(LEASE.toMillis()))))) {
                    return fallback(query);
                }
            } catch (CartDependencyGuard.Unavailable cacheFailure) {
                return fallback(query);
            }

            entries = query.get();
            try {
                if (fill(keys, token, entries)) return entries;
            } catch (CartDependencyGuard.Unavailable cacheFailure) {
                return entries;
            }
            guard.count("cart.cache.refill.rejected");
            return fallback(query);
        } finally {
            try {
                redis.execute(RELEASE, List.of(keys.lock(), keys.load()), token);
            } catch (RuntimeException failure) {
                guard.count("cart.cache.lock.release.failure");
            }
        }
    }

    private List<Entry> read(Keys keys) {
        List<?> values = guard.read(() -> redis.execute(READ, List.of(keys.data(), keys.empty())));
        if (values == null || values.isEmpty()) {
            guard.count("cart.cache.miss");
            return null;
        }
        if (values.equals(List.of("empty"))) {
            guard.count("cart.cache.empty.hit");
            return List.of();
        }
        try {
            if (values.size() > 40 || values.size() % 2 != 0) throw new IllegalArgumentException();
            var parsed = new ArrayList<Entry>(values.size() / 2);
            for (int index = 0; index < values.size(); index += 2) {
                long sku = Long.parseLong(values.get(index).toString());
                int quantity = Integer.parseInt(values.get(index + 1).toString());
                if (sku <= 0 || quantity < 1 || quantity > 100) throw new IllegalArgumentException();
                parsed.add(new Entry(sku, quantity));
            }
            parsed.sort(Comparator.comparingLong(Entry::skuId));
            guard.count("cart.cache.hit");
            return parsed;
        } catch (IllegalArgumentException invalid) {
            guard.count("cart.cache.invalid");
            throw new CartDependencyGuard.Unavailable(invalid);
        }
    }

    private List<Entry> waitForFill(Keys keys) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(30);
        while (!Thread.currentThread().isInterrupted() && System.nanoTime() < deadline) {
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(ThreadLocalRandom.current().nextInt(8, 16)));
            if (System.nanoTime() >= deadline) break;
            var entries = read(keys);
            if (entries != null) return entries;
        }
        return null;
    }

    private boolean fill(Keys keys, String token, List<Entry> entries) {
        int ttl = entries.isEmpty() ? ThreadLocalRandom.current().nextInt(5, 8)
                : ThreadLocalRandom.current().nextInt(30, 41);
        var input = new ArrayList<String>(2 + entries.size() * 2);
        input.add(token);
        input.add(Long.toString(Duration.ofSeconds(ttl).toMillis()));
        for (Entry item : entries) {
            input.add(Long.toString(item.skuId()));
            input.add(Integer.toString(item.quantity()));
        }
        return Long.valueOf(1).equals(guard.write(() -> redis.execute(FILL,
                List.of(keys.lock(), keys.load(), keys.data(), keys.empty()), input.toArray(String[]::new))));
    }

    private List<Entry> fallback(Supplier<List<Entry>> query) {
        guard.count("cart.cache.fallback");
        return query.get();
    }

    public boolean evict(long userId) {
        var keys = new Keys("cart:{" + userId + "}");
        try {
            return guard.write(() -> redis.execute(EVICT, List.of(keys.data(), keys.empty(), keys.load()))) != null;
        } catch (RuntimeException failure) {
            guard.count("cart.cache.invalidation.failure");
            log.warn("event=CART_CACHE_INVALIDATION_RETRY errorType={}", failure.getClass().getSimpleName());
            return false;
        }
    }

    public boolean shouldRecordRead(long userId) {
        try {
            return Boolean.TRUE.equals(guard.write(() -> redis.opsForValue().setIfAbsent(
                    "cart:{" + userId + "}:active", "1", Duration.ofHours(24))));
        } catch (CartDependencyGuard.Unavailable unavailable) {
            return false;
        }
    }

    public boolean differs(long userId, List<Entry> authoritative) {
        var entries = read(new Keys("cart:{" + userId + "}"));
        return entries != null && !entries.equals(authoritative);
    }

    private record Keys(String data) {
        String empty() { return data + ":empty"; }
        String lock() { return data + ":lock"; }
        String load() { return data + ":load"; }
    }
}
