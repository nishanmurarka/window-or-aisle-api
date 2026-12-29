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
    public java.util.UUID existingConversationId;
    public static ApiFailure conversationExists(java.util.UUID id) {
        ApiFailure failure = conflict("CONVERSATION_EXISTS", "This conversation already exists.");
        failure.existingConversationId = id;
        return failure;
    }
    public static ApiFailure chatDisabled() {
        return new ApiFailure(HttpStatus.SERVICE_UNAVAILABLE, "CHAT_UNAVAILABLE", "Chat is unavailable.", List.of());
    }
    public static ApiFailure invalidCursor() {
        return new ApiFailure(HttpStatus.BAD_REQUEST, "INVALID_CURSOR", "Invalid page cursor.", List.of());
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
    public static ApiFailure notFound(String code, String message) {
        return new ApiFailure(HttpStatus.NOT_FOUND, code, message, List.of());
    }
    public static ApiFailure payloadTooLarge(String message) {
        return new ApiFailure(HttpStatus.PAYLOAD_TOO_LARGE, "FILE_TOO_LARGE", message, List.of());
    }
    public static ApiFailure unsupportedMediaType(String message) {
        return new ApiFailure(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "UNSUPPORTED_FILE_TYPE", message, List.of());
    }
    public static ApiFailure tooManyRequests(String message) {
        return new ApiFailure(HttpStatus.TOO_MANY_REQUESTS, "RATE_LIMITED", message, List.of());
    }
    public static ApiFailure processingUnavailable(String message) {
        return new ApiFailure(HttpStatus.SERVICE_UNAVAILABLE, "PROCESSING_UNAVAILABLE", message, List.of());
    }
}
