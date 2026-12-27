package com.windoworaisle.api.itinerary;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Expiry;
import com.github.benmanes.caffeine.cache.Ticker;
import com.github.benmanes.caffeine.cache.stats.CacheStats;
import com.windoworaisle.api.itinerary.TravellerRankingService.CandidateMembership;
import com.windoworaisle.api.itinerary.TravellerRankingService.CandidateProfile;
import com.windoworaisle.api.profile.service.ProfileUpdatedEvent;
import java.sql.Array;
import java.sql.Connection;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLongArray;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Manages the two bounded in-process Caffeine caches for discovery:
 * <ol>
 *   <li>Flight membership snapshots keyed by internal {@code flightId} (no PII, revision-guarded, expires no later than cutoff).</li>
 *   <li>Discovery-safe profile projections keyed by {@code userId} (reused across flights, generation-guarded against stale repopulation).</li>
 * </ol>
 */
@Component
public class DiscoveryCacheManager {
    private static final Logger log = LoggerFactory.getLogger(DiscoveryCacheManager.class);
    private static final int FLIGHT_LOCK_STRIPES = 64;
    private static final int PROFILE_STRIPES = 256;

    public record FlightMembershipSnapshot(
            long flightId,
            long revision,
            Instant discoveryClosesAt,
            DiscoveryCutoffBasis cutoffBasis,
            List<CandidateMembership> candidates) {}

    public sealed interface MembershipLookupResult permits MembershipHit, MembershipOversized, MembershipClosed {}
    public record MembershipHit(FlightMembershipSnapshot snapshot) implements MembershipLookupResult {}
    public record MembershipOversized(long revision, TripEligibilityService.TripEligibility eligibility) implements MembershipLookupResult {}
    public record MembershipClosed(TripEligibilityService.TripEligibility eligibility) implements MembershipLookupResult {}

    private static final String SELECT_FLIGHT_FOR_SNAPSHOT_SQL = """
            SELECT departure_date, departure_at, origin_airport, discovery_revision
            FROM flight_instances
            WHERE id = ?
            """;

    private static final String SELECT_BOUNDED_MEMBERSHIP_SQL = """
            SELECT i.id AS itinerary_id, i.user_id, i.verification_status
            FROM user_itinerary i
            WHERE i.flight_id = ?
              AND i.itinerary_status = 'ACTIVE'
              AND i.is_visible = TRUE
              AND i.verification_status IN ('DOCUMENT_MATCHED', 'VERIFIED')
            ORDER BY i.user_id ASC
            LIMIT ?
            """;

    private static final String SELECT_INTENTIONS_FOR_ITINERARIES_SQL = """
            SELECT itinerary_id, intention
            FROM user_itinerary_intentions
            WHERE itinerary_id = ANY(?)
            ORDER BY itinerary_id ASC, intention ASC
            """;

    private static final String SELECT_PROFILES_BATCH_SQL = """
            SELECT id, name, age, profession, gender, picture_url
            FROM user_profiles
            WHERE id = ANY(?)
            """;

    private static final String SELECT_PROFILE_INTERESTS_BATCH_SQL = """
            SELECT profile_id, interest
            FROM user_profile_interests
            WHERE profile_id = ANY(?)
            ORDER BY profile_id ASC, interest_index ASC
            """;

    private final JdbcTemplate jdbc;
    private final TransactionTemplate snapshotTx;
    private final TripEligibilityService eligibilityService;
    private final Clock clock;
    private final long baseEpochMillis;
    private final long flightCacheTtlNanos;
    private final int maxCachedFlightCandidates;
    private final int profileBatchSize;

    private final Cache<Long, FlightMembershipSnapshot> flightCache;
    private final Cache<UUID, CandidateProfile> profileCache;

    private final Object[] flightLocks = new Object[FLIGHT_LOCK_STRIPES];
    private final Object[] profileLocks = new Object[PROFILE_STRIPES];
    private final AtomicLongArray profileVersions = new AtomicLongArray(PROFILE_STRIPES);

    public DiscoveryCacheManager(
            JdbcTemplate jdbc,
            PlatformTransactionManager transactionManager,
            TripEligibilityService eligibilityService,
            Clock clock,
            @Value("${app.discovery.flight-cache-ttl-seconds:30}") long flightCacheTtlSeconds,
            @Value("${app.discovery.flight-cache-max-size:1000}") long flightCacheMaxSize,
            @Value("${app.discovery.profile-cache-ttl-seconds:300}") long profileCacheTtlSeconds,
            @Value("${app.discovery.profile-cache-max-size:10000}") long profileCacheMaxSize,
            @Value("${app.discovery.max-cached-flight-candidates:500}") int maxCachedFlightCandidates,
            @Value("${app.discovery.profile-batch-size:200}") int profileBatchSize) {
        this.jdbc = jdbc;
        this.snapshotTx = new TransactionTemplate(transactionManager);
        this.snapshotTx.setReadOnly(true);
        this.snapshotTx.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        this.eligibilityService = eligibilityService;
        this.clock = clock;
        this.baseEpochMillis = clock.millis();
        this.flightCacheTtlNanos = Duration.ofSeconds(Math.max(1, flightCacheTtlSeconds)).toNanos();
        this.maxCachedFlightCandidates = Math.max(1, maxCachedFlightCandidates);
        this.profileBatchSize = Math.max(1, profileBatchSize);

        for (int i = 0; i < FLIGHT_LOCK_STRIPES; i++) {
            flightLocks[i] = new Object();
        }
        for (int i = 0; i < PROFILE_STRIPES; i++) {
            profileLocks[i] = new Object();
        }

        Ticker clockTicker = () -> TimeUnit.MILLISECONDS.toNanos(Math.max(0L, this.clock.millis() - this.baseEpochMillis));

        this.flightCache = Caffeine.newBuilder()
                .ticker(clockTicker)
                .maximumSize(Math.max(1, flightCacheMaxSize))
                .recordStats()
                .expireAfter(new Expiry<Long, FlightMembershipSnapshot>() {
                    @Override
                    public long expireAfterCreate(Long key, FlightMembershipSnapshot value, long currentTime) {
                        return remainingTtlNanos(value.discoveryClosesAt());
                    }

                    @Override
                    public long expireAfterUpdate(
                            Long key, FlightMembershipSnapshot value, long currentTime, long currentDuration) {
                        return remainingTtlNanos(value.discoveryClosesAt());
                    }

                    @Override
                    public long expireAfterRead(
                            Long key, FlightMembershipSnapshot value, long currentTime, long currentDuration) {
                        return Math.min(currentDuration, remainingTtlNanos(value.discoveryClosesAt()));
                    }
                })
                .build();

        this.profileCache = Caffeine.newBuilder()
                .ticker(clockTicker)
                .maximumSize(Math.max(1, profileCacheMaxSize))
                .expireAfterWrite(Duration.ofSeconds(Math.max(1, profileCacheTtlSeconds)))
                .recordStats()
                .build();
    }

    public Optional<FlightMembershipSnapshot> getCachedSnapshotIfFresh(long flightId, long expectedRevision) {
        FlightMembershipSnapshot cached = flightCache.getIfPresent(flightId);
        if (cached == null) {
            return Optional.empty();
        }
        if (cached.revision() != expectedRevision || !clock.instant().isBefore(cached.discoveryClosesAt())) {
            return Optional.empty();
        }
        return Optional.of(cached);
    }

    public MembershipLookupResult loadMembership(long flightId, long expectedRevision) {
        Optional<FlightMembershipSnapshot> fastHit = getCachedSnapshotIfFresh(flightId, expectedRevision);
        if (fastHit.isPresent()) {
            return new MembershipHit(fastHit.get());
        }

        Object stripe = flightLocks[Math.floorMod(Long.hashCode(flightId), FLIGHT_LOCK_STRIPES)];
        synchronized (stripe) {
            Optional<FlightMembershipSnapshot> hit = getCachedSnapshotIfFresh(flightId, expectedRevision);
            if (hit.isPresent()) {
                return new MembershipHit(hit.get());
            }
            MembershipLookupResult loaded = loadSnapshotFromDb(flightId);
            if (loaded instanceof MembershipHit membershipHit) {
                FlightMembershipSnapshot snapshot = membershipHit.snapshot();
                if (clock.instant().isBefore(snapshot.discoveryClosesAt())) {
                    flightCache.asMap().compute(flightId, (ignored, existing) -> {
                        if (existing != null && existing.revision() > snapshot.revision()) {
                            return existing;
                        }
                        return snapshot;
                    });
                }
            }
            return loaded;
        }
    }

    private MembershipLookupResult loadSnapshotFromDb(long flightId) {
        return snapshotTx.execute(status -> {
            record FlightMeta(LocalDate departureDate, Instant departureAt, String originAirport, long revision) {}
            List<FlightMeta> metas = jdbc.query(
                    SELECT_FLIGHT_FOR_SNAPSHOT_SQL,
                    (rs, rowNum) -> {
                        var dep = rs.getTimestamp("departure_at");
                        return new FlightMeta(
                                rs.getDate("departure_date").toLocalDate(),
                                dep == null ? null : dep.toInstant(),
                                rs.getString("origin_airport"),
                                rs.getLong("discovery_revision"));
                    },
                    flightId);
            if (metas.isEmpty()) {
                return new MembershipClosed(new TripEligibilityService.TripEligibility(
                        clock.instant(), DiscoveryCutoffBasis.DATE_ONLY, false, "DISCOVERY_CUTOFF_PASSED"));
            }
            FlightMeta meta = metas.getFirst();
            TripEligibilityService.TripEligibility eligibility = eligibilityService.evaluate(
                    meta.departureDate(), meta.departureAt(), meta.originAirport(), ItineraryStatus.ACTIVE);
            if (!eligibility.discoveryOpen()) {
                // Never cache a closed flight's membership.
                return new MembershipClosed(eligibility);
            }

            record RawMember(long itineraryId, UUID userId, VerificationStatus verificationStatus) {}
            List<RawMember> rows = jdbc.query(
                    SELECT_BOUNDED_MEMBERSHIP_SQL,
                    (rs, rowNum) -> new RawMember(
                            rs.getLong("itinerary_id"),
                            rs.getObject("user_id", UUID.class),
                            VerificationStatus.valueOf(rs.getString("verification_status"))),
                    flightId,
                    maxCachedFlightCandidates + 1);
            if (rows.size() > maxCachedFlightCandidates) {
                return new MembershipOversized(meta.revision(), eligibility);
            }

            Map<Long, List<TravelIntention>> intentionsByItinerary = loadIntentionsByItineraryIds(
                    rows.stream().map(RawMember::itineraryId).toList());

            List<CandidateMembership> candidates = new ArrayList<>(rows.size());
            for (RawMember row : rows) {
                List<TravelIntention> rawIntentions = intentionsByItinerary.getOrDefault(row.itineraryId(), List.of());
                candidates.add(new CandidateMembership(
                        row.userId(),
                        row.itineraryId(),
                        TravelIntention.canonicalize(rawIntentions),
                        row.verificationStatus()));
            }
            candidates.sort(Comparator.comparing(c -> c.userId().toString()));

            return new MembershipHit(new FlightMembershipSnapshot(
                    flightId,
                    meta.revision(),
                    eligibility.discoveryClosesAt(),
                    eligibility.cutoffBasis(),
                    List.copyOf(candidates)));
        });
    }

    public Map<UUID, CandidateProfile> getProfiles(Collection<UUID> userIds) {
        if (userIds == null || userIds.isEmpty()) {
            return Map.of();
        }
        Map<UUID, CandidateProfile> result = new HashMap<>(profileCache.getAllPresent(userIds));
        List<UUID> missing = new ArrayList<>();
        for (UUID id : userIds) {
            if (!result.containsKey(id)) {
                missing.add(id);
            }
        }
        if (missing.isEmpty()) {
            return result;
        }

        for (int start = 0; start < missing.size(); start += profileBatchSize) {
            List<UUID> batch = missing.subList(start, Math.min(start + profileBatchSize, missing.size()));
            // Capture per-stripe invalidation generation before reading DB so concurrent evictions prevent stale writes.
            long[] capturedVersions = new long[batch.size()];
            for (int i = 0; i < batch.size(); i++) {
                capturedVersions[i] = profileVersions.get(profileStripeIndex(batch.get(i)));
            }

            Map<UUID, CandidateProfile> loaded = fetchProfilesFromDb(batch);
            for (int i = 0; i < batch.size(); i++) {
                UUID id = batch.get(i);
                CandidateProfile profile = loaded.get(id);
                if (profile == null) {
                    continue;
                }
                result.put(id, profile);
                int stripeIdx = profileStripeIndex(id);
                synchronized (profileLocks[stripeIdx]) {
                    if (profileVersions.get(stripeIdx) == capturedVersions[i]) {
                        profileCache.put(id, profile);
                    }
                }
            }
        }
        return result;
    }

    public Map<UUID, CandidateProfile> fetchProfilesFromDb(Collection<UUID> userIds) {
        if (userIds == null || userIds.isEmpty()) {
            return Map.of();
        }
        UUID[] idArray = userIds.toArray(UUID[]::new);

        Map<UUID, List<String>> interestsByUser = new HashMap<>();
        jdbc.query(
                (Connection con) -> {
                    Array sqlIds = con.createArrayOf("uuid", idArray);
                    var ps = con.prepareStatement(SELECT_PROFILE_INTERESTS_BATCH_SQL);
                    ps.setArray(1, sqlIds);
                    return ps;
                },
                rs -> {
                    UUID profileId = rs.getObject("profile_id", UUID.class);
                    String interest = rs.getString("interest");
                    if (interest != null) {
                        interestsByUser.computeIfAbsent(profileId, ignored -> new ArrayList<>()).add(interest);
                    }
                });

        Map<UUID, CandidateProfile> loaded = new LinkedHashMap<>();
        jdbc.query(
                (Connection con) -> {
                    Array sqlIds = con.createArrayOf("uuid", idArray);
                    var ps = con.prepareStatement(SELECT_PROFILES_BATCH_SQL);
                    ps.setArray(1, sqlIds);
                    return ps;
                },
                rs -> {
                    UUID id = rs.getObject("id", UUID.class);
                    Integer age = rs.getObject("age", Integer.class);
                    List<String> interests = interestsByUser.getOrDefault(id, List.of());
                    loaded.put(id, new CandidateProfile(
                            id,
                            rs.getString("name"),
                            age,
                            rs.getString("profession"),
                            rs.getString("gender"),
                            rs.getString("picture_url"),
                            List.copyOf(interests)));
                });
        return loaded;
    }

    public Map<Long, List<TravelIntention>> loadIntentionsByItineraryIds(Collection<Long> itineraryIds) {
        if (itineraryIds == null || itineraryIds.isEmpty()) {
            return Map.of();
        }
        Long[] idArray = itineraryIds.toArray(Long[]::new);
        Map<Long, List<TravelIntention>> result = new HashMap<>();
        jdbc.query(
                (Connection con) -> {
                    Array sqlIds = con.createArrayOf("bigint", idArray);
                    var ps = con.prepareStatement(SELECT_INTENTIONS_FOR_ITINERARIES_SQL);
                    ps.setArray(1, sqlIds);
                    return ps;
                },
                rs -> {
                    long itineraryId = rs.getLong("itinerary_id");
                    String code = rs.getString("intention");
                    result.computeIfAbsent(itineraryId, ignored -> new ArrayList<>())
                            .add(TravelIntention.valueOf(code));
                });
        result.replaceAll((k, v) -> TravelIntention.canonicalize(v));
        return result;
    }

    public int maxCachedFlightCandidates() {
        return maxCachedFlightCandidates;
    }

    public void evictFlight(long flightId) {
        flightCache.invalidate(flightId);
        log.debug("Evicted flight discovery cache entry: flightId={}", flightId);
    }

    public void evictProfile(UUID userId) {
        int stripeIdx = profileStripeIndex(userId);
        synchronized (profileLocks[stripeIdx]) {
            profileVersions.incrementAndGet(stripeIdx);
            profileCache.invalidate(userId);
        }
        log.debug("Evicted traveller profile cache entry: userId={}", userId);
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    void onFlightInvalidation(FlightDiscoveryInvalidationEvent event) {
        evictFlight(event.flightId());
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    void onProfileUpdated(ProfileUpdatedEvent event) {
        evictProfile(event.userId());
    }

    public void clearAll() {
        flightCache.invalidateAll();
        for (int i = 0; i < PROFILE_STRIPES; i++) {
            synchronized (profileLocks[i]) {
                profileVersions.incrementAndGet(i);
            }
        }
        profileCache.invalidateAll();
    }

    public CacheStats flightCacheStats() {
        return flightCache.stats();
    }

    public CacheStats profileCacheStats() {
        return profileCache.stats();
    }

    public long flightCacheEstimatedSize() {
        return flightCache.estimatedSize();
    }

    public long profileCacheEstimatedSize() {
        return profileCache.estimatedSize();
    }

    private long remainingTtlNanos(Instant closesAt) {
        Instant now = clock.instant();
        if (!now.isBefore(closesAt)) {
            return 0L;
        }
        Duration remaining = Duration.between(now, closesAt);
        long maxNanos = flightCacheTtlNanos;
        try {
            long remNanos = remaining.toNanos();
            return Math.min(maxNanos, Math.max(0L, remNanos));
        } catch (ArithmeticException overflow) {
            return maxNanos;
        }
    }

    private static int profileStripeIndex(UUID userId) {
        return Math.floorMod(userId.hashCode(), PROFILE_STRIPES);
    }
}
