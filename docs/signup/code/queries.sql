-- queries.sql — named parameters look like :name. Each block is one statement, except C3 (two statements in ONE transaction).
-- Run each under READ COMMITTED. Phone numbers only ever appear here as HMAC bytes.

-- C1. Start a sign-up session right after the one-time code was verified.
--     Returns no session while the number or the device is cooling down (an earlier under-13 attempt) or when the number already has an account.
--     An older unfinished session for the same number is replaced.
WITH cool AS (
  SELECT 1 FROM signup_cooldowns c
   WHERE c.blocked_until > now() AND c.key_hash IN (:phone_hmac::bytea, :device_hash::bytea)
), existing AS (
  SELECT 1 FROM users WHERE phone_hmac = :phone_hmac::bytea
), old AS (
  DELETE FROM signup_sessions WHERE phone_hmac = :phone_hmac::bytea
     AND NOT EXISTS (SELECT 1 FROM cool) AND NOT EXISTS (SELECT 1 FROM existing)
), fresh AS (
  INSERT INTO signup_sessions (phone_hmac, phone_hmac_version, phone_enc, device_hash)
  SELECT :phone_hmac::bytea, :version::smallint, :phone_enc::bytea, :device_hash::bytea
   WHERE NOT EXISTS (SELECT 1 FROM cool) AND NOT EXISTS (SELECT 1 FROM existing)
  RETURNING id, expires_at
)
SELECT (SELECT id FROM fresh) AS session_id, (SELECT expires_at FROM fresh) AS expires_at,
       EXISTS (SELECT 1 FROM cool) AS cooling_down, EXISTS (SELECT 1 FROM existing) AS account_exists;

-- C2. Which of these usernames are NOT available? Returns only the unavailable ones, with the reason.
--     A name held by this same session counts as available.
SELECT z.u AS username, z.why
  FROM (SELECT t.u,
               CASE WHEN EXISTS (SELECT 1 FROM users x WHERE lower(x.username) = t.u) THEN 'taken'
                    WHEN EXISTS (SELECT 1 FROM reserved_usernames r WHERE r.skeleton = username_skeleton(t.u)) THEN 'reserved'
                    WHEN EXISTS (SELECT 1 FROM username_reservations v WHERE v.username = t.u AND v.expires_at > now()
                                    AND v.session_id <> :sid::uuid) THEN 'held'
               END AS why
          FROM (SELECT DISTINCT unnest(:usernames::text[]) AS u) AS t) z
 WHERE z.why IS NOT NULL
 ORDER BY z.u;

-- C3a. Reserve a username for 10 minutes. Step 1: let go of this session's old pick and of an expired hold on the same name.
DELETE FROM username_reservations WHERE session_id = :sid::uuid OR (username = :username AND expires_at <= now());
-- C3b. Step 2 (same transaction): take it. No row back = somebody else has it, it is reserved, or the session is not valid.
INSERT INTO username_reservations (username, session_id, expires_at)
SELECT :username, s.id, now() + interval '10 minutes'
  FROM signup_sessions s
 WHERE s.id = :sid::uuid AND s.expires_at > now()
   AND NOT EXISTS (SELECT 1 FROM users x WHERE lower(x.username) = :username)
   AND NOT EXISTS (SELECT 1 FROM reserved_usernames r WHERE r.skeleton = username_skeleton(:username))
ON CONFLICT (username) DO NOTHING
RETURNING username, expires_at;

-- C4. Create the account. One statement: user row, then the session (and its reservation) is deleted. Either everything happens or nothing.
--     The age group and the phone-discovery default are decided HERE from the birth date, never taken from the app.
--     :today is the UTC date. Under 13 on :today = no account (the app should have blocked earlier; this is the backstop).
WITH s AS (
  SELECT * FROM signup_sessions
   WHERE id = :sid::uuid AND expires_at > now() AND first_name IS NOT NULL AND username IS NOT NULL AND birth_date IS NOT NULL
     AND birth_date <= :today::date - interval '13 years'
   FOR UPDATE
), r AS (
  SELECT 1 FROM username_reservations v JOIN s ON v.session_id = s.id AND v.username = s.username WHERE v.expires_at > now()
), ins AS (
  INSERT INTO users (first_name, last_name, name_search_key, username, password_hash, phone_hmac, phone_hmac_version, phone_enc,
                     birth_date, age_group, locale, discoverable_by_phone, onboarding_step)
  SELECT s.first_name, s.last_name, :name_search_key, s.username, :password_hash, s.phone_hmac, s.phone_hmac_version, s.phone_enc,
         s.birth_date,
         CASE WHEN s.birth_date <= :today::date - interval '18 years' THEN 'adult' ELSE 'minor' END,
         :locale,
         CASE WHEN s.birth_date <= :today::date - interval '18 years' THEN :adult_default ELSE 'nobody' END,
         'interests'
    FROM s WHERE EXISTS (SELECT 1 FROM r)
  RETURNING id, age_group, discoverable_by_phone
), gone AS (
  DELETE FROM signup_sessions WHERE id = :sid::uuid AND EXISTS (SELECT 1 FROM ins)
)
SELECT id AS user_id, age_group, discoverable_by_phone FROM ins;

-- C5. The person turned out to be under 13: delete the session (and the birth date with it) and block this number and device for a while.
WITH d AS (
  DELETE FROM signup_sessions WHERE id = :sid::uuid RETURNING phone_hmac, device_hash
)
INSERT INTO signup_cooldowns (key_hash, kind, blocked_until)
SELECT k.h, k.kind, :until::timestamptz
  FROM d, LATERAL (VALUES (d.phone_hmac, 'phone'), (d.device_hash, 'device')) AS k(h, kind)
 WHERE k.h IS NOT NULL
ON CONFLICT (key_hash) DO UPDATE SET blocked_until = GREATEST(signup_cooldowns.blocked_until, EXCLUDED.blocked_until)
RETURNING kind;

-- C6. Save the topics the person picked ("more of" and "less of"). Replaces the previous choice. Unknown or inactive topics are ignored.
--     A topic in both lists is saved as "less".
WITH wanted AS (
  SELECT DISTINCT ON (k.id) k.id AS topic_id, k.kind
    FROM (SELECT unnest(:more::text[]) AS id, 'more' AS kind UNION ALL SELECT unnest(:less::text[]), 'less') k
    JOIN interest_topics t ON t.id = k.id AND t.active
   ORDER BY k.id, (k.kind = 'less') DESC
), gone AS (
  DELETE FROM user_interests ui WHERE ui.user_id = :me AND NOT EXISTS (SELECT 1 FROM wanted w WHERE w.topic_id = ui.topic_id) RETURNING 1
), put AS (
  INSERT INTO user_interests (user_id, topic_id, kind)
  SELECT :me, topic_id, kind FROM wanted
  ON CONFLICT (user_id, topic_id) DO UPDATE SET kind = EXCLUDED.kind, chosen_at = now()
  RETURNING 1
)
SELECT (SELECT count(*) FROM put) AS saved, (SELECT count(*) FROM gone) AS removed;

-- C7. Which of these numbers belong to people the viewer may be shown? Input: up to 500 HMACs in the order the phone sent them.
--     Returns the position in that list and the account. Never returns: the viewer, suspended people, people who chose "nobody", "mutual" people who do not
--     have the viewer's number, the other age group, anyone blocked in either direction, anyone already followed or requested, or dismissed accounts.
SELECT (h.ord - 1)::int AS upload_index, u.id AS candidate_id
  FROM unnest(:hmacs::bytea[]) WITH ORDINALITY AS h(hm, ord)
  JOIN users me ON me.id = :me
  JOIN users u ON u.phone_hmac = h.hm AND u.phone_hmac_version = :version::smallint
 WHERE NOT me.suspended AND u.id <> me.id AND NOT u.suspended
   AND u.age_group = me.age_group
   AND u.discoverable_by_phone <> 'nobody'
   AND (u.discoverable_by_phone = 'everyone'
        OR EXISTS (SELECT 1 FROM contact_edges e WHERE e.owner_id = u.id AND e.number_hmac = me.phone_hmac))
   AND NOT EXISTS (SELECT 1 FROM follows f WHERE f.follower_id = me.id AND f.followee_id = u.id)
   AND NOT EXISTS (SELECT 1 FROM blocks b WHERE (b.blocker_id = me.id AND b.blocked_id = u.id) OR (b.blocker_id = u.id AND b.blocked_id = me.id))
   AND NOT EXISTS (SELECT 1 FROM suggestion_dismissals d WHERE d.user_id = me.id AND d.candidate_id = u.id
                      AND (d.forever OR d.dismissed_at > now() - interval '60 days'))
 ORDER BY h.ord
 LIMIT :n;

-- C8. Remember the viewer's contact numbers (HMACs only) so we can tell them when a contact joins, and so "mutual" works.
--     Stored ONLY when contact sync is on AND the person chose "notify me when contacts join" or "mutual". Their own number is skipped. New numbers are added only while the person holds fewer than :max_edges.
INSERT INTO contact_edges (owner_id, number_hmac, hmac_version)
SELECT me.id, x.h, :version::smallint
  FROM users me, (SELECT DISTINCT unnest(:hmacs::bytea[]) AS h) x
 WHERE me.id = :me AND NOT me.suspended AND me.contacts_sync_enabled
   AND (me.notify_contact_joined OR me.discoverable_by_phone = 'mutual')
   AND x.h IS DISTINCT FROM me.phone_hmac
   AND (EXISTS (SELECT 1 FROM contact_edges k WHERE k.owner_id = me.id AND k.number_hmac = x.h)          -- numbers we already hold are always refreshed
        OR (SELECT count(*) FROM contact_edges c WHERE c.owner_id = me.id) < :max_edges)                -- new ones only while under the cap (checked at the start of the statement)
ON CONFLICT (owner_id, number_hmac) DO UPDATE SET seen_at = now(), hmac_version = EXCLUDED.hmac_version
RETURNING number_hmac;

-- C9. A new account was created: who has this number in their contacts and asked to be told? Same visibility rules as C7. Newest edge first.
SELECT o.id AS owner_id
  FROM users n
  JOIN contact_edges e ON e.number_hmac = n.phone_hmac
  JOIN users o ON o.id = e.owner_id
 WHERE n.id = :new_user AND o.id <> n.id
   AND o.notify_contact_joined AND NOT o.suspended AND NOT n.suspended
   AND o.age_group = n.age_group
   AND n.discoverable_by_phone <> 'nobody'
   AND (n.discoverable_by_phone = 'everyone'
        OR EXISTS (SELECT 1 FROM contact_edges back WHERE back.owner_id = n.id AND back.number_hmac = o.phone_hmac))
   AND NOT EXISTS (SELECT 1 FROM follows f WHERE f.follower_id = o.id AND f.followee_id = n.id)
   AND NOT EXISTS (SELECT 1 FROM blocks b WHERE (b.blocker_id = o.id AND b.blocked_id = n.id) OR (b.blocker_id = n.id AND b.blocked_id = o.id))
 ORDER BY e.seen_at DESC, o.id
 LIMIT :n;

-- C10. "Disconnect contacts and delete what you uploaded": removes every stored number and switches the contact features off.
WITH e AS (DELETE FROM contact_edges WHERE owner_id = :me RETURNING 1),
     u AS (UPDATE users SET contacts_sync_enabled = false, contacts_synced_at = NULL, notify_contact_joined = false
            WHERE id = :me RETURNING 1)
SELECT (SELECT count(*) FROM e) AS edges_deleted, (SELECT count(*) FROM u) AS users_updated;

-- C11. Account deletion: also erase every other person's stored copy of THIS person's number. (This person's own edges go with the user row.)
DELETE FROM contact_edges WHERE number_hmac = (SELECT phone_hmac FROM users WHERE id = :me) RETURNING owner_id;

-- C12. Nightly clean-up: expired sign-up sessions (their reservations go with them), old cooldowns, contact numbers not refreshed for 90 days.
WITH s AS (DELETE FROM signup_sessions WHERE expires_at < now() RETURNING 1),
     c AS (DELETE FROM signup_cooldowns WHERE blocked_until < now() - interval '1 day' RETURNING 1),
     e AS (DELETE FROM contact_edges WHERE seen_at < now() - interval '90 days' RETURNING 1)
SELECT (SELECT count(*) FROM s) AS sessions, (SELECT count(*) FROM c) AS cooldowns, (SELECT count(*) FROM e) AS edges;
