package com.windoworaisle.api.chat;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import org.springframework.stereotype.Component;

/**
 * Bounded per-key sliding-window rate limiter using per-key synchronization
 * inside Caffeine so unrelated users and IPs do not contend on a global lock.
 */
@Component
class ChatLimits {
    private static final class Window {
        final ArrayDeque<Instant> timestamps = new ArrayDeque<>();
    }

    private final Cache<String, Window> windows = Caffeine.newBuilder()
            .expireAfterAccess(Duration.ofHours(1))
            .build();
    private final Clock clock;
    private final int maxKeys;

    ChatLimits(Clock clock, ChatSettings settings) {
        this.clock = clock;
        this.maxKeys = settings.maxKeys();
    }

    boolean admit(String key, int maximum, Duration period) {
        Instant now = clock.instant();
        Window window = windows.getIfPresent(key);
        if (window == null) {
            if (windows.estimatedSize() >= maxKeys) {
                windows.cleanUp();
                if (windows.estimatedSize() >= maxKeys) {
                    return false;
                }
            }
            window = windows.asMap().compute(key, (k, existing) -> existing != null ? existing : new Window());
        }
        synchronized (window) {
            Instant cutoff = now.minus(period);
            while (!window.timestamps.isEmpty() && !window.timestamps.peekFirst().isAfter(cutoff)) {
                window.timestamps.removeFirst();
            }
            if (window.timestamps.size() >= maximum) {
                return false;
            }
            window.timestamps.addLast(now);
            return true;
        }
    }
}
