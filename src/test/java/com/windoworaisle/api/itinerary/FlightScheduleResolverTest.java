package com.windoworaisle.api.itinerary;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.windoworaisle.api.exception.ApiFailure;
import com.windoworaisle.api.traveller.FlightProvider;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class FlightScheduleResolverTest {
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void parsesNestedProviderDetailsWithTimezoneAndOvernightArrival() throws Exception {
        FlightProvider provider = mock(FlightProvider.class);
        AirportTimezoneResolver tz = mock(AirportTimezoneResolver.class);
        when(tz.resolve("DEL")).thenReturn(ZoneId.of("Asia/Kolkata"));

        // 2027-03-09T21:30:00Z is 2027-03-10 03:00 IST (same requested local date 2027-03-10).
        String payload = """
                {
                  "data": {
                    "sortTime": "2027-03-09T21:30:00.000Z",
                    "schedule": {
                      "scheduledDepartureUTC": "2027-03-09T21:30:00Z",
                      "scheduledArrivalUTC": "2027-03-10T04:45:00Z"
                    },
                    "resultHeader": {
                      "carrier": { "fs": "6E" },
                      "flightNumber": "0930",
                      "departureAirportFS": "DEL",
                      "arrivalAirportFS": "CCU"
                    },
                    "departureAirport": {
                      "iata": "DEL",
                      "timeZoneRegionName": "Asia/Kolkata",
                      "times": { "scheduled": { "time24": "03:00" } }
                    },
                    "arrivalAirport": { "iata": "CCU" }
                  }
                }
                """;
        when(provider.lookup("6E", "930", "DEL", "CCU", LocalDate.of(2027, 3, 10)))
                .thenReturn(new FlightProvider.LookupResult("FLIGHT_DETAILS", mapper.readTree(payload)));

        var resolver = new FlightScheduleResolver(provider, tz);
        var resolved = resolver.resolve("6E930", LocalDate.of(2027, 3, 10), "DEL", "CCU");
        assertThat(resolved).isPresent();
        assertThat(resolved.get().departureAt()).isEqualTo(Instant.parse("2027-03-09T21:30:00Z"));
        assertThat(resolved.get().arrivalAt()).isEqualTo(Instant.parse("2027-03-10T04:45:00Z"));
    }

    @Test
    void rejectsIdentityMismatchLocalDateMismatchAndPlaceholderSortTime() throws Exception {
        FlightProvider provider = mock(FlightProvider.class);
        AirportTimezoneResolver tz = mock(AirportTimezoneResolver.class);
        when(tz.resolve("BLR")).thenReturn(ZoneId.of("Asia/Kolkata"));
        var resolver = new FlightScheduleResolver(provider, tz);

        // Wrong destination
        var wrongRoute = mapper.readTree("""
                {
                  "schedule": { "scheduledDepartureUTC": "2027-03-10T06:00:00Z" },
                  "resultHeader": { "carrier": { "fs": "6E" }, "flightNumber": "3451", "departureAirportFS": "BLR", "arrivalAirportFS": "DEL" },
                  "departureAirport": { "iata": "BLR", "timeZoneRegionName": "Asia/Kolkata" },
                  "arrivalAirport": { "iata": "DEL" }
                }
                """);
        assertThat(resolver.parseAndMatch(wrongRoute, "6E3451", LocalDate.of(2027, 3, 10), "BLR", "CCU")).isEmpty();

        // Date mismatch in origin timezone (2027-03-09T17:00Z == 2027-03-09 22:30 IST, not 2027-03-10).
        var wrongDate = mapper.readTree("""
                {
                  "schedule": { "scheduledDepartureUTC": "2027-03-09T17:00:00Z" },
                  "resultHeader": { "carrier": { "fs": "6E" }, "flightNumber": "3451", "departureAirportFS": "BLR", "arrivalAirportFS": "CCU" },
                  "departureAirport": { "iata": "BLR", "timeZoneRegionName": "Asia/Kolkata" },
                  "arrivalAirport": { "iata": "CCU" }
                }
                """);
        assertThat(resolver.parseAndMatch(wrongDate, "6E3451", LocalDate.of(2027, 3, 10), "BLR", "CCU")).isEmpty();

        // Placeholder sortTime without scheduledDepartureUTC or departureAirport.times.scheduled.
        var placeholder = mapper.readTree("""
                {
                  "sortTime": "2027-03-10T00:00:00Z",
                  "schedule": { "scheduledDepartureUTC": null },
                  "resultHeader": { "carrier": { "fs": "6E" }, "flightNumber": "3451", "departureAirportFS": "BLR", "arrivalAirportFS": "CCU" },
                  "departureAirport": { "iata": "BLR", "timeZoneRegionName": "Asia/Kolkata" },
                  "arrivalAirport": { "iata": "CCU" }
                }
                """);
        assertThat(resolver.parseAndMatch(placeholder, "6E3451", LocalDate.of(2027, 3, 10), "BLR", "CCU")).isEmpty();

        // Arrival before departure drops arrivalAt rather than persisting invalid span.
        var invertedArrival = mapper.readTree("""
                {
                  "schedule": {
                    "scheduledDepartureUTC": "2027-03-10T06:00:00Z",
                    "scheduledArrivalUTC": "2027-03-10T05:00:00Z"
                  },
                  "resultHeader": { "carrier": { "fs": "6E" }, "flightNumber": "3451", "departureAirportFS": "BLR", "arrivalAirportFS": "CCU" },
                  "departureAirport": { "iata": "BLR", "timeZoneRegionName": "Asia/Kolkata" },
                  "arrivalAirport": { "iata": "CCU" }
                }
                """);
        var parsed = resolver.parseAndMatch(invertedArrival, "6E3451", LocalDate.of(2027, 3, 10), "BLR", "CCU");
        assertThat(parsed).isPresent();
        assertThat(parsed.get().arrivalAt()).isNull();

        // Unknown timezone without explicit UTC label is rejected instead of guessed.
        var unknownTz = mapper.readTree("""
                {
                  "schedule": { "scheduledDepartureUTC": "2027-03-10T06:00:00Z" },
                  "resultHeader": { "carrier": { "fs": "AA" }, "flightNumber": "100", "departureAirportFS": "JFK", "arrivalAirportFS": "LHR" },
                  "departureAirport": { "iata": "JFK" },
                  "arrivalAirport": { "iata": "LHR" }
                }
                """);
        assertThat(resolver.parseAndMatch(unknownTz, "AA100", LocalDate.of(2027, 3, 10), "JFK", "LHR")).isEmpty();
    }

    @Test
    void swallowsProviderFailureGracefully() {
        FlightProvider provider = mock(FlightProvider.class);
        AirportTimezoneResolver tz = mock(AirportTimezoneResolver.class);
        when(provider.lookup(any(), any(), any(), any(), any()))
                .thenThrow(ApiFailure.serviceUnavailable("offline"));

        var resolver = new FlightScheduleResolver(provider, tz);
        assertThat(resolver.resolve("6E3451", LocalDate.of(2027, 3, 10), "BLR", "CCU")).isEmpty();
    }
}
