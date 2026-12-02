package org.spring.shopcart.repository;

import org.slf4j.MDC;
import org.spring.shopcommon.trace.TraceContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.List;

@Repository
public class CartCacheInvalidationRepository {
    private final JdbcTemplate jdbc;

    CartCacheInvalidationRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void enqueue(long userId, String token) {
        jdbc.update("""
                INSERT INTO cart_cache_invalidation(user_id, token, trace_id) VALUES (?,?,?)
                ON DUPLICATE KEY UPDATE token=?, trace_id=?, attempts=0, next_attempt_at=CURRENT_TIMESTAMP(3)
                """, userId, token, MDC.get(TraceContext.MDC_KEY), token, MDC.get(TraceContext.MDC_KEY));
    }

    public List<Task> pending() {
        return jdbc.query("""
                SELECT user_id,token,attempts,trace_id FROM cart_cache_invalidation
                WHERE next_attempt_at<=CURRENT_TIMESTAMP(3)
                ORDER BY next_attempt_at,user_id LIMIT 100
                """, (row, index) -> new Task(row.getLong(1), row.getString(2), row.getInt(3), row.getString(4)));
    }

    public void acknowledge(Task task) {
        jdbc.update("DELETE FROM cart_cache_invalidation WHERE user_id=? AND token=?", task.userId(), task.token());
    }

    public void defer(Task task, int delaySeconds) {
        jdbc.update("""
                UPDATE cart_cache_invalidation
                SET next_attempt_at=TIMESTAMPADD(SECOND,?,CURRENT_TIMESTAMP(3)), attempts=attempts+1
                WHERE user_id=? AND token=? AND attempts=?
                """, delaySeconds, task.userId(), task.token(), task.attempts());
    }

    public QueueStatus queueStatus() {
        return jdbc.queryForObject("""
                SELECT COUNT(*),COALESCE(TIMESTAMPDIFF(SECOND,MIN(queued_at),CURRENT_TIMESTAMP(3)),0)
                FROM cart_cache_invalidation
                """, (row, index) -> new QueueStatus(row.getLong(1), row.getLong(2)));
    }

    public record QueueStatus(long count, long oldestSeconds) { }

    public record Task(long userId, String token, int attempts, String traceId) { }
}
