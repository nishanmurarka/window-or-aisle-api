ALTER TABLE user_itinerary
    ADD COLUMN verification_method VARCHAR(20);

ALTER TABLE user_itinerary
    DROP CONSTRAINT ck_verification_status,
    ADD CONSTRAINT ck_verification_status CHECK (verification_status IN
        ('UNVERIFIED', 'PENDING', 'VERIFIED', 'DOCUMENT_MATCHED', 'REJECTED')),
    ADD CONSTRAINT ck_verification_method CHECK (
        verification_method IS NULL OR verification_method IN ('BARCODE')
    );
