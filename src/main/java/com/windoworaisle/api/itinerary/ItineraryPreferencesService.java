package com.windoworaisle.api.itinerary;

import com.windoworaisle.api.exception.ApiFailure;
import com.windoworaisle.api.profile.service.UserProfileService;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Handles owner-only atomic updates to trip-specific intentions and discovery visibility.
 * Locks rows in deterministic order ({@code flight_instances} before {@code user_itinerary})
 * to match registration and avoid deadlocks.
 */
@Service
public class ItineraryPreferencesService {
    private static final String FIND_FLIGHT_ID_SQL = """
            SELECT flight_id FROM user_itinerary
            WHERE id = ? AND user_id = ?
            """;

    private static final String LOCK_FLIGHT_SQL = """
            SELECT departure_date, departure_at, origin_airport
            FROM flight_instances
            WHERE id = ?
            FOR UPDATE
            """;

    private static final String LOCK_ITINERARY_SQL = """
            SELECT verification_status, itinerary_status, is_visible
            FROM user_itinerary
            WHERE id = ? AND user_id = ?
            FOR UPDATE
            """;

    private static final String SELECT_INTENTIONS_SQL = """
            SELECT intention FROM user_itinerary_intentions
            WHERE itinerary_id = ?
            ORDER BY intention ASC
            """;

    private static final String DELETE_INTENTIONS_SQL = """
            DELETE FROM user_itinerary_intentions WHERE itinerary_id = ?
            """;

    private static final String INSERT_INTENTION_SQL = """
            INSERT INTO user_itinerary_intentions (itinerary_id, intention) VALUES (?, ?)
            """;

    private static final String UPDATE_VISIBILITY_SQL = """
            UPDATE user_itinerary
            SET is_visible = ?, updated_at = now()
            WHERE id = ? AND user_id = ?
            """;

    private static final String TOUCH_ITINERARY_UPDATED_SQL = """
            UPDATE user_itinerary SET updated_at = now() WHERE id = ? AND user_id = ?
            """;

    private static final String BUMP_FLIGHT_REVISION_SQL = """
            UPDATE flight_instances
            SET discovery_revision = discovery_revision + 1,
                updated_at = now()
            WHERE id = ?
            """;

    private final JdbcTemplate jdbc;
    private final UserProfileService profiles;
    private final TripEligibilityService eligibilityService;
    private final ItineraryRegistrationService registration;
    private final ApplicationEventPublisher events;

    public ItineraryPreferencesService(
            JdbcTemplate jdbc,
            UserProfileService profiles,
            TripEligibilityService eligibilityService,
            ItineraryRegistrationService registration,
            ApplicationEventPublisher events) {
        this.jdbc = jdbc;
        this.profiles = profiles;
        this.eligibilityService = eligibilityService;
        this.registration = registration;
        this.events = events;
    }

    @Transactional
    public ItineraryResponse updatePreferences(
            UUID userId,
            long itineraryId,
            UpdateItineraryPreferencesRequest request) {
        var current = profiles.current(userId);
        if (!current.profileCompleted()) {
            throw ApiFailure.incomplete(current.missingFields());
        }

        List<Long> flightIds = jdbc.queryForList(FIND_FLIGHT_ID_SQL, Long.class, itineraryId, userId);
        if (flightIds.isEmpty()) {
            throw ApiFailure.notFound("ITINERARY_NOT_FOUND", "Itinerary not found.");
        }
        long flightId = flightIds.getFirst();

        // Lock flight_instances first (matching ItineraryRegistrationService) to maintain deterministic lock order.
        record FlightMeta(LocalDate departureDate, Instant departureAt, String originAirport) {}
        FlightMeta flight = jdbc.queryForObject(
                LOCK_FLIGHT_SQL,
                (rs, rowNum) -> {
                    var dep = rs.getTimestamp("departure_at");
                    return new FlightMeta(
                            rs.getDate("departure_date").toLocalDate(),
                            dep == null ? null : dep.toInstant(),
                            rs.getString("origin_airport"));
                },
                flightId);

        record ItineraryState(VerificationStatus verificationStatus, ItineraryStatus itineraryStatus, boolean isVisible) {}
        List<ItineraryState> states = jdbc.query(
                LOCK_ITINERARY_SQL,
                (rs, rowNum) -> new ItineraryState(
                        VerificationStatus.valueOf(rs.getString("verification_status")),
                        ItineraryStatus.valueOf(rs.getString("itinerary_status")),
                        rs.getBoolean("is_visible")),
                itineraryId,
                userId);
        if (states.isEmpty()) {
            throw ApiFailure.notFound("ITINERARY_NOT_FOUND", "Itinerary not found.");
        }
        ItineraryState state = states.getFirst();

        List<String> existingCodes = jdbc.queryForList(SELECT_INTENTIONS_SQL, String.class, itineraryId);
        List<TravelIntention> existingRaw = new ArrayList<>(existingCodes.size());
        for (String code : existingCodes) {
            existingRaw.add(TravelIntention.valueOf(code));
        }
        List<TravelIntention> existingIntentions = TravelIntention.canonicalize(existingRaw);

        var eligibility = eligibilityService.evaluate(
                flight.departureDate(), flight.departureAt(), flight.originAirport(), state.itineraryStatus());

        if (request.isIntentionsPresent() && !eligibility.discoveryOpen()) {
            throw ApiFailure.conflict("TRIP_DISCOVERY_CLOSED", "Discovery has closed for this trip.");
        }
        if (request.isIsVisiblePresent() && Boolean.TRUE.equals(request.getIsVisible())) {
            if (!eligibility.discoveryOpen()) {
                throw ApiFailure.conflict("TRIP_DISCOVERY_CLOSED", "Discovery has closed for this trip.");
            }
            if (!TripEligibilityService.isVerifiedOrMatched(state.verificationStatus())) {
                throw ApiFailure.conflict(
                        "ITINERARY_NOT_VERIFIED",
                        "Match your ticket before making this trip visible.");
            }
        }

        boolean intentionsChanged = request.isIntentionsPresent()
                && !existingIntentions.equals(request.getIntentions());
        boolean visibilityChanged = request.isIsVisiblePresent()
                && state.isVisible() != Boolean.TRUE.equals(request.getIsVisible());

        if (intentionsChanged) {
            jdbc.update(DELETE_INTENTIONS_SQL, itineraryId);
            if (!request.getIntentions().isEmpty()) {
                jdbc.batchUpdate(
                        INSERT_INTENTION_SQL,
                        request.getIntentions(),
                        request.getIntentions().size(),
                        (ps, intention) -> {
                            ps.setLong(1, itineraryId);
                            ps.setString(2, intention.name());
                        });
            }
            if (!visibilityChanged) {
                jdbc.update(TOUCH_ITINERARY_UPDATED_SQL, itineraryId, userId);
            }
        }
        if (visibilityChanged) {
            jdbc.update(UPDATE_VISIBILITY_SQL, Boolean.TRUE.equals(request.getIsVisible()), itineraryId, userId);
        }
        if (intentionsChanged || visibilityChanged) {
            jdbc.update(BUMP_FLIGHT_REVISION_SQL, flightId);
            events.publishEvent(new FlightDiscoveryInvalidationEvent(flightId));
        }
        if (visibilityChanged) {
            events.publishEvent(com.windoworaisle.api.chat.ChatInvalidationEvent
                    .visibilityChanged(flightId, userId));
        }

        return registration.loadSingleForUser(userId, itineraryId);
    }
}
