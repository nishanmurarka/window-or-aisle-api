package com.windoworaisle.api.profile.controller;

import com.windoworaisle.api.profile.dto.*;
import com.windoworaisle.api.profile.service.UserProfileService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.ExampleObject;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import jakarta.validation.Valid;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

@RestController
@io.swagger.v3.oas.annotations.security.SecurityRequirement(name="applicationJwt")
@RequestMapping("/api/v1/users/me")
public class CurrentUserController {
    private static final Logger log = LoggerFactory.getLogger(CurrentUserController.class);
    private final UserProfileService profiles;
    public CurrentUserController(UserProfileService profiles) { this.profiles = profiles; }

    @GetMapping
    @Operation(summary = "Get current user and profile completion status",
            description = "Returns the authenticated user's ID, name, email, age, gender, profession, interests, role (ADMIN, USER_FREE, USER_SUBSCRIBED), derived profileCompleted flag, and missingFields. Does not require a completed profile.")
    @ApiResponse(responseCode = "200", description = "Current user details")
    @ApiResponse(responseCode = "401", description = "AUTHENTICATION_REQUIRED — missing or invalid bearer JWT")
    public CurrentUser current(@AuthenticationPrincipal Jwt jwt) {
        UUID userId = UUID.fromString(jwt.getSubject());
        log.info("Fetching current user {}", userId);
        return profiles.current(userId);
    }

    @PutMapping("/profile")
    @Operation(summary = "Create or update own passenger profile",
            description = "Updates the authenticated user's profile. All five fields (name, age, gender, profession, and at least one nonblank interest) are required for profileCompleted=true. Does not require an already complete profile.")
    @ApiResponse(responseCode = "200", description = "Profile updated")
    @ApiResponse(responseCode = "400", description = "VALIDATION_ERROR — invalid profile fields")
    @ApiResponse(responseCode = "401", description = "AUTHENTICATION_REQUIRED — missing or invalid bearer JWT")
    public ProfileResponse update(
            @AuthenticationPrincipal Jwt jwt,
            @Valid @RequestBody
            @io.swagger.v3.oas.annotations.parameters.RequestBody(content = @Content(
                    schema = @Schema(implementation = CreateProfileRequest.class),
                    examples = @ExampleObject(value = "{\"name\":\"Alex Sharma\",\"age\":25,\"gender\":\"Male\",\"profession\":\"Software Engineer\",\"interests\":[\"Travel\",\"Technology\",\"Music\"]}")))
            CreateProfileRequest request) {
        return profiles.update(UUID.fromString(jwt.getSubject()), request);
    }
}
