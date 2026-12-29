-- rollback.sql — undoes signup.sql. Run it on a branch database ONLY: it drops the new columns and everything stored in them.
-- Phase 0: delete from the DROP COLUMN list every column that already existed before signup.sql (for example username or password_hash). Those must stay.
DROP TABLE IF EXISTS contact_edges;
DROP TABLE IF EXISTS user_interests;
DROP TABLE IF EXISTS interest_topic_tags;
DROP TABLE IF EXISTS interest_topics;
DROP TABLE IF EXISTS signup_cooldowns;
DROP TABLE IF EXISTS username_reservations;
DROP TABLE IF EXISTS signup_sessions;
DROP TRIGGER IF EXISTS users_username_rules ON users;
DROP FUNCTION IF EXISTS users_check_username();
DROP TABLE IF EXISTS reserved_usernames;
ALTER TABLE users
  DROP CONSTRAINT IF EXISTS users_minor_not_discoverable,
  DROP COLUMN IF EXISTS onboarding_step, DROP COLUMN IF EXISTS notify_contact_joined, DROP COLUMN IF EXISTS contacts_synced_at,
  DROP COLUMN IF EXISTS contacts_sync_enabled, DROP COLUMN IF EXISTS discoverable_by_phone, DROP COLUMN IF EXISTS locale, DROP COLUMN IF EXISTS birth_date,
  DROP COLUMN IF EXISTS phone_enc, DROP COLUMN IF EXISTS phone_hmac_version, DROP COLUMN IF EXISTS phone_hmac, DROP COLUMN IF EXISTS password_hash,
  DROP COLUMN IF EXISTS username, DROP COLUMN IF EXISTS name_search_key, DROP COLUMN IF EXISTS full_name, DROP COLUMN IF EXISTS last_name, DROP COLUMN IF EXISTS first_name;
DROP INDEX IF EXISTS users_username_lower_uq;
DROP INDEX IF EXISTS users_phone_hmac_uq;
DROP FUNCTION IF EXISTS username_skeleton(text);
