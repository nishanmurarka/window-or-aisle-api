package com.windoworaisle.api.itinerary;

import java.util.List;
import java.util.UUID;

public record TravellerDiscoveryResponse(
        List<TravellerSummary> travellers,
        int limit,
        boolean hasNext,
        UUID nextCursor) {}
