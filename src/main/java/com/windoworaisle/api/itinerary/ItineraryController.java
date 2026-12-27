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
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

@RestController
@SecurityRequirement(name = "applicationJwt")
public class ItineraryController {
    private static final CacheControl PRIVATE_NO_STORE = CacheControl.noStore().cachePrivate();

    private final ItineraryRegistrationService registration;
    private final ItineraryPreferencesService preferences;
    private final TicketVerificationService verification;
    private final TravellerDiscoveryService discovery;

    public ItineraryController(
            ItineraryRegistrationService registration,
            ItineraryPreferencesService preferences,
            TicketVerificationService verification,
            TravellerDiscoveryService discovery) {
        this.registration = registration;
        this.preferences = preferences;
        this.verification = verification;
        this.discovery = discovery;
    }

    @GetMapping("/api/v1/itineraries")
    @Operation(
            summary = "List the authenticated user's itineraries",
            description = "Requires bearer JWT. Returns only the calling user's own itineraries across all statuses "
                    + "(ACTIVE, COMPLETED, CANCELLED), ordered by departureDate descending, departureAt descending (nulls last), "
                    + "and id descending. Each item includes trip-specific intentions, discovery cutoff metadata "
                    + "(discoveryClosesAt, discoveryCutoffBasis, discoveryOpen), and batched visibleTravellerCount "
                    + "(other eligible visible matched travellers on the same flight; 0 if closed).")
    @ApiResponse(responseCode = "200", description = "Authenticated user's itineraries returned")
    @ApiResponse(responseCode = "401", description = "AUTHENTICATION_REQUIRED — missing or invalid bearer JWT")
    public ResponseEntity<List<ItineraryResponse>> listMine(@AuthenticationPrincipal Jwt jwt) {
        List<ItineraryResponse> body = registration.listForUser(UUID.fromString(jwt.getSubject()));
        return ResponseEntity.ok().cacheControl(PRIVATE_NO_STORE).body(body);
    }

    @PostMapping("/api/v1/itineraries")
    @Operation(
            summary = "Register a hidden unverified itinerary on a flight",
            description = "Requires bearer JWT and a complete profile. Attempts best-effort schedule lookup outside the DB transaction "
                    + "when timestamps are missing (provider failure falls back cleanly to DATE_ONLY cutoff). "
                    + "Atomically persists flight_instances (if absent) and user_itinerary as UNVERIFIED / ACTIVE with isVisible forced to false "
                    + "(client-supplied visibility or verification status cannot bypass barcode verification). "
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
                    .cacheControl(PRIVATE_NO_STORE)
                    .body(outcome.response());
        }
        return ResponseEntity.ok().cacheControl(PRIVATE_NO_STORE).body(outcome.response());
    }

    @PatchMapping("/api/v1/itineraries/{id}/preferences")
    @Operation(
            summary = "Update trip-specific intentions and/or discovery visibility",
            description = "Owner-only update requiring bearer JWT and a complete profile. Uses itinerary id (not flightId). "
                    + "Accepts either or both of intentions (up to 6 unique TravelIntention values; [] clears) and isVisible (boolean). "
                    + "Missing keys remain unchanged; explicit null, unknown enum codes, duplicates, unknown keys, or empty body return 400. "
                    + "Intentions may be edited on active open trips even before verification (never exposed while hidden or unmatched). "
                    + "Turning isVisible=true requires an ACTIVE, open, DOCUMENT_MATCHED/VERIFIED itinerary; turning isVisible=false is always allowed "
                    + "even after discovery closes. Atomically updates preferences and bumps the flight discovery revision in one transaction.")
    @ApiResponse(responseCode = "200", description = "Updated itinerary returned")
    @ApiResponse(responseCode = "400", description = "VALIDATION_ERROR — invalid JSON, null field, duplicate/unknown intention, or empty patch")
    @ApiResponse(responseCode = "401", description = "AUTHENTICATION_REQUIRED — missing or invalid bearer JWT")
    @ApiResponse(responseCode = "403", description = "PROFILE_INCOMPLETE — complete profile fields before updating preferences")
    @ApiResponse(responseCode = "404", description = "ITINERARY_NOT_FOUND — itinerary does not exist or is not owned by the caller")
    @ApiResponse(responseCode = "409", description = "TRIP_DISCOVERY_CLOSED or ITINERARY_NOT_VERIFIED")
    public ResponseEntity<ItineraryResponse> updatePreferences(
            @AuthenticationPrincipal Jwt jwt,
            @Parameter(description = "Owner itinerary ID", required = true)
            @PathVariable("id") long itineraryId,
            @RequestBody
            @io.swagger.v3.oas.annotations.parameters.RequestBody(content = @Content(
                    schema = @Schema(implementation = UpdateItineraryPreferencesRequest.class),
                    examples = @ExampleObject(
                            value = "{\"intentions\":[\"AIRPORT_COFFEE\",\"CASUAL_CONVERSATION\"],\"isVisible\":true}")))
            UpdateItineraryPreferencesRequest request) {
        ItineraryResponse updated = preferences.updatePreferences(
                UUID.fromString(jwt.getSubject()), itineraryId, request);
        return ResponseEntity.ok().cacheControl(PRIVATE_NO_STORE).body(updated);
    }

    @PostMapping(value = "/api/v1/itineraries/verify", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @Operation(
            summary = "Verify a ticket/boarding-pass barcode and register the itinerary",
            description = "Requires bearer JWT and a complete profile. Accepts a PDF, PNG, or JPEG upload (content-verified, max 5 MB, max 5 PDF pages, bounded pixels). "
                    + "Extracts QR, PDF417, Aztec, and Data Matrix barcodes locally using ZXing and PDFBox and parses single-segment IATA BCBP (M1) data. "
                    + "Matches flightNumber (normalized, leading zeros stripped), originAirport, destinationAirport, and departureDate (day-of-year, leap-year aware). "
                    + "Passenger name and booking reference (PNR) are deliberately ignored and never stored, logged, or returned. "
                    + "Note: document matching is not airline booking confirmation or passenger identity verification. "
                    + "Attempts best-effort schedule lookup outside the DB transaction; provider failure never undoes a valid match. "
                    + "Optional isVisible defaults to false and is only honored when DOCUMENT_MATCHED and discovery is still open. "
                    + "Response includes intentions, discoveryClosesAt, discoveryCutoffBasis, discoveryOpen, and visibleTravellerCount.")
    @ApiResponse(responseCode = "201", description = "Itinerary created; check verificationStatus and verificationOutcome")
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
            @Parameter(description = "Opt in to same-flight discovery visibility (default false; only honored when DOCUMENT_MATCHED and open)")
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
                    .cacheControl(PRIVATE_NO_STORE)
                    .body(result.response());
        }
        return ResponseEntity.ok().cacheControl(PRIVATE_NO_STORE).body(result.response());
    }

    @GetMapping("/api/v1/travellers")
    @Operation(
            summary = "Discover eligible fellow travellers on a flight",
            description = "Requires bearer JWT and a complete profile. Uses two bounded in-process Caffeine caches "
                    + "(flight membership snapshots guarded by DB discovery_revision and expiring at discoveryClosesAt, plus reusable "
                    + "discovery-safe profile projections) with a set-oriented PostgreSQL ranking fallback for oversized flights. "
                    + "Eligible candidates are ACTIVE, visible, DOCUMENT_MATCHED or VERIFIED itineraries excluding the caller. "
                    + "CLOSED flights return travellers=[], totalVisibleTravellers=0, viewerAccess=CLOSED. "
                    + "PREVIEW callers (unknown flight, unregistered, or unmatched) receive anonymous aggregate counts only "
                    + "(travellers=[], hasNext=false, nextCursor=null, viewerAccess=PREVIEW; unknown flight returns null cutoff metadata). "
                    + "FULL callers (ACTIVE DOCUMENT_MATCHED/VERIFIED viewer on an open flight, even if hidden) receive profiles ranked "
                    + "synchronously across the entire eligible set by shared trip intentions and shared profile interests (ties broken by "
                    + "canonical unsigned UUID order). Non-matches remain visible; numeric scores are never returned. "
                    + "afterUserId / nextCursor anchor the last traveller in ranked order; stale anchors return 409 DISCOVERY_CURSOR_STALE.")
    @ApiResponse(responseCode = "200", description = "Discovery response with viewerAccess (PREVIEW, FULL, or CLOSED)")
    @ApiResponse(responseCode = "400", description = "VALIDATION_ERROR — invalid flight key, missing departureDate, identical airports, malformed UUID cursor, or limit outside 1–100")
    @ApiResponse(responseCode = "401", description = "AUTHENTICATION_REQUIRED — missing or invalid bearer JWT")
    @ApiResponse(responseCode = "403", description = "PROFILE_INCOMPLETE — complete profile fields before discovering travellers")
    @ApiResponse(responseCode = "409", description = "DISCOVERY_CURSOR_STALE — anchor user is no longer eligible; restart from page one without afterUserId")
    public ResponseEntity<TravellerDiscoveryResponse> discover(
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
            @Parameter(description = "Optional ranked-order UUID anchor from previous page's nextCursor")
            @RequestParam(required = false) UUID afterUserId) {
        TravellerDiscoveryResponse body = discovery.discover(
                UUID.fromString(jwt.getSubject()),
                flightNumber,
                departureDate,
                originAirport,
                destinationAirport,
                limit,
                afterUserId);
        return ResponseEntity.ok().cacheControl(PRIVATE_NO_STORE).body(body);
    }
}
