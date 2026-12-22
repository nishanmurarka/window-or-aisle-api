CREATE TABLE user_profiles (
    id uuid PRIMARY KEY,
    name varchar(100) NOT NULL CHECK (name ~ '[^[:space:]]'),
    age integer NOT NULL CHECK (age BETWEEN 18 AND 120),
    gender varchar(50),
    profession varchar(100),
    created_at timestamptz NOT NULL
);

CREATE TABLE user_profile_interests (
    profile_id uuid NOT NULL REFERENCES user_profiles (id) ON DELETE CASCADE,
    interest_index integer NOT NULL CHECK (interest_index BETWEEN 0 AND 19),
    interest varchar(50) NOT NULL CHECK (interest ~ '[^[:space:]]'),
    PRIMARY KEY (profile_id, interest_index)
);
