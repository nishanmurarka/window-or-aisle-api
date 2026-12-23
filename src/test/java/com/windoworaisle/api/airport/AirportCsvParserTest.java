package com.windoworaisle.api.airport;

import com.windoworaisle.api.airport.AirportCsvParser.ParseResult;
import java.io.InputStream;
import java.io.StringReader;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AirportCsvParserTest {
    @Test
    void filtersInvalidRowsNormalizesCodesAndHandlesQuotesAndIcao() throws Exception {
        String csv = "\uFEFFid,name,iso_country,municipality,scheduled_service,iata_code,icao_code\r\n"
                + "1,\"Paris, \"\"Charles\"\" Airport\",fr,Paris,1,cdg,lfpg\r\n"
                + "2,Empty IATA Airport,US,New York,1,,KJFK\r\n"
                + "3,Too Long IATA,US,Austin,1,ABCD,KAUS\r\n"
                + "4,Too Short IATA,US,Boston,1,BO,KBOS\r\n"
                + "5,Numeric IATA,US,Miami,1,12A,KMIA\r\n"
                + "not-a-number,Bad ID,US,Denver,1,DEN,KDEN\r\n"
                + "6,   ,US,Seattle,1,SEA,KSEA\r\n"
                + "7,Bad Country,USA,London,1,LHR,EGLL\r\n"
                + "8,Invalid ICAO Airport,in,Bengaluru,1,blr,BAD!!\r\n";

        ParseResult result = AirportCsvParser.parse(new StringReader(csv));

        assertThat(result.skippedInvalid()).isEqualTo(7);
        assertThat(result.skippedDuplicates()).isZero();
        assertThat(result.airports()).hasSize(2);
        assertThat(result.airports().get(0).iataCode()).isEqualTo("CDG");
        assertThat(result.airports().get(0).icaoCode()).isEqualTo("LFPG");
        assertThat(result.airports().get(0).name()).isEqualTo("Paris, \"Charles\" Airport");
        assertThat(result.airports().get(0).countryCode()).isEqualTo("FR");
        assertThat(result.airports().get(1).iataCode()).isEqualTo("BLR");
        assertThat(result.airports().get(1).icaoCode()).isNull();
        assertThat(result.airports().get(1).countryCode()).isEqualTo("IN");
    }

    @Test
    void deduplicatesIataAndPrefersScheduledService() throws Exception {
        String csv = "id,name,iso_country,municipality,scheduled_service,iata_code\n"
                + "10,Old Closed Airport,IN,Delhi,0,DEL\n"
                + "11,Indira Gandhi International Airport,IN,New Delhi,1,DEL\n"
                + "12,Duplicate Scheduled Airport,IN,Delhi,1,DEL\n"
                + "11,Duplicate ID Different IATA,IN,Mumbai,1,BOM\n";

        ParseResult result = AirportCsvParser.parse(new StringReader(csv));

        assertThat(result.skippedInvalid()).isZero();
        assertThat(result.skippedDuplicates()).isEqualTo(3);
        assertThat(result.airports()).hasSize(1);
        assertThat(result.airports().getFirst().id()).isEqualTo(11L);
        assertThat(result.airports().getFirst().iataCode()).isEqualTo("DEL");
        assertThat(result.airports().getFirst().name()).isEqualTo("Indira Gandhi International Airport");
    }

    @Test
    void rejectsMissingRequiredHeaders() {
        assertThatThrownBy(() -> AirportCsvParser.parse(new StringReader("id,name\n1,Test\n")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("iata_code");
    }

    @Test
    void parsesBundledOurAirportsDatasetWithProperUtf8() throws Exception {
        try (InputStream stream = new ClassPathResource("data/airports.csv").getInputStream()) {
            ParseResult result = AirportCsvParser.parse(stream);
            assertThat(result.airports()).hasSize(1166);
            assertThat(result.skippedInvalid()).isEqualTo(3);
            assertThat(result.skippedDuplicates()).isZero();
            assertThat(result.airports())
                    .anyMatch(a -> "ZRH".equals(a.iataCode()) && "Zürich Airport".equals(a.name()))
                    .anyMatch(a -> "BLR".equals(a.iataCode()) && "IN".equals(a.countryCode()));
        }
    }

    @Test
    void matchesIfNoneMatchHeaderForms() {
        String etag = "\"abc123\"";
        assertThat(AirportService.matchesIfNoneMatch("\"abc123\"", etag)).isTrue();
        assertThat(AirportService.matchesIfNoneMatch("W/\"abc123\"", etag)).isTrue();
        assertThat(AirportService.matchesIfNoneMatch("\"other\", W/\"abc123\"", etag)).isTrue();
        assertThat(AirportService.matchesIfNoneMatch("*", etag)).isTrue();
        assertThat(AirportService.matchesIfNoneMatch("\"different\"", etag)).isFalse();
        assertThat(AirportService.matchesIfNoneMatch("", etag)).isFalse();
        assertThat(AirportService.matchesIfNoneMatch(null, etag)).isFalse();
    }
}
