package com.windoworaisle.api.chat;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Bounded retention cleanup helper. Deliberately unscheduled in Phase 2A;
 * scheduler activation belongs to Phase 2D after backup/moderation gates pass.
 */
@Service
public class ChatPurge {
    private static final Logger log = LoggerFactory.getLogger(ChatPurge.class);
    private final JdbcTemplate db;
    private final Clock clock;
    private final ChatMetrics metrics;

    public ChatPurge(JdbcTemplate db, Clock clock, ChatMetrics metrics) {
        this.db = db;
        this.clock = clock;
        this.metrics = metrics;
    }

    @Transactional(timeout = 5)
    public int purgeBatch() {
        long startNanos = System.nanoTime();
        Instant now = clock.instant();
        Timestamp until = Timestamp.from(now);
        int conversationsDeleted = db.update("""
                DELETE FROM conversations WHERE id IN (SELECT id FROM conversations WHERE purge_at<=?
                    ORDER BY purge_at LIMIT 100 FOR UPDATE SKIP LOCKED)
                """, until);
        int reportsDeleted = db.update("""
                DELETE FROM user_reports WHERE id IN (SELECT id FROM user_reports WHERE purge_at<=?
                    ORDER BY purge_at LIMIT 100 FOR UPDATE SKIP LOCKED)
                """, until);
        Timestamp oldestConversation = db.queryForObject(
                "SELECT min(purge_at) FROM conversations WHERE purge_at<=?", Timestamp.class, until);
        Timestamp oldestReport = db.queryForObject(
                "SELECT min(purge_at) FROM user_reports WHERE purge_at<=?", Timestamp.class, until);
        long overdueSeconds = maxOverdueSeconds(now, oldestConversation, oldestReport);
        long durationNanos = System.nanoTime() - startNanos;
        int totalDeleted = conversationsDeleted + reportsDeleted;

        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                metrics.recordPurge(conversationsDeleted, reportsDeleted, overdueSeconds, durationNanos);
                if (totalDeleted > 0 || overdueSeconds > 0) {
                    log.info("Chat purge batch completed: conversations={} reports={} overdueSeconds={} durationMs={}",
                            conversationsDeleted, reportsDeleted, overdueSeconds, durationNanos / 1_000_000L);
                }
            }

            @Override
            public void afterCompletion(int status) {
                if (status != STATUS_COMMITTED) {
                    metrics.recordPurgeDuration(System.nanoTime() - startNanos);
                }
            }
        });
        return totalDeleted;
    }

    private static long maxOverdueSeconds(Instant now, Timestamp a, Timestamp b) {
        long overdueA = a == null ? 0L : Math.max(0L, Duration.between(a.toInstant(), now).toSeconds());
        long overdueB = b == null ? 0L : Math.max(0L, Duration.between(b.toInstant(), now).toSeconds());
        return Math.max(overdueA, overdueB);
    }
}
