package com.windoworaisle.api.itinerary;

import com.windoworaisle.api.exception.ApiFailure;
import com.windoworaisle.api.profile.service.UserProfileService;
import java.sql.Array;
import java.sql.Connection;
import java.sql.Date;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class ItineraryRegistrationService {
    public record FlightDetails(
            String flightNumber,
            LocalDate departureDate,
            String originAirport,
            String destinationAirport,
            Instant departureAt,
            Instant arrivalAt) {}

    public record RegistrationOutcome(ItineraryResponse response, boolean created, boolean evictCache) {}
    private record ExistingRow(VerificationStatus verificationStatus, ItineraryStatus itineraryStatus, boolean visible) {}
    private record FlightRowMeta(long flightId, Instant departureAt, Instant arrivalAt, long discoveryRevision) {}
    private record RawItineraryRow(
            long id,
            long flightId,
            String flightNumber,
            LocalDate departureDate,
            String originAirport,
            String destinationAirport,
            Instant departureAt,
            Instant arrivalAt,
            long discoveryRevision,
            VerificationStatus verificationStatus,
            VerificationMethod verificationMethod,
            ItineraryStatus itineraryStatus,
            boolean isVisible,
            Instant verifiedAt,
            Instant createdAt,
            Instant updatedAt,
            boolean alreadyRegistered) {}

    private static final String INSERT_FLIGHT_SQL = """
            INSERT INTO flight_instances (
                flight_number, departure_date, origin_airport, destination_airport, departure_at, arrival_at, discovery_revision
            )
            VALUES (?, ?, ?, ?, ?, ?, 0)
            ON CONFLICT (flight_number, departure_date, origin_airport, destination_airport) DO NOTHING
            RETURNING id
            """;

    private static final String LOCK_FLIGHT_SQL = """
            SELECT id, departure_at, arrival_at, discovery_revision
            FROM flight_instances
            WHERE flight_number = ?
              AND departure_date = ?
              AND origin_airport = ?
              AND destination_airport = ?
            FOR UPDATE
            """;

    private static final String SELECT_FLIGHT_TIMESTAMPS_SQL = """
            SELECT departure_at, arrival_at
            FROM flight_instances
            WHERE flight_number = ?
              AND departure_date = ?
              AND origin_airport = ?
              AND destination_airport = ?
            """;

    private static final String ENRICH_FLIGHT_TIMESTAMPS_SQL = """
            UPDATE flight_instances
            SET departure_at = COALESCE(departure_at, ?::timestamptz),
                arrival_at = COALESCE(arrival_at, ?::timestamptz),
                discovery_revision = discovery_revision + 1,
                updated_at = now()
            WHERE id = ?
              AND (
                  (departure_at IS NULL AND ?::timestamptz IS NOT NULL)
                  OR (arrival_at IS NULL AND ?::timestamptz IS NOT NULL)
              )
            """;

    private static final String BUMP_FLIGHT_REVISION_SQL = """
            UPDATE flight_instances
            SET discovery_revision = discovery_revision + 1,
                updated_at = now()
            WHERE id = ?
            """;

    private static final String INSERT_ITINERARY_SQL = """
            INSERT INTO user_itinerary (
                user_id, flight_id, verification_status, verification_method, itinerary_status, is_visible, verified_at
            )
            VALUES (?, ?, ?, ?, 'ACTIVE', ?, ?)
            ON CONFLICT (user_id, flight_id) DO NOTHING
            RETURNING id
            """;

    private static final String LOCK_EXISTING_ITINERARY_SQL = """
            SELECT verification_status, itinerary_status, is_visible
            FROM user_itinerary
            WHERE user_id = ? AND flight_id = ?
            FOR UPDATE
            """;

    private static final String PROMOTE_ITINERARY_SQL = """
            UPDATE user_itinerary
            SET verification_status = 'DOCUMENT_MATCHED',
                verification_method = 'BARCODE',
                verified_at = now(),
                is_visible = CASE WHEN ? THEN TRUE ELSE is_visible END,
                updated_at = now()
            WHERE user_id = ?
              AND flight_id = ?
              AND itinerary_status = 'ACTIVE'
              AND verification_status IN ('UNVERIFIED', 'PENDING', 'REJECTED')
            """;

    private static final String BASE_ITINERARY_SELECT_SQL = """
            SELECT i.id,
                   f.id AS flight_id,
                   f.flight_number,
                   f.departure_date,
                   f.origin_airport,
                   f.destination_airport,
                   f.departure_at,
                   f.arrival_at,
                   f.discovery_revision,
                   i.verification_status,
                   i.verification_method,
                   i.itinerary_status,
                   i.is_visible,
                   i.verified_at,
                   i.created_at,
                   i.updated_at
            FROM user_itinerary i
            JOIN flight_instances f ON f.id = i.flight_id
            """;

    private static final String SELECT_ITINERARY_RESPONSE_SQL = BASE_ITINERARY_SELECT_SQL + """
            WHERE i.user_id = ? AND i.flight_id = ?
            """;

    private static final String SELECT_USER_ITINERARIES_SQL = BASE_ITINERARY_SELECT_SQL + """
            WHERE i.user_id = ?
            ORDER BY f.departure_date DESC, f.departure_at DESC NULLS LAST, i.id DESC
            """;

    private static final String COUNT_VISIBLE_BY_FLIGHTS_SQL = """
            SELECT i.flight_id, COUNT(*)::int AS cnt
            FROM user_itinerary i
            WHERE i.flight_id = ANY(?)
              AND i.itinerary_status = 'ACTIVE'
              AND i.is_visible = TRUE
              AND i.verification_status IN ('DOCUMENT_MATCHED', 'VERIFIED')
              AND i.user_id <> ?
            GROUP BY i.flight_id
            """;

    private final com.windoworaisle.api.chat.ChatSettings chatSettings;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final UserProfileService profiles;
    private final FlightScheduleResolver scheduleResolver;
    private final TripEligibilityService eligibilityService;
    private final DiscoveryCacheManager caches;
    private final ApplicationEventPublisher events;

    public ItineraryRegistrationService(
            JdbcTemplate jdbc,
            PlatformTransactionManager transactionManager,
            UserProfileService profiles,
            FlightScheduleResolver scheduleResolver,
            TripEligibilityService eligibilityService,
            DiscoveryCacheManager caches,
            ApplicationEventPublisher events, com.windoworaisle.api.chat.ChatSettings chatSettings) {
        this.chatSettings = chatSettings;
        this.jdbc = jdbc;
        this.transactions = new TransactionTemplate(transactionManager);
        this.transactions.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.profiles = profiles;
        this.scheduleResolver = scheduleResolver;
        this.eligibilityService = eligibilityService;
        this.caches = caches;
        this.events = events;
    }

    /**
     * Lists all itineraries owned by the authenticated user (including ACTIVE, COMPLETED, and CANCELLED),
     * enriched with intentions, cutoff metadata, and batched visible traveller counts.
     */
    @Transactional(readOnly = true)
    public List<ItineraryResponse> listForUser(UUID userId) {
        profiles.current(userId);
        List<RawItineraryRow> rows = jdbc.query(
                SELECT_USER_ITINERARIES_SQL, (rs, rowNum) -> mapRawRow(rs, true), userId);
        return enrichItineraries(userId, rows);
    }

    /**
     * Public unverified registration path (POST /api/v1/itineraries).
     * Resolves schedule best-effort outside any transaction; always creates hidden UNVERIFIED itineraries.
     */
    public RegistrationOutcome register(UUID userId, RegisterItineraryRequest request) {
        var current = profiles.current(userId);
        if (!current.profileCompleted()) {
            throw ApiFailure.incomplete(current.missingFields());
        }
        if (request.originAirport().equals(request.destinationAirport())) {
            throw ApiFailure.invalid("originAirport and destinationAirport must be distinct.");
        }
        FlightScheduleResolver.ResolvedSchedule resolved = resolveScheduleIfMissing(request);
        FlightDetails flight = new FlightDetails(
                request.flightNumber(),
                request.departureDate(),
                request.originAirport(),
                request.destinationAirport(),
                resolved == null ? null : resolved.departureAt(),
                resolved == null ? null : resolved.arrivalAt());
        return persistRegistration(userId, flight, false, false);
    }

    /**
     * Internal server-controlled registration path invoked after barcode verification.
     * Caller must perform barcode scanning and schedule resolution outside any DB transaction.
     */
    RegistrationOutcome registerWithVerification(
            UUID userId,
            RegisterItineraryRequest request,
            FlightScheduleResolver.ResolvedSchedule resolvedSchedule,
            boolean documentMatched,
            boolean requestedVisible) {
        FlightDetails flight = new FlightDetails(
                request.flightNumber(),
                request.departureDate(),
                request.originAirport(),
                request.destinationAirport(),
                resolvedSchedule == null ? null : resolvedSchedule.departureAt(),
                resolvedSchedule == null ? null : resolvedSchedule.arrivalAt());
        boolean effectiveVisible = documentMatched && requestedVisible;
        return persistRegistration(userId, flight, documentMatched, effectiveVisible);
    }

    RegistrationOutcome registerWithVerification(
            UUID userId,
            RegisterItineraryRequest request,
            boolean documentMatched,
            boolean requestedVisible) {
        return registerWithVerification(userId, request, null, documentMatched, requestedVisible);
    }

    FlightScheduleResolver.ResolvedSchedule resolveScheduleIfMissing(RegisterItineraryRequest request) {
        List<FlightRowMeta> existing = jdbc.query(
                SELECT_FLIGHT_TIMESTAMPS_SQL,
                (rs, rowNum) -> {
                    Timestamp dep = rs.getTimestamp("departure_at");
                    Timestamp arr = rs.getTimestamp("arrival_at");
                    return new FlightRowMeta(0L, dep == null ? null : dep.toInstant(), arr == null ? null : arr.toInstant(), 0L);
                },
                request.flightNumber(),
                Date.valueOf(request.departureDate()),
                request.originAirport(),
                request.destinationAirport());
        if (!existing.isEmpty() && existing.getFirst().departureAt() != null && existing.getFirst().arrivalAt() != null) {
            return new FlightScheduleResolver.ResolvedSchedule(
                    existing.getFirst().departureAt(), existing.getFirst().arrivalAt());
        }
        Optional<FlightScheduleResolver.ResolvedSchedule> resolved = scheduleResolver.resolve(
                request.flightNumber(),
                request.departureDate(),
                request.originAirport(),
                request.destinationAirport());
        return resolved.orElse(null);
    }

    RegistrationOutcome persistRegistration(UUID userId, FlightDetails flight, boolean documentMatched, boolean visible) {
        return transactions.execute(status -> {
            FlightRowMeta flightMeta = upsertFlightAndLock(flight);
            boolean scheduleEnriched = enrichTimestampsIfMissing(flightMeta, flight);
            Instant effectiveDepartureAt = flightMeta.departureAt() != null
                    ? flightMeta.departureAt()
                    : flight.departureAt();

            // Enforce cutoff server-side even on verification retries or inserts: never make a closed flight visible.
            var eligibility = eligibilityService.evaluate(
                    flight.departureDate(), effectiveDepartureAt, flight.originAirport(), ItineraryStatus.ACTIVE);
            if (scheduleEnriched) {
                Instant arrival = flightMeta.arrivalAt() == null ? flight.arrivalAt() : flightMeta.arrivalAt();
                chatSettings.schedule(eligibility.discoveryClosesAt(), effectiveDepartureAt, arrival)
                        .shorten(jdbc, flightMeta.flightId());
                events.publishEvent(com.windoworaisle.api.chat.ChatInvalidationEvent
                        .flightScheduleChanged(flightMeta.flightId()));
            }
            boolean effectiveVisible = documentMatched && visible && eligibility.discoveryOpen();

            String initialStatus = documentMatched
                    ? VerificationStatus.DOCUMENT_MATCHED.name()
                    : VerificationStatus.UNVERIFIED.name();
            String initialMethod = documentMatched ? VerificationMethod.BARCODE.name() : null;
            Timestamp initialVerifiedAt = documentMatched ? Timestamp.from(eligibilityService.now()) : null;

            List<Long> inserted = jdbc.query(
                    INSERT_ITINERARY_SQL,
                    (rs, rowNum) -> rs.getLong(1),
                    userId,
                    flightMeta.flightId(),
                    initialStatus,
                    initialMethod,
                    effectiveVisible,
                    initialVerifiedAt);
            boolean created = !inserted.isEmpty();
            boolean membershipChanged = created && (documentMatched || effectiveVisible);

            if (!created) {
                ExistingRow existing = jdbc.queryForObject(
                        LOCK_EXISTING_ITINERARY_SQL,
                        (rs, rowNum) -> new ExistingRow(
                                VerificationStatus.valueOf(rs.getString("verification_status")),
                                ItineraryStatus.valueOf(rs.getString("itinerary_status")),
                                rs.getBoolean("is_visible")),
                        userId,
                        flightMeta.flightId());
                if (existing != null && existing.itineraryStatus() == ItineraryStatus.CANCELLED) {
                    throw ApiFailure.conflict(
                            "ITINERARY_CANCELLED",
                            "This flight registration was previously cancelled and cannot be silently reactivated.");
                }
                if (existing != null
                        && existing.itineraryStatus() == ItineraryStatus.ACTIVE
                        && documentMatched
                        && isPromotable(existing.verificationStatus())) {
                    int updated = jdbc.update(PROMOTE_ITINERARY_SQL, effectiveVisible, userId, flightMeta.flightId());
                    if (updated > 0) {
                        membershipChanged = true;
                    }
                }
            }

            if (membershipChanged && !scheduleEnriched) {
                jdbc.update(BUMP_FLIGHT_REVISION_SQL, flightMeta.flightId());
            }
            boolean evictCache = membershipChanged || scheduleEnriched;
            if (evictCache) {
                // Publish after-commit event so rolled-back transactions never evict caches.
                events.publishEvent(new FlightDiscoveryInvalidationEvent(flightMeta.flightId()));
            }
            if (membershipChanged) {
                events.publishEvent(com.windoworaisle.api.chat.ChatInvalidationEvent
                        .itineraryChanged(flightMeta.flightId(), userId));
            }

            RawItineraryRow raw = jdbc.queryForObject(
                    SELECT_ITINERARY_RESPONSE_SQL,
                    (rs, rowNum) -> mapRawRow(rs, !created),
                    userId,
                    flightMeta.flightId());
            ItineraryResponse response = enrichItineraries(userId, List.of(raw)).getFirst();
            return new RegistrationOutcome(response, created, evictCache);
        });
    }

    List<ItineraryResponse> enrichItineraries(UUID userId, List<RawItineraryRow> rows) {
        if (rows.isEmpty()) {
            return List.of();
        }
        List<Long> itineraryIds = rows.stream().map(RawItineraryRow::id).toList();
        Map<Long, List<TravelIntention>> intentionsByItinerary = caches.loadIntentionsByItineraryIds(itineraryIds);

        Map<Long, TripEligibilityService.TripEligibility> eligibilityByItinerary = new HashMap<>(rows.size() * 2);
        Map<Long, Long> openFlightRevisions = new LinkedHashMap<>();
        for (RawItineraryRow row : rows) {
            var eligibility = eligibilityService.evaluate(
                    row.departureDate(), row.departureAt(), row.originAirport(), row.itineraryStatus());
            eligibilityByItinerary.put(row.id(), eligibility);
            if (eligibility.discoveryOpen()) {
                openFlightRevisions.put(row.flightId(), row.discoveryRevision());
            }
        }

        Map<Long, Integer> countsByFlight = new HashMap<>();
        List<Long> missedFlightIds = new ArrayList<>();
        for (var entry : openFlightRevisions.entrySet()) {
            long flightId = entry.getKey();
            long revision = entry.getValue();
            var cached = caches.getCachedSnapshotIfFresh(flightId, revision);
            if (cached.isPresent()) {
                int count = 0;
                for (var candidate : cached.get().candidates()) {
                    if (!userId.equals(candidate.userId())) {
                        count++;
                    }
                }
                countsByFlight.put(flightId, count);
            } else {
                missedFlightIds.add(flightId);
            }
        }

        if (!missedFlightIds.isEmpty()) {
            Long[] idArray = missedFlightIds.toArray(Long[]::new);
            jdbc.query(
                    (Connection con) -> {
                        Array sqlIds = con.createArrayOf("bigint", idArray);
                        var ps = con.prepareStatement(COUNT_VISIBLE_BY_FLIGHTS_SQL);
                        ps.setArray(1, sqlIds);
                        ps.setObject(2, userId);
                        return ps;
                    },
                    (java.sql.ResultSet rs) -> {
                        countsByFlight.put(rs.getLong("flight_id"), rs.getInt("cnt"));
                    });
        }

        List<ItineraryResponse> enriched = new ArrayList<>(rows.size());
        for (RawItineraryRow row : rows) {
            var eligibility = eligibilityByItinerary.get(row.id());
            int visibleCount = eligibility.discoveryOpen()
                    ? countsByFlight.getOrDefault(row.flightId(), 0)
                    : 0;
            enriched.add(new ItineraryResponse(
                    row.id(),
                    row.flightId(),
                    row.flightNumber(),
                    row.departureDate(),
                    row.originAirport(),
                    row.destinationAirport(),
                    row.departureAt(),
                    row.arrivalAt(),
                    row.verificationStatus(),
                    row.verificationMethod(),
                    row.itineraryStatus(),
                    row.isVisible(),
                    row.verifiedAt(),
                    row.createdAt(),
                    row.updatedAt(),
                    row.alreadyRegistered(),
                    TravelIntention.canonicalize(intentionsByItinerary.getOrDefault(row.id(), List.of())),
                    eligibility.discoveryClosesAt(),
                    eligibility.cutoffBasis(),
                    eligibility.discoveryOpen(),
                    visibleCount));
        }
        return enriched;
    }

    private FlightRowMeta upsertFlightAndLock(FlightDetails flight) {
        List<Long> inserted = jdbc.query(
                INSERT_FLIGHT_SQL,
                (rs, rowNum) -> rs.getLong(1),
                flight.flightNumber(),
                Date.valueOf(flight.departureDate()),
                flight.originAirport(),
                flight.destinationAirport(),
                flight.departureAt() == null ? null : Timestamp.from(flight.departureAt()),
                flight.arrivalAt() == null ? null : Timestamp.from(flight.arrivalAt()));
        if (!inserted.isEmpty()) {
            return new FlightRowMeta(inserted.getFirst(), flight.departureAt(), flight.arrivalAt(), 0L);
        }
        return jdbc.queryForObject(
                LOCK_FLIGHT_SQL,
                (rs, rowNum) -> {
                    Timestamp dep = rs.getTimestamp("departure_at");
                    Timestamp arr = rs.getTimestamp("arrival_at");
                    return new FlightRowMeta(
                            rs.getLong("id"),
                            dep == null ? null : dep.toInstant(),
                            arr == null ? null : arr.toInstant(),
                            rs.getLong("discovery_revision"));
                },
                flight.flightNumber(),
                Date.valueOf(flight.departureDate()),
                flight.originAirport(),
                flight.destinationAirport());
    }

    private boolean enrichTimestampsIfMissing(FlightRowMeta meta, FlightDetails incoming) {
        Timestamp dep = incoming.departureAt() == null ? null : Timestamp.from(incoming.departureAt());
        Timestamp arr = incoming.arrivalAt() == null ? null : Timestamp.from(incoming.arrivalAt());
        if (dep == null && arr == null) {
            return false;
        }
        boolean canEnrichDep = meta.departureAt() == null && dep != null;
        boolean canEnrichArr = meta.arrivalAt() == null && arr != null;
        if (!canEnrichDep && !canEnrichArr) {
            return false;
        }
        int updated = jdbc.update(ENRICH_FLIGHT_TIMESTAMPS_SQL, dep, arr, meta.flightId(), dep, arr);
        return updated > 0;
    }

    private static boolean isPromotable(VerificationStatus status) {
        return status == VerificationStatus.UNVERIFIED
                || status == VerificationStatus.PENDING
                || status == VerificationStatus.REJECTED;
    }

    private static RawItineraryRow mapRawRow(ResultSet rs, boolean alreadyRegistered) throws SQLException {
        Timestamp departure = rs.getTimestamp("departure_at");
        Timestamp arrival = rs.getTimestamp("arrival_at");
        Timestamp verifiedAt = rs.getTimestamp("verified_at");
        String methodRaw = rs.getString("verification_method");
        return new RawItineraryRow(
                rs.getLong("id"),
                rs.getLong("flight_id"),
                rs.getString("flight_number"),
                rs.getDate("departure_date").toLocalDate(),
                rs.getString("origin_airport"),
                rs.getString("destination_airport"),
                departure == null ? null : departure.toInstant(),
                arrival == null ? null : arrival.toInstant(),
                rs.getLong("discovery_revision"),
                VerificationStatus.valueOf(rs.getString("verification_status")),
                methodRaw == null ? null : VerificationMethod.valueOf(methodRaw),
                ItineraryStatus.valueOf(rs.getString("itinerary_status")),
                rs.getBoolean("is_visible"),
                verifiedAt == null ? null : verifiedAt.toInstant(),
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant(),
                alreadyRegistered);
    }

    ItineraryResponse loadSingleForUser(UUID userId, long itineraryId) {
        RawItineraryRow raw = jdbc.queryForObject(
                BASE_ITINERARY_SELECT_SQL + " WHERE i.id = ? AND i.user_id = ?",
                (rs, rowNum) -> mapRawRow(rs, true),
                itineraryId,
                userId);
        return enrichItineraries(userId, List.of(raw)).getFirst();
    }
}
