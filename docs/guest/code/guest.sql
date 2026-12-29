-- guest.sql — what a person who is NOT signed in may read. ADDITIVE ONLY: it adds columns, one table, views, indexes and one role. It never changes or drops what exists.
-- Table and column names are ILLUSTRATIVE: Phase 0 maps them to the real schema (users, posts, post_media, post_tags, comments, products).
-- ONE definition of "public" lives in the views below. Every guest query reads those views and nothing else. A new rule is a change to a view, never to a query.
-- Run it on a branch database first. Every statement can be run twice. In production create the two partial indexes with CREATE INDEX CONCURRENTLY, outside a transaction.

-- ───────── new columns (all NOT NULL with a constant default: metadata-only on PostgreSQL 11 and later, no table rewrite) ─────────
ALTER TABLE users
  ADD COLUMN IF NOT EXISTS guest_visible    boolean NOT NULL DEFAULT true,    -- the account owner's switch: "show my profile and posts to people who are not signed in"
  ADD COLUMN IF NOT EXISTS search_indexable boolean NOT NULL DEFAULT true,    -- the owner's switch for search engines. Narrower than guest_visible: never true for hidden accounts
  ADD COLUMN IF NOT EXISTS profile_flagged  boolean NOT NULL DEFAULT false;   -- moderation flagged the avatar, name or bio: hidden from guests until reviewed
ALTER TABLE posts    ADD COLUMN IF NOT EXISTS noindex boolean NOT NULL DEFAULT false;
ALTER TABLE products ADD COLUMN IF NOT EXISTS noindex boolean NOT NULL DEFAULT false;

-- ───────── who a guest may see ─────────
-- Fail closed: every condition must be exactly the good value. A NULL anywhere hides the row.
-- Minors are hidden from guests (and so from search engines). To change that, change age_group here and minorsVisibleToGuests in guest.ts together.
CREATE OR REPLACE VIEW guest_users WITH (security_barrier = true) AS
SELECT u.id, u.username, u.display_name, u.avatar_url, u.bio, u.verified, u.followers_count, u.following_count, u.search_indexable
  FROM users u
 WHERE u.suspended = false AND u.deleted_at IS NULL AND u.is_private = false AND u.guest_visible = true
   AND u.profile_flagged = false AND u.age_group = 'adult';

-- ───────── what a guest may see of a post or reel ─────────
-- A post with no publish time fails the comparison (NULL is never true), so it stays hidden. So does one scheduled for later.
CREATE OR REPLACE VIEW guest_posts WITH (security_barrier = true) AS
SELECT p.id, p.user_id, p.kind, p.caption, p.language, p.like_count, p.comment_count, p.published_at, p.updated_at, p.noindex, u.search_indexable AS owner_search_indexable
  FROM posts p JOIN guest_users u ON u.id = p.user_id
 WHERE p.status = 'published' AND p.deleted_at IS NULL AND p.moderation_status = 'clean' AND p.audience = 'everyone' AND p.age_restricted = false
   AND p.published_at <= now() AND (p.expires_at IS NULL OR p.expires_at > now());

-- Media: only files that finished processing AND passed moderation, and only for a post a guest may see. No public URL for anything pending or rejected.
CREATE OR REPLACE VIEW guest_post_media WITH (security_barrier = true) AS
SELECT m.post_id, m.position, m.kind, m.object_key, m.width, m.height, m.duration_ms
  FROM post_media m JOIN guest_posts p ON p.id = m.post_id
 WHERE m.ready = true AND m.moderation_status = 'clean';

CREATE OR REPLACE VIEW guest_post_tags WITH (security_barrier = true) AS
SELECT t.post_id, t.tag FROM post_tags t JOIN guest_posts p ON p.id = t.post_id;

-- Comments are read-only for guests. A comment by an author a guest may not see is left out, not shown with a blank name.
CREATE OR REPLACE VIEW guest_comments WITH (security_barrier = true) AS
SELECT c.id, c.post_id, c.user_id, c.parent_id, c.body, c.created_at, u.username, u.display_name, u.avatar_url
  FROM comments c JOIN guest_posts p ON p.id = c.post_id JOIN guest_users u ON u.id = c.user_id
 WHERE c.status = 'visible' AND c.deleted_at IS NULL;

CREATE OR REPLACE VIEW guest_products WITH (security_barrier = true) AS
SELECT pr.id, pr.seller_id, pr.title, pr.price, pr.currency, pr.status, pr.published_at, pr.updated_at, pr.noindex, u.search_indexable AS owner_search_indexable
  FROM products pr JOIN guest_users u ON u.id = pr.seller_id
 WHERE pr.status IN ('active', 'sold_out') AND pr.deleted_at IS NULL AND pr.moderation_status = 'clean' AND pr.age_restricted = false
   AND pr.published_at <= now() AND (pr.expires_at IS NULL OR pr.expires_at > now());

-- ───────── the guest reels order: one list per language, refreshed by a job every few minutes ─────────
-- It is only an ORDER. A row here never makes anything visible: G1 joins guest_posts, so a post that turned private a second ago is gone from the next page.
CREATE TABLE IF NOT EXISTS guest_reel_rank (
  language    text             NOT NULL,                       -- 'ckb', 'ar', 'kmr', 'en', and 'all' as the fallback list
  post_id     bigint           NOT NULL REFERENCES posts(id) ON DELETE CASCADE,
  score       double precision NOT NULL,
  computed_at timestamptz      NOT NULL DEFAULT now(),
  PRIMARY KEY (language, post_id)
);
CREATE INDEX IF NOT EXISTS guest_reel_rank_page_idx ON guest_reel_rank (language, score DESC, post_id DESC);

-- ───────── indexes for the public queries (partial: they hold only rows a guest could ever see) ─────────
CREATE INDEX IF NOT EXISTS posts_guest_profile_idx ON posts (user_id, published_at DESC, id DESC)
  WHERE status = 'published' AND deleted_at IS NULL AND moderation_status = 'clean' AND audience = 'everyone' AND age_restricted = false;
CREATE INDEX IF NOT EXISTS products_guest_idx ON products (published_at DESC, id DESC)
  WHERE status IN ('active', 'sold_out') AND deleted_at IS NULL AND moderation_status = 'clean' AND age_restricted = false;

-- ───────── the database role the guest API connects as: it can read the guest views and NOTHING else ─────────
DO $$ BEGIN
  IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'guest_reader') THEN CREATE ROLE guest_reader NOLOGIN; END IF;
END $$;
GRANT USAGE ON SCHEMA public TO guest_reader;                  -- already true for PUBLIC on a default install; stated here so a locked-down schema still works
GRANT SELECT ON guest_users, guest_posts, guest_post_media, guest_post_tags, guest_comments, guest_products, guest_reel_rank TO guest_reader;
-- Phase 0: give the API's login role membership:  GRANT guest_reader TO <guest_api_login>;  and let the guest API use ONLY that login.
