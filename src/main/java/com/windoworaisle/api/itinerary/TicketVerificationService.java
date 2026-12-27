package com.windoworaisle.api.itinerary;

import com.fasterxml.jackson.databind.JsonNode;
import com.windoworaisle.api.exception.ApiFailure;
import com.windoworaisle.api.profile.service.UserProfileService;
import com.windoworaisle.api.traveller.FlightProvider;
import java.time.Instant;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

@Service
public class TicketVerificationService {
    private static final Logger log = LoggerFactory.getLogger(TicketVerificationService.class);
    private static final long RATE_WINDOW_SECONDS = 60L;
    private static final int MAX_RATE_BUCKETS = 10_000;
    private static final Pattern FLIGHT_PARTS =
            Pattern.compile("^([A-Z]{2}|[A-Z][0-9]|[0-9][A-Z]|[A-Z]{3})([0-9]{1,4}[A-Z]?)$");

    public record VerificationResult(VerifyItineraryResponse response, boolean created) {}
    private record RateWindow(long epochMinute, int count) {}
    private record MatchDecision(VerificationOutcome outcome, String reasonCode, List<String> mismatchedFields) {}

    private final UserProfileService profiles;
    private final FlightProvider flightProvider;
    private final TicketBarcodeScanner scanner;
    private final ItineraryRegistrationService registration;
    private final int rateLimitPerMinute;
    private final boolean validateSchedule;
    private final ConcurrentHashMap<UUID, RateWindow> rateBuckets = new ConcurrentHashMap<>();

    public TicketVerificationService(
            UserProfileService profiles,
            FlightProvider flightProvider,
            TicketBarcodeScanner scanner,
            ItineraryRegistrationService registration,
            @Value("${app.verification.rate-limit-per-minute:10}") int rateLimitPerMinute,
            @Value("${app.verification.validate-schedule:false}") boolean validateSchedule) {
        this.profiles = profiles;
        this.flightProvider = flightProvider;
        this.scanner = scanner;
        this.registration = registration;
        this.rateLimitPerMinute = Math.max(1, rateLimitPerMinute);
        this.validateSchedule = validateSchedule;
    }

    /**
     * Orchestrates ticket barcode verification and best-effort schedule resolution outside any
     * database write transaction, then delegates persistence to {@link ItineraryRegistrationService}.
     * Never logs or returns raw barcode payloads, passenger names, or booking references.
     */
    public VerificationResult verifyAndRegister(
            UUID userId,
            MultipartFile file,
            String rawFlightNumber,
            String rawOriginAirport,
            String rawDestinationAirport,
            LocalDate departureDate,
            boolean requestedVisible) {
        var current = profiles.current(userId);
        if (!current.profileCompleted()) {
            throw ApiFailure.incomplete(current.missingFields());
        }
        enforceRateLimit(userId);

        RegisterItineraryRequest request = validateSelectedFlight(
                rawFlightNumber, rawOriginAirport, rawDestinationAirport, departureDate, requestedVisible);
        if (validateSchedule) {
            validateScheduleWithProvider(request);
        }

        long startNanos = System.nanoTime();
        List<String> payloads = scanner.scanUpload(file);
        MatchDecision decision = evaluateCandidates(payloads, request);
        long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L;

        // Resolve schedule outside any DB write transaction; provider failures must not break verification.
        FlightScheduleResolver.ResolvedSchedule resolvedSchedule =
                registration.resolveScheduleIfMissing(request);

        // Log only non-sensitive metadata: never raw barcode text, passenger name, or PNR.
        log.info(
                "Ticket verification processed: userId={} outcome={} reason={} mismatches={} durationMs={}",
                userId,
                decision.outcome(),
                decision.reasonCode(),
                decision.mismatchedFields(),
                elapsedMs);

        boolean matched = decision.outcome() == VerificationOutcome.DOCUMENT_MATCHED;
        var regOutcome = registration.registerWithVerification(
                userId, request, resolvedSchedule, matched, matched && requestedVisible);
        VerifyItineraryResponse body = VerifyItineraryResponse.from(
                regOutcome.response(), decision.outcome(), decision.reasonCode(), decision.mismatchedFields());
        return new VerificationResult(body, regOutcome.created());
    }

    public void clearRateLimits() {
        rateBuckets.clear();
    }

    private void enforceRateLimit(UUID userId) {
        long currentMinute = Instant.now().getEpochSecond() / RATE_WINDOW_SECONDS;
        if (rateBuckets.size() >= MAX_RATE_BUCKETS) {
            rateBuckets.entrySet().removeIf(entry -> entry.getValue().epochMinute() < currentMinute);
        }
        RateWindow updated = rateBuckets.compute(userId, (ignored, existing) -> {
            if (existing == null || existing.epochMinute() < currentMinute) {
                return new RateWindow(currentMinute, 1);
            }
            return new RateWindow(currentMinute, existing.count() + 1);
        });
        if (updated != null && updated.count() > rateLimitPerMinute) {
            throw ApiFailure.tooManyRequests("Too many verification attempts. Please wait a minute and retry.");
        }
    }

    private void validateScheduleWithProvider(RegisterItineraryRequest request) {
        Matcher matcher = FLIGHT_PARTS.matcher(request.flightNumber());
        if (!matcher.matches()) {
            throw ApiFailure.invalid("flightNumber is invalid.");
        }
        FlightProvider.LookupResult lookup = flightProvider.lookup(
                matcher.group(1),
                matcher.group(2),
                request.originAirport(),
                request.destinationAirport(),
                request.departureDate());
        JsonNode data = lookup == null ? null : lookup.data();
        if (data == null || data.isNull() || data.isEmpty()) {
            throw ApiFailure.invalid("Selected flight was not found in the active flight schedule.");
        }
        if (data.has("flights") && data.get("flights").isArray() && data.get("flights").isEmpty()) {
            throw ApiFailure.invalid("Selected flight was not found in the active flight schedule.");
        }
    }

    private static RegisterItineraryRequest validateSelectedFlight(
            String rawFlightNumber,
            String rawOriginAirport,
            String rawDestinationAirport,
            LocalDate departureDate,
            boolean requestedVisible) {
        String flightNumber = RegisterItineraryRequest.normalizeFlightKeyForQuery(rawFlightNumber);
        if (departureDate == null) {
            throw ApiFailure.invalid("departureDate (YYYY-MM-DD) is required.");
        }
        String origin = validateAirport(rawOriginAirport, "originAirport");
        String destination = validateAirport(rawDestinationAirport, "destinationAirport");
        if (origin.equals(destination)) {
            throw ApiFailure.invalid("originAirport and destinationAirport must be distinct.");
        }
        return new RegisterItineraryRequest(flightNumber, departureDate, origin, destination, requestedVisible);
    }

    private static String validateAirport(String raw, String field) {
        String normalized = RegisterItineraryRequest.normalizeCode(raw);
        if (normalized == null || !normalized.matches("[A-Z]{3}")) {
            throw ApiFailure.invalid(field + " must be a 3-letter IATA airport code.");
        }
        return normalized;
    }

    private static MatchDecision evaluateCandidates(List<String> payloads, RegisterItineraryRequest selected) {
        Map<String, BcbpParser.ParsedBcbp> uniqueValid = new LinkedHashMap<>();
        boolean sawMultiLeg = false;
        boolean sawMalformed = false;

        for (String payload : payloads) {
            BcbpParser.ParseResult parsed = BcbpParser.parse(payload);
            switch (parsed.status()) {
                case VALID -> {
                    BcbpParser.ParsedBcbp data = parsed.data();
                    String key = data.normalizedFlightNumber() + "|" + data.originAirport()
                            + "|" + data.destinationAirport() + "|" + data.dayOfYear();
                    uniqueValid.putIfAbsent(key, data);
                }
                case UNSUPPORTED_MULTI_LEG -> sawMultiLeg = true;
                case MALFORMED -> sawMalformed = true;
                case NOT_BCBP -> {
                    // Ignore promotional, payment, or unrelated URL barcodes.
                }
            }
        }

        if (uniqueValid.isEmpty()) {
            if (sawMultiLeg) {
                return new MatchDecision(VerificationOutcome.INCONCLUSIVE, "UNSUPPORTED_MULTI_LEG", List.of());
            }
            if (sawMalformed) {
                return new MatchDecision(VerificationOutcome.INCONCLUSIVE, "UNSUPPORTED_OR_MALFORMED_BARCODE", List.of());
            }
            return new MatchDecision(VerificationOutcome.INCONCLUSIVE, "NO_BARCODE_FOUND", List.of());
        }

        if (uniqueValid.size() > 1) {
            return new MatchDecision(VerificationOutcome.INCONCLUSIVE, "MULTIPLE_CONFLICTING_BARCODES", List.of());
        }

        BcbpParser.ParsedBcbp candidate = uniqueValid.values().iterator().next();
        List<String> mismatches = BcbpParser.mismatchFields(
                candidate,
                selected.flightNumber(),
                selected.originAirport(),
                selected.destinationAirport(),
                selected.departureDate());
        if (mismatches.isEmpty()) {
            return new MatchDecision(VerificationOutcome.DOCUMENT_MATCHED, "FLIGHT_FIELDS_MATCHED", List.of());
        }
        return new MatchDecision(VerificationOutcome.REJECTED, "FLIGHT_MISMATCH", mismatches);
    }
}
