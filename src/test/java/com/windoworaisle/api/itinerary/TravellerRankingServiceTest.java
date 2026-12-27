package com.windoworaisle.api.itinerary;

import com.windoworaisle.api.itinerary.TravellerRankingService.CandidateMembership;
import com.windoworaisle.api.itinerary.TravellerRankingService.CandidateProfile;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class TravellerRankingServiceTest {
    private final TravellerRankingService ranking = new TravellerRankingService();

    @Test
    void ranksUsingWeightedExampleKeepsUnmatchedAndBreaksTiesUnsignedUuid() {
        // Choose UUIDs where Java's signed compareTo differs from canonical unsigned string ordering.
        UUID tieLow = UUID.fromString("10000000-0000-0000-0000-000000000001");
        UUID tieHigh = UUID.fromString("90000000-0000-0000-0000-000000000001");
        assertThat(tieLow.compareTo(tieHigh)).isGreaterThan(0); // signed Java ordering is inverted
        assertThat(tieLow.toString().compareTo(tieHigh.toString())).isLessThan(0); // unsigned PostgreSQL ordering

        UUID id26 = UUID.fromString("f0000000-0000-0000-0000-000000000026");
        UUID id14 = UUID.fromString("e0000000-0000-0000-0000-000000000014");
        UUID id4 = UUID.fromString("d0000000-0000-0000-0000-000000000004");

        var candidates = List.of(
                new CandidateMembership(tieHigh, 5L, List.of(), VerificationStatus.DOCUMENT_MATCHED),
                new CandidateMembership(id4, 3L, List.of(TravelIntention.JUST_BROWSING), VerificationStatus.VERIFIED),
                new CandidateMembership(id14, 2L, List.of(TravelIntention.CASUAL_CONVERSATION), VerificationStatus.DOCUMENT_MATCHED),
                new CandidateMembership(tieLow, 4L, List.of(), VerificationStatus.DOCUMENT_MATCHED),
                new CandidateMembership(id26, 1L, List.of(TravelIntention.AIRPORT_COFFEE, TravelIntention.CASUAL_CONVERSATION), VerificationStatus.DOCUMENT_MATCHED));

        var profiles = Map.of(
                id26, new CandidateProfile(id26, "A", 28, "Eng", "F", null, List.of(" Café ", "CAFÉ", "Music", "Photography", "Cooking")),
                id14, new CandidateProfile(id14, "B", 29, "PM", "M", null, List.of("music", "photography", "Hiking")),
                id4, new CandidateProfile(id4, "C", 30, "Des", "F", null, List.of("café", "MUSIC")),
                tieLow, new CandidateProfile(tieLow, "D", 31, "Doc", "M", null, List.of("Chess")),
                tieHigh, new CandidateProfile(tieHigh, "E", 32, "Arc", "F", null, List.of()));

        var output = ranking.rank(
                candidates,
                profiles,
                List.of(TravelIntention.AIRPORT_COFFEE, TravelIntention.CASUAL_CONVERSATION, TravelIntention.AIRPORT_COFFEE),
                List.of("café", "  music ", "Photography", "PHOTOGRAPHY", "  "));

        assertThat(output.ranked())
                .extracting(r -> r.membership().userId())
                .containsExactly(id26, id14, id4, tieLow, tieHigh);

        assertThat(output.ranked())
                .extracting(TravellerRankingService.RankedCandidate::score)
                .containsExactly(26, 14, 4, 0, 0);

        assertThat(output.ranked().get(0).sharedIntentions())
                .containsExactly(TravelIntention.AIRPORT_COFFEE, TravelIntention.CASUAL_CONVERSATION);
        assertThat(output.ranked().get(0).sharedInterests())
                .containsExactly("Café", "Music", "Photography");
        assertThat(output.ranked().get(3).sharedIntentions()).isEmpty();
        assertThat(output.ranked().get(3).sharedInterests()).isEmpty();
        assertThat(output.ranked().get(4).sharedIntentions()).isEmpty();
        assertThat(output.ranked().get(4).sharedInterests()).isEmpty();
    }

    @Test
    void handlesEmptyInputsWithoutExcludingCandidates() {
        UUID u1 = UUID.fromString("00000000-0000-0000-0000-000000000001");
        var candidates = List.of(new CandidateMembership(u1, 1L, List.of(TravelIntention.SHARE_A_RIDE), VerificationStatus.DOCUMENT_MATCHED));
        var profiles = Map.of(u1, new CandidateProfile(u1, "A", 25, "Dev", "M", null, List.of("Travel")));

        var output = ranking.rank(candidates, profiles, List.of(), List.of());
        assertThat(output.ranked()).hasSize(1);
        assertThat(output.ranked().getFirst().score()).isZero();
        assertThat(output.ranked().getFirst().sharedIntentions()).isEmpty();
        assertThat(output.ranked().getFirst().sharedInterests()).isEmpty();
    }
}
