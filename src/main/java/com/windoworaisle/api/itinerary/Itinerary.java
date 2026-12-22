package com.windoworaisle.api.itinerary;

import jakarta.persistence.*;
import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name="itineraries")
public class Itinerary {
    @Id private UUID id;
    private UUID userId;
    private String originAirport;
    private String destinationAirport;
    private Instant departureAt;
    private String airlineCode;
    private String flightNumber;
    private boolean discoverable;
    private Instant createdAt;
    protected Itinerary() {}
}
