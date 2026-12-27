package com.windoworaisle.api.itinerary;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class TripEligibilityServiceTest {

    private TripEligibilityService serviceAt(Instant now, AirportTimezoneResolver resolver) {
        return new TripEligibilityService(Clock.fixed(now, ZoneOffset.UTC), resolver);
    }

    @Test
    void scheduledDepartureBoundaryIsStrictBeforeEqualityCloses() {
        Instant departure = Instant.parse("2027-03-10T10:00:00Z");
        LocalDate date = LocalDate.of(2027, 3, 10);
        AirportTimezoneResolver resolver = mock(AirportTimezoneResolver.class);

        var before = serviceAt(departure.minusMillis(1), resolver)
                .evaluate(date, departure, "BLR", ItineraryStatus.ACTIVE);
        assertThat(before.discoveryOpen()).isTrue();
        assertThat(before.discoveryClosesAt()).isEqualTo(departure);
        assertThat(before.cutoffBasis()).isEqualTo(DiscoveryCutoffBasis.SCHEDULED_DEPARTURE);
        assertThat(before.closedReason()).isNull();

        var exact = serviceAt(departure, resolver)
                .evaluate(date, departure, "BLR", ItineraryStatus.ACTIVE);
        assertThat(exact.discoveryOpen()).isFalse();
        assertThat(exact.closedReason()).isEqualTo("DISCOVERY_CUTOFF_PASSED");

        var after = serviceAt(departure.plusSeconds(1), resolver)
                .evaluate(date, departure, "BLR", ItineraryStatus.ACTIVE);
        assertThat(after.discoveryOpen()).isFalse();
        assertThat(after.closedReason()).isEqualTo("DISCOVERY_CUTOFF_PASSED");
    }

    @Test
    void dateOnlyUsesKnownOriginTimezoneOrConservativeUtcPlus14Fallback() {
        LocalDate date = LocalDate.of(2027, 3, 10);
        AirportTimezoneResolver resolver = mock(AirportTimezoneResolver.class);
        when(resolver.resolve("BLR")).thenReturn(ZoneId.of("Asia/Kolkata")); // UTC+05:30 -> 2027-03-09T18:30:00Z
        when(resolver.resolve("DXB")).thenReturn(ZoneId.of("Asia/Dubai")); // UTC+04:00 -> 2027-03-09T20:00:00Z
        when(resolver.resolve("JFK")).thenReturn(null); // multi-zone country -> UTC+14 -> 2027-03-09T10:00:00Z

        Instant indiaMidnightUtc = Instant.parse("2027-03-09T18:30:00Z");
        var blrJustBefore = serviceAt(indiaMidnightUtc.minusSeconds(1), resolver)
                .evaluate(date, null, "BLR", ItineraryStatus.ACTIVE);
        assertThat(blrJustBefore.discoveryOpen()).isTrue();
        assertThat(blrJustBefore.discoveryClosesAt()).isEqualTo(indiaMidnightUtc);
        assertThat(blrJustBefore.cutoffBasis()).isEqualTo(DiscoveryCutoffBasis.DATE_ONLY);

        var blrAtMidnight = serviceAt(indiaMidnightUtc, resolver)
                .evaluate(date, null, "BLR", ItineraryStatus.ACTIVE);
        assertThat(blrAtMidnight.discoveryOpen()).isFalse();
        assertThat(blrAtMidnight.cutoffBasis()).isEqualTo(DiscoveryCutoffBasis.DATE_ONLY);

        // At 18:30Z, Dubai is still before local midnight (20:00Z).
        var dxbStillOpen = serviceAt(indiaMidnightUtc, resolver)
                .evaluate(date, null, "DXB", ItineraryStatus.ACTIVE);
        assertThat(dxbStillOpen.discoveryOpen()).isTrue();
        assertThat(dxbStillOpen.discoveryClosesAt()).isEqualTo(Instant.parse("2027-03-09T20:00:00Z"));

        // Unknown timezone falls back strictly to start of date at UTC+14 (2027-03-09T10:00:00Z).
        Instant utcPlus14Cutoff = Instant.parse("2027-03-09T10:00:00Z");
        assertThat(serviceAt(utcPlus14Cutoff.minusSeconds(1), resolver)
                .evaluate(date, null, "JFK", ItineraryStatus.ACTIVE).discoveryOpen()).isTrue();
        var jfkAtCutoff = serviceAt(utcPlus14Cutoff, resolver)
                .evaluate(date, null, "JFK", ItineraryStatus.ACTIVE);
        assertThat(jfkAtCutoff.discoveryOpen()).isFalse();
        assertThat(jfkAtCutoff.discoveryClosesAt()).isEqualTo(utcPlus14Cutoff);
        assertThat(jfkAtCutoff.cutoffBasis()).isEqualTo(DiscoveryCutoffBasis.DATE_ONLY);
    }

    @Test
    void cancelledAndCompletedTripsAreAlwaysClosedEvenBeforeDeparture() {
        Instant now = Instant.parse("2027-01-01T00:00:00Z");
        Instant departure = Instant.parse("2027-03-10T10:00:00Z");
        AirportTimezoneResolver resolver = mock(AirportTimezoneResolver.class);

        var cancelled = serviceAt(now, resolver)
                .evaluate(LocalDate.of(2027, 3, 10), departure, "BLR", ItineraryStatus.CANCELLED);
        assertThat(cancelled.discoveryOpen()).isFalse();
        assertThat(cancelled.closedReason()).isEqualTo("ITINERARY_CANCELLED");

        var completed = serviceAt(now, resolver)
                .evaluate(LocalDate.of(2027, 3, 10), departure, "BLR", ItineraryStatus.COMPLETED);
        assertThat(completed.discoveryOpen()).isFalse();
        assertThat(completed.closedReason()).isEqualTo("ITINERARY_COMPLETED");

        assertThat(TripEligibilityService.canBeVisible(
                ItineraryStatus.ACTIVE, VerificationStatus.UNVERIFIED, true)).isFalse();
        assertThat(TripEligibilityService.canBeVisible(
                ItineraryStatus.ACTIVE, VerificationStatus.DOCUMENT_MATCHED, false)).isFalse();
        assertThat(TripEligibilityService.canBeVisible(
                ItineraryStatus.ACTIVE, VerificationStatus.DOCUMENT_MATCHED, true)).isTrue();
        assertThat(TripEligibilityService.canBeVisible(
                ItineraryStatus.ACTIVE, VerificationStatus.VERIFIED, true)).isTrue();
    }
}
