package com.windoworaisle.api.itinerary;

import com.windoworaisle.api.exception.ApiFailure;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import java.time.LocalDate;
import java.util.Locale;

public record RegisterItineraryRequest(
        @NotBlank @Pattern(regexp = FLIGHT_NUMBER_REGEX)
        String flightNumber,
        @NotNull
        LocalDate departureDate,
        @NotBlank @Pattern(regexp = "^[A-Z]{3}$")
        String originAirport,
        @NotBlank @Pattern(regexp = "^[A-Z]{3}$")
        String destinationAirport,
        Boolean isVisible) {
    static final String FLIGHT_NUMBER_REGEX = "^([A-Z]{2}|[A-Z][0-9]|[0-9][A-Z]|[A-Z]{3})[0-9]{1,4}[A-Z]?$";

    public RegisterItineraryRequest {
        flightNumber = normalizeFlightNumber(flightNumber);
        originAirport = normalizeCode(originAirport);
        destinationAirport = normalizeCode(destinationAirport);
    }

    static String normalizeFlightNumber(String input) {
        if (input == null) {
            return null;
        }
        return input.strip().replaceAll("\\s+", "").toUpperCase(Locale.ROOT);
    }

    static String normalizeFlightKeyForQuery(String rawFlightNumber) {
        String normalized = normalizeFlightNumber(rawFlightNumber);
        if (normalized == null || normalized.isEmpty()) {
            throw ApiFailure.invalid("flightNumber is required.");
        }
        if (!normalized.matches(FLIGHT_NUMBER_REGEX)) {
            throw ApiFailure.invalid("flightNumber must include airline code followed by 1–4 digits and an optional letter.");
        }
        return normalized;
    }

    static String normalizeCode(String input) {
        if (input == null) {
            return null;
        }
        return input.strip().toUpperCase(Locale.ROOT);
    }
}
