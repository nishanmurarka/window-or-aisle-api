package com.windoworaisle.api.airport;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

public final class AirportCsvParser {
    public record AirportRecord(
            long id,
            String iataCode,
            String icaoCode,
            String name,
            String city,
            String countryCode,
            boolean scheduledService) {}

    public record ParseResult(List<AirportRecord> airports, int skippedInvalid, int skippedDuplicates) {}

    private AirportCsvParser() {
    }

    public static ParseResult parse(InputStream input) throws IOException {
        try (Reader reader = new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8))) {
            return parse(reader);
        }
    }

    static ParseResult parse(Reader reader) throws IOException {
        List<String> headerRow = readRow(reader);
        if (headerRow == null || headerRow.isEmpty()) {
            return new ParseResult(List.of(), 0, 0);
        }
        Map<String, Integer> columns = new HashMap<>();
        for (int i = 0; i < headerRow.size(); i++) {
            String header = headerRow.get(i);
            if (i == 0 && !header.isEmpty() && header.charAt(0) == '\uFEFF') {
                header = header.substring(1);
            }
            columns.put(header.strip().toLowerCase(Locale.ROOT), i);
        }
        int idIdx = requiredColumn(columns, "id");
        int iataIdx = requiredColumn(columns, "iata_code");
        int nameIdx = requiredColumn(columns, "name");
        int countryIdx = requiredColumn(columns, "iso_country");
        int cityIdx = columns.getOrDefault("municipality", -1);
        int icaoIdx = columns.getOrDefault("icao_code", -1);
        int scheduledIdx = columns.getOrDefault("scheduled_service", -1);

        Map<String, AirportRecord> byIata = new LinkedHashMap<>();
        Set<Long> seenIds = new HashSet<>();
        int skippedInvalid = 0;
        int skippedDuplicates = 0;

        List<String> row;
        while ((row = readRow(reader)) != null) {
            if (row.size() == 1 && row.getFirst().isBlank()) {
                continue;
            }
            Long id = parseLong(valueAt(row, idIdx));
            String iata = upperOrNull(valueAt(row, iataIdx));
            String name = trimToNull(valueAt(row, nameIdx));
            String country = upperOrNull(valueAt(row, countryIdx));
            if (id == null || iata == null || !iata.matches("[A-Z]{3}")
                    || name == null || name.length() > 200
                    || country == null || !country.matches("[A-Z]{2}")) {
                skippedInvalid++;
                continue;
            }
            String city = trimToNull(valueAt(row, cityIdx));
            if (city != null && city.length() > 150) {
                city = city.substring(0, 150);
            }
            String icao = upperOrNull(valueAt(row, icaoIdx));
            if (icao != null && !icao.matches("[A-Z0-9]{4}")) {
                icao = null;
            }
            boolean scheduled = isScheduled(valueAt(row, scheduledIdx));
            AirportRecord candidate = new AirportRecord(id, iata, icao, name, city, country, scheduled);

            AirportRecord existing = byIata.get(iata);
            if (existing != null) {
                skippedDuplicates++;
                if (!existing.scheduledService() && candidate.scheduledService() && !seenIds.contains(id)) {
                    seenIds.remove(existing.id());
                    seenIds.add(id);
                    byIata.put(iata, candidate);
                }
                continue;
            }
            if (!seenIds.add(id)) {
                skippedDuplicates++;
                continue;
            }
            byIata.put(iata, candidate);
        }
        return new ParseResult(List.copyOf(byIata.values()), skippedInvalid, skippedDuplicates);
    }

    private static int requiredColumn(Map<String, Integer> columns, String name) {
        Integer idx = columns.get(name);
        if (idx == null) {
            throw new IllegalArgumentException("Missing required CSV column: " + name);
        }
        return idx;
    }

    private static String valueAt(List<String> row, int index) {
        return index >= 0 && index < row.size() ? row.get(index) : null;
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.strip();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static String upperOrNull(String value) {
        String trimmed = trimToNull(value);
        return trimmed == null ? null : trimmed.toUpperCase(Locale.ROOT);
    }

    private static Long parseLong(String value) {
        String trimmed = trimToNull(value);
        if (trimmed == null) {
            return null;
        }
        try {
            return Long.parseLong(trimmed);
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static boolean isScheduled(String value) {
        String trimmed = trimToNull(value);
        return "1".equals(trimmed) || "yes".equalsIgnoreCase(trimmed) || "true".equalsIgnoreCase(trimmed);
    }

    private static List<String> readRow(Reader reader) throws IOException {
        List<String> fields = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean inQuotes = false;
        boolean sawChar = false;
        int ch;
        while ((ch = reader.read()) != -1) {
            sawChar = true;
            if (inQuotes) {
                if (ch == '"') {
                    reader.mark(1);
                    int next = reader.read();
                    if (next == '"') {
                        current.append('"');
                    } else {
                        inQuotes = false;
                        if (next != -1) {
                            if (next == ',') {
                                fields.add(current.toString());
                                current.setLength(0);
                            } else if (next == '\n') {
                                fields.add(current.toString());
                                return fields;
                            } else if (next == '\r') {
                                reader.mark(1);
                                int afterCr = reader.read();
                                if (afterCr != '\n' && afterCr != -1) {
                                    reader.reset();
                                }
                                fields.add(current.toString());
                                return fields;
                            } else {
                                current.append((char) next);
                            }
                        }
                    }
                } else {
                    current.append((char) ch);
                }
            } else {
                if (ch == '"') {
                    inQuotes = true;
                } else if (ch == ',') {
                    fields.add(current.toString());
                    current.setLength(0);
                } else if (ch == '\n') {
                    fields.add(current.toString());
                    return fields;
                } else if (ch == '\r') {
                    reader.mark(1);
                    int next = reader.read();
                    if (next != '\n' && next != -1) {
                        reader.reset();
                    }
                    fields.add(current.toString());
                    return fields;
                } else {
                    current.append((char) ch);
                }
            }
        }
        if (!sawChar) {
            return null;
        }
        fields.add(current.toString());
        return fields;
    }
}
