package com.windoworaisle.api.itinerary;

import java.util.UUID;

/**
 * Test-only bridge allowing cross-package chat integration tests to invoke
 * package-private {@link ItineraryRegistrationService#persistRegistration}
 * without widening production visibility.
 */
public final class ItineraryTestBridge {
    private ItineraryTestBridge() {
    }

    public static ItineraryRegistrationService.RegistrationOutcome persistRegistration(
            ItineraryRegistrationService service,
            UUID userId,
            ItineraryRegistrationService.FlightDetails flight,
            boolean documentMatched,
            boolean visible) {
        return service.persistRegistration(userId, flight, documentMatched, visible);
    }
}
