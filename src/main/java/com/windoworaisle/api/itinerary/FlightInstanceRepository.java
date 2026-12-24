package com.windoworaisle.api.itinerary;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface FlightInstanceRepository extends JpaRepository<FlightInstance, Long> {
    Optional<FlightInstance> findByFlightNumberAndDepartureDateAndOriginAirportAndDestinationAirport(
            String flightNumber,
            LocalDate departureDate,
            String originAirport,
            String destinationAirport);

    List<FlightInstance> findByFlightNumberAndDepartureDateOrderByDepartureAtAscIdAsc(
            String flightNumber,
            LocalDate departureDate);

    List<FlightInstance> findByOriginAirportAndDestinationAirportAndDepartureDateOrderByDepartureAtAscIdAsc(
            String originAirport,
            String destinationAirport,
            LocalDate departureDate);
}
