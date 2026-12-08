package org.spring.shoporder.seckill;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.spring.shopcommon.exception.BusinessException;
import org.spring.shopcommon.exception.ErrorCode;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.scripting.support.ResourceScriptSource;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.List;

@Service
@ConditionalOnProperty(name = {"shop.order.m3.enabled", "shop.order.seckill.enabled"}, havingValue = "true")
public class SeckillRedisStock {
    private static final Logger log = LoggerFactory.getLogger(SeckillRedisStock.class);
    private static final long RELEASE_MARKER_TTL_SECONDS = Duration.ofDays(7).toSeconds();

    private final StringRedisTemplate redis;
    private final DefaultRedisScript<Long> deductScript;
    private final DefaultRedisScript<Long> releaseScript;

    public SeckillRedisStock(StringRedisTemplate redis) {
        this.redis = redis;
        this.deductScript = new DefaultRedisScript<>();
        this.deductScript.setScriptSource(new ResourceScriptSource(new ClassPathResource("redis/seckill-deduct.lua")));
        this.deductScript.setResultType(Long.class);

        this.releaseScript = new DefaultRedisScript<>();
        this.releaseScript.setScriptSource(new ResourceScriptSource(new ClassPathResource("redis/seckill-release.lua")));
        this.releaseScript.setResultType(Long.class);
    }

    public void warmup(String campaignId, long skuId, int totalQuota, Duration ttl) {
        String sKey = stockKey(campaignId);
        String uKey = usersKey(campaignId);
        try {
            redis.opsForHash().put(sKey, Long.toString(skuId), Integer.toString(totalQuota));
            redis.delete(uKey);
            if (ttl != null && ttl.toSeconds() > 0) {
                redis.expire(sKey, ttl);
            }
        } catch (DataAccessException failure) {
            log.warn("event=SECKILL_REDIS_WARMUP_FAILED campaignId={} errorType={}",
                    campaignId, failure.getClass().getSimpleName());
            throw new BusinessException(ErrorCode.DEPENDENCY_UNAVAILABLE, failure);
        }
    }

    public DeductResult deduct(String campaignId, long skuId, int quantity, long userId, int maxPerUser) {
        try {
            Long result = redis.execute(
                    deductScript,
                    List.of(stockKey(campaignId), usersKey(campaignId)),
                    Long.toString(skuId),
                    Integer.toString(quantity),
                    Long.toString(userId),
                    Integer.toString(maxPerUser));
            if (result == null) return DeductResult.NOT_READY;
            return switch (result.intValue()) {
                case 1 -> DeductResult.OK;
                case 0 -> DeductResult.SOLD_OUT;
                case -2 -> DeductResult.LIMIT_EXCEEDED;
                default -> DeductResult.NOT_READY;
            };
        } catch (DataAccessException failure) {
            log.warn("event=SECKILL_REDIS_DEDUCT_FAILED campaignId={} skuId={} errorType={}",
                    campaignId, skuId, failure.getClass().getSimpleName());
            throw new BusinessException(ErrorCode.DEPENDENCY_UNAVAILABLE, failure);
        }
    }

    public boolean release(String campaignId, long skuId, int quantity, long userId, String orderNo) {
        try {
            redis.execute(
                    releaseScript,
                    List.of(stockKey(campaignId), usersKey(campaignId), releaseMarkerKey(campaignId, orderNo)),
                    Long.toString(skuId),
                    Integer.toString(quantity),
                    Long.toString(userId),
                    Long.toString(RELEASE_MARKER_TTL_SECONDS));
            return true;
        } catch (DataAccessException failure) {
            log.warn("event=SECKILL_REDIS_RELEASE_FAILED campaignId={} orderNo={} errorType={}",
                    campaignId, orderNo, failure.getClass().getSimpleName());
            return false;
        }
    }

    public Long remainingStock(String campaignId, long skuId) {
        try {
            Object raw = redis.opsForHash().get(stockKey(campaignId), Long.toString(skuId));
            return raw == null ? null : Long.parseLong(raw.toString());
        } catch (DataAccessException | NumberFormatException failure) {
            return null;
        }
    }

    static String stockKey(String campaignId) {
        return "shop:seckill:v1:stock:{" + campaignId + "}";
    }

    static String usersKey(String campaignId) {
        return "shop:seckill:v1:users:{" + campaignId + "}";
    }

    static String releaseMarkerKey(String campaignId, String orderNo) {
        return "shop:seckill:v1:released:{" + campaignId + "}:" + orderNo;
    }

    public enum DeductResult {
        OK, SOLD_OUT, LIMIT_EXCEEDED, NOT_READY
    }
}
