package com.windoworaisle.api.itinerary;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Service;

/**
 * Pure synchronous relevance ranking service (no DB, network, or async execution).
 * Scores eligible candidates deterministically by shared trip intentions and shared profile interests.
 * Ties break by canonical unsigned UUID string order to match PostgreSQL UUID sorting.
 */
@Service
public class TravellerRankingService {
    public static final int INTENTION_WEIGHT = 10;
    public static final int INTEREST_WEIGHT = 2;

    public record CandidateMembership(
            UUID userId,
            Long itineraryId,
            List<TravelIntention> intentions,
            VerificationStatus verificationStatus) {}

    public record CandidateProfile(
            UUID userId,
            String name,
            Integer age,
            String profession,
            String gender,
            String pictureUrl,
            List<String> interests) {}

    public record RankedCandidate(
            CandidateMembership membership,
            CandidateProfile profile,
            List<TravelIntention> sharedIntentions,
            List<String> sharedInterests,
            int score) {}

    public record RankingOutput(
            List<RankedCandidate> ranked,
            long scoringNanos,
            long sortingNanos) {}

    private static final Comparator<RankedCandidate> RANK_ORDER =
            Comparator.comparingInt(RankedCandidate::score).reversed()
                    .thenComparing(candidate -> candidate.membership().userId().toString());

    public RankingOutput rank(
            List<CandidateMembership> candidates,
            Map<UUID, CandidateProfile> profilesByUserId,
            Collection<TravelIntention> viewerIntentions,
            Collection<String> viewerInterests) {
        long scoreStart = System.nanoTime();
        EnumSet<TravelIntention> viewerIntentionSet = toIntentionSet(viewerIntentions);
        Set<String> viewerInterestKeys = toNormalizedInterestSet(viewerInterests);

        List<RankedCandidate> scored = new ArrayList<>(candidates.size());
        for (CandidateMembership candidate : candidates) {
            CandidateProfile profile = profilesByUserId.get(candidate.userId());
            if (profile == null) {
                continue;
            }
            List<TravelIntention> sharedIntentions = computeSharedIntentions(
                    candidate.intentions(), viewerIntentionSet);
            List<String> sharedInterests = computeSharedInterests(
                    profile.interests(), viewerInterestKeys);
            int score = sharedIntentions.size() * INTENTION_WEIGHT
                    + sharedInterests.size() * INTEREST_WEIGHT;
            scored.add(new RankedCandidate(candidate, profile, sharedIntentions, sharedInterests, score));
        }
        long sortStart = System.nanoTime();
        scored.sort(RANK_ORDER);
        long done = System.nanoTime();
        return new RankingOutput(List.copyOf(scored), sortStart - scoreStart, done - sortStart);
    }

    public List<TravelIntention> computeSharedIntentions(
            Collection<TravelIntention> candidateIntentions,
            Set<TravelIntention> viewerIntentionSet) {
        if (candidateIntentions == null || candidateIntentions.isEmpty() || viewerIntentionSet.isEmpty()) {
            return List.of();
        }
        EnumSet<TravelIntention> matches = EnumSet.noneOf(TravelIntention.class);
        for (TravelIntention intention : candidateIntentions) {
            if (intention != null && viewerIntentionSet.contains(intention)) {
                matches.add(intention);
            }
        }
        if (matches.isEmpty()) {
            return List.of();
        }
        return matches.stream()
                .sorted(Comparator.comparingInt(Enum::ordinal))
                .toList();
    }

    public List<String> computeSharedInterests(
            Collection<String> candidateInterests,
            Set<String> viewerInterestKeys) {
        if (candidateInterests == null || candidateInterests.isEmpty() || viewerInterestKeys.isEmpty()) {
            return List.of();
        }
        Set<String> seenKeys = new HashSet<>();
        List<String> matches = new ArrayList<>();
        for (String interest : candidateInterests) {
            String key = normalizeInterestKey(interest);
            if (key == null || !viewerInterestKeys.contains(key) || !seenKeys.add(key)) {
                continue;
            }
            matches.add(interest.strip());
        }
        return matches.isEmpty() ? List.of() : List.copyOf(matches);
    }

    public static EnumSet<TravelIntention> toIntentionSet(Collection<TravelIntention> intentions) {
        EnumSet<TravelIntention> set = EnumSet.noneOf(TravelIntention.class);
        if (intentions != null) {
            for (TravelIntention intention : intentions) {
                if (intention != null) {
                    set.add(intention);
                }
            }
        }
        return set;
    }

    public static Set<String> toNormalizedInterestSet(Collection<String> interests) {
        if (interests == null || interests.isEmpty()) {
            return Set.of();
        }
        Set<String> keys = new HashSet<>();
        for (String interest : interests) {
            String key = normalizeInterestKey(interest);
            if (key != null) {
                keys.add(key);
            }
        }
        return keys.isEmpty() ? Set.of() : Set.copyOf(keys);
    }

    /**
     * Normalizes profile interests identically to the PostgreSQL oversized-flight fallback:
     * trim surrounding whitespace and lowercase using {@link Locale#ROOT}.
     */
    public static String normalizeInterestKey(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.strip();
        if (trimmed.isEmpty()) {
            return null;
        }
        return trimmed.toLowerCase(Locale.ROOT);
    }

    public static TravellerSummary toSummary(RankedCandidate ranked) {
        CandidateProfile p = ranked.profile();
        CandidateMembership m = ranked.membership();
        return new TravellerSummary(
                p.userId(),
                p.name(),
                p.age(),
                p.profession(),
                p.gender(),
                p.pictureUrl(),
                m.verificationStatus(),
                p.interests(),
                m.intentions(),
                ranked.sharedIntentions(),
                ranked.sharedInterests());
    }
}
