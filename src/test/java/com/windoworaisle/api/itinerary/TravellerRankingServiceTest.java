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
    void prioritizesSharedIntentionsStrictlyAboveSharedInterestsAndBreaksTiesUnsignedUuid() {
        // Choose UUIDs where Java's signed compareTo differs from canonical unsigned string ordering.
        UUID tieLow = UUID.fromString("10000000-0000-0000-0000-000000000001");
        UUID tieHigh = UUID.fromString("90000000-0000-0000-0000-000000000001");
        assertThat(tieLow.compareTo(tieHigh)).isGreaterThan(0); // signed Java ordering is inverted
        assertThat(tieLow.toString().compareTo(tieHigh.toString())).isLessThan(0); // unsigned PostgreSQL ordering

        UUID twoIntZeroProf = UUID.fromString("f0000000-0000-0000-0000-000000000002");
        UUID oneIntZeroProf = UUID.fromString("e0000000-0000-0000-0000-000000000001");
        UUID zeroIntManyProf = UUID.fromString("d0000000-0000-0000-0000-000000000006");

        var candidates = List.of(
                new CandidateMembership(tieHigh, 5L, List.of(), VerificationStatus.DOCUMENT_MATCHED),
                new CandidateMembership(zeroIntManyProf, 3L, List.of(TravelIntention.JUST_BROWSING), VerificationStatus.VERIFIED),
                new CandidateMembership(oneIntZeroProf, 2L, List.of(TravelIntention.CASUAL_CONVERSATION), VerificationStatus.DOCUMENT_MATCHED),
                new CandidateMembership(tieLow, 4L, List.of(), VerificationStatus.DOCUMENT_MATCHED),
                new CandidateMembership(twoIntZeroProf, 1L, List.of(TravelIntention.AIRPORT_COFFEE, TravelIntention.CASUAL_CONVERSATION), VerificationStatus.DOCUMENT_MATCHED));

        var profiles = Map.of(
                twoIntZeroProf, new CandidateProfile(twoIntZeroProf, "A", 28, "Eng", "F", null, List.of("Cooking")),
                oneIntZeroProf, new CandidateProfile(oneIntZeroProf, "B", 29, "PM", "M", null, List.of("Hiking")),
                zeroIntManyProf, new CandidateProfile(zeroIntManyProf, "C", 30, "Des", "F", null, List.of(" Café ", "CAFÉ", "Music", "Photography", "Chess", "Books", "Films")),
                tieLow, new CandidateProfile(tieLow, "D", 31, "Doc", "M", null, List.of("Cycling")),
                tieHigh, new CandidateProfile(tieHigh, "E", 32, "Arc", "F", null, List.of()));

        var output = ranking.rank(
                candidates,
                profiles,
                List.of(TravelIntention.AIRPORT_COFFEE, TravelIntention.CASUAL_CONVERSATION, TravelIntention.AIRPORT_COFFEE),
                List.of("café", "  music ", "Photography", "PHOTOGRAPHY", "Chess", "Books", "Films", "  "));

        // 2 intentions/0 interests > 1 intention/0 interests > 0 intentions/6 interests > 0/0 tieLow > 0/0 tieHigh
        assertThat(output.ranked())
                .extracting(r -> r.membership().userId())
                .containsExactly(twoIntZeroProf, oneIntZeroProf, zeroIntManyProf, tieLow, tieHigh);

        assertThat(output.ranked())
                .extracting(TravellerRankingService.RankedCandidate::sharedIntentionCount)
                .containsExactly(2, 1, 0, 0, 0);
        assertThat(output.ranked())
                .extracting(TravellerRankingService.RankedCandidate::sharedInterestCount)
                .containsExactly(0, 0, 6, 0, 0);

        assertThat(output.ranked().get(0).sharedIntentions())
                .containsExactly(TravelIntention.AIRPORT_COFFEE, TravelIntention.CASUAL_CONVERSATION);
        assertThat(output.ranked().get(2).sharedInterests())
                .containsExactly("Café", "Music", "Photography", "Chess", "Books", "Films");
        assertThat(output.ranked().get(3).sharedIntentions()).isEmpty();
        assertThat(output.ranked().get(3).sharedInterests()).isEmpty();
    }

    @Test
    void handlesEmptyInputsWithoutExcludingCandidates() {
        UUID u1 = UUID.fromString("00000000-0000-0000-0000-000000000001");
        var candidates = List.of(new CandidateMembership(u1, 1L, List.of(TravelIntention.SHARE_A_RIDE), VerificationStatus.DOCUMENT_MATCHED));
        var profiles = Map.of(u1, new CandidateProfile(u1, "A", 25, "Dev", "M", null, List.of("Travel")));

        var output = ranking.rank(candidates, profiles, List.of(), List.of());
        assertThat(output.ranked()).hasSize(1);
        assertThat(output.ranked().getFirst().sharedIntentionCount()).isZero();
        assertThat(output.ranked().getFirst().sharedInterestCount()).isZero();
        assertThat(output.ranked().getFirst().sharedIntentions()).isEmpty();
        assertThat(output.ranked().getFirst().sharedInterests()).isEmpty();
    }
}
