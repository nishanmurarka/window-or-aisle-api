package com.windoworaisle.api.security;

import com.windoworaisle.api.exception.ApiFailure;
import java.time.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.*;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/auth")
public class AuthController {
    private final RefreshTokenService tokens;
    private final boolean secure;
    public AuthController(RefreshTokenService tokens, @Value("${AUTH_COOKIE_SECURE:true}") boolean secure) {
        this.tokens = tokens;
        this.secure = secure;
    }

    String cookie(String value, Instant expiry) {
        return ResponseCookie.from("refresh_token", value).httpOnly(true).secure(secure).sameSite("Lax")
                .path("/api/v1/auth").maxAge(Math.max(0, Duration.between(Instant.now(), expiry).toSeconds())).build().toString();
    }

    public record Bootstrap(String headerName, String token) {}
    @GetMapping("/csrf")
    @io.swagger.v3.oas.annotations.Operation(
            summary = "Bootstrap CSRF token",
            description = "Issues a cookie-backed CSRF token (no session) for POST /api/v1/auth/refresh and /api/v1/auth/logout.")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "CSRF token issued")
    public ResponseEntity<Bootstrap> csrf(CsrfToken csrf) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(new Bootstrap(csrf.getHeaderName(), csrf.getToken()));
    }

    @PostMapping("/refresh")
    @io.swagger.v3.oas.annotations.Operation(
            summary = "Rotate refresh token and issue access JWT",
            description = "Send the HttpOnly refresh_token cookie and the X-XSRF-TOKEN header obtained from GET /api/v1/auth/csrf. "
                    + "The browser Origin header must match a trusted origin. Returns a new access JWT in JSON and rotates the refresh cookie; "
                    + "the raw refresh token never appears in JSON.")
    @io.swagger.v3.oas.annotations.Parameter(name="X-XSRF-TOKEN", in=io.swagger.v3.oas.annotations.enums.ParameterIn.HEADER, required=true)
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "Access JWT issued and refresh cookie rotated")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "401", description = "AUTHENTICATION_REQUIRED — missing, expired, revoked, or replayed refresh cookie")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "403", description = "CSRF_INVALID — missing/invalid CSRF token or untrusted Origin")
    public ResponseEntity<RefreshTokenService.Access> refresh(@CookieValue(name="refresh_token",required=false) String raw) {
        var rotation = tokens.rotate(raw).orElseThrow(ApiFailure::unauthorized);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).header(HttpHeaders.SET_COOKIE,
                cookie(rotation.credential().raw(), rotation.credential().expiry())).body(rotation.access());
    }

    @PostMapping("/logout")
    @io.swagger.v3.oas.annotations.Operation(
            summary = "Revoke refresh token family and clear cookie",
            description = "Send the HttpOnly refresh_token cookie, the X-XSRF-TOKEN header from GET /api/v1/auth/csrf, "
                    + "and a trusted Origin header. Existing access JWTs remain valid until expiry.")
    @io.swagger.v3.oas.annotations.Parameter(name="X-XSRF-TOKEN", in=io.swagger.v3.oas.annotations.enums.ParameterIn.HEADER, required=true)
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "204", description = "Refresh family revoked and cookie cleared")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "401", description = "AUTHENTICATION_REQUIRED — missing or unknown refresh cookie")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "403", description = "CSRF_INVALID — missing/invalid CSRF token or untrusted Origin")
    public ResponseEntity<Void> logout(@CookieValue(name="refresh_token",required=false) String raw) {
        tokens.logout(raw);
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore())
                .header(HttpHeaders.SET_COOKIE, cookie("", Instant.EPOCH)).build();
    }
}
