package com.windoworaisle.api.traveller;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import java.time.LocalDate;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class FlightSearchController {
    private final FlightProvider flightLookup;

    public FlightSearchController(FlightProvider flightLookup) {
        this.flightLookup = flightLookup;
    }

    @GetMapping("/api/v1/flights/search")
    @Operation(
            summary = "Look up flight details or route options",
            description = "Public endpoint for flight lookup before login. Responses are cached in memory for 5 minutes (up to 1,000 entries) "
                    + "and reused by subsequent searches. "
                    + "If both airlineCode and flightNumber are provided, looks up flight details via the active FlightProvider "
                    + "(stripping any matching airlineCode prefix from flightNumber). "
                    + "Otherwise, if both originAirport and destinationAirport are provided, looks up route options "
                    + "(with external provider date formatted yyyy/MM/dd and configured query params such as carrierCode left untouched; "
                    + "under the uat profile, MockFlightProvider queries flight_instances in the isolated UAT database). "
                    + "Returns provider JSON under data.")
    @ApiResponse(responseCode = "200", description = "Flight data returned")
    @ApiResponse(responseCode = "400", description = "VALIDATION_ERROR — missing departureDate or invalid/incomplete flight or route parameters")
    @ApiResponse(responseCode = "502", description = "FLIGHT_PROVIDER_ERROR — upstream flight provider failed or returned an empty response")
    @ApiResponse(responseCode = "503", description = "FLIGHT_PROVIDER_UNAVAILABLE — flight provider URL is not configured")
    public FlightProvider.LookupResult lookupFlights(
            @Parameter(description = "Airline code (e.g. 6E)", example = "6E")
            @RequestParam(required = false) String airlineCode,
            @Parameter(description = "Flight number with or without airline prefix (e.g. 6E123 or 123)", example = "6E123")
            @RequestParam(required = false) String flightNumber,
            @Parameter(description = "Origin IATA airport code (e.g. BLR)", example = "BLR")
            @RequestParam(required = false) String originAirport,
            @Parameter(description = "Destination IATA airport code (e.g. CCU)", example = "CCU")
            @RequestParam(required = false) String destinationAirport,
            @Parameter(description = "Local departure date in YYYY-MM-DD format", example = "2026-12-25", required = true)
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate departureDate) {
        return flightLookup.lookup(airlineCode, flightNumber, originAirport, destinationAirport, departureDate);
    }
}
