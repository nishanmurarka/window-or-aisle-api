package com.windoworaisle.api.airport;

import com.windoworaisle.api.airport.AirportService.CachedDirectory;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.headers.Header;
import io.swagger.v3.oas.annotations.media.ArraySchema;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/airports")
public class AirportController {
    private static final String CACHE_CONTROL_VALUE = "public, max-age=86400";

    private final AirportService airportService;

    public AirportController(AirportService airportService) {
        this.airportService = airportService;
    }

    @GetMapping(produces = MediaType.APPLICATION_JSON_VALUE)
    @Operation(
            summary = "Get airport directory",
            description = "Public, non-personalized directory of airports with valid three-letter IATA codes. "
                    + "Served from a thread-safe in-memory cache with precomputed JSON and content-based SHA-256 ETag. "
                    + "Supports conditional requests via If-None-Match (HTTP 304) and HTTP response compression.")
    @ApiResponse(
            responseCode = "200",
            description = "Complete filtered airport directory",
            headers = {
                    @Header(name = HttpHeaders.CACHE_CONTROL, description = "public, max-age=86400",
                            schema = @Schema(type = "string")),
                    @Header(name = HttpHeaders.ETAG, description = "Quoted SHA-256 content ETag",
                            schema = @Schema(type = "string"))
            },
            content = @Content(
                    mediaType = MediaType.APPLICATION_JSON_VALUE,
                    array = @ArraySchema(schema = @Schema(implementation = AirportDto.class))))
    @ApiResponse(
            responseCode = "304",
            description = "Airport directory unchanged (If-None-Match matched current ETag); empty body",
            headers = {
                    @Header(name = HttpHeaders.CACHE_CONTROL, description = "public, max-age=86400",
                            schema = @Schema(type = "string")),
                    @Header(name = HttpHeaders.ETAG, description = "Quoted SHA-256 content ETag",
                            schema = @Schema(type = "string"))
            })
    public ResponseEntity<byte[]> list(
            @Parameter(description = "ETag value returned by a prior GET /api/v1/airports response",
                    example = "\"0123456789abcdef...\"")
            @RequestHeader(value = HttpHeaders.IF_NONE_MATCH, required = false) String ifNoneMatch) {
        CachedDirectory directory = airportService.getDirectory();
        if (AirportService.matchesIfNoneMatch(ifNoneMatch, directory.eTag())) {
            return ResponseEntity.status(HttpStatus.NOT_MODIFIED)
                    .header(HttpHeaders.CACHE_CONTROL, CACHE_CONTROL_VALUE)
                    .eTag(directory.eTag())
                    .build();
        }
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, CACHE_CONTROL_VALUE)
                .eTag(directory.eTag())
                .contentType(MediaType.APPLICATION_JSON)
                .body(directory.jsonBytes());
    }
}
