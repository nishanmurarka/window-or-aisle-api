package com.windoworaisle.api.itinerary;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

class DiscoveryCacheConcurrencyTest {

    @Test
    void concurrentProfileEvictionPreventsStaleLoadFromPopulatingCache() throws Exception {
        UUID userId = UUID.randomUUID();
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        PlatformTransactionManager txManager = mock(PlatformTransactionManager.class);
        when(txManager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        Clock fixedClock = Clock.fixed(Instant.parse("2027-01-01T00:00:00Z"), ZoneOffset.UTC);
        TripEligibilityService eligibility = new TripEligibilityService(
                fixedClock, mock(AirportTimezoneResolver.class));

        DiscoveryCacheManager cacheManager = spy(new DiscoveryCacheManager(
                jdbc, txManager, eligibility, fixedClock,
                30, 100, 300, 1000, 500, 200));

        CountDownLatch insideDbRead = new CountDownLatch(1);
        CountDownLatch allowDbReturn = new CountDownLatch(1);

        doAnswer(inv -> {
            insideDbRead.countDown();
            assertThat(allowDbReturn.await(5, TimeUnit.SECONDS)).isTrue();
            return Map.of(userId, new TravellerRankingService.CandidateProfile(
                    userId, "StaleName", 28, "Eng", "F", null, List.of("Old")));
        }).when(cacheManager).fetchProfilesFromDb(any());

        try (var pool = Executors.newFixedThreadPool(2)) {
            Future<?> loader = pool.submit(() -> cacheManager.getProfiles(List.of(userId)));
            assertThat(insideDbRead.await(5, TimeUnit.SECONDS)).isTrue();

            // Evict while DB read is in flight (simulating committed profile edit).
            cacheManager.evictProfile(userId);
            allowDbReturn.countDown();
            loader.get(5, TimeUnit.SECONDS);
        }

        // Because invalidation happened during the load, the stale profile MUST NOT be cached.
        assertThat(cacheManager.profileCacheEstimatedSize()).isZero();

        // Subsequent clean load populates the cache with fresh data.
        doReturn(Map.of(userId, new TravellerRankingService.CandidateProfile(
                userId, "FreshName", 29, "Lead Eng", "F", null, List.of("New"))))
                .when(cacheManager).fetchProfilesFromDb(any());
        var loaded = cacheManager.getProfiles(List.of(userId));
        assertThat(loaded.get(userId).name()).isEqualTo("FreshName");
        assertThat(cacheManager.profileCacheEstimatedSize()).isOne();
    }
}
