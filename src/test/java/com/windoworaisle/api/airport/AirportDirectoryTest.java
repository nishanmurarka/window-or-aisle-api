package com.windoworaisle.api.airport;

import com.fasterxml.jackson.databind.JsonNode;
import com.windoworaisle.api.DatabaseTest;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MvcResult;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class AirportDirectoryTest extends DatabaseTest {
    @Autowired
    private AirportImportService importService;

    @Autowired
    private AirportService airportService;

    @MockitoSpyBean
    private AirportRepository airportRepository;

    @Test
    void loadsDatasetServesCachedConditionalResponsesAndInvalidatesOnUpdate() throws Exception {
        // Startup import populated all 1,166 valid IATA airports and excluded the 3 blank-IATA rows.
        assertThat(db.queryForObject("SELECT count(*) FROM airports", Integer.class)).isEqualTo(1166);
        assertThat(db.queryForObject(
                "SELECT count(*) FROM airports WHERE id IN (313797, 610368, 610367)", Integer.class)).isZero();

        // DB constraints prevent invalid or duplicate IATA codes.
        assertThatThrownBy(() -> db.update(
                "INSERT INTO airports(id, iata_code, name, city, country_code) VALUES (999990, 'BLR', 'Dup', 'City', 'IN')"))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> db.update(
                "INSERT INTO airports(id, iata_code, name, city, country_code) VALUES (999990, 'XX', 'Bad', 'City', 'IN')"))
                .isInstanceOf(DataIntegrityViolationException.class);

        // Start from a cold cache so repository read count is deterministic.
        airportService.invalidate();
        clearInvocations(airportRepository);

        // First public GET loads from DB, returns lightweight DTOs with Cache-Control and ETag.
        MvcResult first = mvc.perform(get("/api/v1/airports"))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "public, max-age=86400"))
                .andExpect(header().exists("ETag"))
                .andExpect(content().contentTypeCompatibleWith("application/json"))
                .andReturn();

        String initialEtag = first.getResponse().getHeader("ETag");
        JsonNode airports = json.readTree(first.getResponse().getContentAsString(StandardCharsets.UTF_8));
        assertThat(airports).hasSize(1166);
        JsonNode sample = airports.get(0);
        assertThat(sample.has("id")).isTrue();
        assertThat(sample.has("iataCode")).isTrue();
        assertThat(sample.has("name")).isTrue();
        assertThat(sample.has("city")).isTrue();
        assertThat(sample.has("countryCode")).isTrue();
        assertThat(sample.has("icaoCode")).isFalse();
        assertThat(sample.has("updatedAt")).isFalse();

        // Second GET is served purely from memory (zero additional DB queries).
        mvc.perform(get("/api/v1/airports"))
                .andExpect(status().isOk())
                .andExpect(header().string("ETag", initialEtag));
        verify(airportRepository, times(1)).findAllByOrderByIataCodeAscIdAsc();

        // Conditional request with matching strong ETag returns 304 without a body.
        mvc.perform(get("/api/v1/airports").header("If-None-Match", initialEtag))
                .andExpect(status().isNotModified())
                .andExpect(header().string("Cache-Control", "public, max-age=86400"))
                .andExpect(header().string("ETag", initialEtag))
                .andExpect(content().string(""));

        // Weak ETag match also returns 304.
        mvc.perform(get("/api/v1/airports").header("If-None-Match", "W/" + initialEtag))
                .andExpect(status().isNotModified())
                .andExpect(content().string(""));

        // Stale ETag returns 200 with full body.
        mvc.perform(get("/api/v1/airports").header("If-None-Match", "\"stale\""))
                .andExpect(status().isOk())
                .andExpect(header().string("ETag", initialEtag));

        // CORS preflight permits If-None-Match and exposes ETag for the configured frontend origin.
        mvc.perform(options("/api/v1/airports")
                        .header("Origin", "http://localhost:5173")
                        .header("Access-Control-Request-Method", "GET")
                        .header("Access-Control-Request-Headers", "If-None-Match"))
                .andExpect(status().isOk())
                .andExpect(header().string("Access-Control-Allow-Origin", "http://localhost:5173"))
                .andExpect(header().string("Access-Control-Allow-Headers",
                        org.hamcrest.Matchers.containsString("If-None-Match")));

        // Re-importing the exact same CSV is idempotent (0 changes, same ETag, cache stays warm).
        clearInvocations(airportRepository);
        try (InputStream stream = new ClassPathResource("data/airports.csv").getInputStream()) {
            var reimport = importService.importCsv(stream);
            assertThat(reimport.parsed()).isEqualTo(1166);
            assertThat(reimport.changedRows()).isZero();
        }
        mvc.perform(get("/api/v1/airports").header("If-None-Match", initialEtag))
                .andExpect(status().isNotModified());
        verifyNoInteractions(airportRepository);

        // Empty CSV fails loudly without touching DB or invalidating cache.
        assertThatThrownBy(() -> importService.importCsv(
                new ByteArrayInputStream("id,name,iso_country,iata_code\n".getBytes(StandardCharsets.UTF_8))))
                .isInstanceOf(IllegalArgumentException.class);
        mvc.perform(get("/api/v1/airports").header("If-None-Match", initialEtag))
                .andExpect(status().isNotModified());
        verifyNoInteractions(airportRepository);

        // Updating dataset invalidates cache, changes ETag, and returns 200 for old ETag.
        String updatedCsv = "id,name,iso_country,municipality,scheduled_service,iata_code,icao_code\n"
                + "999991,Test Future Airport,IN,Test City,1,ZZZ,VZZZ\n"
                + "999992,Reassigned BLR Airport,IN,Bengaluru,1,BLR,VOBL\n";
        try {
            var update = importService.importCsv(new ByteArrayInputStream(updatedCsv.getBytes(StandardCharsets.UTF_8)));
            assertThat(update.changedRows()).isGreaterThanOrEqualTo(2);

            MvcResult afterUpdate = mvc.perform(get("/api/v1/airports").header("If-None-Match", initialEtag))
                    .andExpect(status().isOk())
                    .andReturn();
            String updatedEtag = afterUpdate.getResponse().getHeader("ETag");
            assertThat(updatedEtag).isNotEqualTo(initialEtag);
            assertThat(afterUpdate.getResponse().getContentAsString(StandardCharsets.UTF_8))
                    .contains("Test Future Airport")
                    .contains("Reassigned BLR Airport");

            // Conditional request with the new ETag returns 304.
            mvc.perform(get("/api/v1/airports").header("If-None-Match", updatedEtag))
                    .andExpect(status().isNotModified())
                    .andExpect(content().string(""));
        } finally {
            db.update("DELETE FROM airports WHERE id IN (999991, 999992)");
            try (InputStream stream = new ClassPathResource("data/airports.csv").getInputStream()) {
                importService.importCsv(stream);
            }
            airportService.invalidate();
        }
    }
}
