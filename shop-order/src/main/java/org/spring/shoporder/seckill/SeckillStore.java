package org.spring.shoporder.seckill;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.List;

@Repository
class SeckillStore {
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private final JdbcClient jdbc;

    SeckillStore(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    void insertCampaign(String campaignId, long skuId, long priceFen, int totalQuota, int maxPerUser,
                        Instant startsAt, Instant endsAt) {
        jdbc.sql("""
                INSERT INTO seckill_campaign
                (campaign_id, sku_id, seckill_price_fen, total_quota, max_per_user, starts_at, ends_at, status)
                VALUES (?, ?, ?, ?, ?, ?, ?, 'ACTIVE')
                """).params(campaignId, skuId, priceFen, totalQuota, maxPerUser,
                Timestamp.from(startsAt), Timestamp.from(endsAt)).update();
    }

    Campaign findCampaign(String campaignId) {
        return jdbc.sql("""
                SELECT campaign_id, sku_id, seckill_price_fen, total_quota, max_per_user, starts_at, ends_at, status
                FROM seckill_campaign WHERE campaign_id=?
                """).param(campaignId).query(this::campaign).optional().orElse(null);
    }

    void insertRequest(String requestId, String campaignId, long userId, long skuId, int quantity, long addressId,
                       String idempotencyKey, String requestHash, String orderNo) {
        jdbc.sql("""
                INSERT INTO seckill_request
                (request_id, campaign_id, user_id, sku_id, quantity, address_id, idempotency_key, request_hash, order_no, status)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 'ACCEPTED')
                """).params(requestId, campaignId, userId, skuId, quantity, addressId, idempotencyKey, requestHash, orderNo)
                .update();
    }

    Request findByIdempotency(long userId, String key) {
        return jdbc.sql(REQUEST_SELECT + " WHERE user_id=? AND idempotency_key=?")
                .params(userId, key).query(this::request).optional().orElse(null);
    }

    Request findByRequestId(long userId, String requestId) {
        return jdbc.sql(REQUEST_SELECT + " WHERE request_id=? AND user_id=?")
                .params(requestId, userId).query(this::request).optional().orElse(null);
    }

    Request findByOrderNo(String orderNo) {
        return jdbc.sql(REQUEST_SELECT + " WHERE order_no=?")
                .param(orderNo).query(this::request).optional().orElse(null);
    }

    boolean markOrderCreated(String requestId) {
        return jdbc.sql("UPDATE seckill_request SET status='ORDER_CREATED' WHERE request_id=? AND status='ACCEPTED'")
                .param(requestId).update() == 1;
    }

    void markTerminalByOrderNo(String orderNo, String status, String failureCode) {
        jdbc.sql("""
                UPDATE seckill_request SET status=?, failure_code=COALESCE(?, failure_code)
                WHERE order_no=? AND status IN ('ACCEPTED', 'ORDER_CREATED')
                """).params(status, failureCode, orderNo).update();
    }

    void markCompensated(String requestId) {
        jdbc.sql("UPDATE seckill_request SET redis_compensated=1 WHERE request_id=? AND redis_compensated=0")
                .param(requestId).update();
    }

    List<Request> dueCompensations(int limit) {
        return jdbc.sql(REQUEST_SELECT + """
                WHERE redis_compensated=0 AND status IN ('FAILED', 'CLOSED')
                ORDER BY updated_at, request_id LIMIT ?
                """).param(limit).query(this::request).list();
    }

    private static final String REQUEST_SELECT = """
            SELECT request_id, campaign_id, user_id, sku_id, quantity, address_id,
                   idempotency_key, request_hash, order_no, status, failure_code,
                   redis_compensated, created_at
            FROM seckill_request
            """;

    private Campaign campaign(ResultSet rs, int idx) throws SQLException {
        return new Campaign(
                rs.getString("campaign_id"),
                rs.getLong("sku_id"),
                rs.getLong("seckill_price_fen"),
                rs.getInt("total_quota"),
                rs.getInt("max_per_user"),
                rs.getTimestamp("starts_at").toInstant(),
                rs.getTimestamp("ends_at").toInstant(),
                rs.getString("status"));
    }

    private Request request(ResultSet rs, int idx) throws SQLException {
        return new Request(
                rs.getString("request_id"),
                rs.getString("campaign_id"),
                rs.getLong("user_id"),
                rs.getLong("sku_id"),
                rs.getInt("quantity"),
                rs.getLong("address_id"),
                rs.getString("idempotency_key"),
                rs.getString("request_hash"),
                rs.getString("order_no"),
                rs.getString("status"),
                rs.getString("failure_code"),
                rs.getBoolean("redis_compensated"),
                OffsetDateTime.ofInstant(rs.getTimestamp("created_at").toInstant(), ZONE));
    }

    record Campaign(String campaignId, long skuId, long seckillPriceFen, int totalQuota, int maxPerUser,
                    Instant startsAt, Instant endsAt, String status) { }

    record Request(String requestId, String campaignId, long userId, long skuId, int quantity, long addressId,
                   String idempotencyKey, String requestHash, String orderNo, String status, String failureCode,
                   boolean redisCompensated, OffsetDateTime createdAt) { }
}
