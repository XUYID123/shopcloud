package org.spring.shopcart.repository;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.ResultSetExtractor;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.util.List;

@Repository
public class CartRepository {
    private static final ResultSetExtractor<Boolean> HAS_ROW = ResultSet::next;
    private final JdbcTemplate jdbc;

    CartRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public List<Entry> list(long userId) {
        return jdbc.query("SELECT sku_id, quantity FROM cart_item WHERE user_id=? ORDER BY sku_id",
                (row, index) -> new Entry(row.getLong("sku_id"), row.getInt("quantity")), userId);
    }

    public void lockOrCreateOwner(long userId) {
        // The duplicate-key update acquires an exclusive lock even for a no-op update.
        jdbc.update("INSERT INTO cart_owner (user_id) VALUES (?) ON DUPLICATE KEY UPDATE user_id=user_id", userId);
    }

    public boolean lockOwner(long userId) {
        return Boolean.TRUE.equals(jdbc.query("SELECT user_id FROM cart_owner WHERE user_id=? FOR UPDATE",
                HAS_ROW, userId));
    }

    public int size(long userId) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM cart_item WHERE user_id=?", Integer.class, userId);
    }

    public boolean contains(long userId, long skuId) {
        return Boolean.TRUE.equals(jdbc.query("SELECT sku_id FROM cart_item WHERE user_id=? AND sku_id=?",
                HAS_ROW, userId, skuId));
    }

    public int quantity(long userId, long skuId) {
        return jdbc.query("SELECT quantity FROM cart_item WHERE user_id=? AND sku_id=?",
                (row, index) -> row.getInt(1), userId, skuId).stream().findFirst().orElse(0);
    }

    public void adjust(long userId, long skuId, int delta) {
        int affected = jdbc.update("""
                UPDATE cart_item SET quantity=CAST(quantity AS SIGNED)+?
                WHERE user_id=? AND sku_id=? AND CAST(quantity AS SIGNED)+? BETWEEN 1 AND 100
                """, delta, userId, skuId, delta);
        if (affected != 1) throw new IllegalStateException("Cart adjustment did not update one row");
    }

    public void deleteOwner(long userId) {
        jdbc.update("DELETE FROM cart_owner WHERE user_id=?", userId);
    }

    public void put(long userId, long skuId, int quantity) {
        jdbc.update("""
                INSERT INTO cart_item (user_id, sku_id, quantity) VALUES (?, ?, ?)
                ON DUPLICATE KEY UPDATE quantity=?
                """, userId, skuId, quantity, quantity);
    }

    public void delete(long userId, long skuId) {
        jdbc.update("DELETE FROM cart_item WHERE user_id=? AND sku_id=?", userId, skuId);
    }

    public void insertDeduction(String orderNo, String fingerprint) {
        jdbc.update("INSERT INTO cart_deduction (order_no, fingerprint) VALUES (?, ?)", orderNo, fingerprint);
    }

    public String deductionFingerprint(String orderNo) {
        return jdbc.queryForObject("SELECT fingerprint FROM cart_deduction WHERE order_no=?", String.class, orderNo);
    }

    public void deductQuantity(long userId, long skuId, int quantity) {
        jdbc.update("DELETE FROM cart_item WHERE user_id=? AND sku_id=? AND quantity<=?", userId, skuId, quantity);
        jdbc.update("UPDATE cart_item SET quantity=quantity-? WHERE user_id=? AND sku_id=?", quantity, userId, skuId);
    }

    public record Entry(long skuId, int quantity) { }
}
