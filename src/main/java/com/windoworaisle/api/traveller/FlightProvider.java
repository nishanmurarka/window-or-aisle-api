package com.windoworaisle.api.traveller;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.LocalDate;

public interface FlightProvider {
    record LookupResult(String source, JsonNode data) {}

    LookupResult lookup(
            String airlineCode,
            String flightNumber,
            String originAirport,
            String destinationAirport,
            LocalDate departureDate);

    default void clearCache() {}
}
