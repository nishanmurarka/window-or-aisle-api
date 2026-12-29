package com.windoworaisle.api.chat;

import java.time.*;
import java.sql.Timestamp;
import org.springframework.jdbc.core.JdbcTemplate;

public record ChatSchedule(Instant cutoff, Instant expires, Instant purge) {
    public static ChatSchedule from(Instant cutoff, Instant departure, Instant arrival, int activeHours,
            int historyDays) {
        boolean trusted = arrival != null && departure != null && !arrival.isBefore(departure);
        Instant anchor = trusted ? arrival : cutoff;
        return new ChatSchedule(cutoff, trusted ? anchor.plus(Duration.ofHours(activeHours)) : cutoff,
                anchor.plus(Duration.ofDays(historyDays)));
    }

    public void shorten(JdbcTemplate db, long flightId) {
        db.update("""
                UPDATE conversations SET discovery_closes_at=least(discovery_closes_at,?),
                    expires_at=least(expires_at,?), purge_at=least(purge_at,?)
                WHERE flight_id=?
                """, Timestamp.from(cutoff), Timestamp.from(expires), Timestamp.from(purge), flightId);
    }
}
