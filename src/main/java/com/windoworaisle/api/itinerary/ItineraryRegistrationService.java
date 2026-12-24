package com.windoworaisle.api.itinerary;

import com.windoworaisle.api.exception.ApiFailure;
import com.windoworaisle.api.profile.service.UserProfileService;
import java.sql.Date;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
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

    public record RegistrationOutcome(ItineraryResponse response, boolean created, boolean becameVisible) {}
    private record ExistingRow(VerificationStatus verificationStatus, ItineraryStatus itineraryStatus, boolean visible) {}

    private static final String INSERT_FLIGHT_SQL = """
            INSERT INTO flight_instances (
                flight_number, departure_date, origin_airport, destination_airport, departure_at, arrival_at
            )
            VALUES (?, ?, ?, ?, ?, ?)
            ON CONFLICT (flight_number, departure_date, origin_airport, destination_airport) DO NOTHING
            RETURNING id
            """;

    private static final String SELECT_FLIGHT_ID_SQL = """
            SELECT id FROM flight_instances
            WHERE flight_number = ?
              AND departure_date = ?
              AND origin_airport = ?
              AND destination_airport = ?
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

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final UserProfileService profiles;
    private final TravellerDiscoveryService discovery;

    public ItineraryRegistrationService(
            JdbcTemplate jdbc,
            PlatformTransactionManager transactionManager,
            UserProfileService profiles,
            TravellerDiscoveryService discovery) {
        this.jdbc = jdbc;
        this.transactions = new TransactionTemplate(transactionManager);
        this.transactions.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.profiles = profiles;
        this.discovery = discovery;
    }

    /**
     * Lists all itineraries owned by the authenticated user (including ACTIVE, COMPLETED, and CANCELLED).
     */
    @Transactional(readOnly = true)
    public List<ItineraryResponse> listForUser(UUID userId) {
        profiles.current(userId);
        return jdbc.query(SELECT_USER_ITINERARIES_SQL, (rs, rowNum) -> mapItineraryRow(rs, true), userId);
    }

    /**
     * Public unverified registration path (POST /api/v1/itineraries).
     * Always creates hidden UNVERIFIED itineraries regardless of client-supplied visibility.
     */
    public RegistrationOutcome register(UUID userId, RegisterItineraryRequest request) {
        var current = profiles.current(userId);
        if (!current.profileCompleted()) {
            throw ApiFailure.incomplete(current.missingFields());
        }
        if (request.originAirport().equals(request.destinationAirport())) {
            throw ApiFailure.invalid("originAirport and destinationAirport must be distinct.");
        }
        FlightDetails flight = new FlightDetails(
                request.flightNumber(),
                request.departureDate(),
                request.originAirport(),
                request.destinationAirport(),
                null,
                null);
        return persistRegistration(userId, flight, false, false);
    }

    /**
     * Internal server-controlled registration path invoked after barcode verification.
     * Caller must derive {@code documentMatched} server-side outside any DB transaction.
     */
    RegistrationOutcome registerWithVerification(
            UUID userId,
            RegisterItineraryRequest request,
            boolean documentMatched,
            boolean requestedVisible) {
        FlightDetails flight = new FlightDetails(
                request.flightNumber(),
                request.departureDate(),
                request.originAirport(),
                request.destinationAirport(),
                null,
                null);
        boolean effectiveVisible = documentMatched && requestedVisible;
        return persistRegistration(userId, flight, documentMatched, effectiveVisible);
    }

    RegistrationOutcome persistRegistration(UUID userId, FlightDetails flight, boolean documentMatched, boolean visible) {
        RegistrationOutcome outcome = transactions.execute(status -> {
            long flightId = upsertFlightAndResolveId(flight);
            String initialStatus = documentMatched
                    ? VerificationStatus.DOCUMENT_MATCHED.name()
                    : VerificationStatus.UNVERIFIED.name();
            String initialMethod = documentMatched ? VerificationMethod.BARCODE.name() : null;
            Timestamp initialVerifiedAt = documentMatched ? Timestamp.from(Instant.now()) : null;

            List<Long> inserted = jdbc.query(
                    INSERT_ITINERARY_SQL,
                    (rs, rowNum) -> rs.getLong(1),
                    userId,
                    flightId,
                    initialStatus,
                    initialMethod,
                    documentMatched && visible,
                    initialVerifiedAt);
            boolean created = !inserted.isEmpty();
            boolean becameVisible = false;

            if (!created) {
                ExistingRow existing = jdbc.queryForObject(
                        LOCK_EXISTING_ITINERARY_SQL,
                        (rs, rowNum) -> new ExistingRow(
                                VerificationStatus.valueOf(rs.getString("verification_status")),
                                ItineraryStatus.valueOf(rs.getString("itinerary_status")),
                                rs.getBoolean("is_visible")),
                        userId,
                        flightId);
                if (existing != null && existing.itineraryStatus() == ItineraryStatus.CANCELLED) {
                    throw ApiFailure.conflict(
                            "ITINERARY_CANCELLED",
                            "This flight registration was previously cancelled and cannot be silently reactivated.");
                }
                if (existing != null
                        && existing.itineraryStatus() == ItineraryStatus.ACTIVE
                        && documentMatched
                        && isPromotable(existing.verificationStatus())) {
                    int updated = jdbc.update(PROMOTE_ITINERARY_SQL, visible, userId, flightId);
                    if (updated > 0 && visible && !existing.visible()) {
                        becameVisible = true;
                    }
                }
            } else {
                becameVisible = documentMatched && visible;
            }

            ItineraryResponse response = loadItinerary(userId, flightId, !created);
            return new RegistrationOutcome(response, created, becameVisible);
        });
        // Evict only after the registration/promotion transaction has committed.
        if (outcome != null && outcome.becameVisible()) {
            discovery.evictFlight(
                    flight.flightNumber(),
                    flight.departureDate(),
                    flight.originAirport(),
                    flight.destinationAirport());
        }
        return outcome;
    }

    private static boolean isPromotable(VerificationStatus status) {
        return status == VerificationStatus.UNVERIFIED
                || status == VerificationStatus.PENDING
                || status == VerificationStatus.REJECTED;
    }

    private long upsertFlightAndResolveId(FlightDetails flight) {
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
            return inserted.getFirst();
        }
        return jdbc.queryForObject(
                SELECT_FLIGHT_ID_SQL,
                Long.class,
                flight.flightNumber(),
                Date.valueOf(flight.departureDate()),
                flight.originAirport(),
                flight.destinationAirport());
    }

    private ItineraryResponse loadItinerary(UUID userId, long flightId, boolean alreadyRegistered) {
        return jdbc.queryForObject(
                SELECT_ITINERARY_RESPONSE_SQL,
                (rs, rowNum) -> mapItineraryRow(rs, alreadyRegistered),
                userId,
                flightId);
    }

    private static ItineraryResponse mapItineraryRow(ResultSet rs, boolean alreadyRegistered) throws SQLException {
        Timestamp departure = rs.getTimestamp("departure_at");
        Timestamp arrival = rs.getTimestamp("arrival_at");
        Timestamp verifiedAt = rs.getTimestamp("verified_at");
        String methodRaw = rs.getString("verification_method");
        return new ItineraryResponse(
                rs.getLong("id"),
                rs.getLong("flight_id"),
                rs.getString("flight_number"),
                rs.getDate("departure_date").toLocalDate(),
                rs.getString("origin_airport"),
                rs.getString("destination_airport"),
                departure == null ? null : departure.toInstant(),
                arrival == null ? null : arrival.toInstant(),
                VerificationStatus.valueOf(rs.getString("verification_status")),
                methodRaw == null ? null : VerificationMethod.valueOf(methodRaw),
                ItineraryStatus.valueOf(rs.getString("itinerary_status")),
                rs.getBoolean("is_visible"),
                verifiedAt == null ? null : verifiedAt.toInstant(),
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant(),
                alreadyRegistered);
    }
}
