package org.spring.shopcart.repository;

import org.slf4j.MDC;
import org.spring.shopcommon.trace.TraceContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.List;

@Repository
public class CartOperationsRepository {
    private final JdbcTemplate jdbc;

    CartOperationsRepository(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    public Receipt receipt(long userId, String requestId) {
        return jdbc.query("""
                SELECT fingerprint,result_quantity FROM cart_request WHERE user_id=? AND request_id=?
                """, (row, index) -> new Receipt(row.getString(1), row.getInt(2)), userId, requestId)
                .stream().findFirst().orElse(null);
    }

    public void recordReceipt(long userId, String requestId, String fingerprint, int quantity) {
        jdbc.update("""
                INSERT INTO cart_request(user_id,request_id,fingerprint,result_quantity,expires_at)
                VALUES (?,?,?,?,CURRENT_TIMESTAMP(3)+INTERVAL 7 DAY)
                """, userId, requestId, fingerprint, quantity);
    }

    public void audit(Long actor, long userId, String action, Long sku, Integer before, Integer after, String reference) {
        jdbc.update("""
                INSERT INTO cart_audit(actor_id,user_id,operation,sku_id,before_quantity,after_quantity,reference,trace_id)
                VALUES (?,?,?,?,?,?,?,?)
                """, actor, userId, action, sku, before, after, reference, MDC.get(TraceContext.MDC_KEY));
    }

    public void touchAfterWrite(long userId) {
        jdbc.update("""
                INSERT INTO cart_activity(user_id) VALUES (?)
                ON DUPLICATE KEY UPDATE last_active_at=CURRENT_TIMESTAMP(3)
                """, userId);
    }

    public boolean hasActivity(long userId) {
        return Boolean.TRUE.equals(jdbc.query("SELECT user_id FROM cart_activity WHERE user_id=?",
                java.sql.ResultSet::next, userId));
    }

    public void touchAfterRead(long userId) {
        jdbc.update("""
                UPDATE cart_activity SET last_active_at=CURRENT_TIMESTAMP(3)
                WHERE user_id=? AND last_active_at<CURRENT_TIMESTAMP(3)-INTERVAL 1 DAY
                """, userId);
    }

    public boolean isRetired(long userId) {
        return Boolean.TRUE.equals(jdbc.query("SELECT user_id FROM cart_retired_user WHERE user_id=?",
                java.sql.ResultSet::next, userId));
    }

    public void retire(long userId) {
        jdbc.update("INSERT INTO cart_retired_user(user_id) VALUES (?) ON DUPLICATE KEY UPDATE user_id=user_id", userId);
        jdbc.update("DELETE FROM cart_request WHERE user_id=?", userId);
        jdbc.update("UPDATE cart_guest_merge SET user_id=NULL WHERE user_id=?", userId);
        jdbc.update("UPDATE cart_audit SET actor_id=NULL WHERE actor_id=?", userId);
        jdbc.update("""
                UPDATE cart_audit SET user_id=NULL, sku_id=NULL, reference=NULL, trace_id=NULL
                WHERE user_id=?
                """, userId);
    }

    public GuestReceipt guestReceipt(String id) {
        return jdbc.query("""
                SELECT user_id,fingerprint,item_count FROM cart_guest_merge WHERE guest_id=?
                """, (row, index) -> new GuestReceipt(row.getLong(1), row.getString(2), row.getInt(3)), id)
                .stream().findFirst().orElse(null);
    }

    public void recordGuestMerge(String id, long userId, String fingerprint, int count) {
        jdbc.update("INSERT INTO cart_guest_merge(guest_id,user_id,fingerprint,item_count) VALUES (?,?,?,?)",
                id, userId, fingerprint, count);
    }

    public List<Long> inactiveOwners() {
        return jdbc.queryForList("""
                SELECT user_id FROM cart_activity
                WHERE last_active_at<CURRENT_TIMESTAMP(3)-INTERVAL 180 DAY
                ORDER BY last_active_at,user_id LIMIT 500
                """, Long.class);
    }

    public boolean isStillInactive(long userId) {
        return Boolean.TRUE.equals(jdbc.query("""
                SELECT user_id FROM cart_activity WHERE user_id=? AND last_active_at<CURRENT_TIMESTAMP(3)-INTERVAL 180 DAY
                FOR UPDATE
                """, java.sql.ResultSet::next, userId));
    }

    public void pruneExpired() {
        jdbc.update("DELETE FROM cart_request WHERE expires_at<CURRENT_TIMESTAMP(3) LIMIT 1000");
        jdbc.update("DELETE FROM cart_guest_merge WHERE committed_at<CURRENT_TIMESTAMP(3)-INTERVAL 14 DAY LIMIT 1000");
        jdbc.update("DELETE FROM cart_audit WHERE occurred_at<CURRENT_TIMESTAMP(3)-INTERVAL 180 DAY LIMIT 1000");
        jdbc.update("DELETE FROM cart_retired_user WHERE retired_at<CURRENT_TIMESTAMP(3)-INTERVAL 30 DAY LIMIT 1000");
    }

    public List<Long> recentOwners() {
        return jdbc.queryForList("""
                SELECT DISTINCT user_id FROM cart_audit
                WHERE occurred_at>=CURRENT_TIMESTAMP(3)-INTERVAL 30 MINUTE AND user_id IS NOT NULL
                ORDER BY user_id LIMIT 200
                """, Long.class);
    }

    public List<Long> sampleOwners(long afterUserId, int bucket) {
        return jdbc.queryForList("""
                SELECT user_id FROM cart_owner WHERE user_id>? AND MOD(user_id,100)=?
                ORDER BY user_id LIMIT 200
                """, Long.class, afterUserId, bucket);
    }

    public record Receipt(String fingerprint, int quantity) { }
    public record GuestReceipt(long userId, String fingerprint, int itemCount) { }
}
