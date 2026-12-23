package com.windoworaisle.api.airport;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;

@Entity
@Table(name = "airports")
public class Airport {
    @Id
    private Long id;

    @Column(name = "iata_code", nullable = false, unique = true, length = 3)
    private String iataCode;

    @Column(name = "icao_code", length = 4)
    private String icaoCode;

    @Column(nullable = false, length = 200)
    private String name;

    @Column(length = 150)
    private String city;

    @Column(name = "country_code", nullable = false, length = 2)
    private String countryCode;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected Airport() {
    }

    public Long getId() { return id; }
    public String getIataCode() { return iataCode; }
    public String getIcaoCode() { return icaoCode; }
    public String getName() { return name; }
    public String getCity() { return city; }
    public String getCountryCode() { return countryCode; }
    public Instant getUpdatedAt() { return updatedAt; }
}
