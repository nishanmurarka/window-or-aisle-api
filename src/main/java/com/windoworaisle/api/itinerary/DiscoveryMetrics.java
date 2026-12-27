package com.windoworaisle.api.itinerary;

import java.util.concurrent.atomic.LongAdder;
import org.springframework.stereotype.Component;

/**
 * Tracks aggregate discovery timing and path counts without logging PII or cache entries.
 */
@Component
public class DiscoveryMetrics {
    public record Snapshot(
            long totalRequests,
            long previewRequests,
            long fullRequests,
            long closedRequests,
            long oversizedFallbackRequests,
            long staleCursorRejections,
            long revisionRetries,
            long eligibilityNanos,
            long flightCacheNanos,
            long profileHydrationNanos,
            long rankingNanos,
            long sortingNanos,
            long dbFallbackNanos,
            long totalNanos) {}

    private final LongAdder totalRequests = new LongAdder();
    private final LongAdder previewRequests = new LongAdder();
    private final LongAdder fullRequests = new LongAdder();
    private final LongAdder closedRequests = new LongAdder();
    private final LongAdder oversizedFallbackRequests = new LongAdder();
    private final LongAdder staleCursorRejections = new LongAdder();
    private final LongAdder revisionRetries = new LongAdder();
    private final LongAdder eligibilityNanos = new LongAdder();
    private final LongAdder flightCacheNanos = new LongAdder();
    private final LongAdder profileHydrationNanos = new LongAdder();
    private final LongAdder rankingNanos = new LongAdder();
    private final LongAdder sortingNanos = new LongAdder();
    private final LongAdder dbFallbackNanos = new LongAdder();
    private final LongAdder totalNanos = new LongAdder();

    public void recordRequest(ViewerAccess access, long elapsedNanos) {
        totalRequests.increment();
        totalNanos.add(elapsedNanos);
        switch (access) {
            case PREVIEW -> previewRequests.increment();
            case FULL -> fullRequests.increment();
            case CLOSED -> closedRequests.increment();
        }
    }

    public void recordEligibility(long nanos) { eligibilityNanos.add(nanos); }
    public void recordFlightCache(long nanos) { flightCacheNanos.add(nanos); }
    public void recordProfileHydration(long nanos) { profileHydrationNanos.add(nanos); }
    public void recordRanking(long nanos) { rankingNanos.add(nanos); }
    public void recordSorting(long nanos) { sortingNanos.add(nanos); }
    public void recordDbFallback(long nanos) {
        oversizedFallbackRequests.increment();
        dbFallbackNanos.add(nanos);
    }
    public void recordStaleCursor() { staleCursorRejections.increment(); }
    public void recordRevisionRetry() { revisionRetries.increment(); }

    public Snapshot snapshot() {
        return new Snapshot(
                totalRequests.sum(),
                previewRequests.sum(),
                fullRequests.sum(),
                closedRequests.sum(),
                oversizedFallbackRequests.sum(),
                staleCursorRejections.sum(),
                revisionRetries.sum(),
                eligibilityNanos.sum(),
                flightCacheNanos.sum(),
                profileHydrationNanos.sum(),
                rankingNanos.sum(),
                sortingNanos.sum(),
                dbFallbackNanos.sum(),
                totalNanos.sum());
    }
}
