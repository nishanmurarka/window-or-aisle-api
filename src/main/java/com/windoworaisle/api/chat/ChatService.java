package com.windoworaisle.api.chat;

import static com.windoworaisle.api.chat.ChatTypes.*;
import com.windoworaisle.api.exception.ApiFailure;
import com.windoworaisle.api.itinerary.*;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@Transactional(timeout = 5)
public class ChatService {
    private final JdbcTemplate db;
    private final ChatSettings settings;
    private final Clock clock;
    private final TripEligibilityService eligibility;
    private final ChatQueries queries;
    private final ApplicationEventPublisher events;

    public ChatService(JdbcTemplate db, Clock clock, TripEligibilityService eligibility, ChatQueries queries,
            ApplicationEventPublisher events, ChatSettings settings) {
        this.settings = settings;
        this.db = db;
        this.clock = clock;
        this.eligibility = eligibility;
        this.queries = queries;
        this.events = events;
    }

    private record Pair(UUID low, UUID high) {
        static Pair of(UUID a, UUID b) {
            if (a.equals(b))
                throw ApiFailure.invalid("Choose another traveller.");
            return a.toString().compareTo(b.toString()) < 0 ? new Pair(a, b) : new Pair(b, a);
        }
    }

    private record Ref(UUID id, long flight, Pair pair, UUID initiator, String status, long sequence) {
    }

    private static final org.springframework.jdbc.core.RowMapper<Ref> REF = (r, i) -> new Ref(
            r.getObject("id", UUID.class), r.getLong("flight_id"),
            new Pair(r.getObject("user_low_id", UUID.class), r.getObject("user_high_id", UUID.class)),
            r.getObject("initiator_id", UUID.class), r.getString("status"), r.getLong("last_sequence"));

    private void lock(Pair pair) {
        db.query("SELECT set_config('lock_timeout', ?, true)", rs -> {
        }, settings.lockMillis() + "ms");
        db.query("SELECT set_config('statement_timeout', ?, true)", rs -> {
        }, settings.statementMillis() + "ms");
        db.query("SELECT pg_advisory_xact_lock(hashtextextended(?,724197))", rs -> {
        }, "chat/" + pair.low() + "/" + pair.high());
    }

    private static ApiFailure unavailable() {
        return ApiFailure.notFound("TRAVELLER_UNAVAILABLE", "Traveller unavailable.");
    }

    private static ApiFailure closed() {
        return ApiFailure.conflict("CONVERSATION_CLOSED", "Sending is unavailable.");
    }

    private ChatSchedule lockFlight(long flight, Pair pair) {
        var schedule = db
                .query("""
                        SELECT departure_date,departure_at,arrival_at,origin_airport FROM flight_instances WHERE id=? FOR SHARE
                        """,
                        (rs, i) -> {
                            var dep = rs.getTimestamp("departure_at");
                            var arr = rs.getTimestamp("arrival_at");
                            Instant departure = dep == null ? null : dep.toInstant();
                            var trip = eligibility.evaluate(rs.getDate("departure_date").toLocalDate(), departure,
                                    rs.getString("origin_airport"), ItineraryStatus.ACTIVE);
                            return settings.schedule(trip.discoveryClosesAt(), departure,
                                    arr == null ? null : arr.toInstant());
                        }, flight)
                .stream().findFirst().orElseThrow(ChatService::unavailable);
        db.query("SELECT id FROM user_itinerary WHERE flight_id=? AND user_id IN (?,?) ORDER BY user_id FOR SHARE",
                rs -> {
                }, flight, pair.low(), pair.high());
        db.query("SELECT id FROM user_profiles WHERE id IN (?,?) ORDER BY id FOR SHARE", rs -> {
        }, pair.low(), pair.high());
        return schedule;
    }

    private Ref owned(UUID user, UUID id) {
        return db.query("SELECT * FROM conversations WHERE id=? AND ? IN (user_low_id,user_high_id)", REF, id, user)
                .stream().findFirst().orElseThrow(ChatQueries::missing);
    }

    private Ref locked(UUID user, UUID id) {
        Ref initial = owned(user, id);
        lock(initial.pair());
        var schedule = lockFlight(initial.flight(), initial.pair());
        var ref = db.query("SELECT * FROM conversations WHERE id=? AND purge_at>? FOR UPDATE", REF, id, now())
                .stream().findFirst().orElseThrow(ChatQueries::missing);
        // Defend against earlier schedule corrections even if a writer bypassed enrichment.
        db.update(
                """
                        UPDATE conversations SET discovery_closes_at=least(discovery_closes_at,?),expires_at=least(expires_at,?),
                            purge_at=least(purge_at,?) WHERE id=? AND (discovery_closes_at>? OR expires_at>? OR purge_at>?)
                        """,
                Timestamp.from(schedule.cutoff()), Timestamp.from(schedule.expires()),
                Timestamp.from(schedule.purge()), id, Timestamp.from(schedule.cutoff()),
                Timestamp.from(schedule.expires()), Timestamp.from(schedule.purge()));
        if (!clock.instant().isBefore(schedule.purge()))
            throw ChatQueries.missing();
        return ref;
    }

    private Timestamp now() {
        return Timestamp.from(clock.instant());
    }

    private boolean blocked(Pair p) {
        return Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS(SELECT FROM user_blocks WHERE (blocker_id,blocked_id) IN ((?,?),(?,?)))
                """, Boolean.class, p.low(), p.high(), p.high(), p.low()));
    }

    private Result replay(Ref ref, UUID user, UUID key, String body, boolean intro) {
        var found = db.query("SELECT * FROM messages WHERE conversation_id=? AND sender_id=? AND client_message_id=?",
                ChatQueries::message, ref.id(), user, key);
        if (found.isEmpty())
            return null;
        Message m = found.getFirst();
        if (!body.equals(m.text()) || intro && !m.sequence().equals("1"))
            throw ApiFailure.conflict("IDEMPOTENCY_KEY_REUSED", "Choose a new clientMessageId.");
        return new Result(new Sent(queries.get(user, ref.id()), m), true);
    }

    public Result introduce(UUID user, Introduction req) {
        Pair pair = Pair.of(user, req.recipientUserId());
        String body = normalize(req.text(), settings.introLength());
        lock(pair);
        var schedule = lockFlight(req.flightId(), pair);
        var existing = db.query(
                "SELECT * FROM conversations WHERE flight_id=? AND user_low_id=? AND user_high_id=? FOR UPDATE", REF,
                req.flightId(), pair.low(), pair.high());
        if (!existing.isEmpty()) {
            Ref ref = existing.getFirst();
            Conversation detail = queries.get(user, ref.id());
            var result = replay(ref, user, req.clientMessageId(), body, true);
            if (result != null)
                return result;
            if (detail.effectiveStatus().equals("UNAVAILABLE"))
                throw unavailable();
            throw ApiFailure.conversationExists(ref.id());
        }
        if (blocked(pair))
            throw unavailable();
        var members = db.queryForList(
                """
                        SELECT user_id,is_visible FROM chat_members WHERE flight_id=? AND user_id IN (?,?) AND eligible AND itinerary_status='ACTIVE'
                        """,
                req.flightId(), pair.low(), pair.high());
        if (members.size() != 2)
            throw unavailable();
        for (var row : members) {
            if (user.equals(row.get("user_id")) && Boolean.FALSE.equals(row.get("is_visible")))
                throw ApiFailure.conflict("TRIP_VISIBILITY_REQUIRED",
                        "Enable trip visibility before sending an introduction.");
        }
        if (members.stream().anyMatch(r -> Boolean.FALSE.equals(r.get("is_visible"))))
            throw unavailable();
        Timestamp at = now();
        if (!at.toInstant().isBefore(schedule.cutoff()))
            throw ApiFailure.conflict("TRIP_DISCOVERY_CLOSED", "Flight discovery has closed.");
        UUID id = UUID.randomUUID();
        db.update(
                """
                        INSERT INTO conversations(id,flight_id,user_low_id,user_high_id,initiator_id,status,created_at,last_message_at,
                            discovery_closes_at,expires_at,purge_at) VALUES (?,?,?,?,?,'PENDING',?,?,?,?,?)
                        """,
                id, req.flightId(), pair.low(), pair.high(), user, at, at, Timestamp.from(schedule.cutoff()),
                Timestamp.from(schedule.expires()), Timestamp.from(schedule.purge()));
        db.update("INSERT INTO conversation_participants(conversation_id,user_id) VALUES (?,?),(?,?)", id, pair.low(),
                id, pair.high());
        return append(new Ref(id, req.flightId(), pair, user, "PENDING", 0), user, req.clientMessageId(), body, at,
                false);
    }

    public Result send(UUID user, UUID id, Send req) {
        String body = normalize(req.text(), settings.messageLength());
        var ref = locked(user, id);
        var detail = queries.get(user, id);
        var result = replay(ref, user, req.clientMessageId(), body, false);
        if (result != null)
            return result;
        if (!detail.canSend()) {
            if (detail.effectiveStatus().equals("PENDING"))
                throw ApiFailure.conflict("AWAITING_REPLY", "Wait for a reply.");
            throw closed();
        }
        Timestamp at = now();
        if (!at.toInstant().isBefore(detail.expiresAt()) || blocked(ref.pair()))
            throw closed();
        return append(ref, user, req.clientMessageId(), body, at, detail.canReply());
    }

    private Result append(Ref ref, UUID user, UUID key, String body, Timestamp at, boolean activate) {
        long seq = ref.sequence() + 1;
        db.update(
                """
                        UPDATE conversations SET last_sequence=?,last_message_at=?,status=CASE WHEN ? THEN 'ACTIVE' ELSE status END,
                          activated_at=CASE WHEN ? THEN ? ELSE activated_at END WHERE id=?
                        """,
                seq, at, activate, activate, at, ref.id());
        Message message = db.queryForObject(
                """
                        INSERT INTO messages(conversation_id,sender_id,conversation_sequence,client_message_id,body,created_at)
                        VALUES (?,?,?,?,?,?) RETURNING *
                        """,
                ChatQueries::message, ref.id(), user, seq, key, body, at);
        if (seq == 1)
            db.update(
                    "UPDATE conversation_participants SET last_read_sequence=1 WHERE conversation_id=? AND user_id=?",
                    ref.id(), user);
        events.publishEvent(new Changed(List.of(ref.pair().low(), ref.pair().high())));
        return new Result(new Sent(queries.get(user, ref.id()), message), false);
    }

    public void read(UUID user, UUID id, long through) {
        Ref ref = locked(user, id);
        if (through < 0 || through > ref.sequence())
            throw ApiFailure.invalid("Read marker exceeds message history.");
        int changed = db.update(
                """
                        UPDATE conversation_participants SET last_read_sequence=? WHERE conversation_id=? AND user_id=? AND last_read_sequence<?
                        """,
                through, id, user, through);
        if (changed > 0)
            events.publishEvent(new Changed(List.of(user)));
    }

    public void ignore(UUID user, UUID id) {
        Ref ref = locked(user, id);
        if (ref.initiator().equals(user))
            throw closed();
        if (ref.status().equals("IGNORED"))
            return;
        if (!queries.get(user, id).canReply())
            throw closed();
        db.update("UPDATE conversations SET status='IGNORED' WHERE id=?", id);
        events.publishEvent(new Changed(List.of(user)));
    }

    public void block(UUID user, UUID target, boolean add) {
        Pair p = Pair.of(user, target);
        lock(p);
        if (!add) {
            db.update("DELETE FROM user_blocks WHERE blocker_id=? AND blocked_id=?", user, target);
            return;
        }
        if (Boolean.TRUE.equals(
                db.queryForObject("SELECT EXISTS(SELECT FROM user_blocks WHERE blocker_id=? AND blocked_id=?)",
                        Boolean.class, user, target)))
            return;
        if (!hasBlockContext(user, target, p))
            throw unavailable();
        db.update("INSERT INTO user_blocks VALUES (?,?,?) ON CONFLICT DO NOTHING", user, target, now());
        db.update(
                "UPDATE conversations SET status='CLOSED' WHERE user_low_id=? AND user_high_id=? AND status IN ('ACTIVE','PENDING')",
                p.low(), p.high());
        events.publishEvent(new Changed(List.of(user)));
    }

    private boolean hasBlockContext(UUID user, UUID target, Pair pair) {
        if (Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS(SELECT FROM conversations WHERE user_low_id=? AND user_high_id=? AND purge_at>?)
                """, Boolean.class, pair.low(), pair.high(), now())))
            return true;
        // Group date-only flights by origin so each zone needs only its latest eligible day.
        var eligibilityByOrigin = db.query("""
                SELECT f.origin_airport,max(f.departure_at) AS scheduled,
                    max(f.departure_date) FILTER (WHERE f.departure_at IS NULL) AS date_only
                FROM chat_members a JOIN chat_members b USING(flight_id) JOIN flight_instances f ON f.id=a.flight_id
                WHERE a.user_id=? AND b.user_id=? AND a.eligible AND b.eligible AND b.is_visible
                  AND a.itinerary_status='ACTIVE' AND b.itinerary_status='ACTIVE'
                GROUP BY f.origin_airport
                """, (r, i) -> {
            var scheduled = r.getTimestamp("scheduled");
            if (scheduled != null && clock.instant().isBefore(scheduled.toInstant()))
                return true;
            var date = r.getDate("date_only");
            return date != null && eligibility
                    .evaluate(date.toLocalDate(), null, r.getString("origin_airport"), ItineraryStatus.ACTIVE)
                    .discoveryOpen();
        }, user, target);
        return eligibilityByOrigin.contains(true);
    }

    public Page<UUID> blocks(UUID user, UUID after, int limit) {
        pageSize(limit);
        var ids = db.queryForList("""
                SELECT blocked_id FROM user_blocks WHERE blocker_id=? AND (?::uuid IS NULL OR blocked_id>?)
                ORDER BY blocked_id LIMIT ?
                """, UUID.class, user, after, after, limit + 1);
        boolean more = ids.size() > limit;
        return new Page<>(ids.subList(0, Math.min(ids.size(), limit)), more,
                more ? ids.get(limit - 1).toString() : null);
    }

    public void report(UUID user, UUID id, Report request) {
        Ref ref = locked(user, id);
        UUID target = user.equals(ref.pair().low()) ? ref.pair().high() : ref.pair().low();
        String evidence = null;
        if (request.messageId() != null)
            evidence = db.queryForList("""
                    SELECT body FROM messages WHERE conversation_id=? AND sender_id=? AND id=?
                    """, String.class, id, target, request.messageId()).stream().findFirst()
                    .orElseThrow(() -> ApiFailure.invalid("Invalid selected message."));
        String description = request.description() == null ? null : normalize(request.description(), 500);
        Instant at = clock.instant();
        db.update(
                """
                        INSERT INTO user_reports(id,reporter_id,reported_user_id,flight_id,conversation_id,reason,description,message_id,evidence,created_at,purge_at)
                        VALUES (?,?,?,?,?,?,?,?,?,?,?)
                        """,
                UUID.randomUUID(), user, target, ref.flight(), id, request.reason().name(), description,
                request.messageId(), evidence, Timestamp.from(at),
                Timestamp.from(at.plus(Duration.ofDays(settings.reportDays()))));
    }
}
