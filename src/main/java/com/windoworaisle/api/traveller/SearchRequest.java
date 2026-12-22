package com.windoworaisle.api.traveller;

import java.util.Locale;
import java.time.OffsetDateTime;
import jakarta.validation.constraints.*;

public record SearchRequest(@NotNull @Pattern(regexp="[A-Z]{3}") String originAirport,
                            @NotNull @Pattern(regexp="[A-Z]{3}") String destinationAirport,
                            @NotNull @Future OffsetDateTime departureAt,
                            @NotNull @Pattern(regexp="[A-Z0-9]{2,3}") String airlineCode,
                            @Size(max=12) String flightNumber) {
    public SearchRequest {
        originAirport = normalize(originAirport);
        destinationAirport = normalize(destinationAirport);
        airlineCode = normalize(airlineCode);
        flightNumber = normalize(flightNumber);
        if ("".equals(flightNumber)) flightNumber = null;
    }
    private static String normalize(String input) {
        return input == null ? null : input.strip().toUpperCase(Locale.ROOT);
    }
}
