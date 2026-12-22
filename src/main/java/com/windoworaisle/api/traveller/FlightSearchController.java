package com.windoworaisle.api.traveller;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.ExampleObject;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import jakarta.validation.Valid;
import java.time.LocalDate;
import java.util.UUID;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class FlightSearchController {
    private final TravellerSearchService travellerSearch;
    private final FlightLookupService flightLookup;

    public FlightSearchController(TravellerSearchService travellerSearch, FlightLookupService flightLookup) {
        this.travellerSearch = travellerSearch;
        this.flightLookup = flightLookup;
    }

    @GetMapping("/api/v1/flights/search")
    @Operation(
            summary = "Look up flight details or route options",
            description = "Public endpoint for flight lookup before login. "
                    + "If both airlineCode and flightNumber are provided, calls FLIGHT_DETAILS_API "
                    + "(stripping any matching airlineCode prefix from flightNumber). "
                    + "Otherwise, if both originAirport and destinationAirport are provided, calls FLIGHT_ROUTE_OPTIONS_API "
                    + "(with date formatted YYYY-MM-DD and configured query params such as carrierCode left untouched). Returns upstream provider JSON unmodified under data.")
    @ApiResponse(responseCode = "200", description = "Upstream flight data returned")
    @ApiResponse(responseCode = "400", description = "VALIDATION_ERROR — missing departureDate or invalid/incomplete flight or route parameters")
    @ApiResponse(responseCode = "502", description = "FLIGHT_PROVIDER_ERROR — upstream flight provider failed or returned an empty response")
    @ApiResponse(responseCode = "503", description = "FLIGHT_PROVIDER_UNAVAILABLE — flight provider URL is not configured")
    public FlightLookupService.LookupResult lookupFlights(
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

    @PostMapping("/api/v1/travellers/search")
    @SecurityRequirement(name = "applicationJwt")
    @Operation(
            summary = "Save itinerary and search fellow travellers",
            description = "Requires a bearer access JWT and a complete profile (no CSRF required). "
                    + "Searching persists or reuses the itinerary and makes it discoverable to matching travellers. "
                    + "Returns POTENTIAL_SAME_FLIGHT public-profile matches only (no booking verification). "
                    + "Airport and airline codes are normalized to uppercase; flightNumber is optional.")
    @ApiResponse(responseCode = "200", description = "Itinerary saved or reused; paginated public traveller matches returned (empty array when none)")
    @ApiResponse(responseCode = "400", description = "VALIDATION_ERROR — invalid itinerary fields or pagination (page >= 0, size 1–100)")
    @ApiResponse(responseCode = "401", description = "AUTHENTICATION_REQUIRED — missing or invalid bearer JWT")
    @ApiResponse(responseCode = "403", description = "PROFILE_INCOMPLETE — complete name, age, gender, profession, and interests before searching")
    @ApiResponse(responseCode = "500", description = "INTERNAL_ERROR — unexpected server error")
    public TravellerSearchService.Result search(
            @AuthenticationPrincipal Jwt jwt,
            @Valid @RequestBody
            @io.swagger.v3.oas.annotations.parameters.RequestBody(content = @Content(
                    schema = @Schema(implementation = SearchRequest.class),
                    examples = @ExampleObject(value = "{\"originAirport\":\"BLR\",\"destinationAirport\":\"CCU\",\"departureAt\":\"2027-01-05T11:35:00+05:30\",\"airlineCode\":\"6E\",\"flightNumber\":\"6E123\"}")))
            SearchRequest request,
            @Parameter(description = "Zero-based page index (>= 0)") @RequestParam(defaultValue = "0") int page,
            @Parameter(description = "Page size (1–100)") @RequestParam(defaultValue = "20") int size) {
        return travellerSearch.search(UUID.fromString(jwt.getSubject()), request, page, size);
    }
}
