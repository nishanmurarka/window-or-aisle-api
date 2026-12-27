package com.windoworaisle.api.itinerary;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import org.springframework.stereotype.Service;

@Service
public class TripEligibilityService {
    public static final ZoneOffset CONSERVATIVE_FALLBACK_OFFSET = ZoneOffset.ofHours(14);

    public record TripEligibility(
            Instant discoveryClosesAt,
            DiscoveryCutoffBasis cutoffBasis,
            boolean discoveryOpen,
            String closedReason) {}

    private final Clock clock;
    private final AirportTimezoneResolver timezoneResolver;

    public TripEligibilityService(Clock clock, AirportTimezoneResolver timezoneResolver) {
        this.clock = clock;
        this.timezoneResolver = timezoneResolver;
    }

    public TripEligibility evaluate(
            LocalDate departureDate,
            Instant departureAt,
            String originAirport,
            ItineraryStatus itineraryStatus) {
        ZoneId originZone = departureAt == null ? timezoneResolver.resolve(originAirport) : null;
        return evaluate(departureDate, departureAt, itineraryStatus, originZone);
    }

    public TripEligibility evaluate(
            LocalDate departureDate,
            Instant departureAt,
            ItineraryStatus itineraryStatus,
            ZoneId originZone) {
        Instant closesAt;
        DiscoveryCutoffBasis basis;
        if (departureAt != null) {
            closesAt = departureAt;
            basis = DiscoveryCutoffBasis.SCHEDULED_DEPARTURE;
        } else {
            ZoneId effectiveZone = originZone != null ? originZone : CONSERVATIVE_FALLBACK_OFFSET;
            closesAt = departureDate.atStartOfDay(effectiveZone).toInstant();
            basis = DiscoveryCutoffBasis.DATE_ONLY;
        }

        Instant now = clock.instant();
        // Discovery closes strictly at cutoff (at equality, closed).
        boolean withinWindow = now.isBefore(closesAt);
        boolean open = itineraryStatus == ItineraryStatus.ACTIVE && withinWindow;
        String closedReason = switch (itineraryStatus) {
            case CANCELLED -> "ITINERARY_CANCELLED";
            case COMPLETED -> "ITINERARY_COMPLETED";
            case ACTIVE -> withinWindow ? null : "DISCOVERY_CUTOFF_PASSED";
        };
        return new TripEligibility(closesAt, basis, open, closedReason);
    }

    public Instant now() {
        return clock.instant();
    }

    public static boolean isVerifiedOrMatched(VerificationStatus status) {
        return status == VerificationStatus.DOCUMENT_MATCHED || status == VerificationStatus.VERIFIED;
    }

    public static boolean canBeVisible(
            ItineraryStatus itineraryStatus,
            VerificationStatus verificationStatus,
            boolean discoveryOpen) {
        return itineraryStatus == ItineraryStatus.ACTIVE
                && discoveryOpen
                && isVerifiedOrMatched(verificationStatus);
    }
}
