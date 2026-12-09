-- Accounts are global, so an email cannot identify different accounts in
-- different facilities. Existing accounts remain valid without an email.
ALTER TABLE medora.user_account ADD COLUMN email VARCHAR(254);

CREATE UNIQUE INDEX uq_user_account_email
    ON medora.user_account (lower(email)) WHERE email IS NOT NULL;

ALTER TABLE medora.user_account ADD CONSTRAINT ck_user_account_email_not_blank
    CHECK (email IS NULL OR (email = btrim(email) AND email <> ''));
