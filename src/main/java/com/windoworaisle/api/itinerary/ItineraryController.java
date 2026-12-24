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
import java.util.List;
import java.util.UUID;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

@RestController
@SecurityRequirement(name = "applicationJwt")
public class ItineraryController {
    private final ItineraryRegistrationService registration;
    private final TicketVerificationService verification;
    private final TravellerDiscoveryService discovery;

    public ItineraryController(
            ItineraryRegistrationService registration,
            TicketVerificationService verification,
            TravellerDiscoveryService discovery) {
        this.registration = registration;
        this.verification = verification;
        this.discovery = discovery;
    }

    @GetMapping("/api/v1/itineraries")
    @Operation(
            summary = "List the authenticated user's itineraries",
            description = "Requires bearer JWT. Returns only the calling user's own itineraries across all statuses "
                    + "(ACTIVE, COMPLETED, CANCELLED), ordered by departureDate descending, departureAt descending (nulls last), "
                    + "and id descending. Returns an empty array when the user has no registered itineraries.")
    @ApiResponse(responseCode = "200", description = "Authenticated user's itineraries returned")
    @ApiResponse(responseCode = "401", description = "AUTHENTICATION_REQUIRED — missing or invalid bearer JWT")
    public List<ItineraryResponse> listMine(@AuthenticationPrincipal Jwt jwt) {
        return registration.listForUser(UUID.fromString(jwt.getSubject()));
    }

    @PostMapping("/api/v1/itineraries")
    @Operation(
            summary = "Register a hidden unverified itinerary on a flight",
            description = "Requires bearer JWT and a complete profile. Does not call the external flight provider. "
                    + "Atomically persists flight_instances (if absent) and user_itinerary as UNVERIFIED / ACTIVE with isVisible forced to false "
                    + "(client-supplied visibility or verification status cannot bypass barcode verification). "
                    + "Accepts departureDate only (departureAt/arrivalAt are stored as null). "
                    + "Duplicate ACTIVE/COMPLETED registrations return HTTP 200 without overwriting verification or visibility. "
                    + "Previously CANCELLED registrations return HTTP 409 ITINERARY_CANCELLED rather than silently reactivating. "
                    + "Use POST /api/v1/itineraries/verify to upload a ticket barcode for DOCUMENT_MATCHED status.")
    @ApiResponse(responseCode = "201", description = "Hidden UNVERIFIED flight itinerary registered for the authenticated user")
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
                            value = "{\"flightNumber\":\"6E3451\",\"departureDate\":\"2026-12-25\",\"originAirport\":\"BLR\",\"destinationAirport\":\"CCU\"}")))
            RegisterItineraryRequest request) {
        var outcome = registration.register(UUID.fromString(jwt.getSubject()), request);
        if (outcome.created()) {
            return ResponseEntity.created(URI.create("/api/v1/itineraries/" + outcome.response().id()))
                    .body(outcome.response());
        }
        return ResponseEntity.ok(outcome.response());
    }

    @PostMapping(value = "/api/v1/itineraries/verify", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @Operation(
            summary = "Verify a ticket/boarding-pass barcode and register the itinerary",
            description = "Requires bearer JWT and a complete profile. Accepts a PDF, PNG, or JPEG upload (content-verified, max 5 MB, max 5 PDF pages, bounded pixels). "
                    + "Extracts QR, PDF417, Aztec, and Data Matrix barcodes locally using ZXing and PDFBox and parses single-segment IATA BCBP (M1) data. "
                    + "Matches flightNumber (normalized, leading zeros stripped), originAirport, destinationAirport, and departureDate (day-of-year, leap-year aware). "
                    + "Passenger name and booking reference (PNR) are deliberately ignored and never stored, logged, or returned. "
                    + "Note: document matching is not airline booking confirmation or passenger identity verification, and mandatory BCBP fields do not independently prove the year. "
                    + "Reuses the shared itinerary registration service for both successful (DOCUMENT_MATCHED, method=BARCODE) and failed/inconclusive (UNVERIFIED) outcomes. "
                    + "Optional isVisible defaults to false and is only honored on DOCUMENT_MATCHED. "
                    + "Retries promote an existing ACTIVE unverified itinerary only on match and never downgrade an existing match. "
                    + "Invalid/unauthorized requests, rejected uploads, rate limits, and processing failures never create itinerary rows.")
    @ApiResponse(responseCode = "201", description = "Itinerary created; check verificationStatus (DOCUMENT_MATCHED or UNVERIFIED) and verificationOutcome (DOCUMENT_MATCHED, REJECTED, or INCONCLUSIVE)")
    @ApiResponse(responseCode = "200", description = "Existing itinerary returned (promoted on match, preserved on failed retry)")
    @ApiResponse(responseCode = "400", description = "VALIDATION_ERROR — missing/empty/corrupt/encrypted file, PDF over page limit, or invalid flight fields")
    @ApiResponse(responseCode = "401", description = "AUTHENTICATION_REQUIRED — missing or invalid bearer JWT")
    @ApiResponse(responseCode = "403", description = "PROFILE_INCOMPLETE — complete profile fields before verifying")
    @ApiResponse(responseCode = "409", description = "ITINERARY_CANCELLED — prior registration for this flight was cancelled")
    @ApiResponse(responseCode = "413", description = "FILE_TOO_LARGE — upload exceeds 5 MB or image/PDF page exceeds maximum pixel count")
    @ApiResponse(responseCode = "415", description = "UNSUPPORTED_FILE_TYPE — file content is not PDF, PNG, or JPEG")
    @ApiResponse(responseCode = "429", description = "RATE_LIMITED — too many verification attempts for this user")
    @ApiResponse(responseCode = "503", description = "PROCESSING_UNAVAILABLE — scanner temporarily busy or timed out")
    public ResponseEntity<VerifyItineraryResponse> verify(
            @AuthenticationPrincipal Jwt jwt,
            @Parameter(description = "Ticket or boarding pass file (PDF, PNG, or JPEG, max 5 MB)", required = true)
            @RequestPart("file") MultipartFile file,
            @Parameter(description = "Selected flight number including airline code (e.g. 6E6439)", example = "6E6439", required = true)
            @RequestParam("flightNumber") String flightNumber,
            @Parameter(description = "Origin IATA airport code", example = "BLR", required = true)
            @RequestParam("originAirport") String originAirport,
            @Parameter(description = "Destination IATA airport code", example = "CCU", required = true)
            @RequestParam("destinationAirport") String destinationAirport,
            @Parameter(description = "Scheduled local departure date at origin (YYYY-MM-DD)", example = "2026-12-25", required = true)
            @RequestParam("departureDate") @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate departureDate,
            @Parameter(description = "Opt in to same-flight discovery visibility (default false; only honored when DOCUMENT_MATCHED)")
            @RequestParam(value = "isVisible", defaultValue = "false") boolean isVisible) {
        var result = verification.verifyAndRegister(
                UUID.fromString(jwt.getSubject()),
                file,
                flightNumber,
                originAirport,
                destinationAirport,
                departureDate,
                isVisible);
        if (result.created()) {
            return ResponseEntity.created(URI.create("/api/v1/itineraries/" + result.response().itineraryId()))
                    .body(result.response());
        }
        return ResponseEntity.ok(result.response());
    }

    @GetMapping("/api/v1/travellers")
    @Operation(
            summary = "Discover visible travellers on a flight",
            description = "Requires bearer JWT and a complete profile. Uses a single SQL query with three JOINs on cache miss "
                    + "(including a LEFT JOIN to user_profile_interests, no separate flight ID lookup, no third-party API call, no writes) "
                    + "and caches visible travellers plus verified active caller IDs (including isVisible=false) per flight in memory for 5 minutes "
                    + "(up to 1,000 flights; evicted after commit on any itinerary insert/promotion for that flight or visible profile updates). "
                    + "Returns all ACTIVE, visible travellers regardless of their verification status, excluding the requester "
                    + "(no email/role/subject/PNR fields). "
                    + "Server-side field gating: if the calling user has an ACTIVE DOCUMENT_MATCHED or VERIFIED itinerary on this flight "
                    + "(even with isVisible=false), returns full TravellerSummary (userId, name, age, profession, gender, pictureUrl, "
                    + "interests, verificationStatus) with cursor pagination via afterUserId (limit 1–100, default 50). "
                    + "Otherwise (no itinerary, UNVERIFIED, CANCELLED, or COMPLETED), returns only LimitedTravellerSummary "
                    + "(name, age, profession) with hasNext=false and nextCursor=null (afterUserId ignored). "
                    + "Note: document matching does not prove passenger identity or booking validity.")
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
