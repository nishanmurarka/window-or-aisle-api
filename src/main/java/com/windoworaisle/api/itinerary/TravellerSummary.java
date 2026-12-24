package com.windoworaisle.api.itinerary;

import java.util.List;
import java.util.UUID;

public record TravellerSummary(
        UUID userId,
        String name,
        Integer age,
        String profession,
        String gender,
        String pictureUrl,
        VerificationStatus verificationStatus,
        List<String> interests) implements TravellerView {}
