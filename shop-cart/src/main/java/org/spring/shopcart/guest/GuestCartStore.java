package org.spring.shopcart.guest;

import io.lettuce.core.ClientOptions;
import io.lettuce.core.SocketOptions;
import org.spring.shopcart.repository.CartRepository.Entry;
import org.spring.shopcommon.exception.BusinessException;
import org.spring.shopcommon.exception.ErrorCode;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.connection.RedisConfiguration;
import org.springframework.data.redis.connection.RedisSentinelConfiguration;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;

@Component
@ConditionalOnProperty(name = "shop.cart.guest.enabled", havingValue = "true")
public class GuestCartStore implements AutoCloseable {
    private static final RedisScript<Long> MUTATE = RedisScript.of("""
            if redis.call('EXISTS', KEYS[2]) == 1 then return -2 end
            if ARGV[2] == '0' then
                redis.call('HDEL', KEYS[1], ARGV[1])
            else
                if redis.call('HEXISTS', KEYS[1], ARGV[1]) == 0 and redis.call('HLEN', KEYS[1]) >= 20 then
                    return -1
                end
                redis.call('HSET', KEYS[1], ARGV[1], ARGV[2])
                redis.call('EXPIRE', KEYS[1], ARGV[3])
            end
            return 1
            """, Long.class);
    private static final RedisScript<List> FREEZE = RedisScript.of("""
            local owner = redis.call('GET', KEYS[2])
            if owner and owner ~= ARGV[1] then return {'busy'} end
            local rows = redis.call('HGETALL', KEYS[1])
            if #rows > 0 then
                redis.call('SET', KEYS[2], ARGV[1], 'EX', ARGV[2])
                redis.call('SADD', KEYS[3], ARGV[3])
                redis.call('EXPIRE', KEYS[3], ARGV[2])
            end
            return rows
            """, List.class);
    private static final RedisScript<Long> FINISH = RedisScript.of("""
            if redis.call('GET', KEYS[2]) ~= ARGV[1] then return 0 end
            if ARGV[2] == 'commit' then return redis.call('DEL', KEYS[1], KEYS[2], KEYS[3]) end
            redis.call('SREM', KEYS[3], ARGV[3])
            if redis.call('SCARD', KEYS[3]) == 0 then return redis.call('DEL', KEYS[2], KEYS[3]) end
            return 0
            """, Long.class);

    private static final RedisScript<Long> LIMIT = RedisScript.of("""
            local count = redis.call('INCR', KEYS[1])
            if count == 1 then redis.call('EXPIRE', KEYS[1], 10) end
            return count
            """, Long.class);
    private final LettuceConnectionFactory connection;
    private final StringRedisTemplate redis;

    GuestCartStore(@Value("${shop.cart.guest.redis-host}") String host,
                   @Value("${shop.cart.guest.redis-port}") int port,
                   @Value("${shop.cart.guest.redis-username:}") String username,
                   @Value("${shop.cart.guest.redis-password:}") String password,
                   @Value("${shop.cart.guest.sentinel-master:}") String master,
                   @Value("${shop.cart.guest.sentinels:}") String sentinels,
                   @Value("${shop.cart.guest.sentinel-password:}") String sentinelPassword,
                   @Value("${shop.cart.guest.redis-tls:false}") boolean tls) {
        RedisConfiguration endpoint;
        if (master.isBlank()) {
            var standalone = new RedisStandaloneConfiguration(host, port);
            if (!username.isBlank()) standalone.setUsername(username);
            if (!password.isEmpty()) standalone.setPassword(password);
            endpoint = standalone;
        } else {
            var sentinel = new RedisSentinelConfiguration();
            sentinel.master(master);
            for (String node : sentinels.split(",")) {
                int separator = node.lastIndexOf(':');
                if (separator <= 0) throw new IllegalArgumentException("Expected host:port for guest Sentinel");
                sentinel.sentinel(node.substring(0, separator).strip(), Integer.parseInt(node.substring(separator + 1).strip()));
            }
            if (!username.isBlank()) sentinel.setUsername(username);
            if (!password.isEmpty()) sentinel.setPassword(password);
            if (!sentinelPassword.isEmpty()) sentinel.setSentinelPassword(
                    org.springframework.data.redis.connection.RedisPassword.of(sentinelPassword));
            endpoint = sentinel;
        }
        var options = ClientOptions.builder().socketOptions(SocketOptions.builder()
                .connectTimeout(Duration.ofMillis(80)).build()).build();
        var client = LettuceClientConfiguration.builder().clientOptions(options).commandTimeout(Duration.ofMillis(40));
        if (tls) client.useSsl();
        connection = new LettuceConnectionFactory(endpoint, client.build());
        connection.afterPropertiesSet();
        redis = new StringRedisTemplate(connection);
    }

    public List<Entry> list(GuestCartSession.Session session) {
        checkRate(session);
        var data = request(() -> redis.<String, String>opsForHash().entries(keys(session).get(0)));
        return data.entrySet().stream().map(row -> new Entry(Long.parseLong(row.getKey()), Integer.parseInt(row.getValue())))
                .sorted(Comparator.comparingLong(Entry::skuId)).toList();
    }

    public void change(GuestCartSession.Session session, long skuId, int quantity) {
        checkRate(session);
        Long result = request(() -> redis.execute(MUTATE, keys(session), Long.toString(skuId),
                Integer.toString(quantity), Long.toString(session.remainingSeconds())));
        if (result == null) throw new BusinessException(ErrorCode.DEPENDENCY_UNAVAILABLE);
        if (result == -1) throw new BusinessException(ErrorCode.CART_LIMIT_EXCEEDED);
        if (result == -2) throw new BusinessException(ErrorCode.MERGE_IN_PROGRESS);
    }

    public FrozenCart freeze(GuestCartSession.Session session, long userId) {
        String attempt = UUID.randomUUID().toString();
        List<?> rows = request(() -> redis.execute(FREEZE, keys(session), Long.toString(userId),
                Long.toString(session.remainingSeconds()), attempt));
        if (rows == null) throw new BusinessException(ErrorCode.DEPENDENCY_UNAVAILABLE);
        if (rows.equals(List.of("busy"))) throw new BusinessException(ErrorCode.MERGE_IN_PROGRESS);
        var entries = new ArrayList<Entry>();
        for (int i = 0; i < rows.size(); i += 2) {
            entries.add(new Entry(Long.parseLong(rows.get(i).toString()), Integer.parseInt(rows.get(i + 1).toString())));
        }
        entries.sort(Comparator.comparingLong(Entry::skuId));
        return new FrozenCart(entries, attempt);
    }

    public void finish(GuestCartSession.Session session, long userId, boolean committed, String attempt) {
        request(() -> redis.execute(FINISH, keys(session), Long.toString(userId),
                committed ? "commit" : "release", attempt));
    }

    public record FrozenCart(List<Entry> entries, String attempt) { }

    private void checkRate(GuestCartSession.Session session) {
        session.remainingSeconds();
        Long count = request(() -> redis.execute(LIMIT, List.of(keys(session).get(0) + ":rate")));
        if (count == null) throw new BusinessException(ErrorCode.DEPENDENCY_UNAVAILABLE);
        if (count > 30) throw new BusinessException(ErrorCode.RATE_LIMITED);
    }

    private static List<String> keys(GuestCartSession.Session session) {
        String key = "cart:guest:{" + session.id() + "}";
        return List.of(key, key + ":merge", key + ":merge-attempts");
    }

    private static <T> T request(Supplier<T> read) {
        try {
            return read.get();
        } catch (DataAccessException unavailable) {
            throw new BusinessException(ErrorCode.DEPENDENCY_UNAVAILABLE, unavailable);
        }
    }

    @Override public void close() { connection.destroy(); }
}
