package com.windoworaisle.api.traveller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.windoworaisle.api.airport.AirportDto;
import com.windoworaisle.api.airport.AirportService;
import com.windoworaisle.api.exception.ApiFailure;
import com.windoworaisle.api.itinerary.FlightInstance;
import com.windoworaisle.api.itinerary.FlightInstanceRepository;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Database-backed mock flight provider active only under the {@code uat} profile.
 * Reads flight records from the existing {@code flight_instances} table in the UAT database
 * (no hardcoded flight data) and returns payloads matching the frontend's
 * {@code FLIGHT_ROUTE_OPTIONS} and {@code FLIGHT_DETAILS} response contracts.
 */
@Service
@Profile("uat")
public class MockFlightProvider implements FlightProvider {
    private static final Logger log = LoggerFactory.getLogger(MockFlightProvider.class);
    private static final DateTimeFormatter HEADER_DATE_FORMAT =
            DateTimeFormatter.ofPattern("dd-MMM-yyyy", Locale.ENGLISH);
    private static final DateTimeFormatter TIME_24_FORMAT =
            DateTimeFormatter.ofPattern("HH:mm", Locale.ENGLISH);
    private static final DateTimeFormatter TIME_12_FORMAT =
            DateTimeFormatter.ofPattern("h:mm", Locale.ENGLISH);
    private static final DateTimeFormatter TIME_AMPM_FORMAT =
            DateTimeFormatter.ofPattern("h:mma", Locale.ENGLISH);
    private static final Pattern FLIGHT_PARTS =
            Pattern.compile("^([A-Z]{2}|[A-Z][0-9]|[0-9][A-Z]|[A-Z]{3})([0-9]{1,4}[A-Z]?)$");

    private final FlightInstanceRepository flights;
    private final AirportService airports;
    private final ObjectMapper objectMapper;

    public MockFlightProvider(
            FlightInstanceRepository flights,
            AirportService airports,
            ObjectMapper objectMapper) {
        this.flights = flights;
        this.airports = airports;
        this.objectMapper = objectMapper;
    }

    @Override
    @Transactional(readOnly = true)
    public LookupResult lookup(
            String airlineCode,
            String flightNumber,
            String originAirport,
            String destinationAirport,
            LocalDate departureDate) {
        if (departureDate == null) {
            throw ApiFailure.invalid("departureDate (YYYY-MM-DD) is required.");
        }
        String airline = FlightLookupService.normalize(airlineCode);
        String flight = FlightLookupService.normalize(flightNumber);
        String origin = FlightLookupService.normalize(originAirport);
        String destination = FlightLookupService.normalize(destinationAirport);

        if (airline != null && flight != null) {
            return lookupDetails(airline, flight, origin, destination, departureDate);
        }
        if (origin != null && destination != null) {
            return lookupRoute(origin, destination, departureDate);
        }
        throw ApiFailure.invalid(
                "Provide either airlineCode and flightNumber, or originAirport and destinationAirport.");
    }

    private LookupResult lookupDetails(
            String airline, String flight, String origin, String destination, LocalDate date) {
        if (!airline.matches("[A-Z0-9]{2,3}")) {
            throw ApiFailure.invalid("airlineCode must be 2–3 alphanumeric characters.");
        }
        String numberOnly = flight.startsWith(airline) ? flight.substring(airline.length()) : flight;
        if (!numberOnly.matches("[0-9]{1,4}[A-Z]?")) {
            throw ApiFailure.invalid(
                    "flightNumber must contain 1–4 digits (with optional letter), optionally prefixed by airlineCode.");
        }
        String fullFlightNumber = airline + numberOnly;
        List<FlightInstance> matches;
        if (origin != null && destination != null) {
            validateRoute(origin, destination);
            matches = flights.findByFlightNumberAndDepartureDateAndOriginAirportAndDestinationAirport(
                    fullFlightNumber, date, origin, destination)
                    .map(List::of)
                    .orElseGet(List::of);
        } else {
            matches = flights.findByFlightNumberAndDepartureDateOrderByDepartureAtAscIdAsc(fullFlightNumber, date);
        }
        log.info("UAT mock flight details lookup: flight={} date={} matches={}", fullFlightNumber, date, matches.size());
        if (matches.isEmpty()) {
            return new LookupResult("FLIGHT_DETAILS", objectMapper.createObjectNode());
        }
        return new LookupResult("FLIGHT_DETAILS", buildFlightDetails(matches.getFirst(), airline, numberOnly));
    }

    private LookupResult lookupRoute(String origin, String destination, LocalDate date) {
        validateRoute(origin, destination);
        List<FlightInstance> matches =
                flights.findByOriginAirportAndDestinationAirportAndDepartureDateOrderByDepartureAtAscIdAsc(
                        origin, destination, date);
        log.info("UAT mock flight route lookup: origin={} destination={} date={} matches={}",
                origin, destination, date, matches.size());
        return new LookupResult("FLIGHT_ROUTE_OPTIONS", buildRouteOptions(origin, destination, date, matches));
    }

    private ObjectNode buildRouteOptions(
            String originCode, String destinationCode, LocalDate date, List<FlightInstance> rows) {
        AirportDto originInfo = findAirport(originCode);
        AirportDto destInfo = findAirport(destinationCode);
        String originName = airportDisplayName(originInfo, originCode);
        String destName = airportDisplayName(destInfo, destinationCode);

        ObjectNode root = objectMapper.createObjectNode();
        ObjectNode header = root.putObject("header");
        header.put("date", date.format(HEADER_DATE_FORMAT));
        header.put("title", "(" + originCode + ") " + originName + " - (" + destinationCode + ") " + destName);
        header.set("departureAirport", airportNode(originCode, originInfo));
        header.set("arrivalAirport", airportNode(destinationCode, destInfo));

        ArrayNode array = root.putArray("flights");
        for (FlightInstance row : rows) {
            String[] parts = splitFlightNumber(row.getFlightNumber());
            String carrierCode = parts[0];
            String flightDigits = parts[1];
            Instant sortInstant = row.getDepartureAt() != null
                    ? row.getDepartureAt()
                    : row.getDepartureDate().atStartOfDay(ZoneOffset.UTC).toInstant();

            ObjectNode item = array.addObject();
            item.put("sortTime", sortInstant.toString());
            if (row.getDepartureAt() != null) {
                item.set("departureTime", routeTimeNode(row.getDepartureAt()));
            } else {
                item.putNull("departureTime");
            }
            if (row.getArrivalAt() != null) {
                item.set("arrivalTime", routeTimeNode(row.getArrivalAt()));
            } else {
                item.putNull("arrivalTime");
            }
            ObjectNode carrier = item.putObject("carrier");
            carrier.put("fs", carrierCode);
            carrier.put("name", carrierCode);
            carrier.put("flightNumber", flightDigits);
            item.putNull("operatedBy");
            item.put("url", "/flight-tracker/" + carrierCode + "/" + flightDigits
                    + "?year=" + row.getDepartureDate().getYear()
                    + "&month=" + row.getDepartureDate().getMonthValue()
                    + "&date=" + row.getDepartureDate().getDayOfMonth()
                    + "&flightId=" + row.getId());
            item.put("isCodeshare", false);
        }
        return root;
    }

    private ObjectNode buildFlightDetails(FlightInstance row, String carrierCode, String flightDigits) {
        AirportDto originInfo = findAirport(row.getOriginAirport());
        AirportDto destInfo = findAirport(row.getDestinationAirport());
        ObjectNode root = objectMapper.createObjectNode();
        root.put("flightId", row.getId());
        if (row.getDepartureAt() != null) {
            root.put("sortTime", row.getDepartureAt().toString());
        } else {
            root.putNull("sortTime");
        }

        ObjectNode schedule = root.putObject("schedule");
        if (row.getDepartureAt() != null) {
            schedule.put("scheduledDepartureUTC", row.getDepartureAt().toString());
        } else {
            schedule.putNull("scheduledDepartureUTC");
        }
        if (row.getArrivalAt() != null) {
            schedule.put("scheduledArrivalUTC", row.getArrivalAt().toString());
        } else {
            schedule.putNull("scheduledArrivalUTC");
        }

        ObjectNode status = root.putObject("status");
        status.put("status", "Scheduled");
        status.put("statusDescription", "Scheduled");

        ObjectNode resultHeader = root.putObject("resultHeader");
        ObjectNode resultCarrier = resultHeader.putObject("carrier");
        resultCarrier.put("fs", carrierCode);
        resultCarrier.put("name", carrierCode);
        resultHeader.put("flightNumber", flightDigits);
        resultHeader.put("status", "Scheduled");
        resultHeader.put("statusDescription", "Scheduled");
        resultHeader.put("departureAirportFS", row.getOriginAirport());
        resultHeader.put("arrivalAirportFS", row.getDestinationAirport());

        ObjectNode ticketHeader = root.putObject("ticketHeader");
        ObjectNode ticketCarrier = ticketHeader.putObject("carrier");
        ticketCarrier.put("fs", carrierCode);
        ticketCarrier.put("name", carrierCode);
        ticketHeader.put("flightNumber", flightDigits);

        root.putNull("operatedBy");

        ObjectNode departureNode = airportNode(row.getOriginAirport(), originInfo);
        departureNode.putNull("terminal");
        if (row.getDepartureAt() != null) {
            departureNode.set("times", detailsTimesNode(row.getDepartureAt()));
        }
        root.set("departureAirport", departureNode);

        ObjectNode arrivalNode = airportNode(row.getDestinationAirport(), destInfo);
        arrivalNode.putNull("terminal");
        if (row.getArrivalAt() != null) {
            arrivalNode.set("times", detailsTimesNode(row.getArrivalAt()));
        }
        root.set("arrivalAirport", arrivalNode);

        if (row.getDepartureAt() != null && row.getArrivalAt() != null) {
            Duration duration = Duration.between(row.getDepartureAt(), row.getArrivalAt());
            if (!duration.isNegative()) {
                long totalMinutes = duration.toMinutes();
                long hours = totalMinutes / 60;
                long minutes = totalMinutes % 60;
                ObjectNode additional = root.putObject("additionalFlightInfo");
                additional.put("flightDuration", hours + "h " + minutes + "m");
            }
        }
        return root;
    }

    private ObjectNode airportNode(String iataCode, AirportDto info) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("fs", iataCode);
        node.put("iata", iataCode);
        node.put("city", info != null && info.city() != null ? info.city() : iataCode);
        node.put("name", airportDisplayName(info, iataCode));
        return node;
    }

    private ObjectNode routeTimeNode(Instant instant) {
        ZonedDateTime utc = instant.atZone(ZoneOffset.UTC);
        ObjectNode time = objectMapper.createObjectNode();
        time.put("time24", utc.format(TIME_24_FORMAT));
        time.put("timeAMPM", utc.format(TIME_AMPM_FORMAT).toUpperCase(Locale.ROOT));
        return time;
    }

    private ObjectNode detailsTimesNode(Instant instant) {
        ZonedDateTime utc = instant.atZone(ZoneOffset.UTC);
        ObjectNode times = objectMapper.createObjectNode();
        ObjectNode scheduled = times.putObject("scheduled");
        scheduled.put("time", utc.format(TIME_12_FORMAT));
        scheduled.put("ampm", utc.getHour() < 12 ? "AM" : "PM");
        scheduled.put("time24", utc.format(TIME_24_FORMAT));
        scheduled.put("timezone", "UTC");
        return times;
    }

    private AirportDto findAirport(String iataCode) {
        for (AirportDto airport : airports.getDirectory().airports()) {
            if (iataCode.equals(airport.iataCode())) {
                return airport;
            }
        }
        return null;
    }

    private static String airportDisplayName(AirportDto info, String fallbackCode) {
        return info != null && info.name() != null && !info.name().isBlank() ? info.name() : fallbackCode;
    }

    private static void validateRoute(String origin, String destination) {
        if (!origin.matches("[A-Z]{3}") || !destination.matches("[A-Z]{3}")) {
            throw ApiFailure.invalid("originAirport and destinationAirport must be 3-letter IATA codes.");
        }
        if (origin.equals(destination)) {
            throw ApiFailure.invalid("Airports must be distinct.");
        }
    }

    private static String[] splitFlightNumber(String flightNumber) {
        var matcher = FLIGHT_PARTS.matcher(flightNumber);
        if (matcher.matches()) {
            return new String[] {matcher.group(1), matcher.group(2)};
        }
        return new String[] {"", flightNumber};
    }
}
