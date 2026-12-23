package com.windoworaisle.api.airport;

public record AirportDto(Long id, String iataCode, String name, String city, String countryCode) {
    static AirportDto from(Airport airport) {
        return new AirportDto(
                airport.getId(),
                airport.getIataCode(),
                airport.getName(),
                airport.getCity(),
                airport.getCountryCode());
    }
}
