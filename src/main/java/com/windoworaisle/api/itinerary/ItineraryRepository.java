package com.windoworaisle.api.itinerary;

import java.util.*;
import java.time.Instant;
import org.springframework.data.jpa.repository.*;
import org.springframework.data.repository.Repository;

public interface ItineraryRepository extends Repository<Itinerary,UUID> {
    @Modifying
    @Query(value="""
        INSERT INTO itineraries(id,user_id,origin_airport,destination_airport,departure_at,airline_code,flight_number,discoverable)
        VALUES (:id,:user,:origin,:destination,:departure,:airline,:flight,true) ON CONFLICT DO NOTHING
        """,nativeQuery=true)
    void insert(UUID id, UUID user, String origin, String destination, Instant departure, String airline, String flight);

    @Query(value="""
        SELECT id FROM itineraries WHERE user_id=:user AND origin_airport=:origin AND destination_airport=:destination
        AND departure_at=:departure AND airline_code=:airline AND flight_key=:flightKey
        """,nativeQuery=true)
    UUID findTrip(UUID user,String origin,String destination,Instant departure,String airline,String flightKey);

    @Query(value="""
        SELECT p.id FROM user_profiles p WHERE p.id<>:user AND p.subject IS NOT NULL AND p.age IS NOT NULL
        AND p.name ~ '[^[:space:]]' AND p.gender ~ '[^[:space:]]' AND p.profession ~ '[^[:space:]]'
        AND EXISTS (SELECT 1 FROM user_profile_interests x WHERE x.profile_id=p.id)
        AND EXISTS (SELECT 1 FROM itineraries i WHERE i.user_id=p.id AND i.discoverable
            AND i.origin_airport=:origin AND i.destination_airport=:destination AND i.airline_code=:airline
            AND i.departure_at=:departure AND i.departure_at>now()
            AND (:flightKey='' OR i.flight_key='' OR i.flight_key=:flightKey))
        ORDER BY p.created_at,p.id LIMIT :limit OFFSET :offset
        """,nativeQuery=true)
    List<UUID> matches(UUID user,String origin,String destination,Instant departure,String airline,String flightKey,int limit,long offset);
}
