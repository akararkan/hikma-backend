-- rollback.sql — undoes guest.sql. Run it on a branch database ONLY: it drops the new columns, the rank table and the views.
-- Phase 0: delete from the DROP COLUMN list every column that already existed before guest.sql (for example profile_flagged or noindex). Those must stay.
DROP VIEW IF EXISTS guest_comments;
DROP VIEW IF EXISTS guest_post_tags;
DROP VIEW IF EXISTS guest_post_media;
DROP VIEW IF EXISTS guest_posts;
DROP VIEW IF EXISTS guest_products;
DROP VIEW IF EXISTS guest_users;
DROP TABLE IF EXISTS guest_reel_rank;
DROP INDEX IF EXISTS posts_guest_profile_idx;
DROP INDEX IF EXISTS products_guest_idx;
ALTER TABLE products DROP COLUMN IF EXISTS noindex;
ALTER TABLE posts DROP COLUMN IF EXISTS noindex;
ALTER TABLE users DROP COLUMN IF EXISTS profile_flagged, DROP COLUMN IF EXISTS search_indexable, DROP COLUMN IF EXISTS guest_visible;
-- A role belongs to the whole cluster. This drops it only when no other database still uses it.
DO $$ BEGIN
  IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'guest_reader') THEN
    REVOKE USAGE ON SCHEMA public FROM guest_reader;
    DROP ROLE guest_reader;
  END IF;
EXCEPTION WHEN dependent_objects_still_exist THEN RAISE NOTICE 'guest_reader is still used in another database: left in place';
END $$;
