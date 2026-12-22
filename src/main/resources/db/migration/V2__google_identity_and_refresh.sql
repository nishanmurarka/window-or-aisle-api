ALTER TABLE user_profiles
    ALTER COLUMN name DROP NOT NULL,
    ALTER COLUMN age DROP NOT NULL,
    ADD COLUMN issuer text,
    ADD COLUMN subject text,
    ADD COLUMN email text,
    ADD COLUMN provider_name text,
    ADD COLUMN picture_url text,
    ADD COLUMN last_login_at timestamptz,
    ADD UNIQUE (issuer, subject);

CREATE TABLE refresh_tokens (
    id uuid PRIMARY KEY,
    user_id uuid NOT NULL REFERENCES user_profiles(id),
    token_hash varchar(64) NOT NULL UNIQUE,
    family_id uuid NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    expires_at timestamptz NOT NULL,
    consumed_at timestamptz,
    revoked_at timestamptz
);
CREATE INDEX refresh_family_idx ON refresh_tokens(family_id);
CREATE INDEX refresh_expiry_idx ON refresh_tokens(expires_at);
