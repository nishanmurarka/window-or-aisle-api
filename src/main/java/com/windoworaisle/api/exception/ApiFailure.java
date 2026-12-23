package com.windoworaisle.api.exception;

import java.util.List;
import org.springframework.http.HttpStatus;

public class ApiFailure extends RuntimeException {
    public final HttpStatus status;
    public final String code;
    public final List<String> missingFields;

    private ApiFailure(HttpStatus status, String code, String message, List<String> missingFields) {
        super(message);
        this.status = status;
        this.code = code;
        this.missingFields = missingFields;
    }

    public static ApiFailure unauthorized() {
        return new ApiFailure(HttpStatus.UNAUTHORIZED, "AUTHENTICATION_REQUIRED", "Authentication required.", List.of());
    }
    public static ApiFailure incomplete(List<String> missing) {
        return new ApiFailure(HttpStatus.FORBIDDEN, "PROFILE_INCOMPLETE", "Complete your profile before searching.", missing);
    }
    public static ApiFailure invalid(String message) {
        return new ApiFailure(HttpStatus.BAD_REQUEST, "VALIDATION_ERROR", message, List.of());
    }
    public static ApiFailure badGateway(String message) {
        return new ApiFailure(HttpStatus.BAD_GATEWAY, "FLIGHT_PROVIDER_ERROR", message, List.of());
    }
    public static ApiFailure serviceUnavailable(String message) {
        return new ApiFailure(HttpStatus.SERVICE_UNAVAILABLE, "FLIGHT_PROVIDER_UNAVAILABLE", message, List.of());
    }
    public static ApiFailure conflict(String code, String message) {
        return new ApiFailure(HttpStatus.CONFLICT, code, message, List.of());
    }
}
