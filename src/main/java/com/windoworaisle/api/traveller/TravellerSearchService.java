package com.windoworaisle.api.traveller;

import com.windoworaisle.api.itinerary.ItineraryRepository;
import com.windoworaisle.api.profile.service.UserProfileService;
import com.windoworaisle.api.profile.repository.UserProfileRepository;
import com.windoworaisle.api.profile.entity.UserProfile;
import com.windoworaisle.api.exception.ApiFailure;
import java.time.*;
import java.util.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class TravellerSearchService {
    public record Traveller(UUID userId,String name,String profession,List<String> interests) {
        static Traveller from(UserProfile p) { return new Traveller(p.getId(),p.getName(),p.getProfession(),List.copyOf(p.getInterests())); }
    }
    public record Result(UUID itineraryId,String matchType,List<Traveller> travellers,int page,int size,boolean hasNext) {}
    private final ItineraryRepository trips;
    private final UserProfileService users;
    private final UserProfileRepository profiles;
    public TravellerSearchService(ItineraryRepository trips,UserProfileService users,UserProfileRepository profiles) {
        this.trips=trips;
        this.users=users;
        this.profiles=profiles;
    }

    @Transactional
    public Result search(UUID user, SearchRequest req, int page, int size) {
        var current = users.current(user);
        if (!current.profileCompleted()) throw ApiFailure.incomplete(current.missingFields());
        if (page < 0 || size < 1 || size > 100) throw ApiFailure.invalid("Page must be nonnegative and size must be 1–100.");
        if (req.originAirport().equals(req.destinationAirport())) throw ApiFailure.invalid("Airports must be distinct.");
        String flight = req.flightNumber();
        if (flight != null && !(flight.startsWith(req.airlineCode()) && flight.substring(req.airlineCode().length()).matches("[0-9]{1,4}[A-Z]?")))
            throw ApiFailure.invalid("Flight number must start with the airline code followed by 1–4 digits and an optional letter.");
        var departure = req.departureAt().toInstant().truncatedTo(java.time.temporal.ChronoUnit.MICROS);
        if (!departure.isAfter(Instant.now())) throw ApiFailure.invalid("Departure must be in the future.");
        String key = flight == null ? "" : flight;
        trips.insert(UUID.randomUUID(),user,req.originAirport(),req.destinationAirport(),departure,req.airlineCode(),flight);
        var id = trips.findTrip(user,req.originAirport(),req.destinationAirport(),departure,req.airlineCode(),key);
        var matches = trips.matches(user,req.originAirport(),req.destinationAirport(),departure,req.airlineCode(),key,size+1,(long)page*size);
        var pageIds = matches.stream().limit(size).toList();
        var byId = new HashMap<UUID, UserProfile>();
        if (!pageIds.isEmpty()) {
            profiles.findAllWithInterestsByIdIn(pageIds).forEach(p -> byId.put(p.getId(), p));
        }
        var people = pageIds.stream().map(byId::get).filter(Objects::nonNull).map(Traveller::from).toList();
        return new Result(id,"POTENTIAL_SAME_FLIGHT",people,page,size,matches.size()>size);
    }
}
