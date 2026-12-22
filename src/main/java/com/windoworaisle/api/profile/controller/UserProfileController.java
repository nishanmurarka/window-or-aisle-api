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
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/profiles")
public class UserProfileController {
    private final UserProfileService service;

    public UserProfileController(UserProfileService service) {
        this.service = service;
    }

    @PostMapping
    @Operation(summary = "Create a passenger profile")
    @ApiResponse(responseCode = "201", description = "Profile created")
    @ApiResponse(responseCode = "400", description = "Invalid profile fields")
    @ApiResponse(responseCode = "500", description = "Unexpected server error")
    public ResponseEntity<ProfileResponse> create(
            @Valid @org.springframework.web.bind.annotation.RequestBody
            @RequestBody(content = @Content(schema = @Schema(implementation = CreateProfileRequest.class),
                    examples = @ExampleObject(value = "{\"name\":\"Alex Sharma\",\"age\":25,\"gender\":\"Male\",\"profession\":\"Software Engineer\",\"interests\":[\"Travel\",\"Technology\",\"Music\"]}")))
            CreateProfileRequest request) {
        ProfileResponse response = service.create(request);
        return ResponseEntity.created(URI.create("/api/v1/profiles/" + response.id())).body(response);
    }
}
