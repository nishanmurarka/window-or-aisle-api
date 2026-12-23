package com.windoworaisle.api.airport;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AirportService {
    public record CachedDirectory(List<AirportDto> airports, byte[] jsonBytes, String eTag) {}

    private final AirportRepository repository;
    private final ObjectMapper objectMapper;
    private final AtomicReference<CachedDirectory> cache = new AtomicReference<>();

    public AirportService(AirportRepository repository, ObjectMapper objectMapper) {
        this.repository = repository;
        this.objectMapper = objectMapper;
    }

    @Transactional(readOnly = true)
    public CachedDirectory getDirectory() {
        CachedDirectory current = cache.get();
        if (current != null) {
            return current;
        }
        synchronized (this) {
            current = cache.get();
            if (current != null) {
                return current;
            }
            List<AirportDto> airports = repository.findAllByOrderByIataCodeAscIdAsc().stream()
                    .map(AirportDto::from)
                    .toList();
            byte[] jsonBytes = serialize(airports);
            String eTag = "\"" + sha256Hex(jsonBytes) + "\"";
            CachedDirectory snapshot = new CachedDirectory(airports, jsonBytes, eTag);
            cache.set(snapshot);
            return snapshot;
        }
    }

    public synchronized void invalidate() {
        cache.set(null);
    }

    public static boolean matchesIfNoneMatch(String header, String eTag) {
        if (header == null || header.isBlank() || eTag == null || eTag.isBlank()) {
            return false;
        }
        String target = stripWeakPrefix(eTag.strip());
        for (String token : header.split(",")) {
            String candidate = token.strip();
            if ("*".equals(candidate)) {
                return true;
            }
            if (target.equals(stripWeakPrefix(candidate))) {
                return true;
            }
        }
        return false;
    }

    private static String stripWeakPrefix(String tag) {
        if (tag.startsWith("W/")) {
            return tag.substring(2).strip();
        }
        return tag;
    }

    private byte[] serialize(List<AirportDto> airports) {
        try {
            return objectMapper.writeValueAsBytes(airports);
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("Failed to serialize airport directory.", failure);
        }
    }

    private static String sha256Hex(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
