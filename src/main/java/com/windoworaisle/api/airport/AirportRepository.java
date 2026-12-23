package com.windoworaisle.api.airport;

import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;

public interface AirportRepository extends JpaRepository<Airport, Long> {
    List<Airport> findAllByOrderByIataCodeAscIdAsc();
}
