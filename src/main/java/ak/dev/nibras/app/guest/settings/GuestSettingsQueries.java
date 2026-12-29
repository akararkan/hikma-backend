package ak.dev.nibras.app.guest.settings;

/**
 * The statements behind the owner's guest switches and the one-time notice (migration 039-guest-mode). Named parameters
 * only. Every statement touches the caller's own row, so a caller can never change another person's switches.
 * {@code src/test/sql/guest_test.py} copies these out of this file at run time and runs them against the real schema.
 */
public final class GuestSettingsQueries {

    private GuestSettingsQueries() {
    }

    /** S1. The caller's switches. Params: me (uuid text). */
    public static final String S1_READ = """
            SELECT u.guest_visible, u.search_indexable
              FROM users u
             WHERE u.id = CAST(:me AS uuid) AND u.deleted_at IS NULL
            """;

    /**
     * S2. Change the switches. A NULL parameter leaves that switch as it is (partial update). Returns the values BEFORE
     * and AFTER, so the caller can tell whether anything changed. Params: me, guest_visible, search_indexable (boolean or null).
     */
    public static final String S2_SET = """
            WITH old AS (
              SELECT id, guest_visible AS was_guest_visible, search_indexable AS was_search_indexable
                FROM users WHERE id = CAST(:me AS uuid) AND deleted_at IS NULL FOR UPDATE
            )
            UPDATE users u
               SET guest_visible    = COALESCE(CAST(:guest_visible AS boolean), u.guest_visible),
                   search_indexable = COALESCE(CAST(:search_indexable AS boolean), u.search_indexable)
              FROM old
             WHERE u.id = old.id
            RETURNING old.was_guest_visible, old.was_search_indexable, u.guest_visible, u.search_indexable
            """;

    /** S3. The notice was shown and closed. Idempotent: the first time stays. Params: me. */
    public static final String S3_ACK = """
            UPDATE users SET guest_notice_seen_at = COALESCE(guest_notice_seen_at, now())
             WHERE id = CAST(:me AS uuid) AND deleted_at IS NULL
            RETURNING guest_notice_seen_at
            """;

    /**
     * S4. Does this person still need to see the one-time card? Only public adult accounts whose guest switch is on and
     * who have not closed it. Private accounts and minors are not visible to guests, so there is nothing to tell them. Params: me.
     */
    public static final String S4_NOTICE_NEEDED = """
            SELECT (u.guest_notice_seen_at IS NULL AND u.guest_visible = true AND u.age_group = 'adult'
                    AND COALESCE(pr.is_private, false) = false) AS needed
              FROM users u LEFT JOIN user_account_privacy pr ON pr.user_id = u.id
             WHERE u.id = CAST(:me AS uuid) AND u.deleted_at IS NULL
            """;
}
