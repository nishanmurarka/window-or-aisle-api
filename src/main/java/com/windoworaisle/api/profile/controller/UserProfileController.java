package com.windoworaisle.api.profile.controller;

import com.windoworaisle.api.profile.dto.CreateProfileRequest;
import com.windoworaisle.api.profile.dto.ProfileResponse;
import com.windoworaisle.api.profile.service.UserProfileService;
import jakarta.validation.Valid;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.ExampleObject;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.parameters.RequestBody;
import java.net.URI;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@io.swagger.v3.oas.annotations.security.SecurityRequirement(name="applicationJwt")
@RequestMapping("/api/v1/profiles")
public class UserProfileController {
    private final UserProfileService service;

    public UserProfileController(UserProfileService service) {
        this.service = service;
    }

    @PostMapping
    @Operation(summary = "Create or update the authenticated passenger profile",
            description = "Legacy route preserved for compatibility; updates the profile of the authenticated bearer JWT subject. Prefer PUT /api/v1/users/me/profile.")
    @ApiResponse(responseCode = "201", description = "Profile saved")
    @ApiResponse(responseCode = "400", description = "VALIDATION_ERROR — invalid profile fields")
    @ApiResponse(responseCode = "401", description = "AUTHENTICATION_REQUIRED — missing or invalid bearer JWT")
    @ApiResponse(responseCode = "500", description = "INTERNAL_ERROR — unexpected server error")
    public ResponseEntity<ProfileResponse> create(
            @Valid @org.springframework.web.bind.annotation.RequestBody
            @RequestBody(content = @Content(schema = @Schema(implementation = CreateProfileRequest.class),
                    examples = @ExampleObject(value = "{\"name\":\"Alex Sharma\",\"age\":25,\"gender\":\"Male\",\"profession\":\"Software Engineer\",\"interests\":[\"Travel\",\"Technology\",\"Music\"]}")))
            CreateProfileRequest request, @AuthenticationPrincipal Jwt jwt) {
        ProfileResponse response = service.update(UUID.fromString(jwt.getSubject()), request);
        return ResponseEntity.created(URI.create("/api/v1/profiles/" + response.id())).body(response);
    }
}
