package com.windoworaisle.api.itinerary;

import java.util.Collection;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.List;

public enum TravelIntention {
    AIRPORT_COFFEE,
    SHARE_A_RIDE,
    CASUAL_CONVERSATION,
    PROFESSIONAL_NETWORKING,
    EXPLORE_DESTINATION,
    JUST_BROWSING;

    public static List<TravelIntention> canonicalize(Collection<TravelIntention> intentions) {
        if (intentions == null || intentions.isEmpty()) {
            return List.of();
        }
        EnumSet<TravelIntention> unique = EnumSet.noneOf(TravelIntention.class);
        unique.addAll(intentions);
        return unique.stream()
                .sorted(Comparator.comparingInt(Enum::ordinal))
                .toList();
    }
}
