package com.windoworaisle.api.itinerary;

import com.windoworaisle.api.DatabaseTest;
import com.windoworaisle.api.profile.dto.CreateProfileRequest;
import com.windoworaisle.api.profile.service.UserProfileService;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DiscoveryClockCutoffTest extends DatabaseTest {
    private static final Instant START_TIME = Instant.parse("2027-05-10T09:59:50Z");
    private static final Instant DEPARTURE_TIME = Instant.parse("2027-05-10T10:00:00Z");
    private static final LocalDate FLIGHT_DATE = LocalDate.of(2027, 5, 10);

    static final class MutableClock extends Clock {
        private final AtomicReference<Instant> current = new AtomicReference<>(START_TIME);

        void set(Instant instant) {
            current.set(instant);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current.get();
        }
    }

    @TestConfiguration
    static class ClockOverride {
        @Bean
        @Primary
        MutableClock testClock() {
            return new MutableClock();
        }
    }

    @Autowired
    private MutableClock testClock;

    @Autowired
    private UserProfileService profiles;

    @Autowired
    private ItineraryRegistrationService registration;

    @Autowired
    private ItineraryPreferencesService preferences;

    @Autowired
    private TravellerDiscoveryService discovery;

    @Autowired
    private DiscoveryCacheManager caches;

    @BeforeEach
    void reset() {
        testClock.set(START_TIME);
        db.update("DELETE FROM user_itinerary");
        db.update("DELETE FROM flight_instances");
        discovery.clearCache();
    }

    @Test
    void cachedEntryClosesImmediatelyAtExactDepartureAndBlocksReEnablingVisibility() {
        UUID u1 = account();
        UUID u2 = account();
        profiles.update(u1, new CreateProfileRequest("Asha", 28, "Female", "Engineer", List.of("Coffee")));
        profiles.update(u2, new CreateProfileRequest("Rohan", 29, "Male", "Designer", List.of("Coffee")));

        var details = new ItineraryRegistrationService.FlightDetails(
                "6E500", FLIGHT_DATE, "BLR", "CCU", DEPARTURE_TIME, DEPARTURE_TIME.plusSeconds(7200));
        var r1 = registration.persistRegistration(u1, details, true, true);
        registration.persistRegistration(u2, details, true, true);

        // Warm cache 10s before departure -> FULL with 1 traveller.
        var openRes = discovery.discover(u1, "6E500", FLIGHT_DATE, "BLR", "CCU", 50, null);
        assertThat(openRes.viewerAccess()).isEqualTo(ViewerAccess.FULL);
        assertThat(openRes.discoveryOpen()).isTrue();
        assertThat(openRes.totalVisibleTravellers()).isEqualTo(1);
        assertThat(caches.flightCacheEstimatedSize()).isOne();

        // Advance clock to exact cutoff (== departureAt) -> immediately CLOSED even without manual eviction!
        testClock.set(DEPARTURE_TIME);
        var closedAtEquality = discovery.discover(u1, "6E500", FLIGHT_DATE, "BLR", "CCU", 50, null);
        assertThat(closedAtEquality.viewerAccess()).isEqualTo(ViewerAccess.CLOSED);
        assertThat(closedAtEquality.discoveryOpen()).isFalse();
        assertThat(closedAtEquality.travellers()).isEmpty();
        assertThat(closedAtEquality.totalVisibleTravellers()).isZero();

        // Cannot edit intentions or enable visibility at cutoff; hiding remains allowed.
        assertThatThrownBy(() -> preferences.updatePreferences(
                u1, r1.response().id(), new UpdateItineraryPreferencesRequest(true, List.of(TravelIntention.AIRPORT_COFFEE), false, null)))
                .extracting("code").isEqualTo("TRIP_DISCOVERY_CLOSED");

        var hidden = preferences.updatePreferences(
                u1, r1.response().id(), new UpdateItineraryPreferencesRequest(false, null, true, false));
        assertThat(hidden.isVisible()).isFalse();
        assertThat(hidden.discoveryOpen()).isFalse();

        assertThatThrownBy(() -> preferences.updatePreferences(
                u1, r1.response().id(), new UpdateItineraryPreferencesRequest(false, null, true, true)))
                .extracting("code").isEqualTo("TRIP_DISCOVERY_CLOSED");
    }
}
