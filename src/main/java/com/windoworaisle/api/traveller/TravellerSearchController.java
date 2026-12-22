package com.windoworaisle.api.traveller;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.ExampleObject;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import java.util.UUID;
import jakarta.validation.Valid;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

@RestController
@io.swagger.v3.oas.annotations.security.SecurityRequirement(name="applicationJwt")
@RequestMapping("/api/v1/travellers")
public class TravellerSearchController {
    private final TravellerSearchService service;
    public TravellerSearchController(TravellerSearchService service) { this.service=service; }

    @PostMapping("/search")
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
            @Parameter(description = "Zero-based page index (>= 0)") @RequestParam(defaultValue="0") int page,
            @Parameter(description = "Page size (1–100)") @RequestParam(defaultValue="20") int size) {
        return service.search(UUID.fromString(jwt.getSubject()),request,page,size);
    }
}
