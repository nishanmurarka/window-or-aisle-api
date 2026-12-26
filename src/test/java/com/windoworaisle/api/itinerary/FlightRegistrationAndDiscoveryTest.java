package com.windoworaisle.api.itinerary;

import com.windoworaisle.api.DatabaseTest;
import com.windoworaisle.api.exception.ApiFailure;
import com.windoworaisle.api.itinerary.ItineraryRegistrationService.FlightDetails;
import com.windoworaisle.api.profile.dto.CreateProfileRequest;
import com.windoworaisle.api.profile.service.UserProfileService;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.hibernate.resource.jdbc.spi.StatementInspector;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@TestPropertySource(properties = {
        "spring.jpa.properties.hibernate.session_factory.statement_inspector="
                + "com.windoworaisle.api.itinerary.FlightRegistrationAndDiscoveryTest$SqlRecorder"
})
class FlightRegistrationAndDiscoveryTest extends DatabaseTest {
    public static class SqlRecorder implements StatementInspector {
        private static final ThreadLocal<List<String>> CAPTURED = new ThreadLocal<>();

        static void start() {
            CAPTURED.set(new ArrayList<>());
        }

        static List<String> stop() {
            List<String> list = CAPTURED.get();
            CAPTURED.remove();
            return list == null ? List.of() : list;
        }

        @Override
        public String inspect(String sql) {
            List<String> list = CAPTURED.get();
            if (list != null) {
                list.add(sql);
            }
            return sql;
        }
    }

    @Autowired
    private UserProfileService profiles;

    @Autowired
    private ItineraryRegistrationService registration;

    @Autowired
    private TravellerDiscoveryService discovery;

    @MockitoSpyBean
    private UserItineraryRepository userItineraryRepository;

    @BeforeEach
    void resetState() {
        db.update("DELETE FROM user_itinerary");
        db.update("DELETE FROM flight_instances");
        discovery.clearCache();
        clearInvocations(userItineraryRepository);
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
    void registersDistinctFlightsSharesSameFlightAndPreventsDuplicatesConcurrently() throws Exception {
        UUID u1 = completeUser("Asha", "Engineer");
        UUID u2 = completeUser("Rohan", "Designer");
        UUID u3 = completeUser("Meera", "Doctor");

        // Verify expected constraints & indexes exist with zero duplicates.
        List<String> flightIndexes = db.queryForList(
                "SELECT indexname FROM pg_indexes WHERE tablename = 'flight_instances' ORDER BY indexname", String.class);
        assertThat(flightIndexes).containsExactly("flight_instances_pkey", "uq_flight_instance");

        List<String> itineraryIndexes = db.queryForList(
                "SELECT indexname FROM pg_indexes WHERE tablename = 'user_itinerary' ORDER BY indexname", String.class);
        assertThat(itineraryIndexes).containsExactly("idx_itinerary_flight_user", "uq_user_flight", "user_itinerary_pkey");

        // First registration defaults isVisible=false and creates UNVERIFIED / ACTIVE directly without provider lookup.
        var firstRes = mvc.perform(post("/api/v1/itineraries")
                        .header("Authorization", "Bearer " + signer.issue(u1))
                        .contentType("application/json")
                        .content("""
                                {"flightNumber":"6e 3451","departureDate":"2026-12-25","originAirport":"blr","destinationAirport":"ccu"}
                                """))
                .andExpect(status().isCreated())
                .andExpect(header().exists("Location"))
                .andExpect(jsonPath("$.flightNumber").value("6E3451"))
                .andExpect(jsonPath("$.departureAt").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.arrivalAt").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.verificationStatus").value("UNVERIFIED"))
                .andExpect(jsonPath("$.itineraryStatus").value("ACTIVE"))
                .andExpect(jsonPath("$.isVisible").value(false))
                .andExpect(jsonPath("$.alreadyRegistered").value(false))
                .andReturn();
        long flightIdDay1 = json.readTree(firstRes.getResponse().getContentAsString()).get("flightId").asLong();
        long u1ItineraryId = json.readTree(firstRes.getResponse().getContentAsString()).get("id").asLong();

        // Mark VERIFIED in DB, then re-register with isVisible=true — must be idempotent and NOT reset fields.
        db.update("UPDATE user_itinerary SET verification_status='VERIFIED', verified_at=now() WHERE id=?", u1ItineraryId);
        mvc.perform(post("/api/v1/itineraries")
                        .header("Authorization", "Bearer " + signer.issue(u1))
                        .contentType("application/json")
                        .content("""
                                {"flightNumber":"6E3451","departureDate":"2026-12-25","originAirport":"BLR","destinationAirport":"CCU","isVisible":true}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(u1ItineraryId))
                .andExpect(jsonPath("$.flightId").value(flightIdDay1))
                .andExpect(jsonPath("$.verificationStatus").value("VERIFIED"))
                .andExpect(jsonPath("$.isVisible").value(false))
                .andExpect(jsonPath("$.alreadyRegistered").value(true));

        // Second user registering same flight shares the exact same flightId.
        // Direct POST /api/v1/itineraries always forces UNVERIFIED and isVisible=false.
        var u2Res = mvc.perform(post("/api/v1/itineraries")
                        .header("Authorization", "Bearer " + signer.issue(u2))
                        .contentType("application/json")
                        .content("""
                                {"flightNumber":"6E3451","departureDate":"2026-12-25","originAirport":"BLR","destinationAirport":"CCU","isVisible":true}
                                """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.flightId").value(flightIdDay1))
                .andExpect(jsonPath("$.verificationStatus").value("UNVERIFIED"))
                .andExpect(jsonPath("$.isVisible").value(false))
                .andReturn();
        assertThat(json.readTree(u2Res.getResponse().getContentAsString()).get("flightId").asLong()).isEqualTo(flightIdDay1);

        // Same flight number on a different date creates a distinct flight_instances row.
        var day2Res = mvc.perform(post("/api/v1/itineraries")
                        .header("Authorization", "Bearer " + signer.issue(u1))
                        .contentType("application/json")
                        .content("""
                                {"flightNumber":"6E3451","departureDate":"2026-12-26","originAirport":"BLR","destinationAirport":"CCU","isVisible":true}
                                """))
                .andExpect(status().isCreated())
                .andReturn();
        long flightIdDay2 = json.readTree(day2Res.getResponse().getContentAsString()).get("flightId").asLong();
        assertThat(flightIdDay2).isNotEqualTo(flightIdDay1);

        // Same flight number on a different route (same date) creates another distinct flight_instances row.
        var route2Res = mvc.perform(post("/api/v1/itineraries")
                        .header("Authorization", "Bearer " + signer.issue(u1))
                        .contentType("application/json")
                        .content("""
                                {"flightNumber":"6E3451","departureDate":"2026-12-25","originAirport":"DEL","destinationAirport":"BOM","isVisible":true}
                                """))
                .andExpect(status().isCreated())
                .andReturn();
        long flightIdRoute2 = json.readTree(route2Res.getResponse().getContentAsString()).get("flightId").asLong();
        assertThat(flightIdRoute2).isNotIn(flightIdDay1, flightIdDay2);

        // Cancelled itinerary is NOT silently reactivated on duplicate registration (409).
        db.update("UPDATE user_itinerary SET itinerary_status='CANCELLED' WHERE user_id=? AND flight_id=?", u1, flightIdDay2);
        mvc.perform(post("/api/v1/itineraries")
                        .header("Authorization", "Bearer " + signer.issue(u1))
                        .contentType("application/json")
                        .content("""
                                {"flightNumber":"6E3451","departureDate":"2026-12-26","originAirport":"BLR","destinationAirport":"CCU","isVisible":true}
                                """))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("ITINERARY_CANCELLED"));
        assertThat(db.queryForObject(
                "SELECT itinerary_status FROM user_itinerary WHERE user_id=? AND flight_id=?",
                String.class, u1, flightIdDay2)).isEqualTo("CANCELLED");

        // Concurrent registration of the same flight across duplicate + distinct users produces zero duplicates.
        RegisterItineraryRequest concurrentReq = new RegisterItineraryRequest(
                "6E4001", LocalDate.of(2026, 12, 27), "BLR", "CCU", true);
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
                "SELECT count(*) FROM flight_instances WHERE flight_number='6E4001' AND departure_date='2026-12-27'",
                Integer.class)).isOne();
        assertThat(db.queryForObject(
                "SELECT count(*) FROM user_itinerary i JOIN flight_instances f ON f.id=i.flight_id WHERE f.flight_number='6E4001'",
                Integer.class)).isEqualTo(3);

        // Real DB rollback: FK failure on user_itinerary rolls back a newly inserted flight_instances row.
        FlightDetails rollbackFlight = new FlightDetails(
                "6E7777",
                LocalDate.of(2026, 12, 28),
                "BLR",
                "CCU",
                Instant.parse("2026-12-28T06:05:00Z"),
                Instant.parse("2026-12-28T08:40:00Z"));
        assertThatThrownBy(() -> registration.persistRegistration(UUID.randomUUID(), rollbackFlight, false, false))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThat(db.queryForObject(
                "SELECT count(*) FROM flight_instances WHERE flight_number='6E7777'", Integer.class)).isZero();
    }

    @Test
    void discoversOnlyActiveVisibleTravellersWithSingleTwoJoinQueryAndCursorPagination() throws Exception {
        UUID requester = completeUser("Requester", "Analyst");
        UUID visibleVerified = completeUser("VisibleOne", "Engineer", List.of("Travel", "Photography", "Coffee"));
        UUID visibleMatched = completeUser("VisibleTwo", "Architect");
        UUID unverified = completeUser("UnverifiedUser", "Writer");
        UUID hidden = completeUser("HiddenUser", "Pilot");
        UUID cancelled = completeUser("CancelledUser", "Chef");
        UUID completed = completeUser("CompletedUser", "Teacher");

        RegisterItineraryRequest reqVisible = new RegisterItineraryRequest(
                "6E3451", LocalDate.of(2026, 12, 25), "BLR", "CCU", true);
        RegisterItineraryRequest reqHidden = new RegisterItineraryRequest(
                "6E3451", LocalDate.of(2026, 12, 25), "BLR", "CCU", false);

        registration.registerWithVerification(requester, reqVisible, true, true);
        var v1 = registration.registerWithVerification(visibleVerified, reqVisible, true, true);
        registration.registerWithVerification(visibleMatched, reqVisible, true, true);
        var unverifiedReg = registration.register(unverified, reqVisible);
        db.update("UPDATE user_itinerary SET is_visible=true WHERE id=?", unverifiedReg.response().id());
        registration.registerWithVerification(hidden, reqHidden, true, false);
        var c1 = registration.registerWithVerification(cancelled, reqVisible, true, true);
        var d1 = registration.registerWithVerification(completed, reqVisible, true, true);

        db.update("UPDATE user_itinerary SET verification_status='VERIFIED', verified_at=now() WHERE id=?", v1.response().id());
        db.update("UPDATE user_profiles SET picture_url=? WHERE id=?", "https://example.invalid/avatar.png", visibleVerified);
        db.update("UPDATE user_itinerary SET itinerary_status='CANCELLED' WHERE id=?", c1.response().id());
        db.update("UPDATE user_itinerary SET itinerary_status='COMPLETED' WHERE id=?", d1.response().id());

        // Unknown flight returns empty array and performs no DB writes.
        int flightsBefore = db.queryForObject("SELECT count(*) FROM flight_instances", Integer.class);
        mvc.perform(get("/api/v1/travellers")
                        .header("Authorization", "Bearer " + signer.issue(requester))
                        .param("flightNumber", "6E9999")
                        .param("departureDate", "2026-12-25")
                        .param("originAirport", "BLR")
                        .param("destinationAirport", "CCU"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.travellers").isEmpty())
                .andExpect(jsonPath("$.hasNext").value(false))
                .andExpect(jsonPath("$.nextCursor").isEmpty());
        assertThat(db.queryForObject("SELECT count(*) FROM flight_instances", Integer.class)).isEqualTo(flightsBefore);

        // Full discovery excludes requester, hidden, cancelled, completed and includes all ACTIVE visible statuses
        // (VERIFIED, DOCUMENT_MATCHED, and UNVERIFIED) without exposing private fields.
        var fullRes = mvc.perform(get("/api/v1/travellers")
                        .header("Authorization", "Bearer " + signer.issue(requester))
                        .param("flightNumber", "6e3451")
                        .param("departureDate", "2026-12-25")
                        .param("originAirport", "blr")
                        .param("destinationAirport", "ccu"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.travellers.length()").value(3))
                .andExpect(jsonPath("$.hasNext").value(false))
                .andExpect(jsonPath("$.travellers[0].name").isString())
                .andExpect(jsonPath("$.travellers[0].age").value(29))
                .andExpect(jsonPath("$.travellers[0].profession").isString())
                .andExpect(jsonPath("$.travellers[0].gender").value("Private"))
                .andExpect(jsonPath("$.travellers[0].email").doesNotExist())
                .andExpect(jsonPath("$.travellers[0].role").doesNotExist())
                .andExpect(jsonPath("$.travellers[0].subject").doesNotExist())
                .andExpect(jsonPath("$.travellers[0].pnr").doesNotExist())
                .andReturn();

        List<UUID> expectedOrder = new ArrayList<>(List.of(visibleVerified, visibleMatched, unverified));
        // PostgreSQL sorts UUIDs unsigned, whereas Java's UUID.compareTo is signed.
        expectedOrder.sort(Comparator.comparing(UUID::toString));
        var tree = json.readTree(fullRes.getResponse().getContentAsString());
        assertThat(UUID.fromString(tree.get("travellers").get(0).get("userId").asText())).isEqualTo(expectedOrder.get(0));
        assertThat(UUID.fromString(tree.get("travellers").get(1).get("userId").asText())).isEqualTo(expectedOrder.get(1));
        assertThat(UUID.fromString(tree.get("travellers").get(2).get("userId").asText())).isEqualTo(expectedOrder.get(2));
        String expectedFirstStatus = expectedOrder.get(0).equals(visibleVerified)
                ? "VERIFIED"
                : expectedOrder.get(0).equals(visibleMatched) ? "DOCUMENT_MATCHED" : "UNVERIFIED";
        assertThat(tree.get("travellers").get(0).get("verificationStatus").asText()).isEqualTo(expectedFirstStatus);
        String expectedFirstPicture = expectedOrder.get(0).equals(visibleVerified)
                ? "https://example.invalid/avatar.png" : null;
        int verifiedIdx = expectedOrder.indexOf(visibleVerified);
        int unverifiedIdx = expectedOrder.indexOf(visibleMatched);
        assertThat(tree.get("travellers").get(verifiedIdx).get("interests"))
                .extracting(com.fasterxml.jackson.databind.JsonNode::asText)
                .containsExactly("Travel", "Photography", "Coffee");
        assertThat(tree.get("travellers").get(unverifiedIdx).get("interests"))
                .extracting(com.fasterxml.jackson.databind.JsonNode::asText)
                .containsExactly("Travel");
        for (int idx = 0; idx < 3; idx++) {
            if (idx == verifiedIdx) {
                assertThat(tree.get("travellers").get(idx).get("pictureUrl").asText())
                        .isEqualTo("https://example.invalid/avatar.png");
            } else {
                assertThat(tree.get("travellers").get(idx).get("pictureUrl").isNull()).isTrue();
            }
        }

        // Cursor pagination via limit=1 + afterUserId.
        var page1 = mvc.perform(get("/api/v1/travellers")
                        .header("Authorization", "Bearer " + signer.issue(requester))
                        .param("flightNumber", "6E3451")
                        .param("departureDate", "2026-12-25")
                        .param("originAirport", "BLR")
                        .param("destinationAirport", "CCU")
                        .param("limit", "1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.travellers.length()").value(1))
                .andExpect(jsonPath("$.hasNext").value(true))
                .andExpect(jsonPath("$.nextCursor").value(expectedOrder.get(0).toString()))
                .andReturn();
        String cursor = json.readTree(page1.getResponse().getContentAsString()).get("nextCursor").asText();
        mvc.perform(get("/api/v1/travellers")
                        .header("Authorization", "Bearer " + signer.issue(requester))
                        .param("flightNumber", "6E3451")
                        .param("departureDate", "2026-12-25")
                        .param("originAirport", "BLR")
                        .param("destinationAirport", "CCU")
                        .param("limit", "1")
                        .param("afterUserId", cursor))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.travellers.length()").value(1))
                .andExpect(jsonPath("$.travellers[0].userId").value(expectedOrder.get(1).toString()))
                .andExpect(jsonPath("$.hasNext").value(true))
                .andExpect(jsonPath("$.nextCursor").value(expectedOrder.get(1).toString()));

        // Verify the discovery repository executes EXACTLY 1 SQL SELECT with 3 JOINs (incl. interests) and no N+1 or COUNT.
        discovery.clearCache();
        clearInvocations(userItineraryRepository);
        SqlRecorder.start();
        List<UserItineraryRepository.TravellerRow> directRows = userItineraryRepository.findFlightDiscoveryRows(
                "6E3451", LocalDate.of(2026, 12, 25), "BLR", "CCU");
        List<String> discoverySql = SqlRecorder.stop();
        assertThat(directRows).hasSize(7); // requester (1) + visibleVerified (3) + visibleMatched (1) + unverified (1) + hidden matched (1)
        assertThat(discoverySql).hasSize(1);
        String sqlLower = discoverySql.getFirst().toLowerCase(Locale.ROOT);
        assertThat(sqlLower).startsWith("select ");
        assertThat(sqlLower).doesNotContain("count(");
        assertThat(sqlLower.split("\\bjoin\\b", -1)).hasSize(4); // exactly 3 JOIN clauses
        assertThat(sqlLower).contains("flight_instances", "user_itinerary", "user_profiles", "user_profile_interests");

        // Shared per-flight cache serves repeated calls (including different viewers & pages) with 1 DB query.
        discovery.clearCache();
        clearInvocations(userItineraryRepository);
        discovery.discover(requester, "6E3451", LocalDate.of(2026, 12, 25), "BLR", "CCU", 50, null);
        discovery.discover(visibleVerified, "6E3451", LocalDate.of(2026, 12, 25), "BLR", "CCU", 1, null);
        discovery.discover(requester, "6E3451", LocalDate.of(2026, 12, 25), "BLR", "CCU", 1, expectedOrder.get(0));
        verify(userItineraryRepository, times(1))
                .findFlightDiscoveryRows("6E3451", LocalDate.of(2026, 12, 25), "BLR", "CCU");

        // New visible matched registration evicts only that flight after commit so the next GET sees the new traveller.
        UUID lateJoiner = completeUser("LateJoiner", "Scientist");
        registration.registerWithVerification(lateJoiner, reqVisible, true, true);
        assertThat(discovery.discover(requester, "6E3451", LocalDate.of(2026, 12, 25), "BLR", "CCU", 50, null).travellers())
                .map(TravellerSummary.class::cast)
                .extracting(TravellerSummary::userId)
                .contains(lateJoiner);
        verify(userItineraryRepository, times(2))
                .findFlightDiscoveryRows("6E3451", LocalDate.of(2026, 12, 25), "BLR", "CCU");

        // Profile update evicts flights containing that user after commit so updated fields & interests appear immediately.
        mvc.perform(put("/api/v1/users/me/profile")
                        .header("Authorization", "Bearer " + signer.issue(lateJoiner))
                        .contentType("application/json")
                        .content("""
                                {"name":"LateUpdated","age":31,"gender":"Private","profession":"Lead Scientist","interests":["Books","Music"]}
                                """))
                .andExpect(status().isOk());
        assertThat(discovery.discover(requester, "6E3451", LocalDate.of(2026, 12, 25), "BLR", "CCU", 50, null).travellers())
                .map(TravellerSummary.class::cast)
                .anyMatch(t -> lateJoiner.equals(t.userId())
                        && "LateUpdated".equals(t.name())
                        && t.age() == 31
                        && List.of("Books", "Music").equals(t.interests()));
        verify(userItineraryRepository, times(3))
                .findFlightDiscoveryRows("6E3451", LocalDate.of(2026, 12, 25), "BLR", "CCU");

        // Caller with NO itinerary on the flight receives only name, age, profession (no UUID cursor/fields).
        UUID outsider = completeUser("Outsider", "Chef");
        // Limited views ignore the cursor and include the requester and late joiner among the visible users.
        // UUIDs are generated randomly, so calculate the first row using PostgreSQL's UUID ordering.
        var expectedLimitedById = Map.of(
                requester, new LimitedTravellerSummary("Requester", 29, "Analyst"),
                visibleVerified, new LimitedTravellerSummary("VisibleOne", 29, "Engineer"),
                visibleMatched, new LimitedTravellerSummary("VisibleTwo", 29, "Architect"),
                unverified, new LimitedTravellerSummary("UnverifiedUser", 29, "Writer"),
                lateJoiner, new LimitedTravellerSummary("LateUpdated", 31, "Lead Scientist"));
        UUID firstLimitedId = expectedLimitedById.keySet().stream()
                .min(Comparator.comparing(UUID::toString))
                .orElseThrow();
        var expectedLimited = expectedLimitedById.get(firstLimitedId);
        mvc.perform(get("/api/v1/travellers")
                        .header("Authorization", "Bearer " + signer.issue(outsider))
                        .param("flightNumber", "6E3451")
                        .param("departureDate", "2026-12-25")
                        .param("originAirport", "BLR")
                        .param("destinationAirport", "CCU")
                        .param("limit", "1")
                        .param("afterUserId", expectedOrder.get(0).toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.travellers.length()").value(1))
                .andExpect(jsonPath("$.travellers[0].name").value(expectedLimited.name()))
                .andExpect(jsonPath("$.travellers[0].age").value(expectedLimited.age()))
                .andExpect(jsonPath("$.travellers[0].profession").value(expectedLimited.profession()))
                .andExpect(jsonPath("$.travellers[0].userId").doesNotExist())
                .andExpect(jsonPath("$.travellers[0].gender").doesNotExist())
                .andExpect(jsonPath("$.travellers[0].pictureUrl").doesNotExist())
                .andExpect(jsonPath("$.travellers[0].interests").doesNotExist())
                .andExpect(jsonPath("$.travellers[0].verificationStatus").doesNotExist())
                .andExpect(jsonPath("$.hasNext").value(false))
                .andExpect(jsonPath("$.nextCursor").isEmpty());

        // Caller with UNVERIFIED itinerary also receives only name, age, profession.
        mvc.perform(get("/api/v1/travellers")
                        .header("Authorization", "Bearer " + signer.issue(unverified))
                        .param("flightNumber", "6E3451")
                        .param("departureDate", "2026-12-25")
                        .param("originAirport", "BLR")
                        .param("destinationAirport", "CCU"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.travellers[0].userId").doesNotExist())
                .andExpect(jsonPath("$.travellers[0].interests").doesNotExist())
                .andExpect(jsonPath("$.hasNext").value(false))
                .andExpect(jsonPath("$.nextCursor").isEmpty());

        // Caller with DOCUMENT_MATCHED itinerary and isVisible=false DOES receive full traveller details.
        mvc.perform(get("/api/v1/travellers")
                        .header("Authorization", "Bearer " + signer.issue(hidden))
                        .param("flightNumber", "6E3451")
                        .param("departureDate", "2026-12-25")
                        .param("originAirport", "BLR")
                        .param("destinationAirport", "CCU"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.travellers[0].userId").isString())
                .andExpect(jsonPath("$.travellers[0].gender").value("Private"))
                .andExpect(jsonPath("$.travellers[0].interests").isArray())
                .andExpect(jsonPath("$.travellers[0].verificationStatus").isString());

        // All three checks above reused the exact same cached flight list (zero extra 3-JOIN queries).
        verify(userItineraryRepository, times(3))
                .findFlightDiscoveryRows("6E3451", LocalDate.of(2026, 12, 25), "BLR", "CCU");

        // Hidden DOCUMENT_MATCHED registration for outsider evicts cache after commit and immediately unlocks full view.
        registration.registerWithVerification(outsider, reqHidden, true, false);
        mvc.perform(get("/api/v1/travellers")
                        .header("Authorization", "Bearer " + signer.issue(outsider))
                        .param("flightNumber", "6E3451")
                        .param("departureDate", "2026-12-25")
                        .param("originAirport", "BLR")
                        .param("destinationAirport", "CCU"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.travellers[0].userId").isString())
                .andExpect(jsonPath("$.travellers[0].interests").isArray());
        verify(userItineraryRepository, times(4))
                .findFlightDiscoveryRows("6E3451", LocalDate.of(2026, 12, 25), "BLR", "CCU");
    }

    @Test
    void listsOnlyAuthenticatedUsersOwnItinerariesOrderedByDepartureDateDescending() throws Exception {
        UUID owner = completeUser("Owner", "Engineer");
        UUID other = completeUser("Other", "Designer");

        // Unauthenticated returns 401.
        mvc.perform(get("/api/v1/itineraries"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("AUTHENTICATION_REQUIRED"));

        // Empty list initially.
        mvc.perform(get("/api/v1/itineraries")
                        .header("Authorization", "Bearer " + signer.issue(owner)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$").isArray())
                .andExpect(jsonPath("$").isEmpty());

        var earlier = registration.register(owner, new RegisterItineraryRequest(
                "6E101", LocalDate.of(2026, 12, 20), "BLR", "DEL", false));
        var later = registration.registerWithVerification(owner, new RegisterItineraryRequest(
                "AI202", LocalDate.of(2026, 12, 28), "BLR", "CCU", true), true, true);
        registration.register(other, new RegisterItineraryRequest(
                "QP303", LocalDate.of(2026, 12, 30), "BOM", "BLR", false));

        db.update("UPDATE user_itinerary SET itinerary_status='CANCELLED' WHERE id=?", earlier.response().id());

        // Returns only owner's itineraries (including CANCELLED), newest departureDate first.
        mvc.perform(get("/api/v1/itineraries")
                        .header("Authorization", "Bearer " + signer.issue(owner)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[0].id").value(later.response().id()))
                .andExpect(jsonPath("$[0].flightNumber").value("AI202"))
                .andExpect(jsonPath("$[0].verificationStatus").value("DOCUMENT_MATCHED"))
                .andExpect(jsonPath("$[0].verificationMethod").value("BARCODE"))
                .andExpect(jsonPath("$[0].isVisible").value(true))
                .andExpect(jsonPath("$[0].alreadyRegistered").value(true))
                .andExpect(jsonPath("$[1].id").value(earlier.response().id()))
                .andExpect(jsonPath("$[1].flightNumber").value("6E101"))
                .andExpect(jsonPath("$[1].itineraryStatus").value("CANCELLED"))
                .andExpect(jsonPath("$[1].verificationStatus").value("UNVERIFIED"))
                .andExpect(jsonPath("$[1].verificationMethod").isEmpty())
                .andExpect(jsonPath("$[1].isVisible").value(false));
    }

    @Test
    void enforcesAuthProfileAndRequestFormatValidationWithoutWrites() throws Exception {
        UUID incomplete = account();
        UUID complete = completeUser("Complete", "Writer");

        assertThat(RegisterItineraryRequest.normalizeFlightKeyForQuery(" 6e 3451 ")).isEqualTo("6E3451");
        assertThatThrownBy(() -> RegisterItineraryRequest.normalizeFlightKeyForQuery("BAD"))
                .isInstanceOf(ApiFailure.class)
                .extracting("code").isEqualTo("VALIDATION_ERROR");

        // Unauthenticated requests return 401.
        mvc.perform(post("/api/v1/itineraries").contentType("application/json")
                        .content("""
                                {"flightNumber":"6E3451","departureDate":"2026-12-25","originAirport":"BLR","destinationAirport":"CCU"}
                                """))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("AUTHENTICATION_REQUIRED"));
        mvc.perform(get("/api/v1/travellers")
                        .param("flightNumber", "6E3451")
                        .param("departureDate", "2026-12-25")
                        .param("originAirport", "BLR")
                        .param("destinationAirport", "CCU"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("AUTHENTICATION_REQUIRED"));

        // Incomplete profile returns 403 PROFILE_INCOMPLETE with zero DB writes.
        mvc.perform(post("/api/v1/itineraries")
                        .header("Authorization", "Bearer " + signer.issue(incomplete))
                        .contentType("application/json")
                        .content("""
                                {"flightNumber":"6E3451","departureDate":"2026-12-25","originAirport":"BLR","destinationAirport":"CCU"}
                                """))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("PROFILE_INCOMPLETE"));
        mvc.perform(get("/api/v1/travellers")
                        .header("Authorization", "Bearer " + signer.issue(incomplete))
                        .param("flightNumber", "6E3451")
                        .param("departureDate", "2026-12-25")
                        .param("originAirport", "BLR")
                        .param("destinationAirport", "CCU"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("PROFILE_INCOMPLETE"));

        // Invalid flight key, distinct airports, missing departureDate, and limit bounds return 400.
        mvc.perform(post("/api/v1/itineraries")
                        .header("Authorization", "Bearer " + signer.issue(complete))
                        .contentType("application/json")
                        .content("""
                                {"flightNumber":"BAD","departureDate":"2026-12-25","originAirport":"BLR","destinationAirport":"CCU"}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));
        mvc.perform(post("/api/v1/itineraries")
                        .header("Authorization", "Bearer " + signer.issue(complete))
                        .contentType("application/json")
                        .content("""
                                {"flightNumber":"6E3451","departureDate":"2026-12-25","originAirport":"BLR","destinationAirport":"BLR"}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));
        mvc.perform(post("/api/v1/itineraries")
                        .header("Authorization", "Bearer " + signer.issue(complete))
                        .contentType("application/json")
                        .content("""
                                {"flightNumber":"6E3451","originAirport":"BLR","destinationAirport":"CCU"}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));
        mvc.perform(get("/api/v1/travellers")
                        .header("Authorization", "Bearer " + signer.issue(complete))
                        .param("flightNumber", "6E3451")
                        .param("departureDate", "2026-12-25")
                        .param("originAirport", "BLR")
                        .param("destinationAirport", "CCU")
                        .param("limit", "101"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));

        assertThat(db.queryForObject("SELECT count(*) FROM flight_instances", Integer.class)).isZero();
        assertThat(db.queryForObject("SELECT count(*) FROM user_itinerary", Integer.class)).isZero();
    }

    @Test
    void inspectsExplainAnalyzeOnSeededRealisticDataset() throws Exception {
        List<UUID> seededUsers = new CopyOnWriteArrayList<>();
        for (int i = 0; i < 60; i++) {
            seededUsers.add(completeUser("Seed" + i, "Profession" + (i % 5)));
        }
        LocalDate baseDate = LocalDate.of(2026, 1, 1);
        for (int f = 0; f < 200; f++) {
            String flightNum = "6E" + (1000 + f);
            LocalDate depDate = baseDate.plusDays(f);
            Long flightId = db.queryForObject("""
                    INSERT INTO flight_instances (flight_number, departure_date, origin_airport, destination_airport, departure_at)
                    VALUES (?, ?, 'BLR', 'CCU', now() + interval '10 days')
                    RETURNING id
                    """, Long.class, flightNum, java.sql.Date.valueOf(depDate));
            for (int u = 0; u < (f == 150 ? 45 : 3); u++) {
                UUID userId = seededUsers.get((f + u) % seededUsers.size());
                String status = (f < 100) ? "COMPLETED" : (u % 7 == 0 ? "CANCELLED" : "ACTIVE");
                boolean visible = u % 4 != 0;
                db.update("""
                        INSERT INTO user_itinerary (user_id, flight_id, verification_status, itinerary_status, is_visible)
                        VALUES (?, ?, ?, ?, ?)
                        ON CONFLICT (user_id, flight_id) DO NOTHING
                        """, userId, flightId, u % 3 == 0 ? "VERIFIED" : "UNVERIFIED", status, visible);
            }
        }
        db.execute("ANALYZE flight_instances");
        db.execute("ANALYZE user_itinerary");
        db.execute("ANALYZE user_profiles");

        String targetFlight = "6E1150";
        LocalDate targetDate = baseDate.plusDays(150);
        UUID requester = seededUsers.getFirst();

        List<String> plan = db.queryForList("""
                EXPLAIN (ANALYZE, BUFFERS)
                SELECT u.id, u.name, u.profession, i.verification_status
                FROM flight_instances f
                JOIN user_itinerary i ON i.flight_id = f.id
                JOIN user_profiles u ON u.id = i.user_id
                WHERE f.flight_number = ?
                  AND f.departure_date = ?
                  AND f.origin_airport = 'BLR'
                  AND f.destination_airport = 'CCU'
                  AND i.itinerary_status = 'ACTIVE'
                  AND i.is_visible = TRUE
                  AND i.user_id <> ?
                ORDER BY u.id
                LIMIT 51
                """, String.class, targetFlight, java.sql.Date.valueOf(targetDate), requester);
        assertThat(plan).isNotEmpty();

        List<Long> latenciesNanos = new CopyOnWriteArrayList<>();
        try (var pool = Executors.newFixedThreadPool(8)) {
            List<Future<?>> tasks = new ArrayList<>();
            for (int i = 0; i < 40; i++) {
                tasks.add(pool.submit(() -> {
                    long start = System.nanoTime();
                    userItineraryRepository.findFlightDiscoveryRows(
                            targetFlight, targetDate, "BLR", "CCU");
                    latenciesNanos.add(System.nanoTime() - start);
                }));
            }
            for (var t : tasks) {
                t.get();
            }
        }
        Collections.sort(latenciesNanos);
        double p95Ms = latenciesNanos.get((int) Math.ceil(latenciesNanos.size() * 0.95) - 1) / 1_000_000.0;
        double p99Ms = latenciesNanos.get((int) Math.ceil(latenciesNanos.size() * 0.99) - 1) / 1_000_000.0;
        assertThat(p95Ms).isGreaterThan(0);
        assertThat(p99Ms).isGreaterThanOrEqualTo(p95Ms);
    }
}
