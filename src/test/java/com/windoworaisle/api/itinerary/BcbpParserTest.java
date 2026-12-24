package com.windoworaisle.api.itinerary;

import java.time.LocalDate;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class BcbpParserTest {
    static String buildBcbp(
            int legs,
            String name,
            String pnr,
            String origin,
            String destination,
            String carrier,
            String flightNumber,
            String dayOfYear,
            String seat,
            String seq,
            String tail) {
        String fixed = "M"
                + legs
                + padRight(name, 20)
                + "E"
                + padRight(pnr, 7)
                + padRight(origin, 3)
                + padRight(destination, 3)
                + padRight(carrier, 3)
                + padRight(flightNumber, 5)
                + dayOfYear
                + "Y"
                + padRight(seat, 4)
                + padRight(seq, 5)
                + "1"
                + String.format("%02X", tail.length());
        assertThat(fixed).hasSize(60);
        return fixed + tail;
    }

    private static String padRight(String value, int width) {
        String v = value == null ? "" : value;
        if (v.length() > width) {
            return v.substring(0, width);
        }
        return v + " ".repeat(width - v.length());
    }

    @Test
    void parsesValidFixedWidthPayloadWithSignificantSpacesLeadingZerosAndOptionalSuffix() {
        String payload = buildBcbp(1, "SYNTHETIC/USER", "ABC123", "BLR", "CCU", "6E", "0451", "359", "", "", "") + "\r\n";
        var result = BcbpParser.parse(payload);
        assertThat(result.status()).isEqualTo(BcbpParser.Status.VALID);
        assertThat(result.data().carrierCode()).isEqualTo("6E");
        assertThat(result.data().normalizedFlightNumber()).isEqualTo("6E451");
        assertThat(result.data().originAirport()).isEqualTo("BLR");
        assertThat(result.data().destinationAirport()).isEqualTo("CCU");
        assertThat(result.data().dayOfYear()).isEqualTo(359);
        assertThat(result.data().toString()).doesNotContain("SYNTHETIC", "ABC123");

        String withSuffixAnd3CharCarrier = buildBcbp(1, "", "", "DEL", "BOM", "UAL", "0007A", "005", "014C", "00123", ">100");
        var suffixResult = BcbpParser.parse(withSuffixAnd3CharCarrier);
        assertThat(suffixResult.status()).isEqualTo(BcbpParser.Status.VALID);
        assertThat(suffixResult.data().normalizedFlightNumber()).isEqualTo("UAL7A");
        assertThat(suffixResult.data().dayOfYear()).isEqualTo(5);
    }

    @Test
    void canonicalizesSelectedFlightNumbersConsistentlyWithBcbp() {
        assertThat(BcbpParser.canonicalizeFlightNumber("6E0451")).isEqualTo("6E451");
        assertThat(BcbpParser.canonicalizeFlightNumber("6e 451")).isEqualTo("6E451");
        assertThat(BcbpParser.canonicalizeFlightNumber("UAL0007A")).isEqualTo("UAL7A");
        assertThat(BcbpParser.canonicalizeFlightNumber("3K012")).isEqualTo("3K12");
    }

    @Test
    void ignoresPassengerNameDifferencesAndValidatesLeapYearDayOfYear() {
        String leapDay = buildBcbp(1, "DIFFERENT/NAME", "ZZZ999", "BLR", "CCU", "6E", "6439", "366", "    ", "     ", "");
        var parsedLeap = BcbpParser.parse(leapDay);
        assertThat(parsedLeap.status()).isEqualTo(BcbpParser.Status.VALID);
        assertThat(BcbpParser.mismatchFields(parsedLeap.data(), "6E6439", "BLR", "CCU", LocalDate.of(2024, 12, 31)))
                .isEmpty();
        assertThat(BcbpParser.mismatchFields(parsedLeap.data(), "6E6439", "BLR", "CCU", LocalDate.of(2025, 12, 31)))
                .containsExactly("departureDate");

        // Isolated mismatches for each required field.
        assertThat(BcbpParser.mismatchFields(parsedLeap.data(), "6E9999", "BLR", "CCU", LocalDate.of(2024, 12, 31)))
                .containsExactly("flightNumber");
        assertThat(BcbpParser.mismatchFields(parsedLeap.data(), "6E6439", "DEL", "CCU", LocalDate.of(2024, 12, 31)))
                .containsExactly("originAirport");
        assertThat(BcbpParser.mismatchFields(parsedLeap.data(), "6E6439", "BLR", "BOM", LocalDate.of(2024, 12, 31)))
                .containsExactly("destinationAirport");
        assertThat(BcbpParser.mismatchFields(parsedLeap.data(), "6E6439", "BLR", "CCU", LocalDate.of(2024, 12, 30)))
                .containsExactly("departureDate");
    }

    @Test
    void handlesNonBcbpMultiLegMalformedAndVariableLengthBounds() {
        assertThat(BcbpParser.parse("https://example.invalid/promo").status()).isEqualTo(BcbpParser.Status.NOT_BCBP);
        assertThat(BcbpParser.parse("M2" + " ".repeat(80)).status()).isEqualTo(BcbpParser.Status.UNSUPPORTED_MULTI_LEG);
        assertThat(BcbpParser.parse("M1SHORT").status()).isEqualTo(BcbpParser.Status.MALFORMED);
        assertThat(BcbpParser.parse(buildBcbp(1, "A", "B", "BLR", "BLR", "6E", "6439", "359", "", "", "")).status())
                .isEqualTo(BcbpParser.Status.MALFORMED);
        assertThat(BcbpParser.parse(buildBcbp(1, "A", "B", "BLR", "CCU", "6E", "0000", "359", "", "", "")).status())
                .isEqualTo(BcbpParser.Status.MALFORMED);
        assertThat(BcbpParser.parse(buildBcbp(1, "A", "B", "BLR", "CCU", "6E", "6439", "367", "", "", "")).status())
                .isEqualTo(BcbpParser.Status.MALFORMED);
        assertThat(BcbpParser.parse(buildBcbp(1, "A", "B", "BLR", "CCU", "6E", "6439", "35A", "", "", "")).status())
                .isEqualTo(BcbpParser.Status.MALFORMED);

        // Truncated variable-length section declared as 0x10 (16 bytes) but only 2 provided.
        String declared = buildBcbp(1, "A", "B", "BLR", "CCU", "6E", "6439", "359", "", "", "1234567890ABCDEF");
        assertThat(BcbpParser.parse(declared.substring(0, 62)).status()).isEqualTo(BcbpParser.Status.MALFORMED);
    }
}
