-- queries.sql — named parameters look like :name. Each block is one statement. Run the guest API as the guest_reader role.
-- Every statement reads guest_* views only. A hidden row and a missing row both return NO ROW, so a stranger cannot learn that something exists.
-- Cursors are keyset cursors: send back the last row's values. First page: cursor_time 'infinity', cursor_score 'Infinity', cursor_id 9223372036854775807.

-- G1. Reels page (kind 'reel') or Explore page (kind 'post') for a guest: one language list, at most 2 per author per page, best first.
--     Rows the author capped out of this page are skipped for this scroll. A hidden or deleted post never appears, even if the rank job has not run yet.
WITH cand AS (
  SELECT r.post_id, r.score, p.user_id
    FROM guest_reel_rank r JOIN guest_posts p ON p.id = r.post_id AND p.kind = :kind::text
   WHERE r.language = :language AND (r.score, r.post_id) < (:cursor_score::float8, :cursor_id::bigint)
   ORDER BY r.score DESC, r.post_id DESC
   LIMIT :limit * 4
), capped AS (
  SELECT c.post_id, c.score, c.user_id, row_number() OVER (PARTITION BY c.user_id ORDER BY c.score DESC, c.post_id DESC) AS rn FROM cand c
)
SELECT c.post_id, c.score, c.user_id FROM capped c WHERE c.rn <= 2 ORDER BY c.score DESC, c.post_id DESC LIMIT :limit;

-- G2. One post or reel by id (a shared link), with its author's public card.
SELECT p.id, p.user_id, p.kind, p.caption, p.language, p.like_count, p.comment_count, p.published_at, u.username, u.display_name, u.avatar_url, u.verified
  FROM guest_posts p JOIN guest_users u ON u.id = p.user_id
 WHERE p.id = :id;

-- G3. Media files for a page of posts (ids come from G1, G2, G5 or G8).
SELECT m.post_id, m.position, m.kind, m.object_key, m.width, m.height, m.duration_ms
  FROM guest_post_media m
 WHERE m.post_id = ANY(:ids::bigint[])
 ORDER BY m.post_id, m.position;

-- G4. A public profile by username (any letter case), with the number of posts a guest can actually see.
SELECT u.id, u.username, u.display_name, u.avatar_url, u.bio, u.verified, u.followers_count, u.following_count,
       (SELECT count(*) FROM guest_posts gp WHERE gp.user_id = u.id) AS posts_count
  FROM guest_users u
 WHERE lower(u.username) = lower(:username);

-- G5. The posts on a public profile, newest first.
SELECT p.id, p.kind, p.caption, p.like_count, p.comment_count, p.published_at
  FROM guest_posts p
 WHERE p.user_id = :user_id AND (p.published_at, p.id) < (:cursor_time::timestamptz, :cursor_id::bigint)
 ORDER BY p.published_at DESC, p.id DESC
 LIMIT :limit;

-- G6. Products, newest first. Pass a seller id to see one store, or NULL for everything.
SELECT pr.id, pr.seller_id, pr.title, pr.price, pr.currency, pr.status, pr.published_at
  FROM guest_products pr
 WHERE (:seller_id::bigint IS NULL OR pr.seller_id = :seller_id::bigint) AND (pr.published_at, pr.id) < (:cursor_time::timestamptz, :cursor_id::bigint)
 ORDER BY pr.published_at DESC, pr.id DESC
 LIMIT :limit;

-- G7. One product by id, with its seller's public card.
SELECT pr.id, pr.seller_id, pr.title, pr.price, pr.currency, pr.status, pr.published_at, u.username, u.display_name, u.avatar_url, u.verified
  FROM guest_products pr JOIN guest_users u ON u.id = pr.seller_id
 WHERE pr.id = :id;

-- G8. A tag page, newest first.
SELECT p.id, p.kind, p.caption, p.published_at
  FROM guest_post_tags t JOIN guest_posts p ON p.id = t.post_id
 WHERE t.tag = :tag AND (p.published_at, p.id) < (:cursor_time::timestamptz, :cursor_id::bigint)
 ORDER BY p.published_at DESC, p.id DESC
 LIMIT :limit;

-- G9. Top-level comments on a post a guest may see, oldest first. Read only.
SELECT c.id, c.user_id, c.body, c.created_at, c.username, c.display_name, c.avatar_url
  FROM guest_comments c
 WHERE c.post_id = :post_id AND c.parent_id IS NULL AND (c.created_at, c.id) > (:cursor_time::timestamptz, :cursor_id::bigint)
 ORDER BY c.created_at, c.id
 LIMIT :limit;

-- G10. Search people by the start of a username or display name. The app lower-cases the text and refuses fewer than 2 characters.
--      starts_with() reads % and _ as plain characters, so the person cannot turn it into a wildcard scan.
SELECT u.id, u.username, u.display_name, u.avatar_url, u.verified, u.followers_count
  FROM guest_users u
 WHERE starts_with(lower(u.username), :q) OR starts_with(lower(u.display_name), :q)
 ORDER BY u.followers_count DESC, u.id
 LIMIT :limit;

-- G11. Sitemap shard: posts that search engines may index, in the order they changed.
SELECT p.id, p.updated_at
  FROM guest_posts p
 WHERE p.owner_search_indexable AND NOT p.noindex AND (p.updated_at, p.id) > (:cursor_time::timestamptz, :cursor_id::bigint)
 ORDER BY p.updated_at, p.id
 LIMIT :limit;

-- G12. Sitemap shard: profiles that search engines may index.
SELECT u.id, u.username
  FROM guest_users u
 WHERE u.search_indexable AND u.id > :cursor_id::bigint
 ORDER BY u.id
 LIMIT :limit;

-- G13. Sitemap shard: products that search engines may index.
SELECT pr.id, pr.updated_at
  FROM guest_products pr
 WHERE pr.owner_search_indexable AND NOT pr.noindex AND (pr.updated_at, pr.id) > (:cursor_time::timestamptz, :cursor_id::bigint)
 ORDER BY pr.updated_at, pr.id
 LIMIT :limit;

-- G14. Popular public people for the Explore page, most followed first. Keyset cursor = the last row's followers_count and id. First page: both 9223372036854775807.
SELECT u.id, u.username, u.display_name, u.avatar_url, u.verified, u.followers_count
  FROM guest_users u
 WHERE (u.followers_count::bigint, u.id) < (:cursor_followers::bigint, :cursor_id::bigint)
 ORDER BY u.followers_count DESC, u.id DESC
 LIMIT :limit;
