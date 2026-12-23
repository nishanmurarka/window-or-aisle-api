package com.windoworaisle.api.itinerary;

import com.windoworaisle.api.exception.ApiFailure;
import com.windoworaisle.api.profile.service.UserProfileService;
import java.sql.Date;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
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

    public record RegistrationOutcome(ItineraryResponse response, boolean created) {}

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
            INSERT INTO user_itinerary (user_id, flight_id, verification_status, itinerary_status, is_visible)
            VALUES (?, ?, 'UNVERIFIED', 'ACTIVE', ?)
            ON CONFLICT (user_id, flight_id) DO NOTHING
            RETURNING id
            """;

    private static final String SELECT_ITINERARY_RESPONSE_SQL = """
            SELECT i.id,
                   f.id AS flight_id,
                   f.flight_number,
                   f.departure_date,
                   f.origin_airport,
                   f.destination_airport,
                   f.departure_at,
                   f.arrival_at,
                   i.verification_status,
                   i.itinerary_status,
                   i.is_visible,
                   i.verified_at,
                   i.created_at,
                   i.updated_at
            FROM user_itinerary i
            JOIN flight_instances f ON f.id = i.flight_id
            WHERE i.user_id = ? AND i.flight_id = ?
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
        boolean visible = Boolean.TRUE.equals(request.isVisible());
        return persistRegistration(userId, flight, visible);
    }

    RegistrationOutcome persistRegistration(UUID userId, FlightDetails flight, boolean visible) {
        RegistrationOutcome outcome = transactions.execute(status -> {
            long flightId = upsertFlightAndResolveId(flight);
            List<Long> inserted = jdbc.query(
                    INSERT_ITINERARY_SQL,
                    (rs, rowNum) -> rs.getLong(1),
                    userId,
                    flightId,
                    visible);
            boolean created = !inserted.isEmpty();
            ItineraryResponse response = loadItinerary(userId, flightId, !created);
            if (!created && response.itineraryStatus() == ItineraryStatus.CANCELLED) {
                throw ApiFailure.conflict(
                        "ITINERARY_CANCELLED",
                        "This flight registration was previously cancelled and cannot be silently reactivated.");
            }
            return new RegistrationOutcome(response, created);
        });
        // Evict only after the registration transaction has committed.
        if (outcome != null && outcome.created() && visible) {
            discovery.evictFlight(
                    flight.flightNumber(),
                    flight.departureDate(),
                    flight.originAirport(),
                    flight.destinationAirport());
        }
        return outcome;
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
                (rs, rowNum) -> {
                    Timestamp departure = rs.getTimestamp("departure_at");
                    Timestamp arrival = rs.getTimestamp("arrival_at");
                    Timestamp verifiedAt = rs.getTimestamp("verified_at");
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
                            ItineraryStatus.valueOf(rs.getString("itinerary_status")),
                            rs.getBoolean("is_visible"),
                            verifiedAt == null ? null : verifiedAt.toInstant(),
                            rs.getTimestamp("created_at").toInstant(),
                            rs.getTimestamp("updated_at").toInstant(),
                            alreadyRegistered);
                },
                userId,
                flightId);
    }
}
