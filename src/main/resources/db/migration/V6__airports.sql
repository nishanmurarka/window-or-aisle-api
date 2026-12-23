CREATE TABLE airports (
    id bigint PRIMARY KEY,
    iata_code varchar(3) NOT NULL UNIQUE CHECK (iata_code ~ '^[A-Z]{3}$'),
    icao_code varchar(4) CHECK (icao_code IS NULL OR icao_code ~ '^[A-Z0-9]{4}$'),
    name varchar(200) NOT NULL CHECK (name ~ '[^[:space:]]'),
    city varchar(150),
    country_code varchar(2) NOT NULL CHECK (country_code ~ '^[A-Z]{2}$'),
    updated_at timestamptz NOT NULL DEFAULT now()
);
