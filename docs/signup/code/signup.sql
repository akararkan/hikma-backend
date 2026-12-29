-- signup.sql — sign-up, names, usernames, interests and phone-contact discovery. ADDITIVE ONLY.
-- `users` and `follows` already exist: this file ADDS columns and tables, it never recreates or drops anything.
-- Table and column names are ILLUSTRATIVE: Phase 0 maps them to the real schema (for example the real password and tag columns).
-- Run it on a branch database first. Every statement can be run twice.

-- ───────── look-alike folding, the same rule as usernameSkeleton() in signup.ts ─────────
CREATE OR REPLACE FUNCTION username_skeleton(k text) RETURNS text
LANGUAGE sql IMMUTABLE PARALLEL SAFE AS $$
  SELECT replace(replace(translate(replace(replace(k, '.', ''), '_', ''), '01345789i', 'oleastbgl'), 'rn', 'm'), 'vv', 'w')
$$;

-- ───────── users: new columns ─────────
ALTER TABLE users
  ADD COLUMN IF NOT EXISTS first_name text,
  ADD COLUMN IF NOT EXISTS last_name text,
  ADD COLUMN IF NOT EXISTS full_name text GENERATED ALWAYS AS
    (CASE WHEN last_name IS NULL OR last_name = '' THEN first_name ELSE first_name || ' ' || last_name END) STORED,
  ADD COLUMN IF NOT EXISTS name_search_key text,                 -- nameSearchKey() from signup.ts: folds ی/ي, ک/ك and so on for people search
  ADD COLUMN IF NOT EXISTS username text,                        -- stored lowercase, Latin only
  ADD COLUMN IF NOT EXISTS password_hash text,
  ADD COLUMN IF NOT EXISTS phone_hmac bytea,                     -- HMAC-SHA256(pepper, E.164): the matching key. A plain hash would be reversible.
  ADD COLUMN IF NOT EXISTS phone_hmac_version smallint,
  ADD COLUMN IF NOT EXISTS phone_enc bytea,                      -- the number itself, encrypted by the app: needed to send codes, never used for matching
  ADD COLUMN IF NOT EXISTS birth_date date,
  ADD COLUMN IF NOT EXISTS locale text,
  ADD COLUMN IF NOT EXISTS discoverable_by_phone text NOT NULL DEFAULT 'nobody'
    CHECK (discoverable_by_phone IN ('everyone', 'mutual', 'nobody')),   -- existing users start at 'nobody': nobody is exposed by this migration
  ADD COLUMN IF NOT EXISTS contacts_sync_enabled boolean NOT NULL DEFAULT false,
  ADD COLUMN IF NOT EXISTS contacts_synced_at timestamptz,
  ADD COLUMN IF NOT EXISTS notify_contact_joined boolean NOT NULL DEFAULT false,
  ADD COLUMN IF NOT EXISTS onboarding_step text;

-- A minor can never be discoverable by phone. Every existing row already satisfies this (the default is 'nobody').
DO $$ BEGIN
  IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'users_minor_not_discoverable') THEN
    ALTER TABLE users ADD CONSTRAINT users_minor_not_discoverable CHECK (age_group <> 'minor' OR discoverable_by_phone = 'nobody');
  END IF;
END $$;
CREATE UNIQUE INDEX IF NOT EXISTS users_username_lower_uq ON users (lower(username)) WHERE username IS NOT NULL;
CREATE UNIQUE INDEX IF NOT EXISTS users_phone_hmac_uq ON users (phone_hmac) WHERE phone_hmac IS NOT NULL;

-- ───────── reserved usernames (second line of defence; the app checks first) ─────────
-- The list must equal RESERVED_USERNAMES in signup.ts (the test compares them). Skeletons are stored, so a.d.m.i.n and adm1n are caught too.
CREATE TABLE IF NOT EXISTS reserved_usernames (skeleton text PRIMARY KEY);
INSERT INTO reserved_usernames (skeleton)
SELECT DISTINCT username_skeleton(w) FROM unnest(ARRAY[
  'admin', 'administrator', 'root', 'support', 'help', 'helpdesk', 'security', 'official', 'verified', 'staff', 'team', 'moderator', 'mod', 'system',
  'null', 'undefined', 'api', 'www', 'mail', 'info', 'contact', 'abuse', 'press', 'legal', 'privacy', 'terms', 'login', 'logout', 'signup', 'register',
  'settings', 'explore', 'search', 'reels', 'stories', 'story', 'chat', 'messages', 'notifications', 'activity', 'anonymous', 'everyone', 'here', 'me', 'you',
  'user', 'users', 'profile', 'home', 'feed', 'tags', 'tag', 'hashtag', 'hashtags', 'create', 'new', 'edit', 'delete', 'post', 'posts',
  'nibras', 'nibrasapp', 'nibrasofficial', 'nibrassupport', 'nibrasteam', 'nibrashelp', 'nibrassecurity']) AS w
ON CONFLICT DO NOTHING;

-- The username rules, checked in a trigger instead of a CHECK constraint on purpose: they run only when a username is set or changed,
-- so an old row such as "Legacy_User" can still be updated for any other reason.
CREATE OR REPLACE FUNCTION users_check_username() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
  IF NEW.username IS NULL OR (TG_OP = 'UPDATE' AND NEW.username IS NOT DISTINCT FROM OLD.username) THEN RETURN NEW; END IF;
  IF NOT (NEW.username ~ '^[a-z0-9._]{3,30}$' AND NEW.username !~ '^[._]' AND NEW.username !~ '[._]$' AND NEW.username !~ '\.\.'
          AND regexp_replace(NEW.username, '[._]', '', 'g') !~ '^[0-9]+$'
          AND length(regexp_replace(NEW.username, '[^0-9]', '', 'g')) <= 6) THEN
    RAISE EXCEPTION 'invalid username' USING ERRCODE = '23514';
  END IF;
  IF coalesce(current_setting('nibras.allow_reserved', true), '') <> 'on'      -- an admin creating the official account sets this for one transaction
     AND EXISTS (SELECT 1 FROM reserved_usernames r WHERE r.skeleton = username_skeleton(NEW.username)) THEN
    RAISE EXCEPTION 'reserved username' USING ERRCODE = '23514';
  END IF;
  RETURN NEW;
END $$;
DROP TRIGGER IF EXISTS users_username_rules ON users;
CREATE TRIGGER users_username_rules BEFORE INSERT OR UPDATE OF username ON users FOR EACH ROW EXECUTE FUNCTION users_check_username();

-- ───────── sign-up in progress (before the account exists) ─────────
CREATE TABLE IF NOT EXISTS signup_sessions (
  id                 uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  phone_hmac         bytea NOT NULL,
  phone_hmac_version smallint NOT NULL,
  phone_enc          bytea NOT NULL,
  device_hash        bytea,                                   -- hash of the device id, only to enforce the under-13 cooldown
  first_name         text, last_name text, birth_date date, username text,
  created_at         timestamptz NOT NULL DEFAULT now(),
  expires_at         timestamptz NOT NULL DEFAULT now() + interval '1 hour'
);
CREATE INDEX IF NOT EXISTS signup_sessions_phone ON signup_sessions (phone_hmac);
CREATE INDEX IF NOT EXISTS signup_sessions_expiry ON signup_sessions (expires_at);

CREATE TABLE IF NOT EXISTS username_reservations (
  username   text PRIMARY KEY CHECK (username ~ '^[a-z0-9._]{3,30}$'),
  session_id uuid NOT NULL REFERENCES signup_sessions(id) ON DELETE CASCADE,
  expires_at timestamptz NOT NULL
);
CREATE INDEX IF NOT EXISTS username_reservations_session ON username_reservations (session_id);

-- Under-13 attempts: only a hash of the number and of the device, never the birth date.
CREATE TABLE IF NOT EXISTS signup_cooldowns (
  key_hash      bytea PRIMARY KEY,
  kind          text NOT NULL CHECK (kind IN ('phone', 'device')),
  blocked_until timestamptz NOT NULL
);

-- ───────── interests: what the person wants to see ─────────
CREATE TABLE IF NOT EXISTS interest_topics (
  id         text PRIMARY KEY CHECK (id ~ '^[a-z0-9_]{2,40}$'),
  sort_order integer NOT NULL DEFAULT 0,
  active     boolean NOT NULL DEFAULT true                    -- labels and icons live in the app's localisation files, not here
);
CREATE TABLE IF NOT EXISTS interest_topic_tags (               -- which tags a topic expands to when the feed asks for it
  topic_id text NOT NULL REFERENCES interest_topics(id) ON DELETE CASCADE,
  tag_id   bigint NOT NULL,                                    -- Phase 0: add the foreign key to the real tags table
  PRIMARY KEY (topic_id, tag_id)
);
CREATE TABLE IF NOT EXISTS user_interests (
  user_id   bigint NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  topic_id  text   NOT NULL REFERENCES interest_topics(id),
  kind      text   NOT NULL CHECK (kind IN ('more', 'less')),
  chosen_at timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (user_id, topic_id)
);

-- ───────── phone contacts: only for people who asked to be told when contacts join, or who chose "mutual" ─────────
CREATE TABLE IF NOT EXISTS contact_edges (
  owner_id     bigint NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  number_hmac  bytea  NOT NULL,                                -- the HMAC of a number in the owner's address book. No name, no number.
  hmac_version smallint NOT NULL,
  seen_at      timestamptz NOT NULL DEFAULT now(),             -- refreshed on every sync; rows not seen for 90 days are purged
  PRIMARY KEY (owner_id, number_hmac)
);
CREATE INDEX IF NOT EXISTS contact_edges_by_number ON contact_edges (number_hmac);
