-- rollback_039.sql: undoes change sets 039-guest-mode and 039b-guest-indexes (Liquibase runs the same text through `rollback`).
-- Run it on a branch database, or in production only if you accept losing the owners' guest switches (the four users columns are
-- dropped; a second forward run starts every account at guest_visible = true again). It never drops scholar_verifications.
-- Order matters: the 039b index first (it is built on the columns), then the views, tables and columns, then the role.
-- Every statement can run twice.

DROP INDEX IF EXISTS users_guest_visible_idx;

DROP VIEW IF EXISTS guest_popular_users;
DROP VIEW IF EXISTS guest_people_search;
DROP VIEW IF EXISTS guest_reel_rank_v;
DROP VIEW IF EXISTS guest_post_tags;
DROP VIEW IF EXISTS guest_post_media;
DROP VIEW IF EXISTS guest_posts;
DROP VIEW IF EXISTS guest_users;
DROP TABLE IF EXISTS guest_reel_rank;
DROP TABLE IF EXISTS guest_post_media_rows;
DROP TABLE IF EXISTS guest_post_state;
ALTER TABLE users
  DROP COLUMN IF EXISTS guest_notice_seen_at, DROP COLUMN IF EXISTS profile_flagged,
  DROP COLUMN IF EXISTS search_indexable, DROP COLUMN IF EXISTS guest_visible;
-- A role belongs to the whole cluster. It is dropped only when nothing else uses it: no member (the guest API login) and no
-- privilege left in another database. scholar_verifications is kept (the app reads it).
DO $$ BEGIN
  IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'guest_reader')
     AND NOT EXISTS (SELECT 1 FROM pg_auth_members m JOIN pg_roles r ON r.oid = m.roleid WHERE r.rolname = 'guest_reader') THEN
    REVOKE ALL ON ALL TABLES IN SCHEMA public FROM guest_reader;
    REVOKE USAGE ON SCHEMA public FROM guest_reader;
    DROP ROLE guest_reader;
  END IF;
EXCEPTION WHEN dependent_objects_still_exist OR insufficient_privilege THEN
  RAISE NOTICE 'guest_reader is still used (another database, a login, or no privilege): left in place';
END $$;
