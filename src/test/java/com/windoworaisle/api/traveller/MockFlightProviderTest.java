package com.windoworaisle.api.traveller;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.client.j2se.MatrixToImageWriter;
import com.google.zxing.qrcode.QRCodeWriter;
import com.windoworaisle.api.DatabaseTest;
import com.windoworaisle.api.profile.dto.CreateProfileRequest;
import com.windoworaisle.api.profile.service.UserProfileService;
import java.io.ByteArrayOutputStream;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.ActiveProfiles;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@ActiveProfiles("uat")
class MockFlightProviderTest extends DatabaseTest {
    @Autowired
    private FlightProvider flightProvider;

    @Autowired
    private UserProfileService profiles;

    @BeforeEach
    void resetFlights() {
        db.update("DELETE FROM user_itinerary");
        db.update("DELETE FROM flight_instances");
    }

    private static String sampleBcbp(String origin, String destination, String carrier, String number, String dayOfYear) {
        return "M1"
                + "SYNTHETIC/PASSENGER "
                + "E"
                + "PNR123 "
                + origin
                + destination
                + String.format("%-3s", carrier)
                + String.format("%-5s", number)
                + dayOfYear
                + "Y"
                + "012A"
                + "00001"
                + "1"
                + "00";
    }

    private static MockMultipartFile qrUpload(String payload) throws Exception {
        var matrix = new QRCodeWriter().encode(payload, BarcodeFormat.QR_CODE, 260, 260);
        var image = MatrixToImageWriter.toBufferedImage(matrix);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(image, "png", out);
        return new MockMultipartFile("file", "pass.png", "image/png", out.toByteArray());
    }

    @Test
    void activatesMockProviderUnderUatAndReturnsFrontendContractShapes() throws Exception {
        assertThat(flightProvider).isInstanceOf(MockFlightProvider.class);

        // No hardcoded flights when table is empty.
        mvc.perform(get("/api/v1/flights/search")
                        .param("originAirport", "BLR")
                        .param("destinationAirport", "CCU")
                        .param("departureDate", "2027-02-10"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.source").value("FLIGHT_ROUTE_OPTIONS"))
                .andExpect(jsonPath("$.data.mock").doesNotExist())
                .andExpect(jsonPath("$.data.header.date").value("10-Feb-2027"))
                .andExpect(jsonPath("$.data.header.departureAirport.iata").value("BLR"))
                .andExpect(jsonPath("$.data.header.arrivalAirport.iata").value("CCU"))
                .andExpect(jsonPath("$.data.flights").isEmpty());

        mvc.perform(get("/api/v1/flights/search")
                        .param("airlineCode", "6E")
                        .param("flightNumber", "3451")
                        .param("departureDate", "2027-02-10"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.source").value("FLIGHT_DETAILS"))
                .andExpect(jsonPath("$.data.mock").doesNotExist())
                .andExpect(jsonPath("$.data.resultHeader").doesNotExist());

        db.update("""
                INSERT INTO flight_instances (
                    flight_number, departure_date, origin_airport, destination_airport, departure_at, arrival_at
                ) VALUES
                    ('6E3451', '2027-02-10', 'BLR', 'CCU', '2027-02-10T06:05:00Z', '2027-02-10T08:40:00Z'),
                    ('AI502',  '2027-02-10', 'BLR', 'CCU', '2027-02-10T04:15:00Z', '2027-02-10T06:50:00Z'),
                    ('6E999',  '2027-02-11', 'BLR', 'CCU', '2027-02-11T09:00:00Z', '2027-02-11T11:30:00Z')
                """);

        // Route options match Format 1 (FLIGHT_ROUTE_OPTIONS), ordered by departure_at ascending.
        mvc.perform(get("/api/v1/flights/search")
                        .param("originAirport", "blr")
                        .param("destinationAirport", "ccu")
                        .param("departureDate", "2027-02-10"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.source").value("FLIGHT_ROUTE_OPTIONS"))
                .andExpect(jsonPath("$.data.mock").doesNotExist())
                .andExpect(jsonPath("$.data.flights.length()").value(2))
                .andExpect(jsonPath("$.data.flights[0].sortTime").value("2027-02-10T04:15:00Z"))
                .andExpect(jsonPath("$.data.flights[0].departureTime.time24").value("04:15"))
                .andExpect(jsonPath("$.data.flights[0].departureTime.timeAMPM").value("4:15AM"))
                .andExpect(jsonPath("$.data.flights[0].arrivalTime.time24").value("06:50"))
                .andExpect(jsonPath("$.data.flights[0].carrier.fs").value("AI"))
                .andExpect(jsonPath("$.data.flights[0].carrier.flightNumber").value("502"))
                .andExpect(jsonPath("$.data.flights[0].isCodeshare").value(false))
                .andExpect(jsonPath("$.data.flights[0].operatedBy").isEmpty())
                .andExpect(jsonPath("$.data.flights[1].carrier.fs").value("6E"))
                .andExpect(jsonPath("$.data.flights[1].carrier.flightNumber").value("3451"));

        // Flight details match Format 2 (FLIGHT_DETAILS), stripping matching carrier prefix.
        mvc.perform(get("/api/v1/flights/search")
                        .param("airlineCode", "6e")
                        .param("flightNumber", "6e3451")
                        .param("originAirport", "BLR")
                        .param("destinationAirport", "CCU")
                        .param("departureDate", "2027-02-10"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.source").value("FLIGHT_DETAILS"))
                .andExpect(jsonPath("$.data.mock").doesNotExist())
                .andExpect(jsonPath("$.data.flightId").isNumber())
                .andExpect(jsonPath("$.data.sortTime").value("2027-02-10T06:05:00Z"))
                .andExpect(jsonPath("$.data.schedule.scheduledDepartureUTC").value("2027-02-10T06:05:00Z"))
                .andExpect(jsonPath("$.data.schedule.scheduledArrivalUTC").value("2027-02-10T08:40:00Z"))
                .andExpect(jsonPath("$.data.resultHeader.carrier.fs").value("6E"))
                .andExpect(jsonPath("$.data.resultHeader.flightNumber").value("3451"))
                .andExpect(jsonPath("$.data.resultHeader.departureAirportFS").value("BLR"))
                .andExpect(jsonPath("$.data.resultHeader.arrivalAirportFS").value("CCU"))
                .andExpect(jsonPath("$.data.ticketHeader.carrier.fs").value("6E"))
                .andExpect(jsonPath("$.data.ticketHeader.flightNumber").value("3451"))
                .andExpect(jsonPath("$.data.departureAirport.iata").value("BLR"))
                .andExpect(jsonPath("$.data.departureAirport.times.scheduled.time24").value("06:05"))
                .andExpect(jsonPath("$.data.arrivalAirport.iata").value("CCU"))
                .andExpect(jsonPath("$.data.arrivalAirport.times.scheduled.time24").value("08:40"))
                .andExpect(jsonPath("$.data.additionalFlightInfo.flightDuration").value("2h 35m"));

        // Parameter validation still matches FlightLookupService.
        mvc.perform(get("/api/v1/flights/search")
                        .param("originAirport", "BLR")
                        .param("destinationAirport", "BLR")
                        .param("departureDate", "2027-02-10"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));
    }

    @Test
    void verificationRunsRealBarcodeScanAndRegistrationWithoutScheduleBlockingInUat() throws Exception {
        UUID user = account();
        profiles.update(user, new CreateProfileRequest("Uat Tester", 27, "Private", "Engineer", List.of("Travel")));
        LocalDate date = LocalDate.of(2027, 2, 10); // day 041
        String bcbp = sampleBcbp("BLR", "CCU", "6E", "3451", "041");

        // With validate-schedule=false, /verify does not require the flight to be pre-seeded in flight_instances;
        // real barcode scanning, BCBP parsing, and registration run normally.
        mvc.perform(multipart("/api/v1/itineraries/verify")
                        .file(qrUpload(bcbp))
                        .param("flightNumber", "6E3451")
                        .param("originAirport", "BLR")
                        .param("destinationAirport", "CCU")
                        .param("departureDate", date.toString())
                        .header("Authorization", "Bearer " + signer.issue(user)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.verificationStatus").value("DOCUMENT_MATCHED"))
                .andExpect(jsonPath("$.verificationMethod").value("BARCODE"))
                .andExpect(jsonPath("$.verificationOutcome").value("DOCUMENT_MATCHED"));
    }
}
