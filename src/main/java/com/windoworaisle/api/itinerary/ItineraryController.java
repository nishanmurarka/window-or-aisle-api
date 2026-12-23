package com.windoworaisle.api.itinerary;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.ExampleObject;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import jakarta.validation.Valid;
import java.net.URI;
import java.time.LocalDate;
import java.util.UUID;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@SecurityRequirement(name = "applicationJwt")
public class ItineraryController {
    private final ItineraryRegistrationService registration;
    private final TravellerDiscoveryService discovery;

    public ItineraryController(ItineraryRegistrationService registration, TravellerDiscoveryService discovery) {
        this.registration = registration;
        this.discovery = discovery;
    }

    @PostMapping("/api/v1/itineraries")
    @Operation(
            summary = "Register a user itinerary on a flight",
            description = "Requires bearer JWT and a complete profile. Does not call the external flight provider. "
                    + "Atomically persists flight_instances (if absent) and user_itinerary as UNVERIFIED / ACTIVE. "
                    + "Accepts departureDate only (departureAt/arrivalAt are stored as null when not populated); isVisible defaults to false. "
                    + "Duplicate ACTIVE/COMPLETED registrations return HTTP 200 without overwriting verification or visibility. "
                    + "Previously CANCELLED registrations return HTTP 409 ITINERARY_CANCELLED rather than silently reactivating.")
    @ApiResponse(responseCode = "201", description = "Flight registered for the authenticated user")
    @ApiResponse(responseCode = "200", description = "Existing ACTIVE/COMPLETED itinerary returned unchanged (idempotent)")
    @ApiResponse(responseCode = "400", description = "VALIDATION_ERROR — invalid flight key, missing departureDate, or distinct-airport violation")
    @ApiResponse(responseCode = "401", description = "AUTHENTICATION_REQUIRED — missing or invalid bearer JWT")
    @ApiResponse(responseCode = "403", description = "PROFILE_INCOMPLETE — complete profile fields before registering")
    @ApiResponse(responseCode = "409", description = "ITINERARY_CANCELLED — prior registration for this flight was cancelled")
    public ResponseEntity<ItineraryResponse> register(
            @AuthenticationPrincipal Jwt jwt,
            @Valid @RequestBody
            @io.swagger.v3.oas.annotations.parameters.RequestBody(content = @Content(
                    schema = @Schema(implementation = RegisterItineraryRequest.class),
                    examples = @ExampleObject(
                            value = "{\"flightNumber\":\"6E3451\",\"departureDate\":\"2026-12-25\",\"originAirport\":\"BLR\",\"destinationAirport\":\"CCU\",\"isVisible\":true}")))
            RegisterItineraryRequest request) {
        var outcome = registration.register(UUID.fromString(jwt.getSubject()), request);
        if (outcome.created()) {
            return ResponseEntity.created(URI.create("/api/v1/itineraries/" + outcome.response().id()))
                    .body(outcome.response());
        }
        return ResponseEntity.ok(outcome.response());
    }

    @GetMapping("/api/v1/travellers")
    @Operation(
            summary = "Discover visible travellers on a flight",
            description = "Requires bearer JWT and a complete profile. Uses a single SQL query with three JOINs on cache miss "
                    + "(including a LEFT JOIN to user_profile_interests, no separate flight ID lookup, no third-party API call, no writes) "
                    + "and caches visible travellers per flight in memory for 5 minutes "
                    + "(up to 1,000 flights; evicted after commit on new visible registrations or profile updates). "
                    + "Returns only ACTIVE, visible travellers excluding the requester (with name, age, profession, gender, pictureUrl, interests, verificationStatus), "
                    + "and no email/role/subject/PNR fields. "
                    + "Supports cursor pagination via afterUserId with limit 1–100 (default 50). "
                    + "Note: production privacy policy (requiring registration or verified membership before discovery) should be confirmed prior to public launch.")
    @ApiResponse(responseCode = "200", description = "Matching visible travellers (empty array when flight is unknown or has no matches)")
    @ApiResponse(responseCode = "400", description = "VALIDATION_ERROR — invalid flight key, missing departureDate, identical airports, or limit outside 1–100")
    @ApiResponse(responseCode = "401", description = "AUTHENTICATION_REQUIRED — missing or invalid bearer JWT")
    @ApiResponse(responseCode = "403", description = "PROFILE_INCOMPLETE — complete profile fields before discovering travellers")
    public TravellerDiscoveryResponse discover(
            @AuthenticationPrincipal Jwt jwt,
            @Parameter(description = "Canonical or unformatted flight number including airline code (e.g. 6E3451)", example = "6E3451", required = true)
            @RequestParam(required = false) String flightNumber,
            @Parameter(description = "Scheduled local departure date at origin (YYYY-MM-DD)", example = "2026-12-25", required = true)
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate departureDate,
            @Parameter(description = "Origin IATA airport code", example = "BLR", required = true)
            @RequestParam(required = false) String originAirport,
            @Parameter(description = "Destination IATA airport code", example = "CCU", required = true)
            @RequestParam(required = false) String destinationAirport,
            @Parameter(description = "Maximum travellers to return (1–100, default 50)", example = "50")
            @RequestParam(defaultValue = "50") int limit,
            @Parameter(description = "Optional cursor: return travellers with userId greater than this UUID")
            @RequestParam(required = false) UUID afterUserId) {
        return discovery.discover(
                UUID.fromString(jwt.getSubject()),
                flightNumber,
                departureDate,
                originAirport,
                destinationAirport,
                limit,
                afterUserId);
    }
}
