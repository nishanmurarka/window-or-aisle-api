package com.windoworaisle.api.itinerary;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import java.time.Instant;
import java.time.LocalDate;

@Entity
@Table(
        name = "flight_instances",
        uniqueConstraints = @UniqueConstraint(
                name = "uq_flight_instance",
                columnNames = {"flight_number", "departure_date", "origin_airport", "destination_airport"}))
public class FlightInstance {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "flight_number", nullable = false, length = 20)
    private String flightNumber;

    @Column(name = "departure_date", nullable = false)
    private LocalDate departureDate;

    @Column(name = "origin_airport", nullable = false, length = 3)
    private String originAirport;

    @Column(name = "destination_airport", nullable = false, length = 3)
    private String destinationAirport;

    @Column(name = "departure_at")
    private Instant departureAt;

    @Column(name = "arrival_at")
    private Instant arrivalAt;

    @Column(name = "discovery_revision", nullable = false)
    private long discoveryRevision;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected FlightInstance() {
    }

    @PrePersist
    void onCreate() {
        Instant now = Instant.now();
        if (createdAt == null) {
            createdAt = now;
        }
        updatedAt = now;
    }

    @PreUpdate
    void onUpdate() {
        updatedAt = Instant.now();
    }

    public Long getId() { return id; }
    public String getFlightNumber() { return flightNumber; }
    public LocalDate getDepartureDate() { return departureDate; }
    public String getOriginAirport() { return originAirport; }
    public String getDestinationAirport() { return destinationAirport; }
    public Instant getDepartureAt() { return departureAt; }
    public Instant getArrivalAt() { return arrivalAt; }
    public long getDiscoveryRevision() { return discoveryRevision; }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getUpdatedAt() { return updatedAt; }
}
