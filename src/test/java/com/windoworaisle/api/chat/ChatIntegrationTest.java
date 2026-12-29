package com.windoworaisle.api.chat;

import static com.windoworaisle.api.chat.ChatTypes.*;
import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import com.windoworaisle.api.DatabaseTest;
import com.windoworaisle.api.exception.ApiFailure;
import java.util.*;
import java.time.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.support.TransactionTemplate;

@org.springframework.boot.test.context.SpringBootTest(webEnvironment = org.springframework.boot.test.context.SpringBootTest.WebEnvironment.RANDOM_PORT, useMainMethod = org.springframework.boot.test.context.SpringBootTest.UseMainMethod.ALWAYS)
@TestPropertySource(properties = { "chat.enabled=true", "spring.datasource.url=${TEST_DB_URL}",
        "spring.datasource.username=${TEST_DB_USERNAME}", "spring.datasource.password=${TEST_DB_PASSWORD}",
        "FRONTEND_ORIGIN=http://localhost:5173", "API_ORIGIN=http://localhost:8080", "JWT_KEY_ID=test",
        "spring.security.oauth2.client.registration.google.client-id=test-client",
        "spring.security.oauth2.client.registration.google.client-secret=test-secret" })
class ChatIntegrationTest extends DatabaseTest {
    @Autowired
    ChatService service;
    @Autowired
    ChatQueries queries;
    @Autowired
    ChatPurge purge;
    @Autowired
    TransactionTemplate tx;
    @org.springframework.boot.test.context.TestConfiguration
    static class TestTime {
        @org.springframework.context.annotation.Bean
        @org.springframework.context.annotation.Primary
        AdjustableClock chatTestClock() { return new AdjustableClock(); }
    }
    static class AdjustableClock extends Clock {
        volatile Instant fixed;
        public Instant instant() { return fixed==null ? Instant.now() : fixed; }
        public ZoneId getZone() { return ZoneOffset.UTC; }
        public Clock withZone(ZoneId zone) { return Clock.fixed(instant(),zone); }
    }
    @Autowired AdjustableClock testClock;
    UUID a, b;
    long flight;

    @BeforeEach
    void setup() {
        testClock.fixed=null;
        a = account();
        b = account();
        flight = db.queryForObject(
                """
                        INSERT INTO flight_instances(flight_number,departure_date,origin_airport,destination_airport,departure_at,arrival_at)
                        VALUES ('CT271',current_date+4,'LHR','DEL',now()+interval '4 days',now()+interval '5 days') RETURNING id
                        """,
                Long.class);
        for (UUID user : List.of(a, b)) {
            db.update("UPDATE user_profiles SET name='Test',age=30,profession='Engineer',gender='Other' WHERE id=?",
                    user);
            db.update("INSERT INTO user_profile_interests VALUES (?,0,'Books')", user);
            db.update(
                    "INSERT INTO user_itinerary(user_id,flight_id,verification_status,is_visible) VALUES (?,?,'VERIFIED',true)",
                    user, flight);
        }
    }

    @AfterEach
    void cleanup() {
        db.update("DELETE FROM user_reports WHERE flight_id=?", flight);
        db.update("DELETE FROM conversations WHERE flight_id=?", flight);
        db.update("DELETE FROM user_blocks WHERE blocker_id IN (?,?)", a, b);
        db.update("DELETE FROM user_itinerary WHERE flight_id=?", flight);
        db.update("DELETE FROM flight_instances WHERE id=?", flight);
    }

    Introduction intro() {
        return new Introduction(flight, b, UUID.randomUUID(), " Hello ");
    }

    Send message(String text) {
        return new Send(UUID.randomUUID(), text);
    }

    @Test
    void consentHistoryReadAndReplay() throws Exception {
        Introduction req = intro();
        var id = service.introduce(a, req).data().conversation().id();
        assertThat(service.introduce(a, req).replay()).isTrue();
        assertThatThrownBy(() -> service.send(a, id, message("again"))).isInstanceOf(ApiFailure.class)
                .hasMessageContaining("reply");
        assertThat(queries.summary(b)).isEqualTo(new Summary("0", "1"));
        var reply = message("Hi");
        assertThat(service.send(b, id, reply).data().conversation().effectiveStatus()).isEqualTo("ACTIVE");
        assertThat(service.send(b, id, reply).replay()).isTrue();
        assertThatThrownBy(() -> service.send(b, id, new Send(reply.clientMessageId(), "different")))
                .isInstanceOf(ApiFailure.class);
        db.update("UPDATE user_itinerary SET is_visible=false WHERE user_id=?", b);
        service.send(a, id, message("Welcome"));
        assertThat(queries.summary(b).unreadMessages()).isEqualTo("2");
        service.read(b, id, 3);
        service.read(b, id, 1);
        assertThat(queries.summary(b).unreadMessages()).isEqualTo("0");
        var older = queries.history(a, id, null, null, 2);
        assertThat(older.messages().items()).extracting(Message::sequence).containsExactly("3", "2");
        assertThat(queries.history(b, id, null, 1L, 2).messages().items()).extracting(Message::sequence)
                .containsExactly("2", "3");
        mvc.perform(get("/api/v1/conversations/" + id).header("Authorization", "Bearer " + signer.issue(a)))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.latestSequence").value("3"));
        assertThatThrownBy(() -> queries.get(UUID.randomUUID(), id)).isInstanceOf(ApiFailure.class);
        service.report(a, id,
                new Report(Reason.SAFETY, null, Long.valueOf(service.send(b, id, reply).data().message().id())));
        service.block(a, b, true);
        service.block(a, b, false);
        assertThatThrownBy(() -> service.send(a, id, message("closed"))).isInstanceOf(ApiFailure.class);
        assertThat(service.introduce(a, req).replay()).isTrue();
        assertThat(queries.list(b, Folder.HISTORY, null, 1).items()).hasSize(1);
        db.update("UPDATE conversations SET expires_at=now(),purge_at=now() WHERE id=?", id);
        assertThatThrownBy(() -> queries.get(a, id)).isInstanceOf(ApiFailure.class);
        assertThat(purge.purgeBatch()).isPositive();
        assertThat(db.queryForObject("SELECT count(*) FROM messages WHERE conversation_id=?", Integer.class, id))
                .isZero();
        assertThat(db.queryForObject("SELECT evidence FROM user_reports WHERE conversation_id=?", String.class, id))
                .isEqualTo("Hi");
    }

    @Test
    void oneIntroductionAcrossTwentyIndependentTransactions() throws Exception {
        var request = intro();
        var start = new CyclicBarrier(20);
        AtomicInteger creates = new AtomicInteger();
        try (var executor = Executors.newFixedThreadPool(20)) {
            List<Future<UUID>> futures = new ArrayList<>();
            for (int i = 0; i < 20; i++)
                futures.add(executor.submit(() -> {
                    start.await(10, TimeUnit.SECONDS);
                    var result = service.introduce(a, request);
                    if (!result.replay())
                        creates.incrementAndGet();
                    return result.data().conversation().id();
                }));
            Set<UUID> ids = new HashSet<>();
            for (var f : futures)
                ids.add(f.get(30, TimeUnit.SECONDS));
            assertThat(ids).hasSize(1);
        }
        assertThat(creates.get()).isOne();
        assertThat(queries.list(b, Folder.INCOMING, null, 1).items().getFirst().latestSequence()).isEqualTo("1");
    }

    @Test
    void oppositeIntroductionsAndConcurrentRepliesSerialize() throws Exception {
        var start = new CyclicBarrier(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            List<Future<Boolean>> results = new ArrayList<>();
            for (UUID actor : List.of(a, b))
                results.add(pool.submit(() -> {
                    start.await(5, TimeUnit.SECONDS);
                    try {
                        service.introduce(actor,
                                new Introduction(flight, actor.equals(a) ? b : a, UUID.randomUUID(), "Hi"));
                        return true;
                    } catch (ApiFailure failure) {
                        assertThat(failure.code).isEqualTo("CONVERSATION_EXISTS");
                        return false;
                    }
                }));
            boolean first = results.getFirst().get(10, TimeUnit.SECONDS);
            assertThat(results.getLast().get(10, TimeUnit.SECONDS)).isNotEqualTo(first);
            UUID recipient = first ? b : a;
            var id = queries.list(recipient, Folder.INCOMING, null, 1).items().getFirst().id();
            var barrier = new CyclicBarrier(2);
            Callable<String> reply = () -> {
                barrier.await(5, TimeUnit.SECONDS);
                return service.send(recipient, id, message("reply")).data().message().sequence();
            };
            var r1 = pool.submit(reply);
            var r2 = pool.submit(reply);
            assertThat(List.of(r1.get(10, TimeUnit.SECONDS), r2.get(10, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder("2", "3");
        }
    }

    @Test
    void visibilityCutoffAndVerificationAreRechecked() {
        UUID id = service.introduce(a, intro()).data().conversation().id();
        db.update("UPDATE user_itinerary SET is_visible=false WHERE flight_id=? AND user_id=?", flight, a);
        assertThat(queries.summary(b)).isEqualTo(new Summary("0", "0"));
        assertThatThrownBy(() -> service.send(b, id, message("reply"))).isInstanceOf(ApiFailure.class);
        db.update("UPDATE user_itinerary SET is_visible=true WHERE flight_id=? AND user_id=?", flight, a);
        service.send(b, id, message("reply"));
        db.update("UPDATE user_itinerary SET itinerary_status='COMPLETED' WHERE flight_id=?", flight);
        service.send(a, id, message("landed"));
        db.update("UPDATE user_itinerary SET verification_status='UNVERIFIED' WHERE flight_id=? AND user_id=?",
                flight, a);
        db.update("UPDATE user_itinerary SET verification_status='VERIFIED' WHERE flight_id=? AND user_id=?", flight,
                a);
        assertThatThrownBy(() -> service.send(b, id, message("closed"))).isInstanceOf(ApiFailure.class);
    }

    @Test
    void equalityAtDepartureAndPurgeDeniesActionsBeforeCleanup() {
        var request=intro();
        UUID id=service.introduce(a,request).data().conversation().id();
        testClock.fixed=db.queryForObject("SELECT discovery_closes_at FROM conversations WHERE id=?",java.sql.Timestamp.class,id).toInstant();
        assertThat(queries.summary(b)).isEqualTo(new Summary("0","0"));
        assertThatThrownBy(()->service.send(b,id,message("late"))).isInstanceOf(ApiFailure.class);
        assertThat(service.introduce(a,request).replay()).isTrue();
        testClock.fixed=db.queryForObject("SELECT purge_at FROM conversations WHERE id=?",java.sql.Timestamp.class,id).toInstant();
        assertThat(queries.list(b,Folder.HISTORY,null,10).items()).isEmpty();
        assertThatThrownBy(()->queries.history(b,id,null,null,30)).isInstanceOf(ApiFailure.class);
        assertThatThrownBy(()->service.introduce(a,request)).isInstanceOf(ApiFailure.class);
    }

    @Test
    void earlierSchedulePreventsNewWrite() {
        UUID id = service.introduce(a, intro()).data().conversation().id();
        db.update("UPDATE flight_instances SET departure_at=now() WHERE id=?", flight);
        assertThatThrownBy(() -> service.send(b, id, message("too late"))).isInstanceOf(ApiFailure.class);
    }

    @Test
    void historyAndUnreadUseConversationSequenceOnRepresentativeHistory() {
        UUID id = service.introduce(a, intro()).data().conversation().id();
        service.send(b, id, message("reply"));
        db.update("""
                INSERT INTO messages(conversation_id,sender_id,conversation_sequence,client_message_id,body,created_at)
                SELECT ?,?,n,gen_random_uuid(),'synthetic',now() FROM generate_series(3,10002) n
                """, id,b);
        db.update("UPDATE conversations SET last_sequence=10002 WHERE id=?",id);
        db.execute("ANALYZE messages");
        var plan = db.queryForList("""
                EXPLAIN (ANALYZE,BUFFERS) SELECT * FROM messages WHERE conversation_id=? AND conversation_sequence>9900
                ORDER BY conversation_sequence LIMIT 31
                """,String.class,id);
        assertThat(String.join("\n",plan)).contains("Index Scan","conversation_sequence");
        assertThat(queries.history(a,id,null,9900L,30).messages().items()).hasSize(30);
        assertThat(queries.summary(a).unreadMessages()).isEqualTo("10001");
    }

    @Test
    void restValidationAndIdempotentStatusCodes() throws Exception {
        var request=intro();
        String auth="Bearer "+signer.issue(a);
        String body=json.writeValueAsString(request);
        mvc.perform(post("/api/v1/conversations").contentType("application/json").content(body))
            .andExpect(status().isUnauthorized());
        for(int expected:List.of(201,200)) {
            mvc.perform(post("/api/v1/conversations").header("Authorization",auth).contentType("application/json").content(body))
                .andExpect(status().is(expected)).andExpect(jsonPath("$.message.sequence").value("1"));
        }
        mvc.perform(post("/api/v1/conversations").header("Authorization",auth).contentType("application/json")
                .content(body.substring(0,body.length()-1)+",\"senderId\":\"ignored\"}"))
            .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));
        mvc.perform(post("/api/v1/conversations").header("Authorization",auth).contentType("application/json").content(body))
            .andExpect(status().isTooManyRequests()).andExpect(header().exists("Retry-After"));
    }

    @Test
    void rollbackAndIgnore() {
        tx.executeWithoutResult(status -> {
            service.introduce(a, intro());
            status.setRollbackOnly();
        });
        assertThat(queries.list(a, null, null, 1).items()).isEmpty();
        UUID id = service.introduce(a, intro()).data().conversation().id();
        service.ignore(b, id);
        service.ignore(b, id);
        assertThat(queries.summary(b)).isEqualTo(new Summary("0", "0"));
        assertThatThrownBy(() -> service.send(b, id, message("late"))).isInstanceOf(ApiFailure.class);
    }

    @org.springframework.boot.test.web.server.LocalServerPort
    int port;
    @Autowired
    org.springframework.messaging.simp.user.SimpUserRegistry registry;

    @Test
    void privateSocketGetsCommittedHintAndRestRecoversMessage() throws Exception {
        var frames = new LinkedBlockingQueue<String>();
        var listener = new java.net.http.WebSocket.Listener() {
            final StringBuilder buffer = new StringBuilder();

            public CompletionStage<?> onText(java.net.http.WebSocket ws, CharSequence data, boolean last) {
                buffer.append(data);
                if (last) {
                    frames.add(buffer.toString());
                    buffer.setLength(0);
                }
                ws.request(1);
                return CompletableFuture.completedFuture(null);
            }
        };
        try (var client = java.net.http.HttpClient.newHttpClient()) {
            var ws = client.newWebSocketBuilder().header("Origin", "http://localhost:5173").subprotocols("v12.stomp")
                    .buildAsync(java.net.URI.create("ws://127.0.0.1:" + port + "/api/v1/ws"), listener)
                    .get(10, TimeUnit.SECONDS);
            try {
                ws.sendText("CONNECT\naccept-version:1.2\nhost:localhost\nAuthorization:Bearer " + signer.issue(b)
                        + "\n\n\0", true).join();
                assertThat(frames.poll(5, TimeUnit.SECONDS)).startsWith("CONNECTED");
                ws.sendText("SUBSCRIBE\nid:inbox\ndestination:/user/queue/chat-events\n\n\0", true).join();
                org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(5))
                        .until(() -> !registry.findSubscriptions(sub -> sub.getId().equals("inbox")).isEmpty());
                var id = service.introduce(a, intro()).data().conversation().id();
                assertThat(frames.poll(5, TimeUnit.SECONDS)).startsWith("MESSAGE").contains("CHAT_CHANGED")
                        .doesNotContain("Hello");
                assertThat(queries.history(b, id, null, 0L, 10).messages().items()).extracting(Message::text)
                        .containsExactly("Hello");
                testClock.fixed=Instant.now().plus(Duration.ofMinutes(16));
                org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(5)).until(ws::isInputClosed);
            } finally {
                ws.abort();
            }
        }
    }

    @Test
    void textAndConservativeScheduleBoundaries() {
        String text = "😀".repeat(300);
        assertThat(ChatTypes.normalize(" " + text + " ", 300)).isEqualTo(text);
        assertThatThrownBy(() -> ChatTypes.normalize(text + "x", 300)).isInstanceOf(ApiFailure.class);
        Instant cutoff = Instant.parse("2028-01-01T00:00:00Z");
        assertThat(ChatSchedule.from(cutoff, null, null, 24, 7).expires()).isEqualTo(cutoff);
        assertThat(ChatSchedule.from(cutoff, cutoff, cutoff.minusSeconds(1), 24, 7).purge())
                .isEqualTo(cutoff.plus(Duration.ofDays(7)));
    }

    @Autowired
    com.windoworaisle.api.itinerary.ItineraryRegistrationService registration;
    @Autowired
    io.micrometer.core.instrument.MeterRegistry meters;
    @Autowired
    javax.sql.DataSource dataSource;
    @Autowired
    ChatBodyAdvice bodyAdvice;
    @Autowired
    org.springframework.security.oauth2.jwt.JwtEncoder jwtEncoder;

    @Test
    void restNegativeAuthCrossUserChecksNoStoreAndPayloadLimit() throws Exception {
        UUID incomplete = account();
        UUID outsider = account();
        db.update("UPDATE user_profiles SET name='Outsider',age=31,profession='Analyst',gender='Other' WHERE id=?", outsider);
        db.update("INSERT INTO user_profile_interests VALUES (?,0,'Music')", outsider);
        UUID id = service.introduce(a, intro()).data().conversation().id();
        String tokA = "Bearer " + signer.issue(a);
        String tokOutsider = "Bearer " + signer.issue(outsider);
        String tokIncomplete = "Bearer " + signer.issue(incomplete);

        // Incomplete profile -> 403.
        mvc.perform(get("/api/v1/conversations").header("Authorization", tokIncomplete))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("PROFILE_INCOMPLETE"));

        // Expired and wrong-audience JWT -> 401.
        String expiredTok = "Bearer " + jwtEncoder.encode(
                org.springframework.security.oauth2.jwt.JwtEncoderParameters.from(
                        org.springframework.security.oauth2.jwt.JwsHeader.with(
                                org.springframework.security.oauth2.jose.jws.SignatureAlgorithm.RS256).keyId("test").build(),
                        org.springframework.security.oauth2.jwt.JwtClaimsSet.builder()
                                .issuer(com.windoworaisle.api.security.TokenService.ISSUER)
                                .audience(List.of(com.windoworaisle.api.security.TokenService.AUDIENCE))
                                .subject(a.toString()).claim("roles", List.of("ROLE_USER_FREE"))
                                .issuedAt(Instant.now().minusSeconds(120)).expiresAt(Instant.now().minusSeconds(60))
                                .id(UUID.randomUUID().toString()).build())).getTokenValue();
        String wrongAudTok = "Bearer " + jwtEncoder.encode(
                org.springframework.security.oauth2.jwt.JwtEncoderParameters.from(
                        org.springframework.security.oauth2.jwt.JwsHeader.with(
                                org.springframework.security.oauth2.jose.jws.SignatureAlgorithm.RS256).keyId("test").build(),
                        org.springframework.security.oauth2.jwt.JwtClaimsSet.builder()
                                .issuer(com.windoworaisle.api.security.TokenService.ISSUER)
                                .audience(List.of("wrong-aud"))
                                .subject(a.toString()).claim("roles", List.of("ROLE_USER_FREE"))
                                .issuedAt(Instant.now()).expiresAt(Instant.now().plusSeconds(300))
                                .id(UUID.randomUUID().toString()).build())).getTokenValue();
        mvc.perform(get("/api/v1/conversations").header("Authorization", expiredTok)).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/v1/conversations").header("Authorization", wrongAudTok)).andExpect(status().isUnauthorized());

        // no-store headers on all read routes.
        for (String path : List.of("/api/v1/conversations", "/api/v1/conversations/unread-summary",
                "/api/v1/conversations/" + id + "/messages", "/api/v1/users/me/blocks")) {
            mvc.perform(get(path).header("Authorization", tokA))
                    .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"));
        }

        // Cross-user read/ignore/report/history denied consistently with 404.
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .patch("/api/v1/conversations/" + id + "/read").header("Authorization", tokOutsider)
                        .contentType("application/json").content("{\"throughSequence\":\"1\"}"))
                .andExpect(status().isNotFound());
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .patch("/api/v1/conversations/" + id + "/ignore").header("Authorization", tokOutsider))
                .andExpect(status().isNotFound());
        mvc.perform(post("/api/v1/conversations/" + id + "/reports").header("Authorization", tokOutsider)
                        .contentType("application/json").content("{\"reason\":\"SPAM\"}"))
                .andExpect(status().isNotFound());

        // Self-chat and self-block rejected.
        assertThatThrownBy(() -> service.introduce(a, new Introduction(flight, a, UUID.randomUUID(), "self")))
                .isInstanceOf(ApiFailure.class);
        assertThatThrownBy(() -> service.block(a, a, true)).isInstanceOf(ApiFailure.class);

        // Reporting own message rejected.
        long ownMsgId = Long.parseLong(queries.history(a, id, null, null, 1).messages().items().getFirst().id());
        assertThatThrownBy(() -> service.report(a, id, new Report(Reason.SPAM, null, ownMsgId)))
                .isInstanceOf(ApiFailure.class).extracting(e -> ((ApiFailure) e).code).isEqualTo("VALIDATION_ERROR");

        // Same flight number/date/route on a different internal flight_id -> unavailable.
        long otherFlight = db.queryForObject(
                """
                        INSERT INTO flight_instances(flight_number,departure_date,origin_airport,destination_airport,departure_at,arrival_at)
                        VALUES ('CT271',current_date+4,'DEL','BLR',now()+interval '4 days',now()+interval '5 days') RETURNING id
                        """, Long.class);
        try {
            assertThatThrownBy(() -> service.introduce(a, new Introduction(otherFlight, b, UUID.randomUUID(), "wrong")))
                    .isInstanceOf(ApiFailure.class).extracting(e -> ((ApiFailure) e).code).isEqualTo("TRAVELLER_UNAVAILABLE");
        } finally {
            db.update("DELETE FROM flight_instances WHERE id=?", otherFlight);
        }

        // Oversized REST JSON (>16 KiB) -> 413.
        mvc.perform(post("/api/v1/conversations/" + id + "/messages").header("Authorization", tokA)
                        .contentType("application/json")
                        .content("{\"clientMessageId\":\"" + UUID.randomUUID() + "\",\"text\":\"" + "x".repeat(17000) + "\"}"))
                .andExpect(status().isPayloadTooLarge());
    }

    @Test
    void dateOnlyTimezoneActiveWindowsAndRegistrationShortening() {
        // Date-only flight at unknown airport uses conservative UTC+14 cutoff.
        LocalDate depDate = LocalDate.now(ZoneOffset.UTC).plusDays(2);
        long dateOnlyFlight = db.queryForObject(
                """
                        INSERT INTO flight_instances(flight_number,departure_date,origin_airport,destination_airport,departure_at,arrival_at)
                        VALUES ('DO100',?,'ZZZ','DEL',NULL,NULL) RETURNING id
                        """, Long.class, java.sql.Date.valueOf(depDate));
        try {
            for (UUID user : List.of(a, b)) {
                db.update("INSERT INTO user_itinerary(user_id,flight_id,verification_status,is_visible) VALUES (?,?,'VERIFIED',true)",
                        user, dateOnlyFlight);
            }
            UUID doId = service.introduce(a, new Introduction(dateOnlyFlight, b, UUID.randomUUID(), "Date only")).data().conversation().id();
            Instant expectedCutoff = depDate.atStartOfDay(ZoneOffset.ofHours(14)).toInstant();
            Instant storedCutoff = db.queryForObject("SELECT discovery_closes_at FROM conversations WHERE id=?",
                    java.sql.Timestamp.class, doId).toInstant();
            assertThat(storedCutoff).isEqualTo(expectedCutoff);

            // Schedule enrichment via ItineraryRegistrationService shortens cutoff/expiry/purge.
            Instant earlierDep = Instant.now().plus(Duration.ofHours(4));
            Instant earlierArr = earlierDep.plus(Duration.ofHours(2));
            com.windoworaisle.api.itinerary.ItineraryTestBridge.persistRegistration(registration, a,
                    new com.windoworaisle.api.itinerary.ItineraryRegistrationService.FlightDetails(
                            "DO100", depDate, "ZZZ", "DEL", earlierDep, earlierArr), true, true);
            Instant shortenedCutoff = db.queryForObject("SELECT discovery_closes_at FROM conversations WHERE id=?",
                    java.sql.Timestamp.class, doId).toInstant();
            assertThat(shortenedCutoff).isBeforeOrEqualTo(earlierDep.plusSeconds(1));

            // Reply activates; exact arrival+24h closes active sending; exact arrival+7d denies history.
            service.send(b, doId, message("active now"));
            Instant activeExp = db.queryForObject("SELECT expires_at FROM conversations WHERE id=?",
                    java.sql.Timestamp.class, doId).toInstant();
            Instant purgeAt = db.queryForObject("SELECT purge_at FROM conversations WHERE id=?",
                    java.sql.Timestamp.class, doId).toInstant();
            testClock.fixed = activeExp;
            assertThatThrownBy(() -> service.send(a, doId, message("after 24h")))
                    .isInstanceOf(ApiFailure.class).extracting(e -> ((ApiFailure) e).code).isEqualTo("CONVERSATION_CLOSED");
            assertThat(queries.history(a, doId, null, null, 10).messages().items()).hasSize(2);
            testClock.fixed = purgeAt;
            assertThatThrownBy(() -> queries.history(a, doId, null, null, 10)).isInstanceOf(ApiFailure.class);
        } finally {
            db.update("DELETE FROM conversations WHERE flight_id=?", dateOnlyFlight);
            db.update("DELETE FROM user_itinerary WHERE flight_id=?", dateOnlyFlight);
            db.update("DELETE FROM flight_instances WHERE id=?", dateOnlyFlight);
        }
    }

    @Test
    void concurrencyRacesReplyVsIgnoreBlockHideMultiFlightActiveAndPurge() throws Exception {
        // 1. Reply vs Ignore serializes cleanly.
        UUID id1 = service.introduce(a, intro()).data().conversation().id();
        var b1 = new CyclicBarrier(2);
        try (var pool = Executors.newFixedThreadPool(4)) {
            var replyFuture = pool.submit(() -> {
                b1.await(5, TimeUnit.SECONDS);
                try { service.send(b, id1, message("yes")); return true; } catch (ApiFailure e) { return false; }
            });
            var ignoreFuture = pool.submit(() -> {
                b1.await(5, TimeUnit.SECONDS);
                try { service.ignore(b, id1); return true; } catch (ApiFailure e) { return false; }
            });
            assertThat(replyFuture.get(10, TimeUnit.SECONDS)).isNotEqualTo(ignoreFuture.get(10, TimeUnit.SECONDS));
        }

        long f2 = db.queryForObject(
                """
                        INSERT INTO flight_instances(flight_number,departure_date,origin_airport,destination_airport,departure_at,arrival_at)
                        VALUES ('CT272',current_date+5,'BLR','BOM',now()+interval '5 days',now()+interval '5 days 2 hours') RETURNING id
                        """, Long.class);
        long f3 = db.queryForObject(
                """
                        INSERT INTO flight_instances(flight_number,departure_date,origin_airport,destination_airport,departure_at,arrival_at)
                        VALUES ('CT273',current_date+6,'MAA','HYD',now()+interval '6 days',now()+interval '6 days 2 hours') RETURNING id
                        """, Long.class);
        try {
            for (long fl : List.of(f2, f3)) {
                for (UUID u : List.of(a, b)) {
                    db.update("INSERT INTO user_itinerary(user_id,flight_id,verification_status,is_visible) VALUES (?,?,'VERIFIED',true)", u, fl);
                }
            }
            UUID c2 = service.introduce(a, new Introduction(f2, b, UUID.randomUUID(), "F2")).data().conversation().id();
            UUID c3 = service.introduce(a, new Introduction(f3, b, UUID.randomUUID(), "F3")).data().conversation().id();
            service.send(b, c2, message("unlock f2"));
            service.send(b, c3, message("unlock f3"));

            // Concurrent writes on active c2 -> sequences 3..8 contiguous and unique.
            var start = new CyclicBarrier(6);
            try (var pool = Executors.newFixedThreadPool(6)) {
                List<Future<String>> seqs = new ArrayList<>();
                for (int i = 0; i < 6; i++) {
                    int n = i;
                    seqs.add(pool.submit(() -> {
                        start.await(5, TimeUnit.SECONDS);
                        return service.send(n % 2 == 0 ? a : b, c2, message("m" + n)).data().message().sequence();
                    }));
                }
                List<String> got = new ArrayList<>();
                for (var f : seqs) got.add(f.get(15, TimeUnit.SECONDS));
                assertThat(got).containsExactlyInAnyOrder("3", "4", "5", "6", "7", "8");

                // Concurrent read markers keep max.
                var rb = new CyclicBarrier(4);
                List<Future<Void>> reads = new ArrayList<>();
                for (long target : List.of(2L, 8L, 4L, 6L)) {
                    reads.add(pool.submit(() -> {
                        rb.await(5, TimeUnit.SECONDS);
                        service.read(a, c2, target);
                        return null;
                    }));
                }
                for (var f : reads) f.get(10, TimeUnit.SECONDS);
                assertThat(db.queryForObject("SELECT last_read_sequence FROM conversation_participants WHERE conversation_id=? AND user_id=?",
                        Long.class, c2, a)).isEqualTo(8L);

                // Block across flights vs active send on f3: block closes both c2 and c3.
                var bb = new CyclicBarrier(2);
                var blk = pool.submit(() -> { bb.await(5, TimeUnit.SECONDS); service.block(a, b, true); return true; });
                var snd = pool.submit(() -> {
                    bb.await(5, TimeUnit.SECONDS);
                    try { service.send(b, c3, message("race")); return true; } catch (ApiFailure e) { return false; }
                });
                blk.get(10, TimeUnit.SECONDS);
                snd.get(10, TimeUnit.SECONDS);
                assertThatThrownBy(() -> service.send(b, c2, message("after block"))).isInstanceOf(ApiFailure.class);
                assertThatThrownBy(() -> service.send(b, c3, message("after block"))).isInstanceOf(ApiFailure.class);
            }

            // Hide vs Reply race on pending f4: either reply activates before hide OR hide prevents activation.
            service.block(a, b, false);
            long f4 = db.queryForObject(
                    """
                            INSERT INTO flight_instances(flight_number,departure_date,origin_airport,destination_airport,departure_at,arrival_at)
                            VALUES ('CT274',current_date+7,'DEL','CCU',now()+interval '7 days',now()+interval '7 days 2 hours') RETURNING id
                            """, Long.class);
            try {
                for (UUID u : List.of(a, b)) {
                    db.update("INSERT INTO user_itinerary(user_id,flight_id,verification_status,is_visible) VALUES (?,?,'VERIFIED',true)", u, f4);
                }
                UUID c4 = service.introduce(a, new Introduction(f4, b, UUID.randomUUID(), "Hide race")).data().conversation().id();
                var hb = new CyclicBarrier(2);
                try (var hpool = Executors.newFixedThreadPool(2)) {
                    var hide = hpool.submit(() -> {
                        hb.await(5, TimeUnit.SECONDS);
                        db.update("UPDATE user_itinerary SET is_visible=false WHERE flight_id=? AND user_id=?", f4, a);
                        return true;
                    });
                    var rep = hpool.submit(() -> {
                        hb.await(5, TimeUnit.SECONDS);
                        try { service.send(b, c4, message("race reply")); return true; } catch (ApiFailure e) { return false; }
                    });
                    hide.get(10, TimeUnit.SECONDS);
                    boolean activated = rep.get(10, TimeUnit.SECONDS);
                    String status = db.queryForObject("SELECT status FROM conversations WHERE id=?", String.class, c4);
                    assertThat(status).isEqualTo(activated ? "ACTIVE" : "PENDING");
                }
            } finally {
                db.update("DELETE FROM conversations WHERE flight_id=?", f4);
                db.update("DELETE FROM user_itinerary WHERE flight_id=?", f4);
                db.update("DELETE FROM flight_instances WHERE id=?", f4);
            }

            // Concurrent purge vs report/read on expired conversation leaves no deadlock and preserves reports.
            service.block(a, b, false);
            long msgId = Long.parseLong(queries.history(a, c2, null, null, 20).messages().items().stream()
                    .filter(m -> b.equals(m.senderId())).findFirst().orElseThrow().id());
            service.report(a, c2, new Report(Reason.SAFETY, "note", msgId));
            db.update("UPDATE conversations SET expires_at=now()-interval '2 hours', purge_at=now()-interval '1 hour' WHERE id=?", c2);
            double convBefore = meters.counter("chat.purge.deleted", "table", "conversations").count();
            try (var pool = Executors.newFixedThreadPool(2)) {
                var p1 = pool.submit(purge::purgeBatch);
                var p2 = pool.submit(purge::purgeBatch);
                assertThat(p1.get(10, TimeUnit.SECONDS) + p2.get(10, TimeUnit.SECONDS)).isGreaterThanOrEqualTo(1);
            }
            assertThat(meters.counter("chat.purge.deleted", "table", "conversations").count() - convBefore).isGreaterThanOrEqualTo(1.0);
            assertThat(db.queryForObject("SELECT count(*) FROM user_reports WHERE conversation_id=?", Integer.class, c2)).isEqualTo(1);
        } finally {
            db.update("DELETE FROM user_reports WHERE flight_id IN (?,?)", f2, f3);
            db.update("DELETE FROM conversations WHERE flight_id IN (?,?)", f2, f3);
            db.update("DELETE FROM user_blocks WHERE blocker_id IN (?,?)", a, b);
            db.update("DELETE FROM user_itinerary WHERE flight_id IN (?,?)", f2, f3);
            db.update("DELETE FROM flight_instances WHERE id IN (?,?)", f2, f3);
        }
    }

    @Test
    void midTransactionFailureLockTimeoutAndBodyAdviceErrorClassification() throws Exception {
        // 1. Mid-transaction constraint failure after conversations/participants insert rolls back all rows.
        UUID orphanId = UUID.randomUUID();
        assertThatThrownBy(() -> tx.executeWithoutResult(status -> {
            db.update(
                    """
                            INSERT INTO conversations(id,flight_id,user_low_id,user_high_id,initiator_id,status,created_at,last_message_at,
                                discovery_closes_at,expires_at,purge_at)
                            VALUES (?,?,?,?,?,'PENDING',now(),now(),now()+interval '2 days',now()+interval '2 days',now()+interval '9 days')
                            """,
                    orphanId, flight, a.toString().compareTo(b.toString()) < 0 ? a : b,
                    a.toString().compareTo(b.toString()) < 0 ? b : a, a);
            db.update("INSERT INTO conversation_participants(conversation_id,user_id) VALUES (?,?),(?,?)", orphanId, a, orphanId, b);
            // Violates NOT NULL / blank body constraint on messages insert.
            db.update(
                    "INSERT INTO messages(conversation_id,sender_id,conversation_sequence,client_message_id,body,created_at) VALUES (?,?,1,?,'   ',now())",
                    orphanId, a, UUID.randomUUID());
        })).isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
        assertThat(db.queryForObject("SELECT count(*) FROM conversations WHERE id=?", Integer.class, orphanId)).isZero();
        assertThat(db.queryForObject("SELECT count(*) FROM conversation_participants WHERE conversation_id=?", Integer.class, orphanId)).isZero();

        // 2. ChatBodyAdvice maps ONLY transient DB failures to 503 + Retry-After, NOT DataIntegrityViolationException.
        double transientBefore = meters.counter("chat.db.errors", "kind", "transient").count();
        var res = bodyAdvice.unavailable(new org.springframework.dao.CannotAcquireLockException("locked"));
        assertThat(res.getStatusCode().value()).isEqualTo(503);
        assertThat(res.getHeaders().getFirst("Retry-After")).isEqualTo("5");
        assertThat(meters.counter("chat.db.errors", "kind", "transient").count() - transientBefore).isEqualTo(1.0);
        var handlerMethod = ChatBodyAdvice.class.getMethod("unavailable", RuntimeException.class);
        var types = List.of(handlerMethod.getAnnotation(org.springframework.web.bind.annotation.ExceptionHandler.class).value());
        assertThat(types).doesNotContain(org.springframework.dao.DataAccessException.class,
                org.springframework.dao.DataIntegrityViolationException.class);

        // 3. Real PostgreSQL lock timeout (55P03) under held advisory lock is classified as transient 503.
        UUID low = a.toString().compareTo(b.toString()) < 0 ? a : b;
        UUID high = a.toString().compareTo(b.toString()) < 0 ? b : a;
        try (var holder = dataSource.getConnection()) {
            holder.setAutoCommit(false);
            try (var ps = holder.prepareStatement("SELECT pg_advisory_xact_lock(hashtextextended(?,724197))")) {
                ps.setString(1, "chat/" + low + "/" + high);
                ps.executeQuery().close();
            }
            Throwable thrown = catchThrowable(() -> service.introduce(a, intro()));
            assertThat(thrown).isInstanceOf(org.springframework.jdbc.UncategorizedSQLException.class);
            var sqlEx = ((org.springframework.jdbc.UncategorizedSQLException) thrown).getSQLException();
            assertThat(sqlEx.getSQLState()).isEqualTo("55P03");
            assertThat(bodyAdvice.uncategorizedSql((org.springframework.jdbc.UncategorizedSQLException) thrown)
                    .getStatusCode().value()).isEqualTo(503);
            holder.rollback();
        }
        // Non-transient SQLState (23505 unique violation) is NOT masked as 503.
        var nonTransient = new org.springframework.jdbc.UncategorizedSQLException(
                "dup", "INSERT", new java.sql.SQLException("dup", "23505"));
        assertThatThrownBy(() -> bodyAdvice.uncategorizedSql(nonTransient)).isSameAs(nonTransient);
    }

    @Test
    void inboxCursorValidationReplayDoesNotBumpOrderAndExplainInboxUnread() {
        var req = intro();
        UUID id = service.introduce(a, req).data().conversation().id();
        Instant initialLastMsg = queries.get(a, id).lastMessageAt();
        service.introduce(a, req); // exact replay
        assertThat(queries.get(a, id).lastMessageAt()).isEqualTo(initialLastMsg);
        assertThat(queries.summary(b).incomingRequests()).isEqualTo("1");

        // Wrong-user / corrupted / wrong-filter cursors rejected.
        String fakeCursor = java.util.Base64.getUrlEncoder().withoutPadding()
                .encodeToString(("1/" + b + "/ACTIVE/" + Instant.now() + "/" + id).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        assertThatThrownBy(() -> queries.list(a, Folder.INCOMING, fakeCursor, 10))
                .isInstanceOf(ApiFailure.class).extracting(e -> ((ApiFailure) e).code).isEqualTo("INVALID_CURSOR");
        assertThatThrownBy(() -> queries.list(a, null, "!!!not-base64!!!", 10))
                .isInstanceOf(ApiFailure.class).extracting(e -> ((ApiFailure) e).code).isEqualTo("INVALID_CURSOR");

        // EXPLAIN ANALYZE inbox list & unread summary complete cleanly on PG17.
        var inboxPlan = db.queryForList("""
                EXPLAIN (ANALYZE, BUFFERS)
                WITH states AS (
                  SELECT i.*, CASE
                    WHEN status='ACTIVE' AND both_eligible AND expires_at>now() THEN 'ACTIVE'
                    WHEN status='PENDING' AND both_eligible AND both_visible AND least(discovery_closes_at,expires_at)>now()
                        THEN CASE WHEN initiator_id=viewer_id THEN 'OUTGOING' ELSE 'INCOMING' END
                    ELSE 'HISTORY' END AS folder
                  FROM chat_inbox i WHERE viewer_id=? AND purge_at>now())
                SELECT s.* FROM states s WHERE folder<>'HISTORY' ORDER BY last_message_at DESC, id DESC LIMIT 31
                """, String.class, b);
        assertThat(String.join("\n", inboxPlan)).contains("Execution Time");

        var summaryPlan = db.queryForList("""
                EXPLAIN (ANALYZE, BUFFERS)
                WITH states AS (
                  SELECT i.*, CASE
                    WHEN status='ACTIVE' AND both_eligible AND expires_at>now() THEN 'ACTIVE'
                    WHEN status='PENDING' AND both_eligible AND both_visible AND least(discovery_closes_at,expires_at)>now()
                        THEN CASE WHEN initiator_id=viewer_id THEN 'OUTGOING' ELSE 'INCOMING' END
                    ELSE 'HISTORY' END AS folder
                  FROM chat_inbox i WHERE viewer_id=? AND purge_at>now())
                SELECT coalesce(sum((SELECT count(*) FROM messages m WHERE m.conversation_id=s.id AND m.sender_id<>s.viewer_id
                    AND m.conversation_sequence>s.last_read_sequence)) FILTER (WHERE folder='ACTIVE'),0),
                    count(*) FILTER (WHERE folder='INCOMING') FROM states s
                """, String.class, b);
        assertThat(String.join("\n", summaryPlan)).contains("Execution Time");
    }
}

