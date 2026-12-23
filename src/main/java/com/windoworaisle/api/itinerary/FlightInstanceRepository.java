package com.windoworaisle.api.itinerary;

import java.time.LocalDate;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface FlightInstanceRepository extends JpaRepository<FlightInstance, Long> {
    Optional<FlightInstance> findByFlightNumberAndDepartureDateAndOriginAirportAndDestinationAirport(
            String flightNumber,
            LocalDate departureDate,
            String originAirport,
            String destinationAirport);
}
