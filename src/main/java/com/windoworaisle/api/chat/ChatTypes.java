package com.windoworaisle.api.chat;

import com.windoworaisle.api.exception.ApiFailure;
import jakarta.validation.constraints.*;
import java.time.Instant;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;

public final class ChatTypes {
    private ChatTypes() {
    }

    public enum Folder {
        INCOMING, OUTGOING, ACTIVE, HISTORY
    }

    public enum Reason {
        HARASSMENT, SPAM, SAFETY, OTHER
    }

    public record Introduction(@NotNull @Positive @io.swagger.v3.oas.annotations.media.Schema(type="string", example="42") Long flightId, @NotNull UUID recipientUserId,
            @NotNull UUID clientMessageId, @NotNull String text) {
    }

    public record Send(@NotNull UUID clientMessageId, @NotNull String text) {
    }

    public record Read(@NotNull @PositiveOrZero @io.swagger.v3.oas.annotations.media.Schema(type="string", example="2") Long throughSequence) {
    }

    public record Report(@NotNull Reason reason, String description, @Positive @io.swagger.v3.oas.annotations.media.Schema(type="string", example="19") Long messageId) {
    }

    public record Message(String id, UUID senderId, String sequence, UUID clientMessageId, String text,
            Instant createdAt) {
    }

    public record Conversation(UUID id, String flightId, String flightNumber, UUID peerId, String peerName,
            String effectiveStatus, boolean canSend, boolean canReply, Instant expiresAt, Instant purgeAt,
            String latestSequence, Instant lastMessageAt, String preview, String unreadCount) {
    }

    public record Page<T>(List<T> items, boolean hasMore, String nextCursor) {
    }

    public record History(Page<Message> messages, String latestSequence) {
    }

    public record Summary(String unreadMessages, String incomingRequests) {
    }

    public record Sent(Conversation conversation, Message message) {
    }

    record Result(Sent data, boolean replay) {
    }

    record Changed(List<UUID> recipients) {
    }

    static String normalize(String value, int limit) {
        if (value == null)
            throw ApiFailure.invalid("Text is required.");
        int start = 0, end = value.length();
        while (start < end && whitespace(value.codePointAt(start)))
            start += Character.charCount(value.codePointAt(start));
        while (start < end && whitespace(value.codePointBefore(end)))
            end -= Character.charCount(value.codePointBefore(end));
        String body = value.substring(start, end);
        if (body.isEmpty() || body.codePointCount(0, body.length()) > limit
                || body.codePoints().anyMatch(c -> c == 0 || c >= 0xd800 && c <= 0xdfff)
                || body.getBytes(StandardCharsets.UTF_8).length > limit * 4)
            throw ApiFailure.invalid("Text must contain between 1 and " + limit + " Unicode characters.");
        return body;
    }

    private static boolean whitespace(int cp) {
        return Character.isWhitespace(cp) || Character.isSpaceChar(cp) || cp == 0x85;
    }

    static void pageSize(int size) {
        if (size < 1 || size > 100)
            throw ApiFailure.invalid("Limit must be between 1 and 100.");
    }
}
