ALTER TABLE flight_instances
    ADD COLUMN discovery_revision BIGINT NOT NULL DEFAULT 0;

CREATE TABLE user_itinerary_intentions (
    itinerary_id BIGINT NOT NULL REFERENCES user_itinerary(id) ON DELETE CASCADE,
    intention VARCHAR(32) NOT NULL,
    PRIMARY KEY (itinerary_id, intention),
    CONSTRAINT ck_itinerary_intention CHECK (intention IN (
        'AIRPORT_COFFEE',
        'SHARE_A_RIDE',
        'CASUAL_CONVERSATION',
        'PROFESSIONAL_NETWORKING',
        'EXPLORE_DESTINATION',
        'JUST_BROWSING'
    ))
);
