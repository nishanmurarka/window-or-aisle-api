package com.windoworaisle.api.chat;

import jakarta.annotation.PreDestroy;
import java.sql.Timestamp;
import java.time.Clock;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.messaging.simp.user.SimpUserRegistry;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionalEventListener;

@Component
class ChatEvents {
    private static final Logger log = LoggerFactory.getLogger(ChatEvents.class);
    private static final Map<String, Object> HINT_PAYLOAD = Map.of("version", 1, "type", "CHAT_CHANGED");
    private static final int MAX_RECIPIENTS_PER_EVENT = 2000;

    private final SimpMessagingTemplate broker;
    private final SimpUserRegistry registry;
    private final JdbcTemplate db;
    private final Clock clock;
    private final ThreadPoolExecutor executor;
    private final ChatMetrics metrics;
    private final AtomicLong lastDropLogNanos = new AtomicLong();

    ChatEvents(SimpMessagingTemplate broker, SimpUserRegistry registry, JdbcTemplate db, Clock clock,
            ChatSettings settings, ChatMetrics metrics) {
        this.metrics = metrics;
        this.broker = broker;
        this.registry = registry;
        this.db = db;
        this.clock = clock;
        this.executor = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(settings.queueCapacity()),
                Thread.ofPlatform().name("chat-events-", 0).factory(),
                new ThreadPoolExecutor.AbortPolicy());
        metrics.bindGauge("chat.events.queue.size", executor, e -> e.getQueue().size());
    }

    @TransactionalEventListener
    public void committed(ChatTypes.Changed event) {
        enqueue(() -> sendHints(event.recipients()));
    }

    @TransactionalEventListener
    public void invalidated(ChatInvalidationEvent event) {
        enqueue(() -> {
            Set<UUID> recipients = findAffectedParticipants(event);
            sendHints(recipients);
        });
    }

    private void enqueue(Runnable task) {
        try {
            executor.execute(task);
        } catch (RejectedExecutionException ex) {
            metrics.droppedQueueFull();
            logDropThrottled("queue_full");
        }
    }

    private Set<UUID> findAffectedParticipants(ChatInvalidationEvent event) {
        Timestamp now = Timestamp.from(clock.instant());
        String statusFilter = event.pendingOnly() ? "status = 'PENDING'" : "status IN ('PENDING','ACTIVE')";
        Set<UUID> participants = new LinkedHashSet<>();
        try {
            if (event.actorUserId() == null) {
                db.query(
                        "SELECT user_low_id, user_high_id FROM conversations WHERE flight_id = ? AND "
                                + statusFilter + " AND purge_at > ? LIMIT ?",
                        rs -> {
                            participants.add(rs.getObject(1, UUID.class));
                            participants.add(rs.getObject(2, UUID.class));
                        },
                        event.flightId(), now, MAX_RECIPIENTS_PER_EVENT);
            } else {
                db.query(
                        "SELECT user_low_id, user_high_id FROM conversations WHERE flight_id = ? AND ? IN (user_low_id, user_high_id) AND "
                                + statusFilter + " AND purge_at > ? LIMIT ?",
                        rs -> {
                            participants.add(rs.getObject(1, UUID.class));
                            participants.add(rs.getObject(2, UUID.class));
                        },
                        event.flightId(), event.actorUserId(), now, MAX_RECIPIENTS_PER_EVENT);
            }
        } catch (RuntimeException ex) {
            metrics.dispatchFailed();
            log.warn("Chat invalidation lookup failed ({})", ex.getClass().getSimpleName());
        }
        return participants;
    }

    private void sendHints(Collection<UUID> users) {
        for (UUID user : users) {
            String key = user.toString();
            if (registry.getUser(key) == null) {
                continue;
            }
            try {
                broker.convertAndSendToUser(key, "/queue/chat-events", HINT_PAYLOAD);
            } catch (RuntimeException ex) {
                metrics.dispatchFailed();
                log.warn("Chat hint dispatch failed ({})", ex.getClass().getSimpleName());
            }
        }
    }

    private void logDropThrottled(String reason) {
        long now = System.nanoTime();
        long previous = lastDropLogNanos.get();
        if (now - previous > TimeUnit.SECONDS.toNanos(10) && lastDropLogNanos.compareAndSet(previous, now)) {
            log.warn("Chat live hint dropped (reason={})", reason);
        }
    }

    int getQueuedHints() {
        return executor.getQueue().size();
    }

    @PreDestroy
    void stop() {
        executor.shutdownNow();
    }
}
