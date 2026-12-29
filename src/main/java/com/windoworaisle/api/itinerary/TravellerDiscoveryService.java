package com.windoworaisle.api.itinerary;

import com.windoworaisle.api.exception.ApiFailure;
import com.windoworaisle.api.itinerary.DiscoveryCacheManager.MembershipClosed;
import com.windoworaisle.api.itinerary.DiscoveryCacheManager.MembershipHit;
import com.windoworaisle.api.itinerary.DiscoveryCacheManager.MembershipLookupResult;
import com.windoworaisle.api.itinerary.DiscoveryCacheManager.MembershipOversized;
import com.windoworaisle.api.itinerary.TravellerRankingService.CandidateMembership;
import com.windoworaisle.api.itinerary.TravellerRankingService.CandidateProfile;
import com.windoworaisle.api.itinerary.TravellerRankingService.RankedCandidate;
import com.windoworaisle.api.itinerary.TravellerRankingService.RankingOutput;
import java.sql.Array;
import java.sql.Connection;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import com.windoworaisle.api.profile.service.UserProfileService;

@Service
public class TravellerDiscoveryService {
    private static final Logger log = LoggerFactory.getLogger(TravellerDiscoveryService.class);
    public static final int DEFAULT_LIMIT = 50;
    public static final int MAX_LIMIT = 100;

    private static final String SELECT_FLIGHT_AND_VIEWER_SQL = """
            SELECT f.id AS flight_id,
                   f.departure_date,
                   f.origin_airport,
                   f.departure_at,
                   f.discovery_revision,
                   i.id AS viewer_itinerary_id,
                   i.itinerary_status AS viewer_itinerary_status,
                   i.verification_status AS viewer_verification_status
            FROM flight_instances f
            LEFT JOIN user_itinerary i
              ON i.flight_id = f.id AND i.user_id = ?
            WHERE f.flight_number = ?
              AND f.departure_date = ?
              AND f.origin_airport = ?
              AND f.destination_airport = ?
            """;

    private static final String SELECT_VIEWER_INTENTIONS_SQL = """
            SELECT intention FROM user_itinerary_intentions
            WHERE itinerary_id = ?
            ORDER BY intention ASC
            """;

    private static final String COUNT_ELIGIBLE_EXCLUDING_SELF_SQL = """
            SELECT COUNT(*)::int
            FROM user_itinerary i
            WHERE i.flight_id = ?
              AND i.itinerary_status = 'ACTIVE'
              AND i.is_visible = TRUE
              AND i.verification_status IN ('DOCUMENT_MATCHED', 'VERIFIED')
              AND i.user_id <> ?
            """;

    private static final String OVERSIZED_RANKED_PAGE_SQL = """
            WITH eligible AS (
                SELECT i.user_id, i.id AS itinerary_id, i.verification_status
                FROM user_itinerary i
                WHERE i.flight_id = ?
                  AND i.itinerary_status = 'ACTIVE'
                  AND i.is_visible = TRUE
                  AND i.verification_status IN ('DOCUMENT_MATCHED', 'VERIFIED')
                  AND i.user_id <> ?
                  AND NOT EXISTS (SELECT FROM user_blocks b WHERE
                      (b.blocker_id,b.blocked_id) IN ((i.user_id,?::uuid),(?::uuid,i.user_id)))
            ),
            shared_int AS (
                SELECT e.user_id, COUNT(DISTINCT ui.intention)::int AS cnt
                FROM eligible e
                JOIN user_itinerary_intentions ui ON ui.itinerary_id = e.itinerary_id
                WHERE ui.intention = ANY(?::varchar[])
                GROUP BY e.user_id
            ),
            shared_prof AS (
                SELECT e.user_id,
                       COUNT(DISTINCT lower(regexp_replace(upi.interest, '^[[:space:]]+|[[:space:]]+$', '', 'g')))::int AS cnt
                FROM eligible e
                JOIN user_profile_interests upi ON upi.profile_id = e.user_id
                WHERE regexp_replace(upi.interest, '^[[:space:]]+|[[:space:]]+$', '', 'g') <> ''
                  AND lower(regexp_replace(upi.interest, '^[[:space:]]+|[[:space:]]+$', '', 'g')) = ANY(?::text[])
                GROUP BY e.user_id
            ),
            scored AS (
                SELECT e.user_id,
                       e.itinerary_id,
                       e.verification_status,
                       COALESCE(si.cnt, 0) AS int_cnt,
                       COALESCE(sp.cnt, 0) AS prof_cnt
                FROM eligible e
                LEFT JOIN shared_int si ON si.user_id = e.user_id
                LEFT JOIN shared_prof sp ON sp.user_id = e.user_id
            ),
            anchor AS (
                SELECT int_cnt, prof_cnt, user_id FROM scored WHERE user_id = ?::uuid
            ),
            paged AS (
                SELECT s.user_id, s.itinerary_id, s.verification_status, s.int_cnt, s.prof_cnt
                FROM scored s
                WHERE ?::uuid IS NULL
                   OR EXISTS (
                       SELECT 1 FROM anchor a
                       WHERE s.int_cnt < a.int_cnt
                          OR (s.int_cnt = a.int_cnt AND s.prof_cnt < a.prof_cnt)
                          OR (s.int_cnt = a.int_cnt AND s.prof_cnt = a.prof_cnt AND s.user_id > a.user_id)
                   )
                ORDER BY s.int_cnt DESC, s.prof_cnt DESC, s.user_id ASC
                LIMIT ?
            )
            SELECT (SELECT COUNT(*)::int FROM eligible) AS total_count,
                   (?::uuid IS NOT NULL AND EXISTS(SELECT 1 FROM anchor)) AS anchor_found,
                   p.user_id,
                   p.itinerary_id,
                   p.verification_status,
                   p.int_cnt,
                   p.prof_cnt
            FROM (SELECT 1) base
            LEFT JOIN paged p ON TRUE
            ORDER BY p.int_cnt DESC NULLS LAST, p.prof_cnt DESC NULLS LAST, p.user_id ASC NULLS LAST
            """;

    private record FlightAndViewer(
            long flightId,
            LocalDate departureDate,
            String originAirport,
            Instant departureAt,
            long revision,
            Long viewerItineraryId,
            ItineraryStatus viewerItineraryStatus,
            VerificationStatus viewerVerificationStatus) {
        boolean viewerHasFullAccess() {
            return viewerItineraryId != null
                    && viewerItineraryStatus == ItineraryStatus.ACTIVE
                    && TripEligibilityService.isVerifiedOrMatched(viewerVerificationStatus);
        }
    }

    private record OversizedRow(
            long itineraryId,
            UUID userId,
            VerificationStatus verificationStatus,
            int intCount,
            int profCount) {}

    private record OversizedResult(
            int totalCount,
            boolean anchorFound,
            List<OversizedRow> rows) {}

    private final UserProfileService profiles;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate readOnlyRepeatableTx;
    private final TripEligibilityService eligibilityService;
    private final DiscoveryCacheManager caches;
    private final TravellerRankingService ranking;
    private final DiscoveryMetrics metrics;

    public TravellerDiscoveryService(
            UserProfileService profiles,
            JdbcTemplate jdbc,
            PlatformTransactionManager transactionManager,
            TripEligibilityService eligibilityService,
            DiscoveryCacheManager caches,
            TravellerRankingService ranking,
            DiscoveryMetrics metrics) {
        this.profiles = profiles;
        this.jdbc = jdbc;
        this.readOnlyRepeatableTx = new TransactionTemplate(transactionManager);
        this.readOnlyRepeatableTx.setReadOnly(true);
        this.readOnlyRepeatableTx.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        this.eligibilityService = eligibilityService;
        this.caches = caches;
        this.ranking = ranking;
        this.metrics = metrics;
    }

    public TravellerDiscoveryResponse discover(
            UUID currentUserId,
            String rawFlightNumber,
            LocalDate departureDate,
            String rawOrigin,
            String rawDestination,
            int limit,
            UUID afterUserId) {
        long requestStart = System.nanoTime();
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

        TravellerDiscoveryResponse response = executeDiscover(
                currentUserId,
                current.interests(),
                flightNumber,
                departureDate,
                origin,
                destination,
                limit,
                afterUserId,
                0);
        long totalElapsed = System.nanoTime() - requestStart;
        metrics.recordRequest(response.viewerAccess(), totalElapsed);
        log.debug(
                "Discovery completed: access={} open={} total={} returned={} hasNext={} elapsedMs={}",
                response.viewerAccess(),
                response.discoveryOpen(),
                response.totalVisibleTravellers(),
                response.travellers().size(),
                response.hasNext(),
                totalElapsed / 1_000_000L);
        return response;
    }

    private TravellerDiscoveryResponse executeDiscover(
            UUID currentUserId,
            List<String> viewerInterests,
            String flightNumber,
            LocalDate departureDate,
            String origin,
            String destination,
            int limit,
            UUID afterUserId,
            int attempt) {
        long eligStart = System.nanoTime();
        FlightAndViewer context = readFlightAndViewer(currentUserId, flightNumber, departureDate, origin, destination);
        metrics.recordEligibility(System.nanoTime() - eligStart);

        if (context == null) {
            boolean unknownWindowOpen = eligibilityService
                    .evaluate(departureDate, null, origin, ItineraryStatus.ACTIVE)
                    .discoveryOpen();
            return new TravellerDiscoveryResponse(
                    List.of(), limit, false, null, unknownWindowOpen, null, null, ViewerAccess.PREVIEW, 0);
        }

        TripEligibilityService.TripEligibility flightEligibility = eligibilityService.evaluate(
                context.departureDate(), context.departureAt(), context.originAirport(), ItineraryStatus.ACTIVE);
        if (!flightEligibility.discoveryOpen()) {
            return closedResponse(limit, flightEligibility);
        }

        if (!context.viewerHasFullAccess()) {
            return buildPreviewResponse(currentUserId, context, flightEligibility, limit);
        }

        long cacheStart = System.nanoTime();
        MembershipLookupResult lookup = caches.loadMembership(context.flightId(), context.revision());
        metrics.recordFlightCache(System.nanoTime() - cacheStart);

        if (lookup instanceof MembershipClosed closed) {
            return closedResponse(limit, closed.eligibility());
        }

        List<TravelIntention> viewerIntentions = loadViewerIntentions(context.viewerItineraryId());

        if (lookup instanceof MembershipOversized) {
            return executeOversizedFallback(
                    currentUserId,
                    context,
                    flightEligibility,
                    viewerIntentions,
                    viewerInterests,
                    flightNumber,
                    departureDate,
                    origin,
                    destination,
                    limit,
                    afterUserId,
                    attempt);
        }

        MembershipHit hit = (MembershipHit) lookup;
        if (hit.snapshot().revision() != context.revision() && attempt == 0) {
            metrics.recordRevisionRetry();
            return executeDiscover(
                    currentUserId, viewerInterests, flightNumber, departureDate, origin, destination,
                    limit, afterUserId, 1);
        }

        List<CandidateMembership> eligible = new ArrayList<>(hit.snapshot().candidates().size());
        var membershipIds = hit.snapshot().candidates().stream().map(CandidateMembership::userId).toList();
        var blockedIds = membershipIds.isEmpty() ? Set.<UUID>of() : Set.copyOf(
                new org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate(jdbc).queryForList("""
                    SELECT blocked_id FROM user_blocks WHERE blocker_id=:viewer AND blocked_id IN (:ids)
                    UNION SELECT blocker_id FROM user_blocks WHERE blocked_id=:viewer AND blocker_id IN (:ids)
                    """, Map.of("viewer",currentUserId,"ids",membershipIds), UUID.class));
        for (CandidateMembership candidate : hit.snapshot().candidates()) {
            if (!currentUserId.equals(candidate.userId()) && !blockedIds.contains(candidate.userId())) {
                eligible.add(candidate);
            }
        }
        int totalVisible = eligible.size();
        if (eligible.isEmpty()) {
            if (afterUserId != null) {
                metrics.recordStaleCursor();
                throw staleCursorFailure();
            }
            return revalidateAndReturn(
                    currentUserId,
                    flightNumber,
                    departureDate,
                    origin,
                    destination,
                    context,
                    flightEligibility,
                    viewerInterests,
                    limit,
                    afterUserId,
                    attempt,
                    new TravellerDiscoveryResponse(
                            List.of(),
                            limit,
                            false,
                            null,
                            true,
                            flightEligibility.discoveryClosesAt(),
                            flightEligibility.cutoffBasis(),
                            ViewerAccess.FULL,
                            0));
        }

        List<UUID> candidateIds = eligible.stream().map(CandidateMembership::userId).toList();
        long profileStart = System.nanoTime();
        Map<UUID, CandidateProfile> profilesById = caches.getProfiles(candidateIds);
        metrics.recordProfileHydration(System.nanoTime() - profileStart);

        RankingOutput output = ranking.rank(eligible, profilesById, viewerIntentions, viewerInterests);
        metrics.recordRanking(output.scoringNanos());
        metrics.recordSorting(output.sortingNanos());

        List<RankedCandidate> ranked = output.ranked();
        int startIndex = 0;
        if (afterUserId != null) {
            int anchorIdx = -1;
            for (int i = 0; i < ranked.size(); i++) {
                if (afterUserId.equals(ranked.get(i).membership().userId())) {
                    anchorIdx = i;
                    break;
                }
            }
            if (anchorIdx < 0) {
                metrics.recordStaleCursor();
                throw staleCursorFailure();
            }
            startIndex = anchorIdx + 1;
        }

        int endIndex = Math.min(startIndex + limit, ranked.size());
        boolean hasNext = endIndex < ranked.size();
        List<TravellerSummary> page = new ArrayList<>(Math.max(0, endIndex - startIndex));
        for (int i = startIndex; i < endIndex; i++) {
            page.add(TravellerRankingService.toSummary(ranked.get(i)));
        }
        UUID nextCursor = hasNext && !page.isEmpty() ? page.getLast().userId() : null;

        TravellerDiscoveryResponse candidateResponse = new TravellerDiscoveryResponse(
                List.copyOf(page),
                limit,
                hasNext,
                nextCursor,
                true,
                flightEligibility.discoveryClosesAt(),
                flightEligibility.cutoffBasis(),
                ViewerAccess.FULL,
                totalVisible);

        return revalidateAndReturn(
                currentUserId,
                flightNumber,
                departureDate,
                origin,
                destination,
                context,
                flightEligibility,
                viewerInterests,
                limit,
                afterUserId,
                attempt,
                candidateResponse);
    }

    private TravellerDiscoveryResponse buildPreviewResponse(
            UUID currentUserId,
            FlightAndViewer context,
            TripEligibilityService.TripEligibility flightEligibility,
            int limit) {
        int count;
        var cached = caches.getCachedSnapshotIfFresh(context.flightId(), context.revision());
        if (cached.isPresent()) {
            count = 0;
            for (CandidateMembership candidate : cached.get().candidates()) {
                if (!currentUserId.equals(candidate.userId())) {
                    count++;
                }
            }
        } else {
            Integer dbCount = jdbc.queryForObject(
                    COUNT_ELIGIBLE_EXCLUDING_SELF_SQL, Integer.class, context.flightId(), currentUserId);
            count = dbCount == null ? 0 : dbCount;
        }
        // PREVIEW never accesses profile cache, runs ranking, or returns personal details/cursor.
        return new TravellerDiscoveryResponse(
                List.of(),
                limit,
                false,
                null,
                true,
                flightEligibility.discoveryClosesAt(),
                flightEligibility.cutoffBasis(),
                ViewerAccess.PREVIEW,
                count);
    }

    private TravellerDiscoveryResponse executeOversizedFallback(
            UUID currentUserId,
            FlightAndViewer context,
            TripEligibilityService.TripEligibility flightEligibility,
            List<TravelIntention> viewerIntentions,
            List<String> viewerInterests,
            String flightNumber,
            LocalDate departureDate,
            String origin,
            String destination,
            int limit,
            UUID afterUserId,
            int attempt) {
        long fallbackStart = System.nanoTime();
        EnumSet<TravelIntention> viewerIntentionSet = TravellerRankingService.toIntentionSet(viewerIntentions);
        Set<String> viewerInterestKeys = TravellerRankingService.toNormalizedInterestSet(viewerInterests);
        String[] intentionCodes = viewerIntentionSet.stream().map(Enum::name).toArray(String[]::new);
        String[] interestKeys = viewerInterestKeys.toArray(String[]::new);

        record FallbackPayload(OversizedResult result, Map<UUID, CandidateProfile> pageProfiles,
                               Map<Long, List<TravelIntention>> pageIntentions) {}

        FallbackPayload payload = readOnlyRepeatableTx.execute(status -> {
            OversizedResult result = runOversizedQuery(
                    context.flightId(), currentUserId, intentionCodes, interestKeys, afterUserId, limit + 1);
            if (afterUserId != null && !result.anchorFound()) {
                return new FallbackPayload(result, Map.of(), Map.of());
            }
            List<OversizedRow> pageRows = result.rows().size() > limit
                    ? result.rows().subList(0, limit)
                    : result.rows();
            if (pageRows.isEmpty()) {
                return new FallbackPayload(result, Map.of(), Map.of());
            }
            List<UUID> pageUserIds = pageRows.stream().map(OversizedRow::userId).toList();
            List<Long> pageItineraryIds = pageRows.stream().map(OversizedRow::itineraryId).toList();
            Map<UUID, CandidateProfile> profilesFromDb = caches.fetchProfilesFromDb(pageUserIds);
            Map<Long, List<TravelIntention>> intentionsFromDb = caches.loadIntentionsByItineraryIds(pageItineraryIds);
            return new FallbackPayload(result, profilesFromDb, intentionsFromDb);
        });
        metrics.recordDbFallback(System.nanoTime() - fallbackStart);

        if (payload == null) {
            return closedResponse(limit, flightEligibility);
        }
        OversizedResult result = payload.result();
        if (afterUserId != null && !result.anchorFound()) {
            metrics.recordStaleCursor();
            throw staleCursorFailure();
        }

        boolean hasNext = result.rows().size() > limit;
        List<OversizedRow> pageRows = hasNext ? result.rows().subList(0, limit) : result.rows();
        List<TravellerSummary> page = new ArrayList<>(pageRows.size());
        for (OversizedRow row : pageRows) {
            CandidateProfile profile = payload.pageProfiles().get(row.userId());
            if (profile == null) {
                continue;
            }
            List<TravelIntention> candidateIntentions = TravelIntention.canonicalize(
                    payload.pageIntentions().getOrDefault(row.itineraryId(), List.of()));
            List<TravelIntention> sharedIntentions = ranking.computeSharedIntentions(
                    candidateIntentions, viewerIntentionSet);
            List<String> sharedInterests = ranking.computeSharedInterests(
                    profile.interests(), viewerInterestKeys);
            page.add(new TravellerSummary(
                    profile.userId(),
                    profile.name(),
                    profile.age(),
                    profile.profession(),
                    profile.gender(),
                    profile.pictureUrl(),
                    row.verificationStatus(),
                    profile.interests(),
                    candidateIntentions,
                    sharedIntentions,
                    sharedInterests));
        }
        UUID nextCursor = hasNext && !page.isEmpty() ? page.getLast().userId() : null;

        TravellerDiscoveryResponse candidateResponse = new TravellerDiscoveryResponse(
                List.copyOf(page),
                limit,
                hasNext,
                nextCursor,
                true,
                flightEligibility.discoveryClosesAt(),
                flightEligibility.cutoffBasis(),
                ViewerAccess.FULL,
                result.totalCount());

        return revalidateAndReturn(
                currentUserId,
                flightNumber,
                departureDate,
                origin,
                destination,
                context,
                flightEligibility,
                viewerInterests,
                limit,
                afterUserId,
                attempt,
                candidateResponse);
    }

    private OversizedResult runOversizedQuery(
            long flightId,
            UUID viewerUserId,
            String[] intentionCodes,
            String[] interestKeys,
            UUID afterUserId,
            int limitPlusOne) {
        int[] totalHolder = {0};
        boolean[] anchorFoundHolder = {false};
        List<OversizedRow> rows = new ArrayList<>();

        jdbc.query(
                (Connection con) -> {
                    Array sqlIntentions = con.createArrayOf("varchar", intentionCodes);
                    Array sqlInterests = con.createArrayOf("text", interestKeys);
                    var ps = con.prepareStatement(OVERSIZED_RANKED_PAGE_SQL);
                    ps.setLong(1, flightId);
                    ps.setObject(2, viewerUserId);
                    ps.setObject(3, viewerUserId);
                    ps.setObject(4, viewerUserId);
                    ps.setArray(5, sqlIntentions);
                    ps.setArray(6, sqlInterests);
                    ps.setObject(7, afterUserId);
                    ps.setObject(8, afterUserId);
                    ps.setInt(9, limitPlusOne);
                    ps.setObject(10, afterUserId);
                    return ps;
                },
                rs -> {
                    totalHolder[0] = rs.getInt("total_count");
                    anchorFoundHolder[0] = rs.getBoolean("anchor_found");
                    UUID userId = rs.getObject("user_id", UUID.class);
                    if (userId != null) {
                        rows.add(new OversizedRow(
                                rs.getLong("itinerary_id"),
                                userId,
                                VerificationStatus.valueOf(rs.getString("verification_status")),
                                rs.getInt("int_cnt"),
                                rs.getInt("prof_cnt")));
                    }
                });

        return new OversizedResult(totalHolder[0], anchorFoundHolder[0], rows);
    }

    private TravellerDiscoveryResponse revalidateAndReturn(
            UUID currentUserId,
            String flightNumber,
            LocalDate departureDate,
            String origin,
            String destination,
            FlightAndViewer originalContext,
            TripEligibilityService.TripEligibility originalEligibility,
            List<String> viewerInterests,
            int limit,
            UUID afterUserId,
            int attempt,
            TravellerDiscoveryResponse candidateResponse) {
        long revalStart = System.nanoTime();
        FlightAndViewer latest = readFlightAndViewer(currentUserId, flightNumber, departureDate, origin, destination);
        metrics.recordEligibility(System.nanoTime() - revalStart);

        if (latest == null) {
            return new TravellerDiscoveryResponse(
                    List.of(), limit, false, null, false, null, null, ViewerAccess.PREVIEW, 0);
        }
        TripEligibilityService.TripEligibility latestEligibility = eligibilityService.evaluate(
                latest.departureDate(), latest.departureAt(), latest.originAirport(), ItineraryStatus.ACTIVE);
        if (!latestEligibility.discoveryOpen()) {
            return closedResponse(limit, latestEligibility);
        }
        if (!latest.viewerHasFullAccess()) {
            return buildPreviewResponse(currentUserId, latest, latestEligibility, limit);
        }
        if (latest.revision() != originalContext.revision()) {
            metrics.recordRevisionRetry();
            if (attempt == 0) {
                return executeDiscover(
                        currentUserId, viewerInterests, flightNumber, departureDate, origin, destination,
                        limit, afterUserId, 1);
            }
            // On repeated concurrent revision churn, return a consistent DB-ranked snapshot instead of looping.
            List<TravelIntention> viewerIntentions = loadViewerIntentions(latest.viewerItineraryId());
            return executeOversizedFallback(
                    currentUserId, latest, latestEligibility, viewerIntentions, viewerInterests,
                    flightNumber, departureDate, origin, destination, limit, afterUserId, 2);
        }
        if (candidateResponse.travellers().isEmpty()) return candidateResponse;
        var travellers = candidateResponse.travellers().stream().map(TravellerSummary.class::cast).toList();
        var peerIds = travellers.stream().map(TravellerSummary::userId).toList();
        var states = new HashMap<UUID,String>();
        new org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate(jdbc).query("""
            SELECT peer_id, CASE
                WHEN status='ACTIVE' AND both_eligible AND expires_at>:now THEN 'ACTIVE'
                WHEN status='PENDING' AND both_eligible AND both_visible AND least(discovery_closes_at,expires_at)>:now
                THEN CASE WHEN initiator_id=viewer_id THEN 'OUTGOING_PENDING' ELSE 'INCOMING_PENDING' END
                ELSE 'UNAVAILABLE' END AS relationship
            FROM chat_inbox WHERE flight_id=:flight AND viewer_id=:viewer AND peer_id IN (:ids) AND purge_at>:now
            """, Map.of("flight",latest.flightId(),"viewer",currentUserId,"ids",peerIds,
                    "now",java.sql.Timestamp.from(eligibilityService.now())),
            (org.springframework.jdbc.core.RowCallbackHandler) rs -> states.put(rs.getObject(1,UUID.class),rs.getString(2)));
        return new TravellerDiscoveryResponse(travellers.stream()
                .map(t -> t.withRelationship(states.getOrDefault(t.userId(),"NONE"))).toList(),
                limit,candidateResponse.hasNext(),candidateResponse.nextCursor(),true,latestEligibility.discoveryClosesAt(),
                latestEligibility.cutoffBasis(),ViewerAccess.FULL,candidateResponse.totalVisibleTravellers());
    }

    private FlightAndViewer readFlightAndViewer(
            UUID viewerUserId, String flightNumber, LocalDate departureDate, String origin, String destination) {
        List<FlightAndViewer> rows = jdbc.query(
                SELECT_FLIGHT_AND_VIEWER_SQL,
                (rs, rowNum) -> {
                    var dep = rs.getTimestamp("departure_at");
                    Long itineraryId = rs.getObject("viewer_itinerary_id", Long.class);
                    String statusRaw = rs.getString("viewer_itinerary_status");
                    String verRaw = rs.getString("viewer_verification_status");
                    return new FlightAndViewer(
                            rs.getLong("flight_id"),
                            rs.getDate("departure_date").toLocalDate(),
                            rs.getString("origin_airport"),
                            dep == null ? null : dep.toInstant(),
                            rs.getLong("discovery_revision"),
                            itineraryId,
                            statusRaw == null ? null : ItineraryStatus.valueOf(statusRaw),
                            verRaw == null ? null : VerificationStatus.valueOf(verRaw));
                },
                viewerUserId,
                flightNumber,
                java.sql.Date.valueOf(departureDate),
                origin,
                destination);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    private List<TravelIntention> loadViewerIntentions(Long itineraryId) {
        if (itineraryId == null) {
            return List.of();
        }
        List<String> codes = jdbc.queryForList(SELECT_VIEWER_INTENTIONS_SQL, String.class, itineraryId);
        List<TravelIntention> intentions = new ArrayList<>(codes.size());
        for (String code : codes) {
            intentions.add(TravelIntention.valueOf(code));
        }
        return TravelIntention.canonicalize(intentions);
    }

    public void evictFlight(long flightId) {
        caches.evictFlight(flightId);
    }

    public void clearCache() {
        caches.clearAll();
    }

    private static TravellerDiscoveryResponse closedResponse(
            int limit, TripEligibilityService.TripEligibility eligibility) {
        return new TravellerDiscoveryResponse(
                List.of(),
                limit,
                false,
                null,
                false,
                eligibility.discoveryClosesAt(),
                eligibility.cutoffBasis(),
                ViewerAccess.CLOSED,
                0);
    }

    private static ApiFailure staleCursorFailure() {
        return ApiFailure.conflict(
                "DISCOVERY_CURSOR_STALE",
                "Traveller ordering changed. Refresh discovery from the first page.");
    }

    private static String validateAirport(String raw, String field) {
        String normalized = RegisterItineraryRequest.normalizeCode(raw);
        if (normalized == null || !normalized.matches("[A-Z]{3}")) {
            throw ApiFailure.invalid(field + " must be a 3-letter IATA airport code.");
        }
        return normalized;
    }
}
