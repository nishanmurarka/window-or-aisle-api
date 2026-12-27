package com.windoworaisle.api.itinerary;

import com.google.zxing.BarcodeFormat;
import com.windoworaisle.api.DatabaseTest;
import com.windoworaisle.api.profile.dto.CreateProfileRequest;
import com.windoworaisle.api.profile.service.UserProfileService;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockMultipartFile;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class TicketVerificationIntegrationTest extends DatabaseTest {
    private static final String FAKE_NAME = "COMPLETELY/DIFFERENT";
    private static final String FAKE_PNR = "PNR777";
    private static final LocalDate FLIGHT_DATE = LocalDate.of(2027, 12, 25); // day 359
    private static final String MATCHING_BCBP = BcbpParserTest.buildBcbp(
            1, FAKE_NAME, FAKE_PNR, "BLR", "CCU", "6E", "0643", "359", "    ", "     ", "");

    @Autowired
    private UserProfileService profiles;

    @Autowired
    private TicketVerificationService verification;

    @Autowired
    private TravellerDiscoveryService discovery;

    @BeforeEach
    void resetState() {
        db.update("DELETE FROM user_itinerary");
        db.update("DELETE FROM flight_instances");
        discovery.clearCache();
        verification.clearRateLimits();
    }

    private UUID completeUser(String name) {
        UUID id = account();
        profiles.update(id, new CreateProfileRequest(name, 28, "Private", "Engineer", List.of("Travel")));
        return id;
    }

    private MockMultipartFile qrFile(String bcbp) throws Exception {
        byte[] png = TicketBarcodeScannerTest.encodeImage(BarcodeFormat.QR_CODE, bcbp, "png", 280, 280);
        return new MockMultipartFile("file", "boarding-pass.png", "image/png", png);
    }

    private MockMultipartFile blankPng() throws Exception {
        BufferedImage blank = new BufferedImage(200, 200, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = blank.createGraphics();
        g.setColor(Color.WHITE);
        g.fillRect(0, 0, 200, 200);
        g.dispose();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(blank, "png", out);
        return new MockMultipartFile("file", "blank.png", "image/png", out.toByteArray());
    }

    @Test
    void matchesIgnoringPassengerNamePromotesUnverifiedAndNeverDowngrades() throws Exception {
        UUID user = completeUser("Real Account Name");
        UUID viewer = completeUser("Viewer User");

        // Legacy POST /api/v1/itineraries forces hidden UNVERIFIED even when client asks for isVisible=true.
        var initial = mvc.perform(post("/api/v1/itineraries")
                        .header("Authorization", "Bearer " + signer.issue(user))
                        .contentType("application/json")
                        .content("""
                                {"flightNumber":"6E643","departureDate":"2027-12-25","originAirport":"BLR","destinationAirport":"CCU","isVisible":true,"verificationStatus":"DOCUMENT_MATCHED"}
                                """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.verificationStatus").value("UNVERIFIED"))
                .andExpect(jsonPath("$.verificationMethod").isEmpty())
                .andExpect(jsonPath("$.isVisible").value(false))
                .andExpect(jsonPath("$.discoveryOpen").value(true))
                .andExpect(jsonPath("$.intentions").isEmpty())
                .andReturn();
        long itineraryId = json.readTree(initial.getResponse().getContentAsString()).get("id").asLong();

        // Discovery must NOT expose hidden UNVERIFIED itinerary.
        mvc.perform(get("/api/v1/travellers")
                        .header("Authorization", "Bearer " + signer.issue(viewer))
                        .param("flightNumber", "6E643")
                        .param("departureDate", "2027-12-25")
                        .param("originAirport", "BLR")
                        .param("destinationAirport", "CCU"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.viewerAccess").value("PREVIEW"))
                .andExpect(jsonPath("$.totalVisibleTravellers").value(0))
                .andExpect(jsonPath("$.travellers").isEmpty());

        // Matching upload with completely different name & leading-zero BCBP flight number promotes the existing row.
        var matchedRes = mvc.perform(multipart("/api/v1/itineraries/verify")
                        .file(qrFile(MATCHING_BCBP))
                        .param("flightNumber", "6E643")
                        .param("originAirport", "blr")
                        .param("destinationAirport", "ccu")
                        .param("departureDate", "2027-12-25")
                        .param("isVisible", "true")
                        .header("Authorization", "Bearer " + signer.issue(user)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.itineraryId").value(itineraryId))
                .andExpect(jsonPath("$.verificationStatus").value("DOCUMENT_MATCHED"))
                .andExpect(jsonPath("$.verificationMethod").value("BARCODE"))
                .andExpect(jsonPath("$.verificationOutcome").value("DOCUMENT_MATCHED"))
                .andExpect(jsonPath("$.isVisible").value(true))
                .andExpect(jsonPath("$.verifiedAt").isNotEmpty())
                .andExpect(jsonPath("$.alreadyRegistered").value(true))
                .andExpect(jsonPath("$.mismatchedFields").isEmpty())
                .andExpect(jsonPath("$.discoveryOpen").value(true))
                .andExpect(jsonPath("$.visibleTravellerCount").value(0))
                .andReturn();
        assertThat(matchedRes.getResponse().getContentAsString())
                .doesNotContain(FAKE_NAME, FAKE_PNR, MATCHING_BCBP);

        // Unverified viewer (no itinerary on this flight) sees anonymous aggregate count only.
        mvc.perform(get("/api/v1/travellers")
                        .header("Authorization", "Bearer " + signer.issue(viewer))
                        .param("flightNumber", "6E643")
                        .param("departureDate", "2027-12-25")
                        .param("originAirport", "BLR")
                        .param("destinationAirport", "CCU"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.viewerAccess").value("PREVIEW"))
                .andExpect(jsonPath("$.discoveryOpen").value(true))
                .andExpect(jsonPath("$.totalVisibleTravellers").value(1))
                .andExpect(jsonPath("$.travellers").isEmpty())
                .andExpect(jsonPath("$.hasNext").value(false))
                .andExpect(jsonPath("$.nextCursor").isEmpty());

        // Once viewer verifies their own boarding pass on the same flight (even hidden), full details unlock.
        mvc.perform(multipart("/api/v1/itineraries/verify")
                        .file(qrFile(MATCHING_BCBP))
                        .param("flightNumber", "6E643")
                        .param("originAirport", "BLR")
                        .param("destinationAirport", "CCU")
                        .param("departureDate", "2027-12-25")
                        .header("Authorization", "Bearer " + signer.issue(viewer)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.verificationStatus").value("DOCUMENT_MATCHED"))
                .andExpect(jsonPath("$.isVisible").value(false));

        mvc.perform(get("/api/v1/travellers")
                        .header("Authorization", "Bearer " + signer.issue(viewer))
                        .param("flightNumber", "6E643")
                        .param("departureDate", "2027-12-25")
                        .param("originAirport", "BLR")
                        .param("destinationAirport", "CCU"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.viewerAccess").value("FULL"))
                .andExpect(jsonPath("$.totalVisibleTravellers").value(1))
                .andExpect(jsonPath("$.travellers.length()").value(1))
                .andExpect(jsonPath("$.travellers[0].userId").value(user.toString()))
                .andExpect(jsonPath("$.travellers[0].verificationStatus").value("DOCUMENT_MATCHED"));

        // Subsequent failed upload must NOT downgrade existing DOCUMENT_MATCHED status or visibility.
        String wrongFlight = BcbpParserTest.buildBcbp(
                1, FAKE_NAME, FAKE_PNR, "BLR", "CCU", "AI", "0101", "359", "", "", "");
        mvc.perform(multipart("/api/v1/itineraries/verify")
                        .file(qrFile(wrongFlight))
                        .param("flightNumber", "6E643")
                        .param("originAirport", "BLR")
                        .param("destinationAirport", "CCU")
                        .param("departureDate", "2027-12-25")
                        .header("Authorization", "Bearer " + signer.issue(user)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.itineraryId").value(itineraryId))
                .andExpect(jsonPath("$.verificationStatus").value("DOCUMENT_MATCHED"))
                .andExpect(jsonPath("$.verificationMethod").value("BARCODE"))
                .andExpect(jsonPath("$.isVisible").value(true))
                .andExpect(jsonPath("$.verificationOutcome").value("REJECTED"))
                .andExpect(jsonPath("$.mismatchedFields[0]").value("flightNumber"));

        assertThat(db.queryForObject("SELECT count(*) FROM user_itinerary WHERE user_id=?", Integer.class, user))
                .isOne();
    }

    @Test
    void persistsUnverifiedOnRejectedAndInconclusiveAndHandlesCancelledAndConcurrency() throws Exception {
        UUID u1 = completeUser("RejectedUser");
        UUID u2 = completeUser("InconclusiveUser");
        UUID u3 = completeUser("ConcurrentUser");

        // Mismatch persists UNVERIFIED / hidden for the SELECTED flight (never the barcode's flight).
        String wrongAll = BcbpParserTest.buildBcbp(
                1, FAKE_NAME, FAKE_PNR, "DEL", "BOM", "AI", "0999", "010", "", "", "");
        mvc.perform(multipart("/api/v1/itineraries/verify")
                        .file(qrFile(wrongAll))
                        .param("flightNumber", "6E643")
                        .param("originAirport", "BLR")
                        .param("destinationAirport", "CCU")
                        .param("departureDate", "2027-12-25")
                        .param("isVisible", "true")
                        .header("Authorization", "Bearer " + signer.issue(u1)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.flightNumber").value("6E643"))
                .andExpect(jsonPath("$.verificationStatus").value("UNVERIFIED"))
                .andExpect(jsonPath("$.verificationMethod").isEmpty())
                .andExpect(jsonPath("$.isVisible").value(false))
                .andExpect(jsonPath("$.verificationOutcome").value("REJECTED"))
                .andExpect(jsonPath("$.mismatchedFields.length()").value(4));

        // Blank image (no barcode) persists UNVERIFIED with INCONCLUSIVE outcome.
        mvc.perform(multipart("/api/v1/itineraries/verify")
                        .file(blankPng())
                        .param("flightNumber", "6E643")
                        .param("originAirport", "BLR")
                        .param("destinationAirport", "CCU")
                        .param("departureDate", "2027-12-25")
                        .header("Authorization", "Bearer " + signer.issue(u2)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.verificationStatus").value("UNVERIFIED"))
                .andExpect(jsonPath("$.verificationOutcome").value("INCONCLUSIVE"))
                .andExpect(jsonPath("$.reasonCode").value("NO_BARCODE_FOUND"));

        // Multi-leg M2 payload returns INCONCLUSIVE / UNVERIFIED.
        String multiLeg = BcbpParserTest.buildBcbp(
                2, FAKE_NAME, FAKE_PNR, "BLR", "CCU", "6E", "0643", "359", "", "", "");
        mvc.perform(multipart("/api/v1/itineraries/verify")
                        .file(qrFile(multiLeg))
                        .param("flightNumber", "6E643")
                        .param("originAirport", "BLR")
                        .param("destinationAirport", "CCU")
                        .param("departureDate", "2027-12-25")
                        .header("Authorization", "Bearer " + signer.issue(completeUser("MultiLegUser"))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.verificationStatus").value("UNVERIFIED"))
                .andExpect(jsonPath("$.verificationOutcome").value("INCONCLUSIVE"))
                .andExpect(jsonPath("$.reasonCode").value("UNSUPPORTED_MULTI_LEG"));

        // Multiple conflicting barcodes on the same image return INCONCLUSIVE.
        BufferedImage pass1 = TicketBarcodeScannerTest.renderBarcode(BarcodeFormat.QR_CODE, MATCHING_BCBP, 240, 240);
        BufferedImage pass2 = TicketBarcodeScannerTest.renderBarcode(BarcodeFormat.QR_CODE, wrongAll, 240, 240);
        BufferedImage combined = new BufferedImage(620, 300, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = combined.createGraphics();
        g.setColor(Color.WHITE);
        g.fillRect(0, 0, 620, 300);
        g.drawImage(pass1, 20, 30, null);
        g.drawImage(pass2, 340, 30, null);
        g.dispose();
        ByteArrayOutputStream comboOut = new ByteArrayOutputStream();
        ImageIO.write(combined, "png", comboOut);
        mvc.perform(multipart("/api/v1/itineraries/verify")
                        .file(new MockMultipartFile("file", "two.png", "image/png", comboOut.toByteArray()))
                        .param("flightNumber", "6E643")
                        .param("originAirport", "BLR")
                        .param("destinationAirport", "CCU")
                        .param("departureDate", "2027-12-25")
                        .header("Authorization", "Bearer " + signer.issue(completeUser("ConflictUser"))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.verificationStatus").value("UNVERIFIED"))
                .andExpect(jsonPath("$.verificationOutcome").value("INCONCLUSIVE"))
                .andExpect(jsonPath("$.reasonCode").value("MULTIPLE_CONFLICTING_BARCODES"));

        // Cancelled row returns 409 and is NOT reactivated.
        db.update("UPDATE user_itinerary SET itinerary_status='CANCELLED' WHERE user_id=?", u1);
        mvc.perform(multipart("/api/v1/itineraries/verify")
                        .file(qrFile(MATCHING_BCBP))
                        .param("flightNumber", "6E643")
                        .param("originAirport", "BLR")
                        .param("destinationAirport", "CCU")
                        .param("departureDate", "2027-12-25")
                        .header("Authorization", "Bearer " + signer.issue(u1)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("ITINERARY_CANCELLED"));

        // Concurrent matched + unmatched uploads for same user/flight produce 1 row promoted to DOCUMENT_MATCHED.
        byte[] matchPng = TicketBarcodeScannerTest.encodeImage(BarcodeFormat.QR_CODE, MATCHING_BCBP, "png", 260, 260);
        byte[] failPng = TicketBarcodeScannerTest.encodeImage(BarcodeFormat.QR_CODE, wrongAll, "png", 260, 260);
        try (var pool = Executors.newFixedThreadPool(4)) {
            List<Future<TicketVerificationService.VerificationResult>> futures = List.of(
                    pool.submit(() -> verification.verifyAndRegister(
                            u3, new MockMultipartFile("file", "f.png", "image/png", failPng),
                            "6E643", "BLR", "CCU", FLIGHT_DATE, false)),
                    pool.submit(() -> verification.verifyAndRegister(
                            u3, new MockMultipartFile("file", "m.png", "image/png", matchPng),
                            "6E643", "BLR", "CCU", FLIGHT_DATE, false)),
                    pool.submit(() -> verification.verifyAndRegister(
                            u3, new MockMultipartFile("file", "f2.png", "image/png", failPng),
                            "6E643", "BLR", "CCU", FLIGHT_DATE, false)),
                    pool.submit(() -> verification.verifyAndRegister(
                            u3, new MockMultipartFile("file", "m2.png", "image/png", matchPng),
                            "6E643", "BLR", "CCU", FLIGHT_DATE, false)));
            for (var f : futures) {
                f.get();
            }
        }
        assertThat(db.queryForObject("SELECT count(*) FROM user_itinerary WHERE user_id=?", Integer.class, u3))
                .isOne();
        assertThat(db.queryForObject("SELECT verification_status FROM user_itinerary WHERE user_id=?", String.class, u3))
                .isEqualTo("DOCUMENT_MATCHED");
        assertThat(db.queryForObject("SELECT count(*) FROM flight_instances WHERE flight_number='6E643'", Integer.class))
                .isOne();
    }

    @Test
    void rejectsUnauthorizedIncompleteUnsupportedAndRateLimitedUploadsWithoutWrites() throws Exception {
        UUID incomplete = account();
        UUID complete = completeUser("LimitedUser");

        mvc.perform(multipart("/api/v1/itineraries/verify")
                        .file(qrFile(MATCHING_BCBP))
                        .param("flightNumber", "6E643")
                        .param("originAirport", "BLR")
                        .param("destinationAirport", "CCU")
                        .param("departureDate", "2027-12-25"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("AUTHENTICATION_REQUIRED"));

        mvc.perform(multipart("/api/v1/itineraries/verify")
                        .file(qrFile(MATCHING_BCBP))
                        .param("flightNumber", "6E643")
                        .param("originAirport", "BLR")
                        .param("destinationAirport", "CCU")
                        .param("departureDate", "2027-12-25")
                        .header("Authorization", "Bearer " + signer.issue(incomplete)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("PROFILE_INCOMPLETE"));

        // Spoofed file type -> 415.
        mvc.perform(multipart("/api/v1/itineraries/verify")
                        .file(new MockMultipartFile("file", "bad.pdf", "application/pdf", "not-a-pdf".getBytes(StandardCharsets.UTF_8)))
                        .param("flightNumber", "6E643")
                        .param("originAirport", "BLR")
                        .param("destinationAirport", "CCU")
                        .param("departureDate", "2027-12-25")
                        .header("Authorization", "Bearer " + signer.issue(complete)))
                .andExpect(status().isUnsupportedMediaType())
                .andExpect(jsonPath("$.code").value("UNSUPPORTED_FILE_TYPE"));

        // Oversized upload -> 413.
        mvc.perform(multipart("/api/v1/itineraries/verify")
                        .file(new MockMultipartFile("file", "big.png", "image/png", new byte[5 * 1024 * 1024 + 5]))
                        .param("flightNumber", "6E643")
                        .param("originAirport", "BLR")
                        .param("destinationAirport", "CCU")
                        .param("departureDate", "2027-12-25")
                        .header("Authorization", "Bearer " + signer.issue(complete)))
                .andExpect(status().isPayloadTooLarge())
                .andExpect(jsonPath("$.code").value("FILE_TOO_LARGE"));

        // Invalid flight field -> 400.
        mvc.perform(multipart("/api/v1/itineraries/verify")
                        .file(qrFile(MATCHING_BCBP))
                        .param("flightNumber", "INVALID")
                        .param("originAirport", "BLR")
                        .param("destinationAirport", "CCU")
                        .param("departureDate", "2027-12-25")
                        .header("Authorization", "Bearer " + signer.issue(complete)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));

        // No writes occurred from any rejected request above.
        assertThat(db.queryForObject("SELECT count(*) FROM flight_instances", Integer.class)).isZero();
        assertThat(db.queryForObject("SELECT count(*) FROM user_itinerary", Integer.class)).isZero();

        // Rate limit enforced on the 11th request per minute for the same user -> 429.
        verification.clearRateLimits();
        byte[] badBytes = "not-a-pdf".getBytes(StandardCharsets.UTF_8);
        for (int i = 0; i < 10; i++) {
            mvc.perform(multipart("/api/v1/itineraries/verify")
                            .file(new MockMultipartFile("file", "bad.pdf", "application/pdf", badBytes))
                            .param("flightNumber", "6E643")
                            .param("originAirport", "BLR")
                            .param("destinationAirport", "CCU")
                            .param("departureDate", "2027-12-25")
                            .header("Authorization", "Bearer " + signer.issue(complete)))
                    .andExpect(status().isUnsupportedMediaType());
        }
        mvc.perform(multipart("/api/v1/itineraries/verify")
                        .file(new MockMultipartFile("file", "bad.pdf", "application/pdf", badBytes))
                        .param("flightNumber", "6E643")
                        .param("originAirport", "BLR")
                        .param("destinationAirport", "CCU")
                        .param("departureDate", "2027-12-25")
                        .header("Authorization", "Bearer " + signer.issue(complete)))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.code").value("RATE_LIMITED"));
    }
}
