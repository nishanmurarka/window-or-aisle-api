CREATE TABLE conversations (
    id uuid PRIMARY KEY,
    flight_id bigint NOT NULL REFERENCES flight_instances,
    user_low_id uuid NOT NULL REFERENCES user_profiles,
    user_high_id uuid NOT NULL REFERENCES user_profiles,
    initiator_id uuid NOT NULL REFERENCES user_profiles,
    status text NOT NULL CHECK (status IN ('PENDING','ACTIVE','IGNORED','CLOSED')),
    created_at timestamptz NOT NULL,
    activated_at timestamptz,
    last_message_at timestamptz NOT NULL,
    last_sequence bigint NOT NULL DEFAULT 0 CHECK (last_sequence >= 0),
    discovery_closes_at timestamptz NOT NULL,
    expires_at timestamptz NOT NULL,
    purge_at timestamptz NOT NULL,
    CHECK (user_low_id < user_high_id AND initiator_id IN (user_low_id,user_high_id)),
    CHECK (expires_at <= purge_at),
    CHECK ((status <> 'ACTIVE' OR activated_at IS NOT NULL)
       AND (status NOT IN ('PENDING','IGNORED') OR activated_at IS NULL)),
    UNIQUE (flight_id,user_low_id,user_high_id)
);
CREATE INDEX chat_purge_idx ON conversations(purge_at);
CREATE TABLE conversation_participants (
    conversation_id uuid NOT NULL REFERENCES conversations ON DELETE CASCADE,
    user_id uuid NOT NULL REFERENCES user_profiles,
    last_read_sequence bigint NOT NULL DEFAULT 0 CHECK (last_read_sequence >= 0),
    PRIMARY KEY (conversation_id,user_id)
);
CREATE INDEX chat_inbox_idx ON conversation_participants(user_id,conversation_id);
CREATE TABLE messages (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    conversation_id uuid NOT NULL,
    sender_id uuid NOT NULL,
    conversation_sequence bigint NOT NULL CHECK (conversation_sequence > 0),
    client_message_id uuid NOT NULL,
    body text NOT NULL CHECK (body ~ '[^[:space:]]' AND char_length(body) <= 2000
        AND octet_length(body) <= 8000 AND (conversation_sequence <> 1 OR char_length(body) <= 300)),
    created_at timestamptz NOT NULL,
    FOREIGN KEY (conversation_id,sender_id) REFERENCES conversation_participants ON DELETE CASCADE,
    UNIQUE(conversation_id,conversation_sequence),
    UNIQUE(conversation_id,sender_id,client_message_id)
);
CREATE TABLE user_blocks (
    blocker_id uuid NOT NULL REFERENCES user_profiles,
    blocked_id uuid NOT NULL REFERENCES user_profiles,
    created_at timestamptz NOT NULL,
    CHECK (blocker_id <> blocked_id),
    PRIMARY KEY(blocker_id,blocked_id)
);
CREATE INDEX chat_block_reverse_idx ON user_blocks(blocked_id,blocker_id);
CREATE TABLE user_reports (
    id uuid PRIMARY KEY,
    reporter_id uuid NOT NULL REFERENCES user_profiles,
    reported_user_id uuid NOT NULL REFERENCES user_profiles,
    flight_id bigint NOT NULL,
    conversation_id uuid NOT NULL,
    reason text NOT NULL CHECK (reason IN ('HARASSMENT','SPAM','SAFETY','OTHER')),
    description text CHECK (char_length(description) <= 500),
    message_id bigint,
    evidence text CHECK (char_length(evidence) <= 2000),
    created_at timestamptz NOT NULL,
    purge_at timestamptz NOT NULL,
    CHECK ((message_id IS NULL) = (evidence IS NULL)),
    CHECK (reporter_id <> reported_user_id)
);
CREATE INDEX chat_report_purge_idx ON user_reports(purge_at);

-- A later change back to ACTIVE/VERIFIED must not revive a terminated conversation.
CREATE FUNCTION close_ineligible_chats() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.itinerary_status = 'CANCELLED' OR NEW.verification_status NOT IN ('VERIFIED','DOCUMENT_MATCHED') THEN
        UPDATE conversations SET status='CLOSED'
        WHERE flight_id=NEW.flight_id AND NEW.user_id IN (user_low_id,user_high_id)
          AND status IN ('PENDING','ACTIVE');
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER itinerary_chat_eligibility AFTER UPDATE OF itinerary_status,verification_status ON user_itinerary
    FOR EACH ROW EXECUTE FUNCTION close_ineligible_chats();

CREATE VIEW chat_members AS
SELECT i.flight_id, i.user_id, i.itinerary_status, i.is_visible, u.name,
       (i.verification_status IN ('VERIFIED','DOCUMENT_MATCHED') AND u.age IS NOT NULL
        AND coalesce(u.name,'') ~ '[^[:space:]]' AND coalesce(u.gender,'') ~ '[^[:space:]]'
        AND coalesce(u.profession,'') ~ '[^[:space:]]' AND EXISTS
        (SELECT 1 FROM user_profile_interests t WHERE t.profile_id=u.id AND t.interest ~ '[^[:space:]]')) AS eligible
FROM user_itinerary i JOIN user_profiles u ON u.id=i.user_id;

CREATE VIEW chat_inbox AS
SELECT c.*, p.user_id AS viewer_id, p.last_read_sequence,
       CASE WHEN c.user_low_id=p.user_id THEN c.user_high_id ELSE c.user_low_id END AS peer_id,
       f.flight_number, peer.name AS peer_name,
       coalesce(me.eligible AND peer.eligible AND me.itinerary_status <> 'CANCELLED'
         AND peer.itinerary_status <> 'CANCELLED', false) AS both_eligible,
       coalesce(me.is_visible AND peer.is_visible AND me.itinerary_status='ACTIVE'
         AND peer.itinerary_status='ACTIVE', false) AS both_visible
FROM conversation_participants p JOIN conversations c ON c.id=p.conversation_id
JOIN flight_instances f ON f.id=c.flight_id
LEFT JOIN chat_members me ON me.flight_id=c.flight_id AND me.user_id=p.user_id
LEFT JOIN chat_members peer ON peer.flight_id=c.flight_id AND peer.user_id=
    CASE WHEN c.user_low_id=p.user_id THEN c.user_high_id ELSE c.user_low_id END;

