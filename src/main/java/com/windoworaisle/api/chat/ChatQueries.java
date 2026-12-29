package com.windoworaisle.api.chat;

import static com.windoworaisle.api.chat.ChatTypes.*;
import com.windoworaisle.api.exception.ApiFailure;
import java.nio.charset.StandardCharsets;
import java.sql.*;
import java.time.*;
import java.util.*;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.*;

@Repository
@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ, timeout = 5)
public class ChatQueries {
    private final JdbcClient sql;
    private final Clock clock;

    public ChatQueries(JdbcClient sql, Clock clock) {
        this.sql = sql;
        this.clock = clock;
    }

    private static final String STATES = """
            WITH states AS (
              SELECT i.*, CASE
                WHEN status='ACTIVE' AND both_eligible AND expires_at>:now THEN 'ACTIVE'
                WHEN status='PENDING' AND both_eligible AND both_visible AND least(discovery_closes_at,expires_at)>:now
                    THEN CASE WHEN initiator_id=viewer_id THEN 'OUTGOING' ELSE 'INCOMING' END
                ELSE 'HISTORY' END AS folder
              FROM chat_inbox i WHERE viewer_id=:user AND purge_at>:now)
            """;
    private static final String UNREAD = """
            (SELECT count(*) FROM messages m WHERE m.conversation_id=s.id AND m.sender_id<>s.viewer_id
                AND m.conversation_sequence>s.last_read_sequence)
            """;
    private static final String PROJECTION = """
            SELECT s.*, (SELECT m.body FROM messages m WHERE m.conversation_id=s.id
                AND m.conversation_sequence=s.last_sequence) AS preview,
            """ + " CASE WHEN folder='HISTORY' THEN 0 ELSE " + UNREAD + " END AS unread FROM states s ";

    private JdbcClient.StatementSpec query(String suffix, UUID user) {
        return sql.sql(STATES + suffix).param("now", Timestamp.from(clock.instant())).param("user", user);
    }

    static ApiFailure missing() {
        return ApiFailure.notFound("CONVERSATION_NOT_FOUND", "Conversation unavailable.");
    }

    private static Conversation conversation(ResultSet rs, int index) throws SQLException {
        String folder = rs.getString("folder");
        Instant expires = rs.getTimestamp("expires_at").toInstant();
        if ("PENDING".equals(rs.getString("status"))) {
            Instant cutoff = rs.getTimestamp("discovery_closes_at").toInstant();
            if (cutoff.isBefore(expires))
                expires = cutoff;
        }
        return new Conversation(rs.getObject("id", UUID.class), rs.getString("flight_id"),
                rs.getString("flight_number"), rs.getObject("peer_id", UUID.class), rs.getString("peer_name"),
                switch (folder) {
                case "INCOMING", "OUTGOING" -> "PENDING";
                case "ACTIVE" -> "ACTIVE";
                default -> "UNAVAILABLE";
                }, folder.equals("ACTIVE") || folder.equals("INCOMING"), folder.equals("INCOMING"), expires,
                rs.getTimestamp("purge_at").toInstant(), rs.getString("last_sequence"),
                rs.getTimestamp("last_message_at").toInstant(), rs.getString("preview"), rs.getString("unread"));
    }

    public Conversation get(UUID user, UUID id) {
        return query(PROJECTION + " WHERE id=:id", user).param("id", id).query(ChatQueries::conversation).optional()
                .orElseThrow(ChatQueries::missing);
    }

    public Page<Conversation> list(UUID user, Folder filter, String cursor, int limit) {
        pageSize(limit);
        String scope = user + "/" + Objects.toString(filter, "ALL") + "/";
        Instant at = null;
        UUID anchor = null;
        if (cursor != null) {
            try {
                if (cursor.length() > 256)
                    throw new IllegalArgumentException();
                String decoded = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8);
                String prefix = "1/" + scope;
                if (!decoded.startsWith(prefix))
                    throw new IllegalArgumentException();
                String[] parts = decoded.substring(prefix.length()).split("/", -1);
                if (parts.length != 2)
                    throw new IllegalArgumentException();
                at = Instant.parse(parts[0]);
                anchor = UUID.fromString(parts[1]);
            } catch (RuntimeException ex) {
                throw ApiFailure.invalidCursor();
            }
        }
        String where = filter == null ? "folder<>'HISTORY'" : "folder=:folder";
        if (anchor != null)
            where += " AND (last_message_at,id)<(:at,:anchor)";
        var q = query(PROJECTION + " WHERE " + where + " ORDER BY last_message_at DESC,id DESC LIMIT :n", user)
                .param("n", limit + 1);
        if (filter != null)
            q = q.param("folder", filter.name());
        if (anchor != null)
            q = q.param("at", Timestamp.from(at)).param("anchor", anchor);
        var items = q.query(ChatQueries::conversation).list();
        boolean more = items.size() > limit;
        String next = null;
        if (more) {
            var last = items.get(limit - 1);
            next = Base64.getUrlEncoder().withoutPadding().encodeToString(
                    ("1/" + scope + last.lastMessageAt() + "/" + last.id()).getBytes(StandardCharsets.UTF_8));
        }
        return new Page<>(items.subList(0, Math.min(items.size(), limit)), more, next);
    }

    public Summary summary(UUID user) {
        return query("SELECT coalesce(sum(" + UNREAD + ") FILTER (WHERE folder='ACTIVE'),0) AS unread, "
                + "count(*) FILTER (WHERE folder='INCOMING') AS requests FROM states s", user)
                .query((rs, i) -> new Summary(rs.getString("unread"), rs.getString("requests"))).single();
    }

    static Message message(ResultSet rs, int i) throws SQLException {
        return new Message(rs.getString("id"), rs.getObject("sender_id", UUID.class),
                rs.getString("conversation_sequence"), rs.getObject("client_message_id", UUID.class),
                rs.getString("body"), rs.getTimestamp("created_at").toInstant());
    }

    public History history(UUID user, UUID id, Long before, Long after, int limit) {
        pageSize(limit);
        if (before != null && after != null || before != null && before < 1 || after != null && after < 0)
            throw ApiFailure.invalidCursor();
        var detail = get(user, id);
        String range = after != null ? "conversation_sequence>:anchor ORDER BY conversation_sequence ASC"
                : "conversation_sequence<=:anchor ORDER BY conversation_sequence DESC";
        long anchor = after != null ? after : before != null ? before - 1 : Long.MAX_VALUE;
        var rows = sql.sql("SELECT * FROM messages WHERE conversation_id=:id AND " + range + " LIMIT :n")
                .param("id", id).param("anchor", anchor).param("n", limit + 1).query(ChatQueries::message).list();
        boolean more = rows.size() > limit;
        return new History(new Page<>(rows.subList(0, Math.min(limit, rows.size())), more,
                more ? rows.get(limit - 1).sequence() : null), detail.latestSequence());
    }
}
