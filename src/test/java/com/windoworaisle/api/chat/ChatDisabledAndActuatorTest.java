package com.windoworaisle.api.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.windoworaisle.api.DatabaseTest;
import com.windoworaisle.api.profile.entity.UserRole;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.TestPropertySource;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, useMainMethod = SpringBootTest.UseMainMethod.ALWAYS)
@TestPropertySource(properties = {
        "chat.enabled=false",
        "spring.datasource.url=${TEST_DB_URL}",
        "spring.datasource.username=${TEST_DB_USERNAME}",
        "spring.datasource.password=${TEST_DB_PASSWORD}",
        "FRONTEND_ORIGIN=http://localhost:5173",
        "API_ORIGIN=http://localhost:8080",
        "JWT_KEY_ID=test",
        "spring.security.oauth2.client.registration.google.client-id=test-client",
        "spring.security.oauth2.client.registration.google.client-secret=test-secret" })
class ChatDisabledAndActuatorTest extends DatabaseTest {
    @LocalServerPort
    int port;

    @Test
    void disabledChatFailsClosedWhilePhaseOneAndHealthRemainAvailable() throws Exception {
        UUID user = account();
        db.update("UPDATE user_profiles SET name='Test',age=29,profession='Engineer',gender='Other' WHERE id=?", user);
        db.update("INSERT INTO user_profile_interests VALUES (?,0,'Travel')", user);
        String bearer = "Bearer " + signer.issue(user);

        // Chat REST fails closed with 503 + Retry-After + no-store when chat.enabled=false.
        mvc.perform(get("/api/v1/conversations").header("Authorization", bearer))
                .andExpect(status().isServiceUnavailable())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(header().string("Retry-After", "5"))
                .andExpect(jsonPath("$.code").value("CHAT_UNAVAILABLE"));

        mvc.perform(post("/api/v1/conversations").header("Authorization", bearer)
                        .contentType("application/json")
                        .content("{\"flightId\":\"1\",\"recipientUserId\":\"" + UUID.randomUUID()
                                + "\",\"clientMessageId\":\"" + UUID.randomUUID() + "\",\"text\":\"Hi\"}"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("CHAT_UNAVAILABLE"));

        // WebSocket upgrade returns 503 when disabled.
        try (var socket = new java.net.Socket("127.0.0.1", port)) {
            socket.setSoTimeout(5000);
            String req = "GET /api/v1/ws HTTP/1.1\r\n"
                    + "Host: 127.0.0.1:" + port + "\r\n"
                    + "Origin: http://localhost:5173\r\n"
                    + "Connection: Upgrade\r\n"
                    + "Upgrade: websocket\r\n"
                    + "Sec-WebSocket-Version: 13\r\n"
                    + "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n\r\n";
            socket.getOutputStream().write(req.getBytes(java.nio.charset.StandardCharsets.ISO_8859_1));
            socket.getOutputStream().flush();
            String statusLine = new java.io.BufferedReader(
                    new java.io.InputStreamReader(socket.getInputStream(), java.nio.charset.StandardCharsets.ISO_8859_1))
                    .readLine();
            assertThat(statusLine).contains(" 503");
        }

        // Phase 1 endpoints continue operating normally.
        mvc.perform(get("/api/v1/airports")).andExpect(status().isOk());
        mvc.perform(get("/api/v1/itineraries").header("Authorization", bearer)).andExpect(status().isOk());
    }

    @Test
    void actuatorProbesArePublicWithoutDetailsAndMetricsRequireAdmin() throws Exception {
        UUID freeUser = account();
        UUID adminUser = account();
        String freeToken = "Bearer " + signer.issue(freeUser, UserRole.USER_FREE);
        String adminToken = "Bearer " + signer.issue(adminUser, UserRole.ADMIN);

        for (String path : new String[] { "/actuator/health", "/actuator/health/liveness", "/actuator/health/readiness" }) {
            mvc.perform(get(path))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").value("UP"))
                    .andExpect(jsonPath("$.components").doesNotExist());
        }

        mvc.perform(get("/actuator/metrics")).andExpect(status().isUnauthorized());
        mvc.perform(get("/actuator/metrics").header("Authorization", freeToken)).andExpect(status().isForbidden());
        mvc.perform(get("/actuator/metrics").header("Authorization", adminToken)).andExpect(status().isOk())
                .andExpect(jsonPath("$.names").isArray());
        mvc.perform(get("/actuator/metrics/chat.messages.written").header("Authorization", adminToken))
                .andExpect(status().isOk());

        // Non-exposed Actuator endpoints are denied even for ADMIN.
        mvc.perform(get("/actuator/env").header("Authorization", adminToken)).andExpect(status().isForbidden());
        mvc.perform(get("/actuator/beans").header("Authorization", adminToken)).andExpect(status().isForbidden());
    }
}
