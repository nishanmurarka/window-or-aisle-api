package com.windoworaisle.api.chat;

import java.util.UUID;

/**
 * Generic after-commit invalidation trigger published when flight schedules or
 * itinerary eligibility/visibility change. Carries no message content or PII;
 * downstream listeners emit only {@code CHAT_CHANGED} hints to connected peers.
 */
public record ChatInvalidationEvent(long flightId, UUID actorUserId, boolean pendingOnly) {
    public static ChatInvalidationEvent flightScheduleChanged(long flightId) {
        return new ChatInvalidationEvent(flightId, null, false);
    }

    public static ChatInvalidationEvent visibilityChanged(long flightId, UUID actorUserId) {
        return new ChatInvalidationEvent(flightId, actorUserId, true);
    }

    public static ChatInvalidationEvent itineraryChanged(long flightId, UUID actorUserId) {
        return new ChatInvalidationEvent(flightId, actorUserId, false);
    }
}
