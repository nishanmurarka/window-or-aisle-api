package com.windoworaisle.api.itinerary;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface UserItineraryRepository extends JpaRepository<UserItinerary, Long> {
    record TravellerRow(
            UUID userId,
            String name,
            Integer age,
            String profession,
            String gender,
            String pictureUrl,
            VerificationStatus verificationStatus,
            boolean isVisible,
            String interest) {}

    @Query("""
            SELECT new com.windoworaisle.api.itinerary.UserItineraryRepository$TravellerRow(
                u.id, u.name, u.age, u.profession, u.gender, u.pictureUrl,
                i.verificationStatus, i.isVisible, interest)
            FROM FlightInstance f
            JOIN UserItinerary i ON i.flight = f
            JOIN i.user u
            LEFT JOIN u.interests interest
            WHERE f.flightNumber = :flightNumber
              AND f.departureDate = :departureDate
              AND f.originAirport = :originAirport
              AND f.destinationAirport = :destinationAirport
              AND i.itineraryStatus = com.windoworaisle.api.itinerary.ItineraryStatus.ACTIVE
              AND (
                  i.isVisible = true
                  OR i.verificationStatus IN (
                      com.windoworaisle.api.itinerary.VerificationStatus.DOCUMENT_MATCHED,
                      com.windoworaisle.api.itinerary.VerificationStatus.VERIFIED
                  )
              )
            ORDER BY u.id ASC, INDEX(interest) ASC
            """)
    List<TravellerRow> findFlightDiscoveryRows(
            @Param("flightNumber") String flightNumber,
            @Param("departureDate") LocalDate departureDate,
            @Param("originAirport") String originAirport,
            @Param("destinationAirport") String destinationAirport);
}
