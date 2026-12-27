package com.windoworaisle.api.itinerary;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

public record TravellerDiscoveryResponse(
        List<? extends TravellerView> travellers,
        int limit,
        boolean hasNext,
        UUID nextCursor,
        boolean discoveryOpen,
        Instant discoveryClosesAt,
        DiscoveryCutoffBasis discoveryCutoffBasis,
        ViewerAccess viewerAccess,
        int totalVisibleTravellers) {}
