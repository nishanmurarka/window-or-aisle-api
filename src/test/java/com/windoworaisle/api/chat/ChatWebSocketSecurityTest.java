package com.windoworaisle.api.chat;

import static org.assertj.core.api.Assertions.assertThat;

import com.windoworaisle.api.DatabaseTest;
import com.windoworaisle.api.chat.ChatTypes.Introduction;
import com.windoworaisle.api.itinerary.ItineraryPreferencesService;
import com.windoworaisle.api.itinerary.ItineraryRegistrationService;
import com.windoworaisle.api.itinerary.ItineraryRegistrationService.FlightDetails;
import com.windoworaisle.api.itinerary.ItineraryTestBridge;
import com.windoworaisle.api.itinerary.UpdateItineraryPreferencesRequest;
import com.windoworaisle.api.security.TokenService;
import io.micrometer.core.instrument.MeterRegistry;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.messaging.simp.user.SimpUserRegistry;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.test.context.TestPropertySource;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, useMainMethod = SpringBootTest.UseMainMethod.ALWAYS)
@TestPropertySource(properties = {
        "chat.enabled=true",
        "chat.upgrades-per-minute=100",
        "spring.datasource.url=${TEST_DB_URL}",
        "spring.datasource.username=${TEST_DB_USERNAME}",
        "spring.datasource.password=${TEST_DB_PASSWORD}",
        "FRONTEND_ORIGIN=http://localhost:5173",
        "API_ORIGIN=http://localhost:8080",
        "JWT_KEY_ID=test",
        "spring.security.oauth2.client.registration.google.client-id=test-client",
        "spring.security.oauth2.client.registration.google.client-secret=test-secret" })
class ChatWebSocketSecurityTest extends DatabaseTest {
    @TestConfiguration
    static class TestTime {
        @Bean
        @Primary
        AdjustableClock wsTestClock() {
            return new AdjustableClock();
        }
    }

    static class AdjustableClock extends Clock {
        volatile Instant fixed;

        @Override
        public Instant instant() {
            return fixed == null ? Instant.now() : fixed;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return Clock.fixed(instant(), zone);
        }
    }

    @LocalServerPort
    int port;
    @Autowired
    AdjustableClock testClock;
    @Autowired
    JwtEncoder encoder;
    @Autowired
    ChatService chatService;
    @Autowired
    ChatSockets sockets;
    @Autowired
    SimpUserRegistry registry;
    @Autowired
    MeterRegistry meters;
    @Autowired
    ItineraryPreferencesService preferences;
    @Autowired
    ItineraryRegistrationService registration;

    UUID a;
    UUID b;
    long flight;
    long itinA;
    LocalDate depDate;

    @BeforeEach
    void setup() {
        testClock.fixed = null;
        a = account();
        b = account();
        depDate = LocalDate.now(ZoneOffset.UTC).plusDays(4);
        flight = db.queryForObject(
                """
                        INSERT INTO flight_instances(flight_number,departure_date,origin_airport,destination_airport,departure_at,arrival_at)
                        VALUES ('WS271',?,'LHR','DEL',?,?) RETURNING id
                        """,
                Long.class,
                java.sql.Date.valueOf(depDate),
                java.sql.Timestamp.from(Instant.now().plus(Duration.ofDays(4))),
                java.sql.Timestamp.from(Instant.now().plus(Duration.ofDays(4).plusHours(8))));
        for (UUID user : List.of(a, b)) {
            db.update("UPDATE user_profiles SET name='Test',age=30,profession='Engineer',gender='Other' WHERE id=?", user);
            db.update("INSERT INTO user_profile_interests VALUES (?,0,'Books')", user);
            long id = db.queryForObject(
                    "INSERT INTO user_itinerary(user_id,flight_id,verification_status,is_visible) VALUES (?,?,'VERIFIED',true) RETURNING id",
                    Long.class, user, flight);
            if (user.equals(a)) {
                itinA = id;
            }
        }
    }

    @AfterEach
    void cleanup() {
        testClock.fixed = null;
        db.update("DELETE FROM conversations WHERE flight_id=?", flight);
        db.update("DELETE FROM user_itinerary WHERE flight_id=?", flight);
        db.update("DELETE FROM flight_instances WHERE id=?", flight);
        Awaitility.await().atMost(Duration.ofSeconds(5)).until(() -> sockets.getRawSessions() == 0);
    }

    private record ClientSocket(WebSocket ws, LinkedBlockingQueue<String> frames) implements AutoCloseable {
        void send(String frame) {
            ws.sendText(frame, true).join();
        }

        String nextFrame() throws InterruptedException {
            return frames.poll(5, TimeUnit.SECONDS);
        }

        @Override
        public void close() {
            ws.abort();
        }
    }

    private ClientSocket open(HttpClient client) throws Exception {
        var frames = new LinkedBlockingQueue<String>();
        var listener = new WebSocket.Listener() {
            final StringBuilder buf = new StringBuilder();

            @Override
            public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
                buf.append(data);
                if (last) {
                    frames.add(buf.toString());
                    buf.setLength(0);
                }
                ws.request(1);
                return CompletableFuture.completedFuture(null);
            }
        };
        var ws = client.newWebSocketBuilder()
                .header("Origin", "http://localhost:5173")
                .subprotocols("v12.stomp")
                .buildAsync(URI.create("ws://127.0.0.1:" + port + "/api/v1/ws"), listener)
                .get(10, TimeUnit.SECONDS);
        return new ClientSocket(ws, frames);
    }

    private String customToken(UUID subject, Instant issuedAt, Instant expiresAt, String audience) {
        var claims = JwtClaimsSet.builder()
                .issuer(TokenService.ISSUER)
                .audience(List.of(audience))
                .subject(subject.toString())
                .claim("roles", List.of("ROLE_USER_FREE"))
                .issuedAt(issuedAt)
                .expiresAt(expiresAt)
                .id(UUID.randomUUID().toString())
                .build();
        var header = JwsHeader.with(SignatureAlgorithm.RS256).keyId("test").build();
        return encoder.encode(JwtEncoderParameters.from(header, claims)).getTokenValue();
    }

    private void assertUpgradeStatus(String originHeader, String query, int expected) throws Exception {
        try (var socket = new java.net.Socket("127.0.0.1", port)) {
            socket.setSoTimeout(5000);
            StringBuilder req = new StringBuilder();
            req.append("GET /api/v1/ws").append(query).append(" HTTP/1.1\r\n")
                    .append("Host: 127.0.0.1:").append(port).append("\r\n");
            if (originHeader != null) {
                req.append("Origin: ").append(originHeader).append("\r\n");
            }
            req.append("Connection: Upgrade\r\n")
                    .append("Upgrade: websocket\r\n")
                    .append("Sec-WebSocket-Version: 13\r\n")
                    .append("Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n\r\n");
            socket.getOutputStream().write(req.toString().getBytes(java.nio.charset.StandardCharsets.ISO_8859_1));
            socket.getOutputStream().flush();
            String statusLine = new java.io.BufferedReader(
                    new java.io.InputStreamReader(socket.getInputStream(), java.nio.charset.StandardCharsets.ISO_8859_1))
                    .readLine();
            assertThat(statusLine).contains(" " + expected);
        }
    }

    @Test
    void rejectsMissingOriginUntrustedOriginAndQueryStringToken() throws Exception {
        assertUpgradeStatus(null, "", 403);
        assertUpgradeStatus("https://evil.example", "", 403);
        assertUpgradeStatus("http://localhost:5173", "?token=" + signer.issue(a), 403);
    }

    @Test
    void rejectsInvalidExpiredWrongAudienceLowercaseHeaderAndIncompleteProfileConnect() throws Exception {
        UUID incomplete = account();
        String expired = customToken(b, Instant.now().minusSeconds(120), Instant.now().minusSeconds(60), TokenService.AUDIENCE);
        String wrongAud = customToken(b, Instant.now(), Instant.now().plusSeconds(300), "other-api");

        StringBuilder tooManyHeaders = new StringBuilder();
        for (int i = 0; i < 17; i++) {
            tooManyHeaders.append("x-h").append(i).append(":v\n");
        }

        List<String> badConnects = List.of(
                "CONNECT\naccept-version:1.2\nhost:localhost\n\n\0",
                "CONNECT\naccept-version:1.2\nhost:localhost\nauthorization:Bearer " + signer.issue(b) + "\n\n\0",
                "CONNECT\naccept-version:1.2\nhost:localhost\nAuthorization:Bearer not-a-jwt\n\n\0",
                "CONNECT\naccept-version:1.2\nhost:localhost\nAuthorization:Bearer " + expired + "\n\n\0",
                "CONNECT\naccept-version:1.2\nhost:localhost\nAuthorization:Bearer " + wrongAud + "\n\n\0",
                "CONNECT\naccept-version:1.2\nhost:localhost\nAuthorization:Bearer " + signer.issue(incomplete) + "\n\n\0",
                "CONNECT\naccept-version:1.2\nhost:localhost\n" + tooManyHeaders
                        + "Authorization:Bearer " + signer.issue(b) + "\n\n\0");

        try (var client = HttpClient.newHttpClient()) {
            for (String frame : badConnects) {
                try (var sock = open(client)) {
                    sock.send(frame);
                    String reply = sock.nextFrame();
                    assertThat(reply).startsWith("ERROR").contains("Session rejected")
                            .doesNotContain("Bearer ").doesNotContain("eyJ");
                    Awaitility.await().atMost(Duration.ofSeconds(5)).until(sock.ws()::isInputClosed);
                }
            }
        }
    }

    @Test
    void deniesDuplicateConnectUnauthorizedSubscribeSecondSubscribeAndClientSend() throws Exception {
        String token = signer.issue(b);
        List<String> badActions = List.of(
                "CONNECT\naccept-version:1.2\nhost:localhost\nAuthorization:Bearer " + token + "\n\n\0",
                "SUBSCRIBE\nid:s1\ndestination:/topic/chat\n\n\0",
                "SUBSCRIBE\nid:s2\ndestination:/user/" + a + "/queue/chat-events\n\n\0",
                "SUBSCRIBE\nid:s3\ndestination:/user/queue/*\n\n\0",
                "SEND\ndestination:/app/chat\n\nhello\0",
                "SEND\ndestination:/user/queue/chat-events\n\n{\"fake\":true}\0");

        try (var client = HttpClient.newHttpClient()) {
            for (String action : badActions) {
                try (var sock = open(client)) {
                    sock.send("CONNECT\naccept-version:1.2\nhost:localhost\nAuthorization:Bearer " + token + "\n\n\0");
                    assertThat(sock.nextFrame()).startsWith("CONNECTED");
                    sock.send(action);
                    assertThat(sock.nextFrame()).startsWith("ERROR").contains("Session rejected");
                    Awaitility.await().atMost(Duration.ofSeconds(5)).until(sock.ws()::isInputClosed);
                }
            }

            // Second SUBSCRIBE on same session is rejected.
            try (var sock = open(client)) {
                sock.send("CONNECT\naccept-version:1.2\nhost:localhost\nAuthorization:Bearer " + token + "\n\n\0");
                assertThat(sock.nextFrame()).startsWith("CONNECTED");
                sock.send("SUBSCRIBE\nid:one\ndestination:/user/queue/chat-events\n\n\0");
                Awaitility.await().atMost(Duration.ofSeconds(5))
                        .until(() -> !registry.findSubscriptions(sub -> sub.getId().equals("one")).isEmpty());
                sock.send("SUBSCRIBE\nid:two\ndestination:/user/queue/chat-events\n\n\0");
                assertThat(sock.nextFrame()).startsWith("ERROR").contains("Session rejected");
                Awaitility.await().atMost(Duration.ofSeconds(5)).until(sock.ws()::isInputClosed);
            }
        }
    }

    @Test
    void multiTabDeliveryTabCapExpiryCountsOnceAndReconnectSucceeds() throws Exception {
        double expiredBefore = meters.counter("chat.ws.sessions.expired").count();
        try (var client = HttpClient.newHttpClient()) {
            List<ClientSocket> tabs = new ArrayList<>();
            try {
                for (int i = 0; i < 4; i++) {
                    var sock = open(client);
                    tabs.add(sock);
                    sock.send("CONNECT\naccept-version:1.2\nhost:localhost\nAuthorization:Bearer " + signer.issue(b) + "\n\n\0");
                    assertThat(sock.nextFrame()).startsWith("CONNECTED");
                    String subId = "tab-" + i;
                    sock.send("SUBSCRIBE\nid:" + subId + "\ndestination:/user/queue/chat-events\n\n\0");
                    Awaitility.await().atMost(Duration.ofSeconds(5))
                            .until(() -> !registry.findSubscriptions(sub -> sub.getId().equals(subId)).isEmpty());
                }

                // 5th tab is rejected.
                try (var fifth = open(client)) {
                    fifth.send("CONNECT\naccept-version:1.2\nhost:localhost\nAuthorization:Bearer " + signer.issue(b) + "\n\n\0");
                    assertThat(fifth.nextFrame()).startsWith("ERROR").contains("Session rejected");
                }

                // All 4 tabs receive generic CHAT_CHANGED without message text.
                chatService.introduce(a, new Introduction(flight, b, UUID.randomUUID(), "Secret intro body"));
                for (var tab : tabs) {
                    assertThat(tab.nextFrame()).startsWith("MESSAGE").contains("CHAT_CHANGED")
                            .doesNotContain("Secret intro body");
                }

                // Advance clock past JWT expiry and sweep twice: metric increments strictly once per socket.
                testClock.fixed = Instant.now().plus(Duration.ofMinutes(16));
                sockets.sweep();
                sockets.sweep();
                assertThat(meters.counter("chat.ws.sessions.expired").count() - expiredBefore).isEqualTo(4.0);
                assertThat(sockets.getRawSessions()).isZero();
                assertThat(sockets.getAuthenticatedSessions()).isZero();

                // Reset clock: user is NOT locked out by stale expired slots and can reconnect cleanly.
                testClock.fixed = null;
                try (var reconnected = open(client)) {
                    reconnected.send("CONNECT\naccept-version:1.2\nhost:localhost\nAuthorization:Bearer " + signer.issue(b) + "\n\n\0");
                    assertThat(reconnected.nextFrame()).startsWith("CONNECTED");
                    // Duplicate close does not break counters or leave slots behind.
                    reconnected.ws().sendClose(WebSocket.NORMAL_CLOSURE, "bye");
                    reconnected.ws().abort();
                }
            } finally {
                tabs.forEach(ClientSocket::close);
            }
        }
    }

    @Test
    void idleUnauthenticatedUpgradeAndLifecycleInvalidationsAndOversizedFrame() throws Exception {
        try (var client = HttpClient.newHttpClient()) {
            // Idle unauthenticated upgrade creates no subscription and is evicted by sweep after 8s deadline.
            try (var idle = open(client)) {
                Awaitility.await().atMost(Duration.ofSeconds(5)).until(() -> sockets.getRawSessions() == 1);
                testClock.fixed = Instant.now().plusSeconds(10);
                sockets.sweep();
                assertThat(sockets.getRawSessions()).isZero();
                assertThat(registry.getUserCount()).isZero();
                testClock.fixed = null;
            }

            // Lifecycle invalidations emit generic CHAT_CHANGED hints without PII or flight IDs.
            try (var sock = open(client)) {
                sock.send("CONNECT\naccept-version:1.2\nhost:localhost\nAuthorization:Bearer " + signer.issue(b) + "\n\n\0");
                assertThat(sock.nextFrame()).startsWith("CONNECTED");
                sock.send("SUBSCRIBE\nid:life\ndestination:/user/queue/chat-events\n\n\0");
                Awaitility.await().atMost(Duration.ofSeconds(5))
                        .until(() -> !registry.findSubscriptions(sub -> sub.getId().equals("life")).isEmpty());

                chatService.introduce(a, new Introduction(flight, b, UUID.randomUUID(), "Coffee?"));
                assertGenericChatChanged(sock.nextFrame());

                // Visibility change emits CHAT_CHANGED to connected peer.
                var hideReq = json.readValue("{\"isVisible\":false}", UpdateItineraryPreferencesRequest.class);
                preferences.updatePreferences(a, itinA, hideReq);
                assertGenericChatChanged(sock.nextFrame());

                // Missing arrival enriched via ItineraryRegistrationService emits CHAT_CHANGED to participants.
                db.update("UPDATE flight_instances SET arrival_at=NULL WHERE id=?", flight);
                Instant depAt = db.queryForObject("SELECT departure_at FROM flight_instances WHERE id=?",
                        java.sql.Timestamp.class, flight).toInstant();
                ItineraryTestBridge.persistRegistration(registration, a,
                        new FlightDetails("WS271", depDate, "LHR", "DEL", depAt, depAt.plus(Duration.ofHours(5))), true, true);
                assertGenericChatChanged(sock.nextFrame());
            }

            // Oversized STOMP frame (>8 KiB) causes connection close.
            try (var sock = open(client)) {
                sock.send("CONNECT\naccept-version:1.2\nhost:localhost\nAuthorization:Bearer " + signer.issue(b)
                        + "\nx-pad:" + "z".repeat(9000) + "\n\n\0");
                Awaitility.await().atMost(Duration.ofSeconds(5)).until(sock.ws()::isInputClosed);
            }
        }
    }

    private void assertGenericChatChanged(String frame) throws Exception {
        assertThat(frame).startsWith("MESSAGE");
        int sep = frame.indexOf("\n\n");
        assertThat(sep).isGreaterThan(0);
        String body = frame.substring(sep + 2).replace("\0", "").trim();
        var node = json.readTree(body);
        assertThat(node.size()).isEqualTo(2);
        assertThat(node.get("version").asInt()).isEqualTo(1);
        assertThat(node.get("type").asText()).isEqualTo("CHAT_CHANGED");
    }
}
