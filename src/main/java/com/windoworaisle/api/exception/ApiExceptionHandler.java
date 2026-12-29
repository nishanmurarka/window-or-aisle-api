package com.windoworaisle.api.exception;

import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.MultipartException;
import org.springframework.web.multipart.support.MissingServletRequestPartException;

@RestControllerAdvice
public class ApiExceptionHandler {
    @ExceptionHandler(ApiFailure.class)
    public ResponseEntity<Map<String, Object>> failure(ApiFailure failure) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", failure.code);
        body.put("message", failure.getMessage());
        if (!failure.missingFields.isEmpty()) {
            body.put("missingFields", failure.missingFields);
        }
        if (failure.existingConversationId != null) body.put("conversationId", failure.existingConversationId);
        var response = ResponseEntity.status(failure.status);
        if (failure.status.value() == 429 || failure.status.value() == 503) response.header("Retry-After", "5");
        return response.body(body);
    }
    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ProblemDetail> invalidFields(MethodArgumentNotValidException exception) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, "Request validation failed.");
        Map<String, String> errors = new LinkedHashMap<>();
        exception.getBindingResult().getFieldErrors().forEach(error ->
                errors.put(error.getField(), error.getDefaultMessage()));
        problem.setProperty("errors", errors);
        problem.setProperty("message", problem.getDetail());
        problem.setProperty("code", "VALIDATION_ERROR");
        return ResponseEntity.badRequest().body(problem);
    }

    @ExceptionHandler({HttpMessageNotReadableException.class, org.springframework.web.method.annotation.MethodArgumentTypeMismatchException.class})
    public ResponseEntity<?> malformedRequest(Exception exception) {
        Throwable cause = exception.getCause();
        while (cause != null) {
            if (cause instanceof ApiFailure apiFailure) {
                return failure(apiFailure);
            }
            cause = cause.getCause();
        }
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, "Invalid JSON request.");
        problem.setProperty("code", "VALIDATION_ERROR");
        problem.setProperty("message", "Invalid request.");
        return ResponseEntity.badRequest().body(problem);
    }

    @ExceptionHandler(MaxUploadSizeExceededException.class)
    public ResponseEntity<ProblemDetail> uploadTooLarge() {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(
                HttpStatus.PAYLOAD_TOO_LARGE, "Uploaded file exceeds the maximum allowed size.");
        problem.setProperty("code", "FILE_TOO_LARGE");
        problem.setProperty("message", problem.getDetail());
        return ResponseEntity.status(HttpStatus.PAYLOAD_TOO_LARGE).body(problem);
    }

    @ExceptionHandler({MissingServletRequestPartException.class, MissingServletRequestParameterException.class, MultipartException.class})
    public ResponseEntity<ProblemDetail> missingOrInvalidPart(Exception exception) {
        String detail = exception instanceof MissingServletRequestPartException part
                ? "Required multipart field is missing: " + part.getRequestPartName() + "."
                : exception instanceof MissingServletRequestParameterException param
                        ? "Required parameter is missing: " + param.getParameterName() + "."
                        : "Invalid multipart upload request.";
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, detail);
        problem.setProperty("code", "VALIDATION_ERROR");
        problem.setProperty("message", detail);
        return ResponseEntity.badRequest().body(problem);
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ProblemDetail> unexpectedFailure() {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(
                HttpStatus.INTERNAL_SERVER_ERROR, "An unexpected error occurred.");
        problem.setProperty("code", "INTERNAL_ERROR");
        problem.setProperty("message", problem.getDetail());
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(problem);
    }
}
