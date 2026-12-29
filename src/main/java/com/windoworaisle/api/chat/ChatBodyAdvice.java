package com.windoworaisle.api.chat;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.windoworaisle.api.exception.ApiFailure;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.RecordComponent;
import java.lang.reflect.Type;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.MethodParameter;
import org.springframework.core.annotation.Order;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpInputMessage;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.jdbc.UncategorizedSQLException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.TransactionTimedOutException;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.servlet.mvc.method.annotation.RequestBodyAdviceAdapter;

@Order(0)
@ControllerAdvice(assignableTypes = ChatController.class)
class ChatBodyAdvice extends RequestBodyAdviceAdapter {
    private static final Logger log = LoggerFactory.getLogger(ChatBodyAdvice.class);
    // PostgreSQL SQLStates for transient lock/deadlock/serialization/timeout/connection failures.
    // Spring maps 55P03 (lock_timeout) to UncategorizedSQLException rather than TransientDataAccessException.
    private static final Set<String> TRANSIENT_SQL_STATES = Set.of(
            "55P03", // lock_not_available
            "40P01", // deadlock_detected
            "40001", // serialization_failure
            "57014", // query_canceled / statement_timeout
            "53300"  // too_many_connections
    );
    private static final JsonFactory JSON = JsonFactory.builder()
            .streamReadConstraints(StreamReadConstraints.builder()
                    .maxNestingDepth(2).maxStringLength(8192).maxNumberLength(20).build())
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build();

    private final ChatMetrics metrics;

    ChatBodyAdvice(ChatMetrics metrics) {
        this.metrics = metrics;
    }

    public boolean supports(MethodParameter p, Type t, Class<? extends HttpMessageConverter<?>> c) {
        return true;
    }

    public HttpInputMessage beforeBodyRead(HttpInputMessage input, MethodParameter p, Type t,
            Class<? extends HttpMessageConverter<?>> c) throws IOException {
        byte[] bytes = input.getBody().readNBytes(16385);
        if (bytes.length > 16384)
            throw ApiFailure.payloadTooLarge("Chat request exceeds 16 KiB.");
        if (!p.getParameterType().isRecord())
            throw ApiFailure.invalid("Invalid chat request.");
        var fields = Arrays.stream(p.getParameterType().getRecordComponents())
                .map(RecordComponent::getName).toList();
        try (var parser = JSON.createParser(bytes)) {
            if (parser.nextToken() != JsonToken.START_OBJECT)
                throw ApiFailure.invalid("Expected a JSON object.");
            while (parser.nextToken() == JsonToken.FIELD_NAME) {
                String name = parser.currentName();
                var value = parser.nextToken();
                if (!fields.contains(name) || value == null || !value.isScalarValue())
                    throw ApiFailure.invalid("Unexpected chat request field.");
            }
            if (parser.currentToken() != JsonToken.END_OBJECT || parser.nextToken() != null)
                throw ApiFailure.invalid("Invalid chat request.");
        } catch (JsonProcessingException ex) {
            throw ApiFailure.invalid("Invalid chat request.");
        }
        return new HttpInputMessage() {
            public InputStream getBody() {
                return new ByteArrayInputStream(bytes);
            }

            public HttpHeaders getHeaders() {
                return input.getHeaders();
            }
        };
    }

    @ExceptionHandler({
            TransientDataAccessException.class,
            DataAccessResourceFailureException.class,
            CannotGetJdbcConnectionException.class,
            TransactionTimedOutException.class,
            CannotCreateTransactionException.class })
    public ResponseEntity<Map<String, String>> unavailable(RuntimeException ex) {
        return transientUnavailable(ex);
    }

    @ExceptionHandler(UncategorizedSQLException.class)
    public ResponseEntity<Map<String, String>> uncategorizedSql(UncategorizedSQLException ex) {
        if (isTransientSqlState(ex.getSQLException())) {
            return transientUnavailable(ex);
        }
        throw ex;
    }

    static boolean isTransientSqlState(SQLException ex) {
        if (ex == null || ex.getSQLState() == null) {
            return false;
        }
        String state = ex.getSQLState();
        return state.startsWith("08") || TRANSIENT_SQL_STATES.contains(state);
    }

    private ResponseEntity<Map<String, String>> transientUnavailable(RuntimeException ex) {
        metrics.transientDbError();
        log.warn("Transient chat database failure ({})", ex.getClass().getSimpleName());
        return ResponseEntity.status(503).header("Retry-After", "5")
                .body(Map.of("code", "CHAT_UNAVAILABLE", "message", "Chat temporarily unavailable."));
    }
}
