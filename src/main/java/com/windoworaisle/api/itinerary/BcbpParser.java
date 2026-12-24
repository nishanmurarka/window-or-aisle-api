package com.windoworaisle.api.itinerary;

import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Fixed-width IATA BCBP (Resolution 792) parser supporting single-segment (M1) payloads.
 * Passenger name ([2, 22)) and booking reference/PNR ([23, 30)) are skipped without
 * validation, retention, or logging.
 */
public final class BcbpParser {
    private static final int MANDATORY_LENGTH = 60;
    private static final Pattern IATA_AIRPORT = Pattern.compile("^[A-Z]{3}$");
    private static final Pattern CARRIER = Pattern.compile("^[A-Z0-9]{2,3}$");
    private static final Pattern BCBP_FLIGHT_NUMBER = Pattern.compile("^([0-9]{1,4})([A-Z]?)$");
    private static final Pattern DAY_OF_YEAR = Pattern.compile("^[0-9]{3}$");
    private static final Pattern HEX_SIZE = Pattern.compile("^[0-9A-F]{2}$");
    private static final Pattern FULL_FLIGHT_NUMBER =
            Pattern.compile("^([A-Z]{2}|[A-Z][0-9]|[0-9][A-Z]|[A-Z]{3})([0-9]{1,4})([A-Z]?)$");

    public enum Status {
        VALID,
        NOT_BCBP,
        UNSUPPORTED_MULTI_LEG,
        MALFORMED
    }

    public record ParsedBcbp(
            String carrierCode,
            String normalizedFlightNumber,
            String originAirport,
            String destinationAirport,
            int dayOfYear) {}

    public record ParseResult(Status status, ParsedBcbp data, String reasonCode) {
        static ParseResult valid(ParsedBcbp data) {
            return new ParseResult(Status.VALID, data, null);
        }

        static ParseResult notBcbp() {
            return new ParseResult(Status.NOT_BCBP, null, "NOT_BCBP");
        }

        static ParseResult multiLeg() {
            return new ParseResult(Status.UNSUPPORTED_MULTI_LEG, null, "UNSUPPORTED_MULTI_LEG");
        }

        static ParseResult malformed(String reasonCode) {
            return new ParseResult(Status.MALFORMED, null, reasonCode);
        }
    }

    private BcbpParser() {
    }

    public static ParseResult parse(String rawPayload) {
        if (rawPayload == null || rawPayload.isEmpty()) {
            return ParseResult.notBcbp();
        }
        // Remove only trailing line terminators; never strip leading or internal significant spaces.
        String payload = stripTrailingLineBreaks(rawPayload);
        if (payload.isEmpty() || payload.charAt(0) != 'M') {
            return ParseResult.notBcbp();
        }
        if (payload.length() < MANDATORY_LENGTH) {
            // Distinguish arbitrary text starting with 'M' from an actual truncated BCBP string.
            if (payload.length() >= 2 && payload.charAt(1) >= '1' && payload.charAt(1) <= '9') {
                return ParseResult.malformed("TRUNCATED_BCBP");
            }
            return ParseResult.notBcbp();
        }

        char legChar = payload.charAt(1);
        if (legChar >= '2' && legChar <= '9') {
            return ParseResult.multiLeg();
        }
        if (legChar != '1') {
            return ParseResult.malformed("INVALID_LEG_COUNT");
        }

        // Fixed-width fields [2, 22) passenger name, [22, 23) e-ticket indicator, and [23, 30) PNR
        // are deliberately skipped without inspection, validation, or retention.
        String origin = payload.substring(30, 33).trim().toUpperCase(Locale.ROOT);
        String destination = payload.substring(33, 36).trim().toUpperCase(Locale.ROOT);
        String carrier = payload.substring(36, 39).trim().toUpperCase(Locale.ROOT);
        String flightRaw = payload.substring(39, 44).trim().toUpperCase(Locale.ROOT);
        String dayRaw = payload.substring(44, 47);
        // [47, 58) cabin class, seat, check-in sequence, and passenger status are optional pre-check-in.
        String fieldSizeHex = payload.substring(58, 60).toUpperCase(Locale.ROOT);

        if (!IATA_AIRPORT.matcher(origin).matches() || !IATA_AIRPORT.matcher(destination).matches()) {
            return ParseResult.malformed("INVALID_AIRPORT_CODE");
        }
        if (origin.equals(destination)) {
            return ParseResult.malformed("IDENTICAL_AIRPORTS");
        }
        if (!CARRIER.matcher(carrier).matches()) {
            return ParseResult.malformed("INVALID_CARRIER_CODE");
        }

        Matcher flightMatcher = BCBP_FLIGHT_NUMBER.matcher(flightRaw);
        if (!flightMatcher.matches()) {
            return ParseResult.malformed("INVALID_FLIGHT_NUMBER");
        }
        String digits = stripLeadingZeros(flightMatcher.group(1));
        if ("0".equals(digits)) {
            return ParseResult.malformed("INVALID_FLIGHT_NUMBER");
        }
        String suffix = flightMatcher.group(2);
        String normalizedFlight = carrier + digits + suffix;

        if (!DAY_OF_YEAR.matcher(dayRaw).matches()) {
            return ParseResult.malformed("INVALID_DAY_OF_YEAR");
        }
        int dayOfYear = Integer.parseInt(dayRaw);
        if (dayOfYear < 1 || dayOfYear > 366) {
            return ParseResult.malformed("INVALID_DAY_OF_YEAR");
        }

        if (!HEX_SIZE.matcher(fieldSizeHex).matches()) {
            return ParseResult.malformed("INVALID_VARIABLE_SECTION_SIZE");
        }
        int variableSize = Integer.parseInt(fieldSizeHex, 16);
        if (payload.length() < MANDATORY_LENGTH + variableSize) {
            return ParseResult.malformed("TRUNCATED_VARIABLE_SECTION");
        }

        return ParseResult.valid(new ParsedBcbp(carrier, normalizedFlight, origin, destination, dayOfYear));
    }

    /**
     * Canonicalizes a flight number (e.g. "6E0451" or "6E 451") to match BCBP normalization ("6E451").
     */
    public static String canonicalizeFlightNumber(String flightNumber) {
        if (flightNumber == null) {
            return null;
        }
        String compact = flightNumber.strip().replaceAll("\\s+", "").toUpperCase(Locale.ROOT);
        Matcher matcher = FULL_FLIGHT_NUMBER.matcher(compact);
        if (!matcher.matches()) {
            return compact;
        }
        String digits = stripLeadingZeros(matcher.group(2));
        return matcher.group(1) + digits + matcher.group(3);
    }

    private static String stripLeadingZeros(String digits) {
        int i = 0;
        while (i < digits.length() - 1 && digits.charAt(i) == '0') {
            i++;
        }
        return digits.substring(i);
    }

    private static String stripTrailingLineBreaks(String value) {
        int end = value.length();
        while (end > 0) {
            char c = value.charAt(end - 1);
            if (c == '\r' || c == '\n') {
                end--;
            } else {
                break;
            }
        }
        return end == value.length() ? value : value.substring(0, end);
    }

    static List<String> mismatchFields(
            ParsedBcbp candidate,
            String expectedFlightNumber,
            String expectedOrigin,
            String expectedDestination,
            java.time.LocalDate expectedDepartureDate) {
        java.util.ArrayList<String> mismatches = new java.util.ArrayList<>(4);
        String canonicalExpected = canonicalizeFlightNumber(expectedFlightNumber);
        if (!candidate.normalizedFlightNumber().equals(canonicalExpected)) {
            mismatches.add("flightNumber");
        }
        if (!candidate.originAirport().equals(expectedOrigin)) {
            mismatches.add("originAirport");
        }
        if (!candidate.destinationAirport().equals(expectedDestination)) {
            mismatches.add("destinationAirport");
        }
        boolean validDayForYear = candidate.dayOfYear() <= expectedDepartureDate.lengthOfYear();
        if (!validDayForYear || candidate.dayOfYear() != expectedDepartureDate.getDayOfYear()) {
            mismatches.add("departureDate");
        }
        return List.copyOf(mismatches);
    }
}
