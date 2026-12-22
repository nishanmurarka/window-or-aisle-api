CREATE TABLE itineraries (
    id uuid PRIMARY KEY,
    user_id uuid NOT NULL REFERENCES user_profiles(id),
    origin_airport varchar(3) NOT NULL CHECK (origin_airport ~ '^[A-Z]{3}$'),
    destination_airport varchar(3) NOT NULL CHECK (destination_airport ~ '^[A-Z]{3}$' AND destination_airport <> origin_airport),
    departure_at timestamptz NOT NULL,
    airline_code varchar(3) NOT NULL CHECK (airline_code ~ '^[A-Z0-9]{2,3}$'),
    flight_number varchar(12),
    flight_key varchar(12) GENERATED ALWAYS AS (coalesce(flight_number, '')) STORED,
    discoverable boolean NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE(user_id, origin_airport, destination_airport, departure_at, airline_code, flight_key)
);
CREATE INDEX itinerary_match_idx ON itineraries(origin_airport,destination_airport,airline_code,departure_at) WHERE discoverable;
