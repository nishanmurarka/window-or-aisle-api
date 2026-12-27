package com.windoworaisle.api.itinerary;

import com.windoworaisle.api.profile.entity.UserProfile;
import jakarta.persistence.CollectionTable;
import jakarta.persistence.Column;
import jakarta.persistence.ElementCollection;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.Set;

@Entity
@Table(
        name = "user_itinerary",
        uniqueConstraints = @UniqueConstraint(
                name = "uq_user_flight",
                columnNames = {"user_id", "flight_id"}))
public class UserItinerary {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "user_id", nullable = false)
    private UserProfile user;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "flight_id", nullable = false)
    private FlightInstance flight;

    @Enumerated(EnumType.STRING)
    @Column(name = "verification_status", nullable = false, length = 20)
    private VerificationStatus verificationStatus = VerificationStatus.UNVERIFIED;

    @Enumerated(EnumType.STRING)
    @Column(name = "verification_method", length = 20)
    private VerificationMethod verificationMethod;

    @Enumerated(EnumType.STRING)
    @Column(name = "itinerary_status", nullable = false, length = 20)
    private ItineraryStatus itineraryStatus = ItineraryStatus.ACTIVE;

    @Column(name = "is_visible", nullable = false)
    private boolean isVisible;

    @ElementCollection(fetch = FetchType.LAZY)
    @CollectionTable(name = "user_itinerary_intentions", joinColumns = @JoinColumn(name = "itinerary_id"))
    @Enumerated(EnumType.STRING)
    @Column(name = "intention", nullable = false, length = 32)
    private Set<TravelIntention> intentions = new LinkedHashSet<>();

    @Column(name = "verified_at")
    private Instant verifiedAt;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected UserItinerary() {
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
    public UserProfile getUser() { return user; }
    public FlightInstance getFlight() { return flight; }
    public VerificationStatus getVerificationStatus() { return verificationStatus; }
    public VerificationMethod getVerificationMethod() { return verificationMethod; }
    public ItineraryStatus getItineraryStatus() { return itineraryStatus; }
    public boolean isVisible() { return isVisible; }
    public Set<TravelIntention> getIntentions() { return intentions; }
    public Instant getVerifiedAt() { return verifiedAt; }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getUpdatedAt() { return updatedAt; }
}
