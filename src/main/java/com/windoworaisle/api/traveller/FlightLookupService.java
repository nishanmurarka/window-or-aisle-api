package com.windoworaisle.api.traveller;

import com.fasterxml.jackson.databind.JsonNode;
import com.windoworaisle.api.exception.ApiFailure;
import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.util.UriComponentsBuilder;

@Service
@Profile("!uat")
public class FlightLookupService implements FlightProvider {
    private static final Logger log = LoggerFactory.getLogger(FlightLookupService.class);
    private static final DateTimeFormatter ROUTE_DATE_FORMAT = DateTimeFormatter.ofPattern("yyyy/MM/dd");
    private static final Duration CACHE_TTL = Duration.ofMinutes(5);
    private static final int MAX_CACHE_ENTRIES = 1500;

    private record CachedEntry(JsonNode data, Instant expiresAt) {}

    private final RestClient client;
    private final String detailsTemplate;
    private final String routeTemplate;
    private final ConcurrentHashMap<String, CachedEntry> cache = new ConcurrentHashMap<>();

    public FlightLookupService(
            @Value("${FLIGHT_DETAILS_API:}") String detailsTemplate,
            @Value("${FLIGHT_ROUTE_OPTIONS_API:}") String routeTemplate) {
        this.detailsTemplate = detailsTemplate == null ? "" : detailsTemplate.strip();
        this.routeTemplate = routeTemplate == null ? "" : routeTemplate.strip();
        HttpClient httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build();
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(httpClient);
        factory.setReadTimeout(Duration.ofSeconds(10));
        this.client = RestClient.builder().requestFactory(factory).build();
    }

    @Override
    public LookupResult lookup(
            String airlineCode,
            String flightNumber,
            String originAirport,
            String destinationAirport,
            LocalDate departureDate) {
        if (departureDate == null) {
            throw ApiFailure.invalid("departureDate (YYYY-MM-DD) is required.");
        }
        String airline = normalize(airlineCode);
        String flight = normalize(flightNumber);
        String origin = normalize(originAirport);
        String destination = normalize(destinationAirport);

        if (airline != null && flight != null) {
            return fetchDetails(airline, flight, departureDate);
        }
        if (origin != null && destination != null) {
            return fetchRouteOptions(origin, destination, departureDate);
        }
        throw ApiFailure.invalid(
                "Provide either airlineCode and flightNumber, or originAirport and destinationAirport.");
    }

    private LookupResult fetchDetails(String airline, String flight, LocalDate date) {
        if (detailsTemplate.isBlank()) {
            throw ApiFailure.serviceUnavailable("Flight details API is not configured.");
        }
        if (!airline.matches("[A-Z0-9]{2,3}")) {
            throw ApiFailure.invalid("airlineCode must be 2–3 alphanumeric characters.");
        }
        String numberOnly = flight.startsWith(airline) ? flight.substring(airline.length()) : flight;
        if (!numberOnly.matches("[0-9]{1,4}[A-Z]?")) {
            throw ApiFailure.invalid("flightNumber must contain 1–4 digits (with optional letter), optionally prefixed by airlineCode.");
        }
        String detailsKey = detailsCacheKey(airline, numberOnly, date);
        Optional<JsonNode> cached = getCached(detailsKey);
        if (cached.isPresent()) {
            log.info("Cache hit for flight details key: {}", detailsKey);
            return new LookupResult("FLIGHT_DETAILS", cached.get());
        }
        String detailsDate = date.format(ROUTE_DATE_FORMAT);
        String expanded = detailsTemplate
                .replace("{Airline_code}", airline)
                .replace("{airlineCode}", airline)
                .replace("{flight_number}", numberOnly)
                .replace("{flightNumber}", numberOnly)
                .replace("{date(yyyy/MM/dd)}", detailsDate)
                .replace("{YYYY}", String.format("%04d", date.getYear()))
                .replace("{MM}", String.format("%02d", date.getMonthValue()))
                .replace("{DD}", String.format("%02d", date.getDayOfMonth()));
        URI uri = URI.create(UriComponentsBuilder.fromUriString(expanded).build().encode().toUriString());
        log.info("Calling flight details API: {}", uri);
        JsonNode data = fetchJson(uri);
        putCached(detailsKey, data);
        return new LookupResult("FLIGHT_DETAILS", data);
    }

    private LookupResult fetchRouteOptions(String origin, String destination, LocalDate date) {
        if (routeTemplate.isBlank()) {
            throw ApiFailure.serviceUnavailable("Flight route options API is not configured.");
        }
        if (!origin.matches("[A-Z]{3}") || !destination.matches("[A-Z]{3}")) {
            throw ApiFailure.invalid("originAirport and destinationAirport must be 3-letter IATA codes.");
        }
        if (origin.equals(destination)) {
            throw ApiFailure.invalid("Airports must be distinct.");
        }
        String routeKey = routeCacheKey(origin, destination, date);
        Optional<JsonNode> cached = getCached(routeKey);
        if (cached.isPresent()) {
            log.info("Cache hit for flight route key: {}", routeKey);
            return new LookupResult("FLIGHT_ROUTE_OPTIONS", cached.get());
        }
        String routeDate = date.format(ROUTE_DATE_FORMAT);
        String expanded = routeTemplate
                .replace("{origin}", origin)
                .replace("{destination}", destination)
                .replace("{date(yyyy/MM/dd)}", routeDate);
        URI uri = UriComponentsBuilder.fromUriString(expanded).build().encode().toUri();
        log.info("Calling flight route options API: {}", uri);
        JsonNode data = fetchJson(uri);
        putCached(routeKey, data);
        return new LookupResult("FLIGHT_ROUTE_OPTIONS", data);
    }

    @Override
    public void clearCache() {
        cache.clear();
    }

    private Optional<JsonNode> getCached(String key) {
        CachedEntry entry = cache.get(key);
        if (entry == null) {
            return Optional.empty();
        }
        if (entry.expiresAt().isAfter(Instant.now())) {
            return Optional.of(entry.data());
        }
        cache.remove(key, entry);
        return Optional.empty();
    }

    private void putCached(String key, JsonNode data) {
        Instant now = Instant.now();
        if (cache.size() >= MAX_CACHE_ENTRIES) {
            cache.entrySet().removeIf(entry -> !entry.getValue().expiresAt().isAfter(now));
            if (cache.size() >= MAX_CACHE_ENTRIES) {
                cache.clear();
            }
        }
        cache.put(key, new CachedEntry(data, now.plus(CACHE_TTL)));
    }

    private static String detailsCacheKey(String airline, String numberOnly, LocalDate date) {
        return "DETAILS|" + airline + numberOnly + "|" + date;
    }

    private static String routeCacheKey(String origin, String destination, LocalDate date) {
        return "ROUTE|" + origin + "|" + destination + "|" + date;
    }

    private JsonNode fetchJson(URI uri) {
        try {
            JsonNode body = client.get()
                    .uri(uri)
                    .accept(MediaType.APPLICATION_JSON)
                    .retrieve()
                    .body(JsonNode.class);
            if (body == null) {
                throw ApiFailure.badGateway("Flight provider returned an empty response.");
            }
            return body;
        } catch (ApiFailure failure) {
            throw failure;
        } catch (RestClientException failure) {
            throw ApiFailure.badGateway("Unable to retrieve flight data from provider.");
        }
    }

    static String normalize(String input) {
        if (input == null) {
            return null;
        }
        String trimmed = input.strip().toUpperCase(Locale.ROOT);
        return trimmed.isEmpty() ? null : trimmed;
    }
}
