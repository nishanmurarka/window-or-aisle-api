package com.windoworaisle.api.itinerary;

import com.windoworaisle.api.exception.ApiFailure;
import com.windoworaisle.api.profile.service.ProfileUpdatedEvent;
import com.windoworaisle.api.profile.service.UserProfileService;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

@Service
public class TravellerDiscoveryService {
    public static final int DEFAULT_LIMIT = 50;
    public static final int MAX_LIMIT = 100;
    private static final Duration CACHE_TTL = Duration.ofMinutes(5);
    private static final int MAX_CACHE_ENTRIES = 1000;

    private record CachedFlightTravellers(List<TravellerSummary> travellers, Set<UUID> userIds, Instant expiresAt) {}

    private final UserProfileService profiles;
    private final UserItineraryRepository itineraries;
    private final ConcurrentHashMap<String, CachedFlightTravellers> cache = new ConcurrentHashMap<>();

    public TravellerDiscoveryService(UserProfileService profiles, UserItineraryRepository itineraries) {
        this.profiles = profiles;
        this.itineraries = itineraries;
    }

    @Transactional(readOnly = true)
    public TravellerDiscoveryResponse discover(
            UUID currentUserId,
            String rawFlightNumber,
            LocalDate departureDate,
            String rawOrigin,
            String rawDestination,
            int limit,
            UUID afterUserId) {
        var current = profiles.current(currentUserId);
        if (!current.profileCompleted()) {
            throw ApiFailure.incomplete(current.missingFields());
        }
        String flightNumber = RegisterItineraryRequest.normalizeFlightKeyForQuery(rawFlightNumber);
        if (departureDate == null) {
            throw ApiFailure.invalid("departureDate (YYYY-MM-DD) is required.");
        }
        String origin = validateAirport(rawOrigin, "originAirport");
        String destination = validateAirport(rawDestination, "destinationAirport");
        if (origin.equals(destination)) {
            throw ApiFailure.invalid("originAirport and destinationAirport must be distinct.");
        }
        if (limit < 1 || limit > MAX_LIMIT) {
            throw ApiFailure.invalid("limit must be between 1 and " + MAX_LIMIT + ".");
        }

        List<TravellerSummary> allVisible = loadFlightTravellers(flightNumber, departureDate, origin, destination);
        String afterKey = afterUserId == null ? null : afterUserId.toString();

        List<TravellerSummary> window = new ArrayList<>(limit + 1);
        for (TravellerSummary traveller : allVisible) {
            if (currentUserId.equals(traveller.userId())) {
                continue;
            }
            // Match PostgreSQL's unsigned UUID ordering rather than Java's signed UUID.compareTo.
            if (afterKey != null && traveller.userId().toString().compareTo(afterKey) <= 0) {
                continue;
            }
            window.add(traveller);
            if (window.size() > limit) {
                break;
            }
        }

        boolean hasNext = window.size() > limit;
        List<TravellerSummary> page = hasNext ? List.copyOf(window.subList(0, limit)) : List.copyOf(window);
        UUID nextCursor = hasNext && !page.isEmpty() ? page.getLast().userId() : null;
        return new TravellerDiscoveryResponse(page, limit, hasNext, nextCursor);
    }

    private List<TravellerSummary> loadFlightTravellers(
            String flightNumber, LocalDate departureDate, String origin, String destination) {
        String key = flightKey(flightNumber, departureDate, origin, destination);
        Instant now = Instant.now();
        CachedFlightTravellers cached = cache.get(key);
        if (cached != null && cached.expiresAt().isAfter(now)) {
            return cached.travellers();
        }
        if (cached != null) {
            cache.remove(key, cached);
        }

        List<TravellerSummary> loaded = collapseRows(
                itineraries.findAllVisibleTravellerRows(flightNumber, departureDate, origin, destination));
        Set<UUID> userIds = loaded.stream().map(TravellerSummary::userId).collect(Collectors.toUnmodifiableSet());
        if (cache.size() >= MAX_CACHE_ENTRIES) {
            cache.entrySet().removeIf(entry -> !entry.getValue().expiresAt().isAfter(now));
            if (cache.size() >= MAX_CACHE_ENTRIES) {
                cache.clear();
            }
        }
        cache.put(key, new CachedFlightTravellers(loaded, userIds, now.plus(CACHE_TTL)));
        return loaded;
    }

    public void evictFlight(String flightNumber, LocalDate departureDate, String origin, String destination) {
        cache.remove(flightKey(flightNumber, departureDate, origin, destination));
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    void onProfileUpdated(ProfileUpdatedEvent event) {
        UUID userId = event.userId();
        cache.entrySet().removeIf(entry -> entry.getValue().userIds().contains(userId));
    }

    public void clearCache() {
        cache.clear();
    }

    private static List<TravellerSummary> collapseRows(List<UserItineraryRepository.TravellerRow> rows) {
        Map<UUID, UserItineraryRepository.TravellerRow> firstByUser = new LinkedHashMap<>();
        Map<UUID, List<String>> interestsByUser = new LinkedHashMap<>();
        for (UserItineraryRepository.TravellerRow row : rows) {
            firstByUser.putIfAbsent(row.userId(), row);
            List<String> interests = interestsByUser.computeIfAbsent(row.userId(), ignored -> new ArrayList<>());
            if (row.interest() != null) {
                interests.add(row.interest());
            }
        }
        List<TravellerSummary> summaries = new ArrayList<>(firstByUser.size());
        for (var entry : firstByUser.entrySet()) {
            UserItineraryRepository.TravellerRow row = entry.getValue();
            summaries.add(new TravellerSummary(
                    row.userId(),
                    row.name(),
                    row.age(),
                    row.profession(),
                    row.gender(),
                    row.pictureUrl(),
                    row.verificationStatus(),
                    List.copyOf(interestsByUser.get(entry.getKey()))));
        }
        return List.copyOf(summaries);
    }

    private static String flightKey(String flightNumber, LocalDate departureDate, String origin, String destination) {
        return flightNumber + "|" + departureDate + "|" + origin + "|" + destination;
    }

    private static String validateAirport(String raw, String field) {
        String normalized = RegisterItineraryRequest.normalizeCode(raw);
        if (normalized == null || !normalized.matches("[A-Z]{3}")) {
            throw ApiFailure.invalid(field + " must be a 3-letter IATA airport code.");
        }
        return normalized;
    }
}
