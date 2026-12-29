package ak.dev.nibras.app.signup.data;

/**
 * Every SQL statement of the phone sign-up, interests and contact-discovery features, as constants.
 *
 * <p>This is docs/signup/BRIEF.md Appendix B (queries C1–C12) mapped onto the real schema (docs/signup/PHASE0_REPORT.md):
 * uuid ids, {@code user_follows(follower_id, following_id)}, {@code user_blocks}, {@code follow_requests}, and "suspended" meaning
 * {@code suspended_until} in the future or {@code deleted_at} set. Phone numbers appear only as HMAC <b>hex strings</b>
 * (same HMAC as {@code PhoneService}); no query ever returns one.</p>
 *
 * <p>Rules for this file: parameters only (named {@code :name}, bound through {@code NamedParameterJdbcTemplate}), never string-built;
 * lists travel as one comma-joined string and are split inside SQL with {@code string_to_array} (values are hex / {@code [a-z0-9._]}
 * / topic ids, none can contain a comma); each constant is one statement, so it is atomic. {@code src/test/sql/signup_test.py} copies
 * these constants out at run time and runs them on a throwaway database, so a changed query is what gets tested.</p>
 */
public final class SignupQueries {

    private SignupQueries() {}

    /**
     * C1. Start a sign-up session right after the one-time code was verified. No session while the number or the device is cooling
     * down (an earlier under-13 attempt) or when the number already has an account. An older unfinished session for the same number
     * is replaced. Params: phone_hmac, version, phone_enc (bytea), device_hash (nullable).
     */
    public static final String C1_START_SESSION = """
            WITH cool AS (
              SELECT 1 FROM signup_cooldowns c
               WHERE c.blocked_until > now() AND c.key_hash IN (CAST(:phone_hmac AS text), CAST(:device_hash AS text))
            ), existing AS (
              SELECT 1 FROM users WHERE phone_hmac = CAST(:phone_hmac AS text)   -- includes accounts in their deletion grace: the number is still bound to them
            ), old AS (
              DELETE FROM signup_sessions WHERE phone_hmac = CAST(:phone_hmac AS text)
                 AND NOT EXISTS (SELECT 1 FROM cool) AND NOT EXISTS (SELECT 1 FROM existing)
            ), fresh AS (
              INSERT INTO signup_sessions (phone_hmac, phone_hmac_version, phone_enc, device_hash)
              SELECT CAST(:phone_hmac AS text), CAST(:version AS smallint), :phone_enc, CAST(:device_hash AS text)
               WHERE NOT EXISTS (SELECT 1 FROM cool) AND NOT EXISTS (SELECT 1 FROM existing)
              RETURNING id, expires_at
            )
            SELECT (SELECT id FROM fresh) AS session_id, (SELECT expires_at FROM fresh) AS expires_at,
                   EXISTS (SELECT 1 FROM cool) AS cooling_down, EXISTS (SELECT 1 FROM existing) AS account_exists
            """;

    /**
     * C2. Which of these usernames are NOT available? Only the unavailable ones, with the reason. A name held by this same session
     * counts as available. Params: sid (uuid), usernames (comma-joined, already normalised to lower case).
     */
    public static final String C2_AVAILABILITY = """
            SELECT z.u AS username, z.why
              FROM (SELECT t.u,
                           CASE WHEN EXISTS (SELECT 1 FROM users x WHERE lower(x.username) = t.u) THEN 'taken'
                                WHEN EXISTS (SELECT 1 FROM reserved_usernames r WHERE r.skeleton = username_skeleton(t.u)) THEN 'reserved'
                                WHEN EXISTS (SELECT 1 FROM username_reservations v WHERE v.username = t.u AND v.expires_at > now()
                                                AND v.session_id <> CAST(:sid AS uuid)) THEN 'held'
                           END AS why
                      FROM (SELECT DISTINCT unnest(string_to_array(:usernames, ',')) AS u) AS t) z
             WHERE z.why IS NOT NULL
             ORDER BY z.u
            """;

    /** C3a. Reserve a username for 10 minutes, step 1: let go of this session's old pick and of an expired hold on the same name. */
    public static final String C3A_RELEASE = """
            DELETE FROM username_reservations
             WHERE session_id = CAST(:sid AS uuid) OR (username = :username AND expires_at <= now())
            """;

    /**
     * C3b. Step 2 (same transaction as C3a): take it. No row back = somebody else has it, it is reserved, or the session is not valid.
     */
    public static final String C3B_RESERVE = """
            INSERT INTO username_reservations (username, session_id, expires_at)
            SELECT :username, s.id, now() + interval '10 minutes'
              FROM signup_sessions s
             WHERE s.id = CAST(:sid AS uuid) AND s.expires_at > now()
               AND NOT EXISTS (SELECT 1 FROM users x WHERE lower(x.username) = :username)
               AND NOT EXISTS (SELECT 1 FROM reserved_usernames r WHERE r.skeleton = username_skeleton(:username))
            ON CONFLICT (username) DO NOTHING
            RETURNING username, expires_at
            """;

    /**
     * C4. Create the account. ONE statement: user row, profile row, and the session (with its reservation) is deleted. Either
     * everything happens or nothing. The age group and the phone-discovery default are decided HERE from the birth date, never taken
     * from the app. :today is the UTC date; under 13 on :today = no account (backstop). Phone sign-up accounts get a placeholder
     * address that can never receive mail, so every e-mail switch starts off. Params: sid, name_search_key, password_hash,
     * locale (AR|CKB|EN), adult_default (everyone|mutual|nobody), today.
     */
    public static final String C4_CREATE_ACCOUNT = """
            WITH s AS (
              SELECT * FROM signup_sessions
               WHERE id = CAST(:sid AS uuid) AND expires_at > now() AND first_name IS NOT NULL AND username IS NOT NULL AND birth_date IS NOT NULL
                 AND birth_date <= CAST(:today AS date) - interval '13 years'
               FOR UPDATE
            ), r AS (
              SELECT 1 FROM username_reservations v JOIN s ON v.session_id = s.id AND v.username = s.username WHERE v.expires_at > now()
            ), nid AS (
              SELECT gen_random_uuid() AS id
            ), ins AS (
              INSERT INTO users (id, fname, lname, username, email, password, role, is_enabled, is_account_non_expired, is_account_non_locked,
                                 is_credentials_non_expired, two_factor_enabled, preferred_language,
                                 email_notifications_enabled, email_social_enabled, email_mentions_enabled, email_system_enabled, email_trending_enabled,
                                 created_at, updated_at, last_action, phone_hmac, phone_hmac_version, phone_enc, phone_verified_at,
                                 birth_date, age_group, discoverable_by_phone, onboarding_step, name_search_key)
              SELECT nid.id, s.first_name, coalesce(s.last_name, ''), s.username, CAST(nid.id AS text) || '@phone.nibras.invalid', :password_hash, 'USER', true, true, true,
                     true, false, :locale,
                     false, false, false, false, false,
                     localtimestamp, localtimestamp, 'CREATE', s.phone_hmac, s.phone_hmac_version, s.phone_enc, localtimestamp,
                     s.birth_date,
                     CASE WHEN s.birth_date <= CAST(:today AS date) - interval '18 years' THEN 'adult' ELSE 'minor' END,
                     CASE WHEN s.birth_date <= CAST(:today AS date) - interval '18 years' THEN :adult_default ELSE 'nobody' END,
                     'interests', :name_search_key
                FROM s, nid WHERE EXISTS (SELECT 1 FROM r)
              RETURNING id, age_group, discoverable_by_phone, fname, lname
            ), prof AS (
              INSERT INTO user_profiles (id, user_id, display_name, content_language, fatwa_count, research_count, is_for_hire, is_profile_locked,
                                         follower_count, following_count, profile_views, created_at, updated_at, last_action)
              SELECT gen_random_uuid(), ins.id, left(CASE WHEN ins.lname = '' THEN ins.fname ELSE ins.fname || ' ' || ins.lname END, 120),
                     :locale, 0, 0, false, false, 0, 0, 0, localtimestamp, localtimestamp, 'CREATE'
                FROM ins
              RETURNING 1
            ), gone AS (
              DELETE FROM signup_sessions WHERE id = CAST(:sid AS uuid) AND EXISTS (SELECT 1 FROM ins)
            )
            SELECT id AS user_id, age_group, discoverable_by_phone, (SELECT count(*) FROM prof) AS profiles FROM ins
            """;

    /**
     * C5. The person turned out to be under 13: delete the session (and the birth date with it) and block this number and device for
     * a while. Params: sid, until (timestamptz).
     */
    public static final String C5_UNDERAGE_BLOCK = """
            WITH d AS (
              DELETE FROM signup_sessions WHERE id = CAST(:sid AS uuid) RETURNING phone_hmac, device_hash
            )
            INSERT INTO signup_cooldowns (key_hash, kind, blocked_until)
            SELECT k.h, k.kind, CAST(:until AS timestamptz)
              FROM d, LATERAL (VALUES (d.phone_hmac, 'phone'), (d.device_hash, 'device')) AS k(h, kind)
             WHERE k.h IS NOT NULL
            ON CONFLICT (key_hash) DO UPDATE SET blocked_until = GREATEST(signup_cooldowns.blocked_until, EXCLUDED.blocked_until)
            RETURNING kind
            """;

    /**
     * C6. Save the topics the person picked ("more of" and "less of"). Replaces the previous choice. Unknown or inactive topics are
     * ignored. A topic in both lists is saved as "less". Params: me (uuid), more, less (comma-joined; may be empty).
     */
    public static final String C6_SAVE_INTERESTS = """
            WITH wanted AS (
              SELECT DISTINCT ON (k.id) k.id AS topic_id, k.kind
                FROM (SELECT unnest(string_to_array(:more, ',')) AS id, 'more' AS kind
                      UNION ALL SELECT unnest(string_to_array(:less, ',')), 'less') k
                JOIN interest_topics t ON t.id = k.id AND t.active
               ORDER BY k.id, (k.kind = 'less') DESC
            ), gone AS (
              DELETE FROM user_interests ui WHERE ui.user_id = CAST(:me AS uuid)
                 AND NOT EXISTS (SELECT 1 FROM wanted w WHERE w.topic_id = ui.topic_id) RETURNING 1
            ), put AS (
              INSERT INTO user_interests (user_id, topic_id, kind)
              SELECT CAST(:me AS uuid), topic_id, kind FROM wanted
              ON CONFLICT (user_id, topic_id) DO UPDATE SET kind = EXCLUDED.kind, chosen_at = now()
              RETURNING 1
            )
            SELECT (SELECT count(*) FROM put) AS saved, (SELECT count(*) FROM gone) AS removed
            """;

    /**
     * C7. Which of these numbers belong to people the viewer may be shown? Input: up to 500 HMACs in the order the phone sent them.
     * Returns the position in that list and the account. Never returns: the viewer, suspended or deleted people, people who chose
     * "nobody", "mutual" people who do not have the viewer's number, the other age group, anyone blocked in either direction, anyone
     * already followed or requested, or dismissed accounts. Params: me, hmacs (comma-joined hex), version, n.
     */
    public static final String C7_MATCH = """
            SELECT CAST(h.ord - 1 AS int) AS upload_index, u.id AS candidate_id
              FROM unnest(string_to_array(:hmacs, ',')) WITH ORDINALITY AS h(hm, ord)
              JOIN users me ON me.id = CAST(:me AS uuid)
              JOIN users u ON u.phone_hmac = h.hm AND u.phone_hmac_version = CAST(:version AS smallint)
             WHERE me.deleted_at IS NULL AND (me.suspended_until IS NULL OR me.suspended_until <= localtimestamp)
               AND u.id <> me.id AND u.deleted_at IS NULL AND (u.suspended_until IS NULL OR u.suspended_until <= localtimestamp)
               AND u.age_group = me.age_group
               AND u.discoverable_by_phone <> 'nobody'
               AND (u.discoverable_by_phone = 'everyone'
                    OR EXISTS (SELECT 1 FROM contact_edges e WHERE e.owner_id = u.id AND e.number_hmac = me.phone_hmac))
               AND NOT EXISTS (SELECT 1 FROM user_follows f WHERE f.follower_id = me.id AND f.following_id = u.id)
               AND NOT EXISTS (SELECT 1 FROM follow_requests q WHERE q.requester_id = me.id AND q.target_id = u.id)
               AND NOT EXISTS (SELECT 1 FROM user_blocks b WHERE (b.blocker_id = me.id AND b.blocked_id = u.id) OR (b.blocker_id = u.id AND b.blocked_id = me.id))
               AND NOT EXISTS (SELECT 1 FROM suggestion_dismissals d WHERE d.user_id = me.id AND d.candidate_id = u.id
                                  AND (d.forever OR d.dismissed_at > now() - interval '60 days'))
             ORDER BY h.ord
             LIMIT CAST(:n AS int)
            """;

    /**
     * C8. Remember the viewer's contact numbers (HMACs only) so we can tell them when a contact joins, and so "mutual" works. Stored
     * ONLY when contact sync is on AND the person chose "notify me when contacts join" or "mutual". Their own number is skipped. New
     * numbers are added only while the person holds fewer than :max_edges. Params: me, hmacs, version, max_edges.
     */
    public static final String C8_SAVE_EDGES = """
            INSERT INTO contact_edges (owner_id, number_hmac, hmac_version)
            SELECT me.id, x.h, CAST(:version AS smallint)
              FROM users me, (SELECT DISTINCT unnest(string_to_array(:hmacs, ',')) AS h) x
             WHERE me.id = CAST(:me AS uuid) AND me.deleted_at IS NULL AND (me.suspended_until IS NULL OR me.suspended_until <= localtimestamp)
               AND me.contacts_sync_enabled AND me.age_group = 'adult'
               AND (me.notify_contact_joined OR me.discoverable_by_phone = 'mutual')
               AND x.h IS DISTINCT FROM me.phone_hmac
               AND (EXISTS (SELECT 1 FROM contact_edges k WHERE k.owner_id = me.id AND k.number_hmac = x.h)
                    OR (SELECT count(*) FROM contact_edges c WHERE c.owner_id = me.id) < CAST(:max_edges AS int))
            ON CONFLICT (owner_id, number_hmac) DO UPDATE SET seen_at = now(), hmac_version = EXCLUDED.hmac_version
            RETURNING 1 AS stored
            """;

    /**
     * C9. A new account was created: who has this number in their contacts and asked to be told? Same visibility rules as C7. Newest
     * edge first. Params: new_user, n.
     */
    public static final String C9_WHO_TO_TELL = """
            SELECT o.id AS owner_id
              FROM users n
              JOIN contact_edges e ON e.number_hmac = n.phone_hmac
              JOIN users o ON o.id = e.owner_id
             WHERE n.id = CAST(:new_user AS uuid) AND o.id <> n.id
               AND o.notify_contact_joined AND o.contacts_sync_enabled
               AND o.deleted_at IS NULL AND (o.suspended_until IS NULL OR o.suspended_until <= localtimestamp)
               AND n.deleted_at IS NULL AND (n.suspended_until IS NULL OR n.suspended_until <= localtimestamp)
               AND o.age_group = n.age_group
               AND n.discoverable_by_phone <> 'nobody'
               AND (n.discoverable_by_phone = 'everyone'
                    OR EXISTS (SELECT 1 FROM contact_edges back WHERE back.owner_id = n.id AND back.number_hmac = o.phone_hmac))
               AND NOT EXISTS (SELECT 1 FROM user_follows f WHERE f.follower_id = o.id AND f.following_id = n.id)
               AND NOT EXISTS (SELECT 1 FROM user_blocks b WHERE (b.blocker_id = o.id AND b.blocked_id = n.id) OR (b.blocker_id = n.id AND b.blocked_id = o.id))
             ORDER BY e.seen_at DESC, o.id
             LIMIT CAST(:n AS int)
            """;

    /**
     * C10. "Disconnect contacts and delete what you uploaded": removes every stored number and switches the contact features off.
     * (The caller also deletes the old SHA-256 upload rows in the same transaction.) Params: me.
     */
    public static final String C10_DISCONNECT = """
            WITH e AS (DELETE FROM contact_edges WHERE owner_id = CAST(:me AS uuid) RETURNING 1),
                 u AS (UPDATE users SET contacts_sync_enabled = false, contacts_synced_at = NULL, notify_contact_joined = false
                        WHERE id = CAST(:me AS uuid) RETURNING 1)
            SELECT (SELECT count(*) FROM e) AS edges_deleted, (SELECT count(*) FROM u) AS users_updated
            """;

    /**
     * C11. Account deletion: also erase every other person's stored copy of THIS person's number. (This person's own edges go with
     * the user row, or with C10.) Params: me.
     */
    public static final String C11_ERASE_COPIES = """
            DELETE FROM contact_edges
             WHERE number_hmac = (SELECT phone_hmac FROM users WHERE id = CAST(:me AS uuid) AND phone_hmac IS NOT NULL)
            RETURNING owner_id
            """;

    /**
     * C12. Nightly clean-up: expired sign-up sessions (their reservations go with them), expired name holds, old cooldowns, contact
     * numbers not refreshed for 90 days, upload flags older than 30 days. No params.
     */
    public static final String C12_CLEANUP = """
            WITH s AS (DELETE FROM signup_sessions WHERE expires_at < now() RETURNING 1),
                 v AS (DELETE FROM username_reservations WHERE expires_at < now() RETURNING 1),
                 c AS (DELETE FROM signup_cooldowns WHERE blocked_until < now() - interval '1 day' RETURNING 1),
                 e AS (DELETE FROM contact_edges WHERE seen_at < now() - interval '90 days' RETURNING 1),
                 f AS (DELETE FROM contact_upload_flags WHERE flagged_at < now() - interval '30 days' RETURNING 1)
            SELECT (SELECT count(*) FROM s) AS sessions, (SELECT count(*) FROM v) AS holds, (SELECT count(*) FROM c) AS cooldowns,
                   (SELECT count(*) FROM e) AS edges, (SELECT count(*) FROM f) AS flags
            """;

    /**
     * C13. Daily: people who turned 18 become adults. Their phone discoverability stays "nobody" until they choose otherwise (the
     * safe direction). Params: today.
     */
    public static final String C13_PROMOTE_MINORS = """
            UPDATE users SET age_group = 'adult'
             WHERE age_group = 'minor' AND birth_date IS NOT NULL AND birth_date <= CAST(:today AS date) - interval '18 years'
            RETURNING id
            """;

    /**
     * C14. Flag an account whose uploads look like counting through numbers. Keeps the first reason, counts repeats. Params: me, reason.
     */
    public static final String C14_FLAG_UPLOADER = """
            INSERT INTO contact_upload_flags (user_id, reason) VALUES (CAST(:me AS uuid), :reason)
            ON CONFLICT (user_id) DO UPDATE SET hits = contact_upload_flags.hits + 1, flagged_at = now()
            RETURNING hits
            """;

    /** S1. Read a live sign-up session (nothing here is returned to the app except which step is next). Params: sid. */
    public static final String S1_SESSION = """
            SELECT id, first_name, last_name, username, birth_date IS NOT NULL AS has_birth, phone_hmac, phone_enc, device_hash, expires_at
              FROM signup_sessions WHERE id = CAST(:sid AS uuid) AND expires_at > now()
            """;

    /** S2. Save the name. Every saved step moves the expiry to the earlier of 24 h after the start and :idle minutes from now. Params: sid, first, last, idle. */
    public static final String S2_SAVE_NAME = """
            UPDATE signup_sessions SET first_name = :first, last_name = :last,
                   expires_at = LEAST(created_at + interval '24 hours', now() + make_interval(mins => CAST(:idle AS int)))
             WHERE id = CAST(:sid AS uuid) AND expires_at > now()
            RETURNING id
            """;

    /** S3. Save the birth date (only after the name). The date lives only inside the session and, later, on the account. Params: sid, birth, idle. */
    public static final String S3_SAVE_BIRTH = """
            UPDATE signup_sessions SET birth_date = CAST(:birth AS date),
                   expires_at = LEAST(created_at + interval '24 hours', now() + make_interval(mins => CAST(:idle AS int)))
             WHERE id = CAST(:sid AS uuid) AND expires_at > now() AND first_name IS NOT NULL
            RETURNING id
            """;

    /** S4. Remember the held username on the session (run in the same transaction as C3a/C3b). Params: sid, username, idle. */
    public static final String S4_SET_USERNAME = """
            UPDATE signup_sessions SET username = :username,
                   expires_at = LEAST(created_at + interval '24 hours', now() + make_interval(mins => CAST(:idle AS int)))
             WHERE id = CAST(:sid AS uuid) AND expires_at > now() AND birth_date IS NOT NULL
            RETURNING id
            """;

    /** S5. "Wrong number?": throw the session away (its name hold goes with it). Params: sid. */
    public static final String S5_DELETE_SESSION = """
            DELETE FROM signup_sessions WHERE id = CAST(:sid AS uuid)
            """;

    /** S6. Find the account behind a phone number HMAC (sign-in by phone). Params: phone_hmac. */
    public static final String S6_USERNAME_BY_PHONE = """
            SELECT username FROM users WHERE phone_hmac = :phone_hmac AND deleted_at IS NULL
            """;

    /** Q1. Newest posts and reels carrying a tag of a topic the person wants more of, minus anything that also carries a tag of a topic they want less of. Params: me, before (timestamptz), n. */
    public static final String Q1_DECLARED_POSTS = """
            SELECT ct.content_id AS id
              FROM content_tags ct
             WHERE ct.content_type IN ('POST', 'REEL') AND ct.created_at < CAST(:before AS timestamptz)
               AND ct.tag_id IN (SELECT t.tag_id FROM user_interests ui JOIN interest_topic_tags t ON t.topic_id = ui.topic_id
                                  WHERE ui.user_id = CAST(:me AS uuid) AND ui.kind = 'more')
               AND NOT EXISTS (SELECT 1 FROM content_tags lc JOIN interest_topic_tags lt ON lt.tag_id = lc.tag_id
                                 JOIN user_interests lu ON lu.topic_id = lt.topic_id AND lu.user_id = CAST(:me AS uuid) AND lu.kind = 'less'
                                WHERE lc.content_id = ct.content_id)
             GROUP BY ct.content_id
             ORDER BY max(ct.created_at) DESC, ct.content_id
             LIMIT CAST(:n AS int)
            """;

    /** Q2. Keep only the ids that carry no tag of a topic the person wants less of; order is kept. Params: me, ids (comma-joined uuids). */
    public static final String Q2_WITHOUT_LESS = """
            SELECT t.u AS id
              FROM unnest(CAST(string_to_array(:ids, ',') AS uuid[])) WITH ORDINALITY AS t(u, ord)
             WHERE NOT EXISTS (SELECT 1 FROM content_tags ct JOIN interest_topic_tags itt ON itt.tag_id = ct.tag_id
                                 JOIN user_interests ui ON ui.topic_id = itt.topic_id AND ui.user_id = CAST(:me AS uuid) AND ui.kind = 'less'
                                WHERE ct.content_id = t.u)
             ORDER BY t.ord
            """;

    /** Q3. What the person picked. Params: me. */
    public static final String Q3_MY_INTERESTS = """
            SELECT topic_id, kind FROM user_interests WHERE user_id = CAST(:me AS uuid) ORDER BY chosen_at, topic_id
            """;

    /** Q4. The topic catalogue (labels and icons live in the apps). */
    public static final String Q4_TOPICS = """
            SELECT id, sort_order FROM interest_topics WHERE active ORDER BY sort_order, id
            """;

    /** K1. The person's contact settings and what the budget needs. Params: me. */
    public static final String K1_STATUS = """
            SELECT age_group, discoverable_by_phone, contacts_sync_enabled, notify_contact_joined, contacts_synced_at,
                   phone_hmac IS NOT NULL AS has_phone,
                   extract(epoch FROM (localtimestamp - created_at)) / 3600.0 AS age_hours
              FROM users WHERE id = CAST(:me AS uuid) AND deleted_at IS NULL
            """;

    /** K2. Save the contact switches. A minor can only keep everything off. Params: me, sync, notify, disc. */
    public static final String K2_CONSENT = """
            UPDATE users SET contacts_sync_enabled = CAST(:sync AS boolean), notify_contact_joined = CAST(:notify AS boolean),
                   discoverable_by_phone = :disc
             WHERE id = CAST(:me AS uuid) AND deleted_at IS NULL
               AND (age_group = 'adult' OR (:disc = 'nobody' AND NOT CAST(:sync AS boolean) AND NOT CAST(:notify AS boolean)))
            RETURNING id
            """;

    /** K3. Is this account flagged for counting through numbers? Params: me. */
    public static final String K3_FLAGGED = """
            SELECT 1 FROM contact_upload_flags WHERE user_id = CAST(:me AS uuid)
            """;

    /** K4. Remember when the contacts were last matched. Params: me. */
    public static final String K4_TOUCH_SYNCED = """
            UPDATE users SET contacts_synced_at = now() WHERE id = CAST(:me AS uuid) AND contacts_sync_enabled
            """;

    /**
     * K5. People already in the viewer's stored contacts who may be shown to them (same rules as C7), for "People you may know".
     * Params: me, n.
     */
    public static final String K5_CONTACT_CANDIDATES = """
            SELECT u.id AS candidate_id
              FROM users me
              JOIN contact_edges e ON e.owner_id = me.id
              JOIN users u ON u.phone_hmac = e.number_hmac AND u.phone_hmac_version = e.hmac_version
             WHERE me.id = CAST(:me AS uuid) AND me.contacts_sync_enabled AND me.age_group = 'adult'
               AND me.deleted_at IS NULL AND (me.suspended_until IS NULL OR me.suspended_until <= localtimestamp)
               AND u.id <> me.id AND u.deleted_at IS NULL AND (u.suspended_until IS NULL OR u.suspended_until <= localtimestamp)
               AND u.age_group = me.age_group
               AND u.discoverable_by_phone <> 'nobody'
               AND (u.discoverable_by_phone = 'everyone'
                    OR EXISTS (SELECT 1 FROM contact_edges b WHERE b.owner_id = u.id AND b.number_hmac = me.phone_hmac))
               AND NOT EXISTS (SELECT 1 FROM user_follows f WHERE f.follower_id = me.id AND f.following_id = u.id)
               AND NOT EXISTS (SELECT 1 FROM follow_requests q WHERE q.requester_id = me.id AND q.target_id = u.id)
               AND NOT EXISTS (SELECT 1 FROM user_blocks b WHERE (b.blocker_id = me.id AND b.blocked_id = u.id) OR (b.blocker_id = u.id AND b.blocked_id = me.id))
               AND NOT EXISTS (SELECT 1 FROM suggestion_dismissals d WHERE d.user_id = me.id AND d.candidate_id = u.id
                                  AND (d.forever OR d.dismissed_at > now() - interval '60 days'))
             ORDER BY e.seen_at DESC, u.id
             LIMIT CAST(:n AS int)
            """;

    /** K6. "Disconnect and delete" also removes the older client-hashed uploads of the same person. Params: me. */
    public static final String K6_DELETE_LEGACY_HASHES = """
            DELETE FROM user_contact_hashes WHERE owner_id = CAST(:me AS uuid)
            """;

    /**
     * Q6. For the starter list: accounts that post in the tags of one topic, most posts in the last 90 days first. Same age group, not the viewer,
     * not suspended or deleted, not followed. (The suggestions safety pass checks blocks, privacy and dismissals afterwards.) Params: me, topic, n.
     */
    public static final String Q6_TOPIC_AUTHORS = """
            SELECT sd.author_id AS id
              FROM content_tags ct
              JOIN interest_topic_tags itt ON itt.tag_id = ct.tag_id AND itt.topic_id = :topic
              JOIN search_documents sd ON sd.content_type = ct.content_type AND sd.content_id = ct.content_id
              JOIN users u ON u.id = sd.author_id
              JOIN users me ON me.id = CAST(:me AS uuid)
             WHERE ct.created_at > now() - interval '90 days'
               AND u.id <> me.id AND u.deleted_at IS NULL AND (u.suspended_until IS NULL OR u.suspended_until <= localtimestamp)
               AND u.age_group = me.age_group
               AND NOT EXISTS (SELECT 1 FROM user_follows f WHERE f.follower_id = me.id AND f.following_id = u.id)
             GROUP BY sd.author_id
             ORDER BY count(DISTINCT ct.content_id) DESC, sd.author_id
             LIMIT CAST(:n AS int)
            """;

    /** Q7. Keep only the ids in the viewer's own age group. Order is kept. Params: me, ids (comma-joined uuids). */
    public static final String Q7_SAME_AGE_GROUP = """
            SELECT t.u AS id
              FROM unnest(CAST(string_to_array(:ids, ',') AS uuid[])) WITH ORDINALITY AS t(u, ord)
              JOIN users x ON x.id = t.u
              JOIN users me ON me.id = CAST(:me AS uuid) AND me.age_group = x.age_group
             ORDER BY t.ord
            """;

    /** O1. Where the person is in the sign-up flow after the account exists. Params: me. */
    public static final String O1_GET_STEP = """
            SELECT onboarding_step FROM users WHERE id = CAST(:me AS uuid) AND deleted_at IS NULL
            """;

    /** O2. Move the person to a step ('done' ends it; null is never written). Params: me, step. */
    public static final String O2_SET_STEP = """
            UPDATE users SET onboarding_step = :step WHERE id = CAST(:me AS uuid) AND deleted_at IS NULL RETURNING id
            """;

    /** K8. Accounts created since :since that may be found by phone (the "contact joined" pass reads this, then C9 per account). Params: since (timestamp), n. */
    public static final String K8_RECENT_JOINERS = """
            SELECT id, created_at FROM users
             WHERE created_at >= CAST(:since AS timestamp) AND phone_hmac IS NOT NULL AND discoverable_by_phone <> 'nobody'
               AND deleted_at IS NULL AND (suspended_until IS NULL OR suspended_until <= localtimestamp)
             ORDER BY created_at, id
             LIMIT CAST(:n AS int)
            """;
}
