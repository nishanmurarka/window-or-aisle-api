package com.windoworaisle.api.traveller;

import com.sun.net.httpserver.HttpServer;
import com.windoworaisle.api.DatabaseTest;
import com.windoworaisle.api.exception.ApiFailure;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class FlightLookupTest extends DatabaseTest {
    private static HttpServer provider;
    private static final AtomicReference<String> lastPathAndQuery = new AtomicReference<>();
    private static volatile int providerStatus = 200;

    @DynamicPropertySource
    static void flightApis(DynamicPropertyRegistry properties) throws Exception {
        provider = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        provider.createContext("/", exchange -> {
            String raw = exchange.getRequestURI().getRawPath();
            String query = exchange.getRequestURI().getRawQuery();
            lastPathAndQuery.set(query == null ? raw : raw + "?" + query);
            byte[] bytes = ("{\"echo\":\"" + raw + "\"}").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(providerStatus, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        provider.start();
        String base = "http://127.0.0.1:" + provider.getAddress().getPort();
        properties.add("FLIGHT_DETAILS_API", () -> base + "/details/{Airline_code}/{flight_number}/{date(yyyy/MM/dd)}");
        properties.add("FLIGHT_ROUTE_OPTIONS_API",
                () -> base + "/route/{origin}/{destination}/{date(yyyy/MM/dd)}?carrierCode=&numHours=24&hour=0");
    }

    @AfterAll
    static void stop() {
        if (provider != null) {
            provider.stop(0);
        }
    }

    @Test
    void looksUpFlightDetailsPubliclyAndPrioritizesOverRoute() throws Exception {
        providerStatus = 200;
        mvc.perform(get("/api/v1/flights/search")
                        .param("airlineCode", "6e")
                        .param("flightNumber", "6e123")
                        .param("originAirport", "BLR")
                        .param("destinationAirport", "CCU")
                        .param("departureDate", "2027-01-05"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.source").value("FLIGHT_DETAILS"))
                .andExpect(jsonPath("$.data.echo").value("/details/6E/123/2027/01/05"));
        assertThat(lastPathAndQuery.get()).isEqualTo("/details/6E/123/2027/01/05");
    }

    @Test
    void looksUpRouteOptionsWithSlashDateAndLeavesCarrierCodeUntouched() throws Exception {
        providerStatus = 200;
        mvc.perform(get("/api/v1/flights/search")
                        .param("originAirport", "blr")
                        .param("destinationAirport", "ccu")
                        .param("departureDate", "2027-01-05"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.source").value("FLIGHT_ROUTE_OPTIONS"))
                .andExpect(jsonPath("$.data.echo").value("/route/BLR/CCU/2027/01/05"));
        assertThat(lastPathAndQuery.get()).isEqualTo("/route/BLR/CCU/2027/01/05?carrierCode=&numHours=24&hour=0");

        mvc.perform(get("/api/v1/flights/search")
                        .param("originAirport", "BLR")
                        .param("destinationAirport", "CCU")
                        .param("airlineCode", "6e")
                        .param("departureDate", "2027-01-05"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.source").value("FLIGHT_ROUTE_OPTIONS"));
        assertThat(lastPathAndQuery.get()).isEqualTo("/route/BLR/CCU/2027/01/05?carrierCode=&numHours=24&hour=0");
    }

    @Test
    void validatesParamsMapsUpstreamErrorsAndKeepsTravellerSearchAuthenticated() throws Exception {
        mvc.perform(get("/api/v1/flights/search")
                        .param("airlineCode", "6E")
                        .param("flightNumber", "123"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));

        mvc.perform(get("/api/v1/flights/search")
                        .param("airlineCode", "6E")
                        .param("departureDate", "2027-01-05"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));

        mvc.perform(get("/api/v1/flights/search")
                        .param("originAirport", "BLR")
                        .param("destinationAirport", "BLR")
                        .param("departureDate", "2027-01-05"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));

        mvc.perform(get("/api/v1/flights/search")
                        .param("airlineCode", "6E")
                        .param("flightNumber", "6E")
                        .param("departureDate", "2027-01-05"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));

        providerStatus = 500;
        mvc.perform(get("/api/v1/flights/search")
                        .param("airlineCode", "6E")
                        .param("flightNumber", "123")
                        .param("departureDate", "2027-01-05"))
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.code").value("FLIGHT_PROVIDER_ERROR"));

        mvc.perform(post("/api/v1/travellers/search")).andExpect(status().isUnauthorized());

        FlightLookupService unconfigured = new FlightLookupService("", "");
        assertThatThrownBy(() -> unconfigured.lookup("6E", "123", null, null, LocalDate.of(2027, 1, 5)))
                .isInstanceOf(ApiFailure.class)
                .extracting("code")
                .isEqualTo("FLIGHT_PROVIDER_UNAVAILABLE");
    }
}
