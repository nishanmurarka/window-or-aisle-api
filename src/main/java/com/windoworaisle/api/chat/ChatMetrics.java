package com.windoworaisle.api.chat;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.ToDoubleFunction;
import org.springframework.stereotype.Component;

/**
 * Low-cardinality Micrometer metrics for flight chat. Never attach user,
 * flight, conversation, or message-content tags.
 */
@Component
public class ChatMetrics {
    private final MeterRegistry registry;
    private final Counter written;
    private final Counter replays;
    private final Counter rejected;
    private final Counter droppedQueueFull;
    private final Counter dispatchFailed;
    private final Counter handshakesRejected;
    private final Counter expiryCloses;
    private final Counter inboundExecutorRejected;
    private final Counter outboundExecutorRejected;
    private final Counter conversationsPurged;
    private final Counter reportsPurged;
    private final Counter transientDbErrors;
    private final Timer restDuration;
    private final Timer purgeDuration;
    private final AtomicLong purgeOverdueSeconds = new AtomicLong();

    public ChatMetrics(MeterRegistry registry) {
        this.registry = registry;
        this.written = registry.counter("chat.messages.written");
        this.replays = registry.counter("chat.messages.replayed");
        this.rejected = registry.counter("chat.admission.rejected");
        this.droppedQueueFull = Counter.builder("chat.events.dropped")
                .tag("reason", "queue_full").register(registry);
        this.dispatchFailed = Counter.builder("chat.events.dropped")
                .tag("reason", "dispatch_failed").register(registry);
        this.handshakesRejected = registry.counter("chat.ws.handshakes.rejected");
        this.expiryCloses = registry.counter("chat.ws.sessions.expired");
        this.inboundExecutorRejected = Counter.builder("chat.ws.executor.rejected")
                .tag("channel", "inbound").register(registry);
        this.outboundExecutorRejected = Counter.builder("chat.ws.executor.rejected")
                .tag("channel", "outbound").register(registry);
        this.conversationsPurged = Counter.builder("chat.purge.deleted")
                .tag("table", "conversations").register(registry);
        this.reportsPurged = Counter.builder("chat.purge.deleted")
                .tag("table", "user_reports").register(registry);
        this.transientDbErrors = Counter.builder("chat.db.errors")
                .tag("kind", "transient").register(registry);
        this.restDuration = Timer.builder("chat.rest.duration")
                .publishPercentiles(0.5, 0.95, 0.99)
                .register(registry);
        this.purgeDuration = Timer.builder("chat.purge.duration")
                .register(registry);
        Gauge.builder("chat.purge.overdue.seconds", purgeOverdueSeconds, AtomicLong::get)
                .register(registry);
    }

    <T> void bindGauge(String name, T target, ToDoubleFunction<T> valueFn) {
        Gauge.builder(name, target, valueFn).register(registry);
    }

    void written(boolean replay) {
        (replay ? replays : written).increment();
    }

    void rejected() {
        rejected.increment();
    }

    void droppedQueueFull() {
        droppedQueueFull.increment();
    }

    void dispatchFailed() {
        dispatchFailed.increment();
    }

    void handshakeRejected() {
        handshakesRejected.increment();
    }

    void expired() {
        expiryCloses.increment();
    }

    void executorRejected(boolean inbound) {
        (inbound ? inboundExecutorRejected : outboundExecutorRejected).increment();
    }

    void transientDbError() {
        transientDbErrors.increment();
    }

    void request(long nanos) {
        restDuration.record(Math.max(0L, nanos), TimeUnit.NANOSECONDS);
    }

    void recordPurge(int conversationsDeleted, int reportsDeleted, long overdueSeconds, long durationNanos) {
        if (conversationsDeleted > 0) {
            conversationsPurged.increment(conversationsDeleted);
        }
        if (reportsDeleted > 0) {
            reportsPurged.increment(reportsDeleted);
        }
        purgeOverdueSeconds.set(Math.max(0L, overdueSeconds));
        purgeDuration.record(Math.max(0L, durationNanos), TimeUnit.NANOSECONDS);
    }

    void recordPurgeDuration(long durationNanos) {
        purgeDuration.record(Math.max(0L, durationNanos), TimeUnit.NANOSECONDS);
    }
}
