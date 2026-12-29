package com.windoworaisle.api.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.windoworaisle.api.exception.ApiFailure;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.messaging.simp.user.SimpUser;
import org.springframework.messaging.simp.user.SimpUserRegistry;

class ChatUnitAndSecurityTest {
    @Test
    void trustedClientIpIgnoresUntrustedForwardedHeadersAndPeelsTrustedChain() {
        var resolver = new TrustedClientIpResolver("127.0.0.1/32,::1/128,172.18.0.0/16");

        // Untrusted remote peer cannot spoof X-Forwarded-For.
        assertThat(resolver.resolve("198.51.100.25", List.of("203.0.113.10"))).isEqualTo("198.51.100.25");

        // Trusted proxy chain peels right-to-left and stops at first untrusted hop.
        assertThat(resolver.resolve("172.18.0.5", List.of("192.0.2.99, 203.0.113.10, 127.0.0.1")))
                .isEqualTo("203.0.113.10");

        // Multiple X-Forwarded-For headers are concatenated in wire order.
        assertThat(resolver.resolve("127.0.0.1", List.of("192.0.2.1", "203.0.113.44")))
                .isEqualTo("203.0.113.44");

        // Malformed or hostname token stops without DNS resolution.
        assertThat(resolver.resolve("127.0.0.1", List.of("attacker.example, 172.18.0.2")))
                .isEqualTo("172.18.0.2");

        // Invalid CIDR/IP fails fast at startup.
        assertThatThrownBy(() -> new TrustedClientIpResolver("not-a-cidr"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new TrustedClientIpResolver("10.0.0.0/99"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void originValidationAcceptsOnlyExactHttpOrHttpsOrigins() {
        assertThat(ChatSockets.validateOrigin("https://windoworaisle.in")).isEqualTo("https://windoworaisle.in");
        assertThat(ChatSockets.validateOrigin("http://localhost:5173")).isEqualTo("http://localhost:5173");

        for (String bad : List.of("", " ", "*", "https://*.example.com", "https://example.com/",
                "https://example.com/path", "https://example.com?a=1", "https://example.com#frag",
                "ws://localhost:5173", "ftp://example.com")) {
            assertThatThrownBy(() -> ChatSockets.validateOrigin(bad))
                    .as("origin=%s", bad)
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void chatLimitsIsolatesKeysAndFailsConservativelyAtKeyCap() throws Exception {
        var settings = new ChatSettings(false, 4, 500, 4, 4, 100, "127.0.0.1/32",
                300, 2000, 24, 7, 30, 10, 3, 30, 5, 60, 5, 60, 256, 15000, 2000, 4000);
        var limits = new ChatLimits(Clock.fixed(Instant.parse("2027-01-01T00:00:00Z"), ZoneOffset.UTC), settings);

        for (int i = 0; i < 100; i++) {
            assertThat(limits.admit("k/" + i, 2, Duration.ofMinutes(1))).isTrue();
        }
        // Key cap reached: unknown key is denied conservatively, existing key still admitted up to its cap.
        assertThat(limits.admit("k/overflow", 2, Duration.ofMinutes(1))).isFalse();
        assertThat(limits.admit("k/0", 2, Duration.ofMinutes(1))).isTrue();
        assertThat(limits.admit("k/0", 2, Duration.ofMinutes(1))).isFalse();

        // Parallel checks on another existing key succeed without contention failures.
        try (var pool = Executors.newFixedThreadPool(4)) {
            List<Future<Boolean>> results = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                results.add(pool.submit(() -> limits.admit("k/1", 2, Duration.ofMinutes(1))));
            }
            long allowed = 0;
            for (var f : results) {
                if (f.get(5, TimeUnit.SECONDS)) allowed++;
            }
            assertThat(allowed).isEqualTo(1);
        }
    }

    @Test
    void textNormalizationEnforcesUnicodeWhitespaceSurrogatesAndByteBounds() {
        assertThat(ChatTypes.normalize("\u00A0\u0085 Hello \u2003", 300)).isEqualTo("Hello");
        assertThatThrownBy(() -> ChatTypes.normalize("\u00A0\u0085 ", 300)).isInstanceOf(ApiFailure.class);
        assertThatThrownBy(() -> ChatTypes.normalize("a\u0000b", 300)).isInstanceOf(ApiFailure.class);
        assertThatThrownBy(() -> ChatTypes.normalize("a\uD800b", 300)).isInstanceOf(ApiFailure.class);
        assertThatThrownBy(() -> ChatTypes.normalize("😀".repeat(301), 300)).isInstanceOf(ApiFailure.class);
        assertThat(ChatTypes.normalize("😀".repeat(300), 300)).hasSize(600);
    }

    @Test
    void chatEventsIsolatesBrokerErrorsAndTracksQueueOverflow() throws Exception {
        var registry = new SimpleMeterRegistry();
        var metrics = new ChatMetrics(registry);
        var broker = Mockito.mock(SimpMessagingTemplate.class);
        var userRegistry = Mockito.mock(SimpUserRegistry.class);
        var db = Mockito.mock(JdbcTemplate.class);
        UUID u1 = UUID.randomUUID();
        Mockito.when(userRegistry.getUser(u1.toString())).thenReturn(Mockito.mock(SimpUser.class));

        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Mockito.doAnswer(inv -> {
            entered.countDown();
            release.await(5, TimeUnit.SECONDS);
            throw new IllegalStateException("broker down");
        }).when(broker).convertAndSendToUser(Mockito.eq(u1.toString()), Mockito.eq("/queue/chat-events"), Mockito.any());

        var settings = new ChatSettings(true, 4, 500, 4, 4, 1000, "127.0.0.1/32",
                300, 2000, 24, 7, 30, 10, 3, 30, 5, 60, 5, 60, 1, 15000, 2000, 4000);
        var events = new ChatEvents(broker, userRegistry, db, Clock.systemUTC(), settings, metrics);
        try {
            // Task 1 occupies the single worker thread.
            events.committed(new ChatTypes.Changed(List.of(u1)));
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            // Task 2 fills queue (capacity=1).
            events.committed(new ChatTypes.Changed(List.of(u1)));
            // Task 3 overflows and is dropped without blocking.
            events.committed(new ChatTypes.Changed(List.of(u1)));
            assertThat(registry.counter("chat.events.dropped", "reason", "queue_full").count()).isEqualTo(1.0);
        } finally {
            release.countDown();
        }
        org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(5))
                .until(() -> registry.counter("chat.events.dropped", "reason", "dispatch_failed").count() >= 1.0);
        events.stop();
    }
}
