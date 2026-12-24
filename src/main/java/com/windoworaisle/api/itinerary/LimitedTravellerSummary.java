package com.windoworaisle.api.itinerary;

public record LimitedTravellerSummary(
        String name,
        Integer age,
        String profession) implements TravellerView {}
