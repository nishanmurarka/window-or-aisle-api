package com.windoworaisle.api.itinerary;

import com.windoworaisle.api.airport.AirportDto;
import com.windoworaisle.api.airport.AirportService;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * Resolves reliable IANA origin timezones only for unambiguous single-timezone countries.
 * Multi-timezone countries and unknown airports intentionally return {@code null} so callers
 * fall back to the conservative UTC+14 earliest-worldwide boundary.
 */
@Component
public class AirportTimezoneResolver {
    private static final Map<String, ZoneId> SINGLE_ZONE_BY_COUNTRY = Map.ofEntries(
            Map.entry("IN", ZoneId.of("Asia/Kolkata")),
            Map.entry("SG", ZoneId.of("Asia/Singapore")),
            Map.entry("AE", ZoneId.of("Asia/Dubai")),
            Map.entry("QA", ZoneId.of("Asia/Qatar")),
            Map.entry("OM", ZoneId.of("Asia/Muscat")),
            Map.entry("BH", ZoneId.of("Asia/Bahrain")),
            Map.entry("KW", ZoneId.of("Asia/Kuwait")),
            Map.entry("SA", ZoneId.of("Asia/Riyadh")),
            Map.entry("LK", ZoneId.of("Asia/Colombo")),
            Map.entry("NP", ZoneId.of("Asia/Kathmandu")),
            Map.entry("BD", ZoneId.of("Asia/Dhaka")),
            Map.entry("PK", ZoneId.of("Asia/Karachi")),
            Map.entry("TH", ZoneId.of("Asia/Bangkok")),
            Map.entry("MY", ZoneId.of("Asia/Kuala_Lumpur")),
            Map.entry("VN", ZoneId.of("Asia/Ho_Chi_Minh")),
            Map.entry("PH", ZoneId.of("Asia/Manila")),
            Map.entry("TW", ZoneId.of("Asia/Taipei")),
            Map.entry("HK", ZoneId.of("Asia/Hong_Kong")),
            Map.entry("JP", ZoneId.of("Asia/Tokyo")),
            Map.entry("KR", ZoneId.of("Asia/Seoul")),
            Map.entry("DE", ZoneId.of("Europe/Berlin")),
            Map.entry("CH", ZoneId.of("Europe/Zurich")),
            Map.entry("IT", ZoneId.of("Europe/Rome")),
            Map.entry("AT", ZoneId.of("Europe/Vienna")),
            Map.entry("BE", ZoneId.of("Europe/Brussels")),
            Map.entry("IE", ZoneId.of("Europe/Dublin")));

    private final AirportService airports;
    private volatile AirportService.CachedDirectory indexedDirectory;
    private volatile Map<String, String> countryByIata = Map.of();

    public AirportTimezoneResolver(AirportService airports) {
        this.airports = airports;
    }

    public ZoneId resolve(String iataCode) {
        if (iataCode == null || iataCode.isBlank()) {
            return null;
        }
        String normalized = iataCode.strip().toUpperCase(Locale.ROOT);
        String country = countryIndex().get(normalized);
        if (country == null) {
            return null;
        }
        return SINGLE_ZONE_BY_COUNTRY.get(country);
    }

    private Map<String, String> countryIndex() {
        AirportService.CachedDirectory current = airports.getDirectory();
        if (current == indexedDirectory) {
            return countryByIata;
        }
        synchronized (this) {
            if (current == indexedDirectory) {
                return countryByIata;
            }
            Map<String, String> index = new HashMap<>(current.airports().size() * 2);
            for (AirportDto airport : current.airports()) {
                if (airport.iataCode() != null && airport.countryCode() != null) {
                    index.put(airport.iataCode().toUpperCase(Locale.ROOT), airport.countryCode().toUpperCase(Locale.ROOT));
                }
            }
            countryByIata = Map.copyOf(index);
            indexedDirectory = current;
            return countryByIata;
        }
    }
}
