package com.windoworaisle.api.itinerary;

import com.windoworaisle.api.DatabaseTest;
import com.windoworaisle.api.exception.ApiFailure;
import com.windoworaisle.api.itinerary.ItineraryRegistrationService.FlightDetails;
import com.windoworaisle.api.profile.dto.CreateProfileRequest;
import com.windoworaisle.api.profile.service.UserProfileService;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.MediaType;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.PlatformTransactionManager;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class FlightRegistrationAndDiscoveryTest extends DatabaseTest {
    private static final LocalDate FUTURE_DAY_1 = LocalDate.now().plusDays(40);
    private static final LocalDate FUTURE_DAY_2 = LocalDate.now().plusDays(41);
    private static final LocalDate FUTURE_DAY_3 = LocalDate.now().plusDays(42);
    private static final LocalDate FUTURE_DAY_4 = LocalDate.now().plusDays(43);

    @Autowired
    private UserProfileService profiles;

    @Autowired
    private ItineraryRegistrationService registration;

    @Autowired
    private ItineraryPreferencesService preferences;

    @Autowired
    private TravellerDiscoveryService discovery;

    @Autowired
    private DiscoveryCacheManager caches;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @BeforeEach
    void resetState() {
        db.update("DELETE FROM user_itinerary");
        db.update("DELETE FROM flight_instances");
        discovery.clearCache();
    }

    private UUID completeUser(String name, String profession) {
        return completeUser(name, profession, List.of("Travel"));
    }

    private UUID completeUser(String name, String profession, List<String> interests) {
        UUID id = account();
        profiles.update(id, new CreateProfileRequest(name, 29, "Private", profession, interests));
        return id;
    }

    @Test
    void registersDistinctFlightsEnrichesScheduleWithoutOverwritingAndPreventsDuplicates() throws Exception {
        UUID u1 = completeUser("Asha", "Engineer");
        UUID u2 = completeUser("Rohan", "Designer");
        UUID u3 = completeUser("Meera", "Doctor");

        List<String> flightIndexes = db.queryForList(
                "SELECT indexname FROM pg_indexes WHERE tablename = 'flight_instances' ORDER BY indexname", String.class);
        assertThat(flightIndexes).containsExactly("flight_instances_pkey", "uq_flight_instance");

        List<String> itineraryIndexes = db.queryForList(
                "SELECT indexname FROM pg_indexes WHERE tablename = 'user_itinerary' ORDER BY indexname", String.class);
        assertThat(itineraryIndexes).containsExactly("idx_itinerary_flight_user", "uq_user_flight", "user_itinerary_pkey");

        var firstRes = mvc.perform(post("/api/v1/itineraries")
                        .header("Authorization", "Bearer " + signer.issue(u1))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"flightNumber":"6e 3451","departureDate":"%s","originAirport":"blr","destinationAirport":"ccu"}
                                """.formatted(FUTURE_DAY_1)))
                .andExpect(status().isCreated())
                .andExpect(header().exists("Location"))
                .andExpect(header().string("Cache-Control", org.hamcrest.Matchers.containsString("no-store")))
                .andExpect(jsonPath("$.flightNumber").value("6E3451"))
                .andExpect(jsonPath("$.departureAt").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.arrivalAt").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.verificationStatus").value("UNVERIFIED"))
                .andExpect(jsonPath("$.itineraryStatus").value("ACTIVE"))
                .andExpect(jsonPath("$.isVisible").value(false))
                .andExpect(jsonPath("$.alreadyRegistered").value(false))
                .andExpect(jsonPath("$.intentions").isEmpty())
                .andExpect(jsonPath("$.discoveryCutoffBasis").value("DATE_ONLY"))
                .andExpect(jsonPath("$.discoveryOpen").value(true))
                .andExpect(jsonPath("$.visibleTravellerCount").value(0))
                .andReturn();
        long flightIdDay1 = json.readTree(firstRes.getResponse().getContentAsString()).get("flightId").asLong();
        long u1ItineraryId = json.readTree(firstRes.getResponse().getContentAsString()).get("id").asLong();

        // Schedule enrichment fills null timestamps and bumps discovery_revision; subsequent null never overwrites.
        Instant dep = FUTURE_DAY_1.atTime(9, 30).toInstant(java.time.ZoneOffset.UTC);
        Instant arr = dep.plusSeconds(9000);
        long revBefore = db.queryForObject("SELECT discovery_revision FROM flight_instances WHERE id=?", Long.class, flightIdDay1);
        registration.persistRegistration(
                u2, new FlightDetails("6E3451", FUTURE_DAY_1, "BLR", "CCU", dep, arr), false, false);
        long revAfter = db.queryForObject("SELECT discovery_revision FROM flight_instances WHERE id=?", Long.class, flightIdDay1);
        assertThat(revAfter).isGreaterThan(revBefore);
        assertThat(db.queryForObject("SELECT departure_at FROM flight_instances WHERE id=?", java.sql.Timestamp.class, flightIdDay1).toInstant())
                .isEqualTo(dep);

        // Re-upserting with null timestamps preserves existing timestamps and does not wipe them.
        registration.persistRegistration(
                u3, new FlightDetails("6E3451", FUTURE_DAY_1, "BLR", "CCU", null, null), false, false);
        assertThat(db.queryForObject("SELECT departure_at FROM flight_instances WHERE id=?", java.sql.Timestamp.class, flightIdDay1).toInstant())
                .isEqualTo(dep);
        assertThat(db.queryForObject("SELECT arrival_at FROM flight_instances WHERE id=?", java.sql.Timestamp.class, flightIdDay1).toInstant())
                .isEqualTo(arr);

        // Mark VERIFIED in DB, then re-register with isVisible=true — must be idempotent.
        db.update("UPDATE user_itinerary SET verification_status='VERIFIED', verified_at=now() WHERE id=?", u1ItineraryId);
        mvc.perform(post("/api/v1/itineraries")
                        .header("Authorization", "Bearer " + signer.issue(u1))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"flightNumber":"6E3451","departureDate":"%s","originAirport":"BLR","destinationAirport":"CCU","isVisible":true}
                                """.formatted(FUTURE_DAY_1)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(u1ItineraryId))
                .andExpect(jsonPath("$.flightId").value(flightIdDay1))
                .andExpect(jsonPath("$.verificationStatus").value("VERIFIED"))
                .andExpect(jsonPath("$.isVisible").value(false))
                .andExpect(jsonPath("$.discoveryCutoffBasis").value("SCHEDULED_DEPARTURE"))
                .andExpect(jsonPath("$.alreadyRegistered").value(true));

        // Same flight number on a different date creates a distinct flight_instances row.
        var day2Res = mvc.perform(post("/api/v1/itineraries")
                        .header("Authorization", "Bearer " + signer.issue(u1))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"flightNumber":"6E3451","departureDate":"%s","originAirport":"BLR","destinationAirport":"CCU","isVisible":true}
                                """.formatted(FUTURE_DAY_2)))
                .andExpect(status().isCreated())
                .andReturn();
        long flightIdDay2 = json.readTree(day2Res.getResponse().getContentAsString()).get("flightId").asLong();
        assertThat(flightIdDay2).isNotEqualTo(flightIdDay1);

        // Cancelled itinerary is NOT silently reactivated (409).
        db.update("UPDATE user_itinerary SET itinerary_status='CANCELLED' WHERE user_id=? AND flight_id=?", u1, flightIdDay2);
        mvc.perform(post("/api/v1/itineraries")
                        .header("Authorization", "Bearer " + signer.issue(u1))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"flightNumber":"6E3451","departureDate":"%s","originAirport":"BLR","destinationAirport":"CCU","isVisible":true}
                                """.formatted(FUTURE_DAY_2)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("ITINERARY_CANCELLED"));

        // Concurrent registration of the same flight produces zero duplicates.
        RegisterItineraryRequest concurrentReq = new RegisterItineraryRequest(
                "6E4001", FUTURE_DAY_3, "BLR", "CCU", true);
        try (var pool = Executors.newFixedThreadPool(4)) {
            List<Future<ItineraryRegistrationService.RegistrationOutcome>> futures = List.of(
                    pool.submit(() -> registration.register(u1, concurrentReq)),
                    pool.submit(() -> registration.register(u1, concurrentReq)),
                    pool.submit(() -> registration.register(u2, concurrentReq)),
                    pool.submit(() -> registration.register(u3, concurrentReq)));
            List<Long> flightIds = new ArrayList<>();
            for (var f : futures) {
                flightIds.add(f.get().response().flightId());
            }
            assertThat(flightIds).containsOnly(flightIds.getFirst());
        }
        assertThat(db.queryForObject(
                "SELECT count(*) FROM flight_instances WHERE flight_number='6E4001' AND departure_date=?",
                Integer.class, java.sql.Date.valueOf(FUTURE_DAY_3))).isOne();

        // Real DB rollback: FK failure rolls back newly inserted flight_instances row.
        FlightDetails rollbackFlight = new FlightDetails(
                "6E7777",
                FUTURE_DAY_4,
                "BLR",
                "CCU",
                FUTURE_DAY_4.atTime(6, 5).toInstant(java.time.ZoneOffset.UTC),
                FUTURE_DAY_4.atTime(8, 40).toInstant(java.time.ZoneOffset.UTC));
        assertThatThrownBy(() -> registration.persistRegistration(UUID.randomUUID(), rollbackFlight, false, false))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThat(db.queryForObject(
                "SELECT count(*) FROM flight_instances WHERE flight_number='6E7777'", Integer.class)).isZero();
    }

    @Test
    void enforcesPreviewClosedRankedFullPaginationStaleCursorAndTwoCacheSemantics() throws Exception {
        UUID viewer = completeUser("Viewer", "Analyst", List.of("Coffee", "Music", "Photography"));
        UUID topMatch = completeUser("TopMatch", "Engineer", List.of("coffee", "  MUSIC ", "Photography", "Cooking"));
        UUID midMatch = completeUser("MidMatch", "Architect", List.of("music", "photography"));
        UUID lowMatch = completeUser("LowMatch", "Designer", List.of("Cooking"));
        UUID unverified = completeUser("UnverifiedUser", "Writer", List.of("Coffee", "Music"));
        UUID hidden = completeUser("HiddenUser", "Pilot", List.of("Coffee"));
        UUID cancelled = completeUser("CancelledUser", "Chef", List.of("Coffee"));
        UUID completed = completeUser("CompletedUser", "Teacher", List.of("Coffee"));
        UUID outsider = completeUser("Outsider", "Lawyer", List.of("Coffee"));

        RegisterItineraryRequest flightReq = new RegisterItineraryRequest("6E3451", FUTURE_DAY_1, "BLR", "CCU", false);
        var viewerReg = registration.registerWithVerification(viewer, flightReq, true, true);
        var topReg = registration.registerWithVerification(topMatch, flightReq, true, true);
        var midReg = registration.registerWithVerification(midMatch, flightReq, true, true);
        var lowReg = registration.registerWithVerification(lowMatch, flightReq, true, true);
        var unverifiedReg = registration.register(unverified, flightReq);
        db.update("UPDATE user_itinerary SET is_visible=true WHERE id=?", unverifiedReg.response().id());
        registration.registerWithVerification(hidden, flightReq, true, false);
        var cancelledReg = registration.registerWithVerification(cancelled, flightReq, true, true);
        var completedReg = registration.registerWithVerification(completed, flightReq, true, true);
        db.update("UPDATE user_itinerary SET verification_status='VERIFIED', verified_at=now() WHERE id=?", topReg.response().id());
        db.update("UPDATE user_itinerary SET itinerary_status='CANCELLED' WHERE id=?", cancelledReg.response().id());
        db.update("UPDATE user_itinerary SET itinerary_status='COMPLETED' WHERE id=?", completedReg.response().id());

        // Assign intentions via PATCH endpoint
        mvc.perform(patch("/api/v1/itineraries/{id}/preferences", viewerReg.response().id())
                        .header("Authorization", "Bearer " + signer.issue(viewer))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"intentions":["AIRPORT_COFFEE","CASUAL_CONVERSATION"]}
                                """))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", org.hamcrest.Matchers.containsString("no-store")))
                .andExpect(jsonPath("$.intentions[0]").value("AIRPORT_COFFEE"))
                .andExpect(jsonPath("$.intentions[1]").value("CASUAL_CONVERSATION"))
                // Unverified visible row MUST be excluded from visibleTravellerCount!
                .andExpect(jsonPath("$.visibleTravellerCount").value(3));

        preferences.updatePreferences(topMatch, topReg.response().id(),
                new UpdateItineraryPreferencesRequest(true, List.of(TravelIntention.AIRPORT_COFFEE, TravelIntention.CASUAL_CONVERSATION), false, null));
        preferences.updatePreferences(midMatch, midReg.response().id(),
                new UpdateItineraryPreferencesRequest(true, List.of(TravelIntention.CASUAL_CONVERSATION), false, null));
        preferences.updatePreferences(lowMatch, lowReg.response().id(),
                new UpdateItineraryPreferencesRequest(true, List.of(TravelIntention.JUST_BROWSING), false, null));

        // Unknown flight returns PREVIEW with zero count and null cutoff metadata.
        mvc.perform(get("/api/v1/travellers")
                        .header("Authorization", "Bearer " + signer.issue(viewer))
                        .param("flightNumber", "6E9999")
                        .param("departureDate", FUTURE_DAY_1.toString())
                        .param("originAirport", "BLR")
                        .param("destinationAirport", "CCU"))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", org.hamcrest.Matchers.containsString("no-store")))
                .andExpect(jsonPath("$.viewerAccess").value("PREVIEW"))
                .andExpect(jsonPath("$.totalVisibleTravellers").value(0))
                .andExpect(jsonPath("$.discoveryClosesAt").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.discoveryCutoffBasis").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.travellers").isEmpty());

        // PREVIEW caller (outsider & unverified) sees anonymous count only and NEVER touches profile cache.
        discovery.clearCache();
        long profileHitsBefore = caches.profileCacheStats().hitCount();
        long profileMissesBefore = caches.profileCacheStats().missCount();
        mvc.perform(get("/api/v1/travellers")
                        .header("Authorization", "Bearer " + signer.issue(outsider))
                        .param("flightNumber", "6E3451")
                        .param("departureDate", FUTURE_DAY_1.toString())
                        .param("originAirport", "BLR")
                        .param("destinationAirport", "CCU"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.viewerAccess").value("PREVIEW"))
                .andExpect(jsonPath("$.totalVisibleTravellers").value(4)) // viewer + top + mid + low (no unverified/hidden/cancelled/completed)
                .andExpect(jsonPath("$.travellers").isEmpty())
                .andExpect(jsonPath("$.hasNext").value(false))
                .andExpect(jsonPath("$.nextCursor").value(org.hamcrest.Matchers.nullValue()));
        assertThat(caches.profileCacheStats().hitCount()).isEqualTo(profileHitsBefore);
        assertThat(caches.profileCacheStats().missCount()).isEqualTo(profileMissesBefore);

        // FULL ranked discovery returns topMatch (26) -> midMatch (14) -> lowMatch (0), NO score field, NO unverified.
        var fullRes = mvc.perform(get("/api/v1/travellers")
                        .header("Authorization", "Bearer " + signer.issue(viewer))
                        .param("flightNumber", "6e3451")
                        .param("departureDate", FUTURE_DAY_1.toString())
                        .param("originAirport", "blr")
                        .param("destinationAirport", "ccu"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.viewerAccess").value("FULL"))
                .andExpect(jsonPath("$.totalVisibleTravellers").value(3))
                .andExpect(jsonPath("$.travellers.length()").value(3))
                .andExpect(jsonPath("$.travellers[0].userId").value(topMatch.toString()))
                .andExpect(jsonPath("$.travellers[0].score").doesNotExist())
                .andExpect(jsonPath("$.travellers[0].email").doesNotExist())
                .andExpect(jsonPath("$.travellers[0].pnr").doesNotExist())
                .andExpect(jsonPath("$.travellers[0].sharedIntentions[0]").value("AIRPORT_COFFEE"))
                .andExpect(jsonPath("$.travellers[0].sharedIntentions[1]").value("CASUAL_CONVERSATION"))
                .andExpect(jsonPath("$.travellers[0].sharedInterests.length()").value(3))
                .andExpect(jsonPath("$.travellers[1].userId").value(midMatch.toString()))
                .andExpect(jsonPath("$.travellers[1].sharedIntentions[0]").value("CASUAL_CONVERSATION"))
                .andExpect(jsonPath("$.travellers[1].sharedInterests.length()").value(2))
                .andExpect(jsonPath("$.travellers[2].userId").value(lowMatch.toString()))
                .andExpect(jsonPath("$.travellers[2].sharedIntentions").isEmpty())
                .andExpect(jsonPath("$.travellers[2].sharedInterests").isEmpty())
                .andReturn();
        assertThat(fullRes.getResponse().getContentAsString()).doesNotContain("\"score\"");

        // Second FULL call hits BOTH flight cache and profile cache.
        long fHitsBefore = caches.flightCacheStats().hitCount();
        long pHitsBefore = caches.profileCacheStats().hitCount();
        discovery.discover(viewer, "6E3451", FUTURE_DAY_1, "BLR", "CCU", 50, null);
        assertThat(caches.flightCacheStats().hitCount()).isGreaterThan(fHitsBefore);
        assertThat(caches.profileCacheStats().hitCount()).isGreaterThan(pHitsBefore);

        // Ranked pagination with limit=1 and afterUserId follows ranked order (not UUID order).
        var page1 = mvc.perform(get("/api/v1/travellers")
                        .header("Authorization", "Bearer " + signer.issue(viewer))
                        .param("flightNumber", "6E3451")
                        .param("departureDate", FUTURE_DAY_1.toString())
                        .param("originAirport", "BLR")
                        .param("destinationAirport", "CCU")
                        .param("limit", "1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.travellers[0].userId").value(topMatch.toString()))
                .andExpect(jsonPath("$.hasNext").value(true))
                .andExpect(jsonPath("$.nextCursor").value(topMatch.toString()))
                .andReturn();
        String cursor1 = json.readTree(page1.getResponse().getContentAsString()).get("nextCursor").asText();
        mvc.perform(get("/api/v1/travellers")
                        .header("Authorization", "Bearer " + signer.issue(viewer))
                        .param("flightNumber", "6E3451")
                        .param("departureDate", FUTURE_DAY_1.toString())
                        .param("originAirport", "BLR")
                        .param("destinationAirport", "CCU")
                        .param("limit", "1")
                        .param("afterUserId", cursor1))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.travellers[0].userId").value(midMatch.toString()))
                .andExpect(jsonPath("$.hasNext").value(true))
                .andExpect(jsonPath("$.nextCursor").value(midMatch.toString()));

        // Malformed UUID cursor returns 400 VALIDATION_ERROR.
        mvc.perform(get("/api/v1/travellers")
                        .header("Authorization", "Bearer " + signer.issue(viewer))
                        .param("flightNumber", "6E3451")
                        .param("departureDate", FUTURE_DAY_1.toString())
                        .param("originAirport", "BLR")
                        .param("destinationAirport", "CCU")
                        .param("afterUserId", "not-a-uuid"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));

        // Profile update invalidates ONLY Cache 2 (NOT Cache 1) and new profile data appears immediately.
        long fHitsBeforeProfileEdit = caches.flightCacheStats().hitCount();
        long fMissBeforeProfileEdit = caches.flightCacheStats().missCount();
        mvc.perform(put("/api/v1/users/me/profile")
                        .header("Authorization", "Bearer " + signer.issue(lowMatch))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"name":"LowUpdated","age":31,"gender":"Private","profession":"Lead Designer","interests":["Coffee","Music","Photography"]}
                                """))
                .andExpect(status().isOk());
        var afterProfileEdit = discovery.discover(viewer, "6E3451", FUTURE_DAY_1, "BLR", "CCU", 50, null);
        assertThat(caches.flightCacheStats().hitCount()).isGreaterThan(fHitsBeforeProfileEdit);
        assertThat(caches.flightCacheStats().missCount()).isEqualTo(fMissBeforeProfileEdit);
        assertThat(((TravellerSummary) afterProfileEdit.travellers().get(2)).name()).isEqualTo("LowUpdated");

        // Same user profile is reused across flights without reloading from DB.
        RegisterItineraryRequest secondFlight = new RegisterItineraryRequest("AI202", FUTURE_DAY_2, "BLR", "DEL", false);
        registration.registerWithVerification(viewer, secondFlight, true, true);
        registration.registerWithVerification(topMatch, secondFlight, true, true);
        long pHitsBeforeSecondFlight = caches.profileCacheStats().hitCount();
        long pMissBeforeSecondFlight = caches.profileCacheStats().missCount();
        discovery.discover(viewer, "AI202", FUTURE_DAY_2, "BLR", "DEL", 50, null);
        assertThat(caches.profileCacheStats().hitCount()).isEqualTo(pHitsBeforeSecondFlight + 1);
        assertThat(caches.profileCacheStats().missCount()).isEqualTo(pMissBeforeSecondFlight);

        // Hidden matched viewer can still browse FULL results.
        mvc.perform(get("/api/v1/travellers")
                        .header("Authorization", "Bearer " + signer.issue(hidden))
                        .param("flightNumber", "6E3451")
                        .param("departureDate", FUTURE_DAY_1.toString())
                        .param("originAirport", "BLR")
                        .param("destinationAirport", "CCU"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.viewerAccess").value("FULL"))
                .andExpect(jsonPath("$.totalVisibleTravellers").value(4));

        // Hiding anchor traveller immediately invalidates cache and causes 409 DISCOVERY_CURSOR_STALE.
        mvc.perform(patch("/api/v1/itineraries/{id}/preferences", topReg.response().id())
                        .header("Authorization", "Bearer " + signer.issue(topMatch))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"isVisible\":false}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.isVisible").value(false));

        mvc.perform(get("/api/v1/travellers")
                        .header("Authorization", "Bearer " + signer.issue(viewer))
                        .param("flightNumber", "6E3451")
                        .param("departureDate", FUTURE_DAY_1.toString())
                        .param("originAirport", "BLR")
                        .param("destinationAirport", "CCU")
                        .param("afterUserId", topMatch.toString()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("DISCOVERY_CURSOR_STALE"));
    }

    @Test
    void validatesPreferencesOwnershipIsolationCutoffAndRollbackSafety() throws Exception {
        UUID owner = completeUser("Owner", "Engineer");
        UUID other = completeUser("Other", "Designer");

        var openUnverified = registration.register(owner, new RegisterItineraryRequest(
                "6E101", FUTURE_DAY_1, "BLR", "DEL", false));
        var openMatched = registration.registerWithVerification(owner, new RegisterItineraryRequest(
                "AI202", FUTURE_DAY_2, "BLR", "CCU", true), true, true);
        var pastMatched = registration.registerWithVerification(owner, new RegisterItineraryRequest(
                "QP303", LocalDate.now().minusDays(2), "BOM", "BLR", true), true, true);
        // Simulate a trip previously made visible before cutoff.
        db.update("UPDATE user_itinerary SET is_visible=true WHERE id=?", pastMatched.response().id());

        // Foreign itinerary ID -> 404.
        mvc.perform(patch("/api/v1/itineraries/{id}/preferences", openMatched.response().id())
                        .header("Authorization", "Bearer " + signer.issue(other))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"isVisible\":false}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("ITINERARY_NOT_FOUND"));

        // Invalid patches -> 400.
        for (String badBody : List.of(
                "{}",
                "{\"intentions\":null}",
                "{\"isVisible\":null}",
                "{\"intentions\":[\"UNKNOWN\"]}",
                "{\"intentions\":[\"AIRPORT_COFFEE\",\"AIRPORT_COFFEE\"]}",
                "{\"visible\":true}")) {
            mvc.perform(patch("/api/v1/itineraries/{id}/preferences", openMatched.response().id())
                            .header("Authorization", "Bearer " + signer.issue(owner))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(badBody))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));
        }

        // Intentions allowed on active open UNVERIFIED trip, but turning visibility ON returns 409 ITINERARY_NOT_VERIFIED.
        mvc.perform(patch("/api/v1/itineraries/{id}/preferences", openUnverified.response().id())
                        .header("Authorization", "Bearer " + signer.issue(owner))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"intentions\":[\"SHARE_A_RIDE\"]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.intentions[0]").value("SHARE_A_RIDE"))
                .andExpect(jsonPath("$.isVisible").value(false));
        mvc.perform(patch("/api/v1/itineraries/{id}/preferences", openUnverified.response().id())
                        .header("Authorization", "Bearer " + signer.issue(owner))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"isVisible\":true}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("ITINERARY_NOT_VERIFIED"));

        // Editing one trip does not affect another; missing key leaves existing intentions unchanged; [] clears.
        mvc.perform(patch("/api/v1/itineraries/{id}/preferences", openMatched.response().id())
                        .header("Authorization", "Bearer " + signer.issue(owner))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"intentions\":[\"EXPLORE_DESTINATION\",\"AIRPORT_COFFEE\"]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.intentions[0]").value("AIRPORT_COFFEE"))
                .andExpect(jsonPath("$.intentions[1]").value("EXPLORE_DESTINATION"));
        mvc.perform(patch("/api/v1/itineraries/{id}/preferences", openMatched.response().id())
                        .header("Authorization", "Bearer " + signer.issue(owner))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"isVisible\":false}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.intentions.length()").value(2))
                .andExpect(jsonPath("$.isVisible").value(false));
        mvc.perform(patch("/api/v1/itineraries/{id}/preferences", openMatched.response().id())
                        .header("Authorization", "Bearer " + signer.issue(owner))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"intentions\":[]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.intentions").isEmpty());

        // Past/closed trip rejects editing intentions or enabling visibility (409 TRIP_DISCOVERY_CLOSED), allows hiding!
        mvc.perform(patch("/api/v1/itineraries/{id}/preferences", pastMatched.response().id())
                        .header("Authorization", "Bearer " + signer.issue(owner))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"intentions\":[\"AIRPORT_COFFEE\"]}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("TRIP_DISCOVERY_CLOSED"));
        mvc.perform(patch("/api/v1/itineraries/{id}/preferences", pastMatched.response().id())
                        .header("Authorization", "Bearer " + signer.issue(owner))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"isVisible\":true}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("TRIP_DISCOVERY_CLOSED"));
        mvc.perform(patch("/api/v1/itineraries/{id}/preferences", pastMatched.response().id())
                        .header("Authorization", "Bearer " + signer.issue(owner))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"isVisible\":false}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.isVisible").value(false))
                .andExpect(jsonPath("$.discoveryOpen").value(false));

        // Discovery on closed flight returns CLOSED with zero count and empty list.
        mvc.perform(get("/api/v1/travellers")
                        .header("Authorization", "Bearer " + signer.issue(owner))
                        .param("flightNumber", "QP303")
                        .param("departureDate", LocalDate.now().minusDays(2).toString())
                        .param("originAirport", "BOM")
                        .param("destinationAirport", "BLR"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.viewerAccess").value("CLOSED"))
                .andExpect(jsonPath("$.discoveryOpen").value(false))
                .andExpect(jsonPath("$.totalVisibleTravellers").value(0))
                .andExpect(jsonPath("$.travellers").isEmpty());

        // Verify endpoint cannot make an expired trip visible.
        var closedVerifyAttempt = registration.registerWithVerification(
                other, new RegisterItineraryRequest("QP303", LocalDate.now().minusDays(2), "BOM", "BLR", true), true, true);
        assertThat(closedVerifyAttempt.response().isVisible()).isFalse();
        assertThat(closedVerifyAttempt.response().discoveryOpen()).isFalse();

        // Also verify GET /api/v1/itineraries returns batched counts, intentions, and cutoff metadata (including closed/cancelled).
        mvc.perform(get("/api/v1/itineraries")
                        .header("Authorization", "Bearer " + signer.issue(owner)))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", org.hamcrest.Matchers.containsString("no-store")))
                .andExpect(jsonPath("$.length()").value(3))
                .andExpect(jsonPath("$[0].discoveryOpen").value(true))
                .andExpect(jsonPath("$[0].discoveryClosesAt").isNotEmpty())
                .andExpect(jsonPath("$[2].discoveryOpen").value(false))
                .andExpect(jsonPath("$[2].visibleTravellerCount").value(0));

        // Rolled-back transaction does not bump discovery_revision or evict Cache 1.
        long fId = openMatched.response().flightId();
        long revBefore = db.queryForObject("SELECT discovery_revision FROM flight_instances WHERE id=?", Long.class, fId);
        // Warm cache for flight
        discovery.discover(owner, "AI202", FUTURE_DAY_2, "BLR", "CCU", 10, null);
        long hitsBefore = caches.flightCacheStats().hitCount();
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        tx.executeWithoutResult(status -> {
            preferences.updatePreferences(owner, openMatched.response().id(),
                    new UpdateItineraryPreferencesRequest(true, List.of(TravelIntention.SHARE_A_RIDE), false, null));
            status.setRollbackOnly();
        });
        long revAfter = db.queryForObject("SELECT discovery_revision FROM flight_instances WHERE id=?", Long.class, fId);
        assertThat(revAfter).isEqualTo(revBefore);
        discovery.discover(owner, "AI202", FUTURE_DAY_2, "BLR", "CCU", 10, null);
        assertThat(caches.flightCacheStats().hitCount()).isGreaterThan(hitsBefore);
    }

    @Test
    void enforcesAuthProfileAndRequestFormatValidationWithoutWrites() throws Exception {
        UUID incomplete = account();
        UUID complete = completeUser("Complete", "Writer");

        assertThat(RegisterItineraryRequest.normalizeFlightKeyForQuery(" 6e 3451 ")).isEqualTo("6E3451");
        assertThatThrownBy(() -> RegisterItineraryRequest.normalizeFlightKeyForQuery("BAD"))
                .isInstanceOf(ApiFailure.class)
                .extracting("code").isEqualTo("VALIDATION_ERROR");

        mvc.perform(post("/api/v1/itineraries").contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"flightNumber":"6E3451","departureDate":"%s","originAirport":"BLR","destinationAirport":"CCU"}
                                """.formatted(FUTURE_DAY_1)))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("AUTHENTICATION_REQUIRED"));
        mvc.perform(get("/api/v1/travellers")
                        .param("flightNumber", "6E3451")
                        .param("departureDate", FUTURE_DAY_1.toString())
                        .param("originAirport", "BLR")
                        .param("destinationAirport", "CCU"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("AUTHENTICATION_REQUIRED"));
        mvc.perform(patch("/api/v1/itineraries/1/preferences")
                        .header("Authorization", "Bearer " + signer.issue(incomplete))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"isVisible\":false}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("PROFILE_INCOMPLETE"));
        mvc.perform(get("/api/v1/travellers")
                        .header("Authorization", "Bearer " + signer.issue(complete))
                        .param("flightNumber", "6E3451")
                        .param("departureDate", FUTURE_DAY_1.toString())
                        .param("originAirport", "BLR")
                        .param("destinationAirport", "CCU")
                        .param("limit", "101"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));

        assertThat(db.queryForObject("SELECT count(*) FROM flight_instances", Integer.class)).isZero();
        assertThat(db.queryForObject("SELECT count(*) FROM user_itinerary", Integer.class)).isZero();
    }
}
