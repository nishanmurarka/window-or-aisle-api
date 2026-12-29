package com.windoworaisle.api.itinerary;

import com.windoworaisle.api.DatabaseTest;
import com.windoworaisle.api.profile.dto.CreateProfileRequest;
import com.windoworaisle.api.profile.service.UserProfileService;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@TestPropertySource(properties = {
        "app.discovery.max-cached-flight-candidates=3"
})
class OversizedDiscoveryFallbackTest extends DatabaseTest {
    private static final LocalDate FLIGHT_DATE = LocalDate.now().plusDays(50);

    @Autowired
    private UserProfileService profiles;

    @Autowired
    private ItineraryRegistrationService registration;

    @Autowired
    private ItineraryPreferencesService preferences;

    @Autowired
    private TravellerDiscoveryService discovery;

    @Autowired
    private TravellerRankingService ranking;

    @Autowired
    private DiscoveryCacheManager caches;

    @BeforeEach
    void resetState() {
        db.update("DELETE FROM user_itinerary");
        db.update("DELETE FROM flight_instances");
        discovery.clearCache();
    }

    private UUID createTraveller(String name, List<String> interests) {
        UUID id = account();
        profiles.update(id, new CreateProfileRequest(name, 28, "Private", "Engineer", interests));
        return id;
    }

    @Test
    void matchesJavaRankingExactlyForOversizedFlightsIncludingUnicodeWhitespaceAndPagination() {
        UUID viewer = createTraveller("Viewer", List.of("  café ", "MUSIC", "Photography", "music", "Chess", "Books", "Films"));
        UUID c1 = createTraveller("C1", List.of("CAFÉ"));
        UUID c2 = createTraveller("C2", List.of("Cooking")); // 1 shared intention, 0 shared interests -> MUST beat c3!
        UUID c3 = createTraveller("C3", List.of("Café", "\tmusic\t", "Photography", "PHOTOGRAPHY", "Chess", "Books", "Films")); // 0 intentions, 6 shared interests
        UUID c4 = createTraveller("C4", List.of("MUSIC"));
        UUID c5 = createTraveller("C5", List.of("Hiking"));

        RegisterItineraryRequest req = new RegisterItineraryRequest("6E8080", FLIGHT_DATE, "BLR", "CCU", false);
        var vReg = registration.registerWithVerification(viewer, req, true, true);
        var r1 = registration.registerWithVerification(c1, req, true, true);
        var r2 = registration.registerWithVerification(c2, req, true, true);
        var r3 = registration.registerWithVerification(c3, req, true, true);
        var r4 = registration.registerWithVerification(c4, req, true, true);
        var r5 = registration.registerWithVerification(c5, req, true, true);

        preferences.updatePreferences(viewer, vReg.response().id(),
                new UpdateItineraryPreferencesRequest(true, List.of(TravelIntention.AIRPORT_COFFEE, TravelIntention.CASUAL_CONVERSATION), false, null));
        preferences.updatePreferences(c1, r1.response().id(),
                new UpdateItineraryPreferencesRequest(true, List.of(TravelIntention.AIRPORT_COFFEE, TravelIntention.CASUAL_CONVERSATION), false, null));
        preferences.updatePreferences(c2, r2.response().id(),
                new UpdateItineraryPreferencesRequest(true, List.of(TravelIntention.CASUAL_CONVERSATION), false, null));
        preferences.updatePreferences(c3, r3.response().id(),
                new UpdateItineraryPreferencesRequest(true, List.of(), false, null));
        preferences.updatePreferences(c4, r4.response().id(),
                new UpdateItineraryPreferencesRequest(true, List.of(TravelIntention.JUST_BROWSING), false, null));
        preferences.updatePreferences(c5, r5.response().id(),
                new UpdateItineraryPreferencesRequest(true, List.of(), false, null));

        // 6 visible candidates > max-cached-flight-candidates=3 triggers oversized SQL global ranking.
        long flightId = vReg.response().flightId();
        var page1 = discovery.discover(viewer, "6E8080", FLIGHT_DATE, "BLR", "CCU", 2, null);
        assertThat(caches.flightCacheEstimatedSize()).isZero(); // Oversized flight must NOT be cached.
        assertThat(page1.viewerAccess()).isEqualTo(ViewerAccess.FULL);
        assertThat(page1.totalVisibleTravellers()).isEqualTo(5);
        assertThat(page1.hasNext()).isTrue();
        assertThat(page1.travellers()).hasSize(2);

        var page2 = discovery.discover(viewer, "6E8080", FLIGHT_DATE, "BLR", "CCU", 2, page1.nextCursor());
        assertThat(page2.hasNext()).isTrue();
        assertThat(page2.travellers()).hasSize(2);

        var page3 = discovery.discover(viewer, "6E8080", FLIGHT_DATE, "BLR", "CCU", 2, page2.nextCursor());
        assertThat(page3.hasNext()).isFalse();
        assertThat(page3.nextCursor()).isNull();
        assertThat(page3.travellers()).hasSize(1);

        // Anchor == very last row returns empty page (NOT 409 STALE).
        UUID lastId = ((TravellerSummary) page3.travellers().getFirst()).userId();
        var afterLast = discovery.discover(viewer, "6E8080", FLIGHT_DATE, "BLR", "CCU", 2, lastId);
        assertThat(afterLast.travellers()).isEmpty();
        assertThat(afterLast.hasNext()).isFalse();
        assertThat(afterLast.totalVisibleTravellers()).isEqualTo(5);

        // Unknown anchor returns 409 DISCOVERY_CURSOR_STALE.
        assertThatThrownBy(() -> discovery.discover(viewer, "6E8080", FLIGHT_DATE, "BLR", "CCU", 2, UUID.randomUUID()))
                .extracting("code").isEqualTo("DISCOVERY_CURSOR_STALE");

        // Compare combined SQL-fallback order & shared reasons directly against in-memory Java TravellerRankingService.
        List<TravellerSummary> sqlCombined = new java.util.ArrayList<>();
        page1.travellers().forEach(t -> sqlCombined.add((TravellerSummary) t));
        page2.travellers().forEach(t -> sqlCombined.add((TravellerSummary) t));
        page3.travellers().forEach(t -> sqlCombined.add((TravellerSummary) t));

        var memberships = List.of(
                new TravellerRankingService.CandidateMembership(c1, r1.response().id(), List.of(TravelIntention.AIRPORT_COFFEE, TravelIntention.CASUAL_CONVERSATION), VerificationStatus.DOCUMENT_MATCHED),
                new TravellerRankingService.CandidateMembership(c2, r2.response().id(), List.of(TravelIntention.CASUAL_CONVERSATION), VerificationStatus.DOCUMENT_MATCHED),
                new TravellerRankingService.CandidateMembership(c3, r3.response().id(), List.of(), VerificationStatus.DOCUMENT_MATCHED),
                new TravellerRankingService.CandidateMembership(c4, r4.response().id(), List.of(TravelIntention.JUST_BROWSING), VerificationStatus.DOCUMENT_MATCHED),
                new TravellerRankingService.CandidateMembership(c5, r5.response().id(), List.of(), VerificationStatus.DOCUMENT_MATCHED));
        Map<UUID, TravellerRankingService.CandidateProfile> profileMap = caches.fetchProfilesFromDb(List.of(c1, c2, c3, c4, c5));
        var javaRanked = ranking.rank(
                memberships,
                profileMap,
                List.of(TravelIntention.AIRPORT_COFFEE, TravelIntention.CASUAL_CONVERSATION),
                List.of("  café ", "MUSIC", "Photography", "music", "Chess", "Books", "Films"));

        assertThat(sqlCombined.stream().map(TravellerSummary::userId).toList())
                .isEqualTo(javaRanked.ranked().stream().map(r -> r.membership().userId()).toList());
        // Strict priority: c1 (2 int) -> c2 (1 int, 0 prof) -> c3 (0 int, 6 prof) -> c4 (0 int, 1 prof) -> c5 (0, 0).
        assertThat(sqlCombined.stream().map(TravellerSummary::userId).toList())
                .containsExactly(c1, c2, c3, c4, c5);
        assertThat(sqlCombined.stream().collect(Collectors.toMap(TravellerSummary::userId, TravellerSummary::sharedIntentions)))
                .isEqualTo(javaRanked.ranked().stream().collect(Collectors.toMap(r -> r.membership().userId(), TravellerRankingService.RankedCandidate::sharedIntentions)));
        assertThat(sqlCombined.stream().collect(Collectors.toMap(TravellerSummary::userId, TravellerSummary::sharedInterests)))
                .isEqualTo(javaRanked.ranked().stream().collect(Collectors.toMap(r -> r.membership().userId(), TravellerRankingService.RankedCandidate::sharedInterests)));
        assertThat(flightId).isPositive();
        db.update("INSERT INTO user_blocks VALUES (?,?,now())",c1,viewer);
        try {
            var filtered = discovery.discover(viewer,"6E8080",FLIGHT_DATE,"BLR","CCU",2,null);
            assertThat(filtered.totalVisibleTravellers()).isEqualTo(4);
            assertThat(filtered.travellers().stream().map(TravellerSummary.class::cast).map(TravellerSummary::userId))
                    .containsExactly(c2,c3);
        } finally {
            db.update("DELETE FROM user_blocks WHERE blocker_id=? AND blocked_id=?",c1,viewer);
        }
    }
}
