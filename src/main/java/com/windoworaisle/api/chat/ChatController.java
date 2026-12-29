package com.windoworaisle.api.chat;

import static com.windoworaisle.api.chat.ChatTypes.*;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@Tag(name = "Flight chat", description = "Flight-scoped, consent-based 1:1 messaging. Responses use Cache-Control: no-store.")
@SecurityRequirement(name = "applicationJwt")
@ApiResponses({
        @ApiResponse(responseCode = "400", description = "VALIDATION_ERROR or INVALID_CURSOR"),
        @ApiResponse(responseCode = "401", description = "AUTHENTICATION_REQUIRED — bearer token required"),
        @ApiResponse(responseCode = "403", description = "PROFILE_INCOMPLETE — complete your profile"),
        @ApiResponse(responseCode = "404", description = "CONVERSATION_NOT_FOUND or TRAVELLER_UNAVAILABLE"),
        @ApiResponse(responseCode = "409", description = "CONVERSATION_EXISTS, TRIP_VISIBILITY_REQUIRED, TRIP_DISCOVERY_CLOSED, AWAITING_REPLY, CONVERSATION_CLOSED, or IDEMPOTENCY_KEY_REUSED"),
        @ApiResponse(responseCode = "413", description = "FILE_TOO_LARGE — request body exceeds 16 KiB"),
        @ApiResponse(responseCode = "429", description = "RATE_LIMITED — observe Retry-After header"),
        @ApiResponse(responseCode = "503", description = "CHAT_UNAVAILABLE or PROCESSING_UNAVAILABLE — observe Retry-After header") })
@RestController
@RequestMapping("/api/v1")
public class ChatController {
    private final ChatService service;
    private final ChatQueries queries;
    private final ChatMetrics metrics;

    public ChatController(ChatService service, ChatQueries queries, ChatMetrics metrics) {
        this.service = service;
        this.queries = queries;
        this.metrics = metrics;
    }

    private UUID user(Jwt jwt) {
        return UUID.fromString(jwt.getSubject());
    }

    private ResponseEntity<Sent> response(Result result) {
        metrics.written(result.replay());
        return ResponseEntity.status(result.replay() ? 200 : 201).body(result.data());
    }

    @Operation(
            summary = "Send an introduction message to start a flight conversation",
            description = "Creates a PENDING conversation and message sequence \"1\" atomically when both passengers share the exact internal flightId, "
                    + "are eligible and visible, are not blocked, and discovery is still open. Exact retries with the same clientMessageId and normalized text return 200 "
                    + "without creating a message or emitting a live hint. Existing non-replay pairs return 409 CONVERSATION_EXISTS with conversationId when authorized.")
    @ApiResponse(responseCode = "201", description = "Conversation and initial message created", useReturnTypeSchema = true)
    @ApiResponse(responseCode = "200", description = "Exact idempotent replay", useReturnTypeSchema = true)
    @PostMapping("/conversations")
    public ResponseEntity<Sent> introduce(@AuthenticationPrincipal Jwt jwt,
            @Valid @RequestBody Introduction request) {
        return response(service.introduce(user(jwt), request));
    }

    @Operation(
            summary = "List conversations in the caller's inbox",
            description = "Cursor-paginated list ordered by lastMessageAt DESC, id DESC. Filter values are INCOMING, OUTGOING, ACTIVE, or HISTORY. "
                    + "Omit filter for the open inbox (INCOMING, OUTGOING, ACTIVE). Default limit is 30 (max 100). Merge by conversation id because order is mutable.")
    @GetMapping("/conversations")
    public Page<Conversation> list(@AuthenticationPrincipal Jwt jwt,
            @RequestParam(required = false) Folder filter,
            @RequestParam(required = false) String cursor,
            @RequestParam(defaultValue = "30") int limit) {
        return queries.list(user(jwt), filter, cursor, limit);
    }

    @Operation(
            summary = "Get participant-only conversation details",
            description = "Returns server-derived effectiveStatus, canSend, canReply, expiresAt, purgeAt, latestSequence, preview, and unreadCount. "
                    + "Returns 404 for unknown, non-participant, or purged conversations.")
    @GetMapping("/conversations/{id}")
    public Conversation get(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id) {
        return queries.get(user(jwt), id);
    }

    @Operation(
            summary = "Fetch messages in a conversation",
            description = "Uses exclusive sequence cursors beforeSequence (older) or afterSequence (catch-up), which are mutually exclusive. "
                    + "Latest and beforeSequence pages return descending sequence order; afterSequence catch-up pages return ascending sequence order. Default limit 30 (max 100).")
    @GetMapping("/conversations/{id}/messages")
    public History history(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id,
            @RequestParam(required = false) Long beforeSequence,
            @RequestParam(required = false) Long afterSequence,
            @RequestParam(defaultValue = "30") int limit) {
        return queries.history(user(jwt), id, beforeSequence, afterSequence, limit);
    }

    @Operation(
            summary = "Reply to unlock a pending conversation or send in an active conversation",
            description = "First recipient reply before discovery cutoff atomically activates the conversation. Initiators cannot send while PENDING (409 AWAITING_REPLY). "
                    + "Sending a reply does not mark earlier incoming messages read. Exact retries with the same clientMessageId and text return 200 without re-emitting a hint.")
    @ApiResponse(responseCode = "201", description = "Message persisted", useReturnTypeSchema = true)
    @ApiResponse(responseCode = "200", description = "Exact idempotent replay", useReturnTypeSchema = true)
    @PostMapping("/conversations/{id}/messages")
    public ResponseEntity<Sent> send(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id,
            @Valid @RequestBody Send request) {
        return response(service.send(user(jwt), id, request));
    }

    @Operation(
            summary = "Advance caller's read marker monotonically",
            description = "Sets last_read_sequence to greatest(existing, throughSequence), validated against committed latestSequence.")
    @PatchMapping("/conversations/{id}/read")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void read(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id, @Valid @RequestBody Read request) {
        service.read(user(jwt), id, request.throughSequence());
    }

    @Operation(
            summary = "Ignore/decline a pending introduction",
            description = "Recipient only, pending only, idempotent. Terminal state with no notification sent to the initiator.")
    @PatchMapping("/conversations/{id}/ignore")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void ignore(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id) {
        service.ignore(user(jwt), id);
    }

    @Operation(
            summary = "Get authoritative unread summary counts",
            description = "Returns unreadMessages across ACTIVE conversations (excluding caller's own messages) and incomingRequests for actionable INCOMING intros. "
                    + "Do not double count across navigation badges.")
    @GetMapping("/conversations/unread-summary")
    public Summary summary(@AuthenticationPrincipal Jwt jwt) {
        return queries.summary(user(jwt));
    }

    @Operation(
            summary = "Globally block a passenger across flights",
            description = "Idempotent block requiring an authorized flight or conversation context. Closes existing PENDING/ACTIVE conversations across all flights without notifying the target.")
    @PostMapping("/users/{id}/block")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void block(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id) {
        service.block(user(jwt), id, true);
    }

    @Operation(
            summary = "Remove a global block",
            description = "Idempotent unblock. Never resurrects previously closed conversations or bypasses the one-introduction-per-flight rule.")
    @PostMapping("/users/{id}/unblock")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void unblock(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id) {
        service.block(user(jwt), id, false);
    }

    @Operation(
            summary = "List blocked user UUIDs for the authenticated account",
            description = "Owner-only cursor-paginated list ordered by blocked user UUID ascending. Default limit 30 (max 100).")
    @GetMapping("/users/me/blocks")
    public Page<UUID> blocks(@AuthenticationPrincipal Jwt jwt,
            @RequestParam(required = false) UUID cursor,
            @RequestParam(defaultValue = "30") int limit) {
        return service.blocks(user(jwt), cursor, limit);
    }

    @Operation(
            summary = "Report a conversation peer with optional single-message evidence",
            description = "Copies only the selected peer message belonging to this conversation into user_reports (independent of conversation cascade). "
                    + "No notification is sent to the reported user. No public report-reading endpoint exists.")
    @PostMapping("/conversations/{id}/reports")
    @ResponseStatus(HttpStatus.CREATED)
    public void report(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id, @Valid @RequestBody Report request) {
        service.report(user(jwt), id, request);
    }
}
