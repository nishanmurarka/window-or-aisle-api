package com.windoworaisle.api.itinerary;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

public record VerifyItineraryResponse(
        Long itineraryId,
        Long flightId,
        String flightNumber,
        LocalDate departureDate,
        String originAirport,
        String destinationAirport,
        VerificationStatus verificationStatus,
        VerificationMethod verificationMethod,
        ItineraryStatus itineraryStatus,
        boolean isVisible,
        Instant verifiedAt,
        boolean alreadyRegistered,
        VerificationOutcome verificationOutcome,
        String reasonCode,
        List<String> mismatchedFields) {
    static VerifyItineraryResponse from(
            ItineraryResponse itinerary,
            VerificationOutcome outcome,
            String reasonCode,
            List<String> mismatchedFields) {
        return new VerifyItineraryResponse(
                itinerary.id(),
                itinerary.flightId(),
                itinerary.flightNumber(),
                itinerary.departureDate(),
                itinerary.originAirport(),
                itinerary.destinationAirport(),
                itinerary.verificationStatus(),
                itinerary.verificationMethod(),
                itinerary.itineraryStatus(),
                itinerary.isVisible(),
                itinerary.verifiedAt(),
                itinerary.alreadyRegistered(),
                outcome,
                reasonCode,
                List.copyOf(mismatchedFields));
    }
}
