package com.windoworaisle.api.itinerary;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

public record ItineraryResponse(
        Long id,
        Long flightId,
        String flightNumber,
        LocalDate departureDate,
        String originAirport,
        String destinationAirport,
        Instant departureAt,
        Instant arrivalAt,
        VerificationStatus verificationStatus,
        VerificationMethod verificationMethod,
        ItineraryStatus itineraryStatus,
        boolean isVisible,
        Instant verifiedAt,
        Instant createdAt,
        Instant updatedAt,
        boolean alreadyRegistered,
        List<TravelIntention> intentions,
        Instant discoveryClosesAt,
        DiscoveryCutoffBasis discoveryCutoffBasis,
        boolean discoveryOpen,
        int visibleTravellerCount) {}
