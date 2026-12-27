package com.windoworaisle.api.itinerary;

import com.fasterxml.jackson.databind.JsonNode;
import com.windoworaisle.api.traveller.FlightProvider;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Resolves server-trusted scheduled departure/arrival instants from {@link FlightProvider}.
 * Must always be called outside any database write transaction.
 */
@Service
public class FlightScheduleResolver {
    private static final Logger log = LoggerFactory.getLogger(FlightScheduleResolver.class);
    private static final Pattern FLIGHT_PARTS =
            Pattern.compile("^([A-Z]{2}|[A-Z][0-9]|[0-9][A-Z]|[A-Z]{3})([0-9]{1,4}[A-Z]?)$");

    public record ResolvedSchedule(Instant departureAt, Instant arrivalAt) {}

    private final FlightProvider flightProvider;
    private final AirportTimezoneResolver timezoneResolver;

    public FlightScheduleResolver(FlightProvider flightProvider, AirportTimezoneResolver timezoneResolver) {
        this.flightProvider = flightProvider;
        this.timezoneResolver = timezoneResolver;
    }

    public Optional<ResolvedSchedule> resolve(
            String flightNumber,
            LocalDate departureDate,
            String originAirport,
            String destinationAirport) {
        if (flightNumber == null || departureDate == null || originAirport == null || destinationAirport == null) {
            return Optional.empty();
        }
        Matcher matcher = FLIGHT_PARTS.matcher(flightNumber);
        if (!matcher.matches()) {
            return Optional.empty();
        }
        try {
            FlightProvider.LookupResult lookup = flightProvider.lookup(
                    matcher.group(1),
                    matcher.group(2),
                    originAirport,
                    destinationAirport,
                    departureDate);
            if (lookup == null || lookup.data() == null || lookup.data().isNull() || lookup.data().isEmpty()) {
                return Optional.empty();
            }
            return parseAndMatch(lookup.data(), flightNumber, departureDate, originAirport, destinationAirport);
        } catch (RuntimeException failure) {
            log.warn(
                    "Schedule resolution unavailable for flight={} date={} origin={} destination={} ({})",
                    flightNumber,
                    departureDate,
                    originAirport,
                    destinationAirport,
                    failure.getClass().getSimpleName());
            return Optional.empty();
        }
    }

    Optional<ResolvedSchedule> parseAndMatch(
            JsonNode rawData,
            String expectedFlightNumber,
            LocalDate expectedDepartureDate,
            String expectedOrigin,
            String expectedDestination) {
        JsonNode details = unwrapData(rawData);
        if (details == null || !details.isObject() || details.isEmpty()) {
            return Optional.empty();
        }

        // Verify exact 4-field flight identity match before trusting timestamps.
        String carrier = firstNonBlank(
                text(details, "resultHeader", "carrier", "fs"),
                text(details, "ticketHeader", "carrier", "fs"));
        String number = firstNonBlank(
                text(details, "resultHeader", "flightNumber"),
                text(details, "ticketHeader", "flightNumber"));
        String origin = firstNonBlank(
                text(details, "departureAirport", "iata"),
                text(details, "departureAirport", "fs"),
                text(details, "resultHeader", "departureAirportFS"));
        String destination = firstNonBlank(
                text(details, "arrivalAirport", "iata"),
                text(details, "arrivalAirport", "fs"),
                text(details, "resultHeader", "arrivalAirportFS"));

        if (carrier == null || number == null || origin == null || destination == null) {
            return Optional.empty();
        }
        String actualFlight = normalizeFlightIdentity(carrier, number);
        String expectedNormalized = normalizeWholeFlight(expectedFlightNumber);
        if (!actualFlight.equals(expectedNormalized)
                || !origin.equalsIgnoreCase(expectedOrigin)
                || !destination.equalsIgnoreCase(expectedDestination)) {
            return Optional.empty();
        }

        JsonNode depScheduledNode = details.path("departureAirport").path("times").path("scheduled");
        String scheduledDepartureUtc = text(details, "schedule", "scheduledDepartureUTC");
        Instant departureAt = parseInstant(scheduledDepartureUtc);
        if (departureAt == null && depScheduledNode.isObject() && !depScheduledNode.isEmpty()) {
            // Only accept sortTime when accompanied by real scheduled time metadata.
            departureAt = parseInstant(text(details, "sortTime"));
        }
        if (departureAt == null) {
            return Optional.empty();
        }

        ZoneId originZone = resolveOriginZone(details, expectedOrigin);
        if (originZone != null) {
            LocalDate actualLocalDate = departureAt.atZone(originZone).toLocalDate();
            if (!expectedDepartureDate.equals(actualLocalDate)) {
                return Optional.empty();
            }
        } else {
            // Without an explicit or known origin timezone, verify UTC only when provider explicitly specifies UTC.
            String depTz = text(details, "departureAirport", "times", "scheduled", "timezone");
            if (depTz != null && isUtcLabel(depTz)) {
                if (!expectedDepartureDate.equals(departureAt.atZone(ZoneOffset.UTC).toLocalDate())) {
                    return Optional.empty();
                }
            } else {
                // Reject unverifiable date-to-instant mapping rather than guessing a timezone.
                return Optional.empty();
            }
        }

        Instant arrivalAt = parseInstant(text(details, "schedule", "scheduledArrivalUTC"));
        if (arrivalAt != null && arrivalAt.isBefore(departureAt)) {
            arrivalAt = null;
        }
        return Optional.of(new ResolvedSchedule(departureAt, arrivalAt));
    }

    private ZoneId resolveOriginZone(JsonNode details, String originAirport) {
        String providerZone = text(details, "departureAirport", "timeZoneRegionName");
        ZoneId parsed = parseZoneId(providerZone);
        if (parsed != null) {
            return parsed;
        }
        ZoneId resolved = timezoneResolver.resolve(originAirport);
        if (resolved != null) {
            return resolved;
        }
        String scheduledTz = text(details, "departureAirport", "times", "scheduled", "timezone");
        if (scheduledTz != null && !isUtcLabel(scheduledTz)) {
            return parseZoneId(scheduledTz);
        }
        return null;
    }

    private static boolean isUtcLabel(String raw) {
        String upper = raw.strip().toUpperCase(Locale.ROOT);
        return "UTC".equals(upper) || "GMT".equals(upper) || "Z".equals(upper);
    }

    private static ZoneId parseZoneId(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return ZoneId.of(raw.strip());
        } catch (DateTimeException ignored) {
            return null;
        }
    }

    private static Instant parseInstant(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return OffsetDateTime.parse(raw.strip()).toInstant();
        } catch (DateTimeParseException ignored) {
            try {
                return Instant.parse(raw.strip());
            } catch (DateTimeParseException alsoIgnored) {
                return null;
            }
        }
    }

    private static JsonNode unwrapData(JsonNode node) {
        JsonNode current = node;
        for (int depth = 0; depth < 2; depth++) {
            if (current != null && current.isObject() && current.has("data") && current.get("data").isObject()) {
                current = current.get("data");
            } else {
                break;
            }
        }
        return current;
    }

    private static String normalizeFlightIdentity(String carrier, String number) {
        String c = carrier.strip().replaceAll("\\s+", "").toUpperCase(Locale.ROOT);
        String n = number.strip().replaceAll("\\s+", "").toUpperCase(Locale.ROOT);
        if (n.startsWith(c)) {
            n = n.substring(c.length());
        }
        n = stripLeadingZeros(n);
        return c + n;
    }

    private static String normalizeWholeFlight(String flightNumber) {
        String normalized = flightNumber.strip().replaceAll("\\s+", "").toUpperCase(Locale.ROOT);
        Matcher matcher = FLIGHT_PARTS.matcher(normalized);
        if (!matcher.matches()) {
            return normalized;
        }
        return matcher.group(1) + stripLeadingZeros(matcher.group(2));
    }

    private static String stripLeadingZeros(String digitsAndOptionalSuffix) {
        String stripped = digitsAndOptionalSuffix.replaceFirst("^0+(?=[0-9])", "");
        return stripped.isEmpty() ? digitsAndOptionalSuffix : stripped;
    }

    private static String text(JsonNode root, String... path) {
        JsonNode current = root;
        for (String segment : path) {
            if (current == null || current.isMissingNode() || current.isNull()) {
                return null;
            }
            current = current.path(segment);
        }
        if (current == null || !current.isTextual()) {
            return null;
        }
        String value = current.asText().strip();
        return value.isEmpty() ? null : value;
    }

    private static String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value;
            }
        }
        return null;
    }
}
