-- =============================================================================
--  remove-channels-live-calls-cleanup.sql            (PostgreSQL)   *** NOT EXECUTED ***
-- =============================================================================
--  Companion to the branch `remove-channels`, which removed broadcast CHANNELS,
--  LIVE STREAMING and VOICE/VIDEO CALLS from the Java code (and earlier commit
--  a5efacb removed the bulk of live/calls).  The app uses hibernate
--  ddl-auto=update, so it never drops anything and never widens/narrows enum
--  CHECK constraints.  This script reconciles the database with the code.
--
--  READ BEFORE RUNNING
--    1. BACK UP FIRST (pg_dump of the whole database, and a snapshot of the
--       Cassandra keyspace if you plan to run the CQL section at the bottom).
--    2. Review every statement.  Part B DELETES DATA permanently.
--    3. Run it against a COPY / staging database first.
--    4. Run in ONE transaction (the BEGIN/COMMIT below).  Check the row counts
--       reported by the SELECTs in Part 0, then COMMIT (or ROLLBACK).
--    5. Stop all app instances (or at least deploy the new build first) before
--       running -- the OLD build still understands CHANNEL values, the NEW build
--       cannot even load rows that carry a removed enum value.
--    6. Part C (DROP TABLE / DROP COLUMN) is entirely COMMENTED OUT.  Only run it
--       after Parts A and B have been in production for a while and you are sure
--       you do not need a rollback path.
--
--  CONTENTS
--    Part 0  inventory (read-only counts)
--    Part A  rename ModeratedEntityType CHANNEL -> CONVERSATION (+ settings keys)
--    Part B  delete rows holding removed enum values / channel-live-call data
--    Part C  (commented) DROP orphaned tables / columns
--    Part D  recreate enum CHECK constraints for the shrunken enums
--    Part E  (commented) Cassandra CQL clean-up -- run in cqlsh, NOT in psql
-- =============================================================================

BEGIN;

-- -----------------------------------------------------------------------------
-- Part 0 -- inventory (read-only)
-- -----------------------------------------------------------------------------
SELECT 'conversations type=CHANNEL'              AS what, count(*) FROM conversations WHERE type = 'CHANNEL'
UNION ALL SELECT 'moderation_cases entity_type=CHANNEL',   count(*) FROM moderation_cases WHERE entity_type = 'CHANNEL'
UNION ALL SELECT 'moderation_cases STREAM_META/LIVE_CHAT', count(*) FROM moderation_cases WHERE entity_type IN ('STREAM_META','LIVE_CHAT')
UNION ALL SELECT 'reports target CHANNEL/STREAM/CALL',     count(*) FROM reports WHERE target_type IN ('CHANNEL','STREAM','CALL')
UNION ALL SELECT 'notifications CHANNEL_*/CALL_*/STREAM_*', count(*) FROM notifications
          WHERE type LIKE 'CHANNEL\_%' OR type LIKE 'CALL\_%' OR type LIKE 'STREAM\_%' OR type LIKE 'LIVE\_%'
UNION ALL SELECT 'user_notification_prefs for removed events', count(*) FROM user_notification_prefs
          WHERE event_type LIKE 'CHANNEL\_%' OR event_type LIKE 'CALL\_%' OR event_type LIKE 'STREAM\_%' OR event_type LIKE 'LIVE\_%'
UNION ALL SELECT 'upload_sessions CHANNEL_* surface',      count(*) FROM upload_sessions WHERE surface IN ('CHANNEL_PHOTO','CHANNEL_COVER');

-- -----------------------------------------------------------------------------
-- Part A -- ModeratedEntityType CHANNEL -> CONVERSATION
--   (group title/description moderation used the CHANNEL constant; the Java enum
--    constant is now CONVERSATION.)  Do this BEFORE Part B so that cases that
--    belong to groups survive; cases that belong to deleted channels are removed
--    in Part B.
-- -----------------------------------------------------------------------------
-- The old CHECK (…IN (…'CHANNEL'…)) would reject the new value; also dropped at
-- app start by EnumCheckConstraintReconciler, so this is idempotent.
ALTER TABLE moderation_cases DROP CONSTRAINT IF EXISTS moderation_cases_entity_type_check;

-- Cases of channel conversations are about to disappear (Part B): drop them now
-- instead of renaming them.
DELETE FROM moderation_case_fields
 WHERE case_id IN (SELECT mc.id FROM moderation_cases mc
                    WHERE mc.entity_type = 'CHANNEL'
                      AND mc.entity_ref IN (SELECT id::text FROM conversations WHERE type = 'CHANNEL'));
DELETE FROM moderation_cases
 WHERE entity_type = 'CHANNEL'
   AND entity_ref IN (SELECT id::text FROM conversations WHERE type = 'CHANNEL');

UPDATE moderation_cases SET entity_type = 'CONVERSATION' WHERE entity_type = 'CHANNEL';

-- Per-type moderation tuning stored in moderation_settings
-- (keys: hold.<type>.ms, inline.<type>.ms, fallback.<type>).
-- If a 'conversation' key already exists, keep it and drop the legacy 'channel' one.
DELETE FROM moderation_settings s
 WHERE s.setting_key IN ('hold.channel.ms','inline.channel.ms','fallback.channel')
   AND EXISTS (SELECT 1 FROM moderation_settings t
                WHERE t.setting_key = replace(s.setting_key, 'channel', 'conversation'));
UPDATE moderation_settings
   SET setting_key = replace(setting_key, 'channel', 'conversation')
 WHERE setting_key IN ('hold.channel.ms','inline.channel.ms','fallback.channel');

-- -----------------------------------------------------------------------------
-- Part B -- delete rows that hold removed enum values / feature data
-- -----------------------------------------------------------------------------

-- B1. Moderation cases for removed live-streaming entity types.
DELETE FROM moderation_case_fields
 WHERE case_id IN (SELECT id FROM moderation_cases WHERE entity_type IN ('STREAM_META','LIVE_CHAT'));
DELETE FROM moderation_cases WHERE entity_type IN ('STREAM_META','LIVE_CHAT');
DELETE FROM moderation_settings
 WHERE setting_key IN ('hold.stream_meta.ms','inline.stream_meta.ms','fallback.stream_meta',
                       'hold.live_chat.ms','inline.live_chat.ms','fallback.live_chat');

-- B2. Reports (and their evidence snapshots) against removed targets.
DELETE FROM report_evidence WHERE target_type IN ('CHANNEL','STREAM','CALL');
DELETE FROM reports         WHERE target_type IN ('CHANNEL','STREAM','CALL');

-- B3. Notifications / notification preferences of removed kinds.
--     (CHANNEL_NEW_POST, CHANNEL_JOIN_REQUEST, CHANNEL_JOIN_APPROVED,
--      CALL_MISSED / CALL_*, STREAM_STARTED / STREAM_* / LIVE_*)
DELETE FROM notifications
 WHERE type LIKE 'CHANNEL\_%' OR type LIKE 'CALL\_%' OR type LIKE 'STREAM\_%' OR type LIKE 'LIVE\_%'
    OR resource_type IN ('Channel','Stream','Call');
DELETE FROM user_notification_prefs
 WHERE event_type LIKE 'CHANNEL\_%' OR event_type LIKE 'CALL\_%'
    OR event_type LIKE 'STREAM\_%'  OR event_type LIKE 'LIVE\_%';

-- B4. Media bookkeeping of the removed channel upload surfaces
--     (surface is stored as plain text in upload_sessions).
DELETE FROM upload_sessions WHERE surface IN ('CHANNEL_PHOTO','CHANNEL_COVER');
--     media_attachments.surface is a handler key; channels never registered one,
--     but be defensive:
DELETE FROM media_attachments WHERE surface LIKE 'CHANNEL%';
--     NOTE: media_assets rows (and the R2/S3 objects) uploaded as channel photos /
--     covers / posts are NOT removed here -- media_assets has no surface column.
--     Let the media reconcile job / quota sweeps reclaim unattached assets, or
--     delete by owner after reviewing conversations.avatar_key/cover_key values
--     captured below.

-- B5. Channel conversations and everything in Postgres that hangs off them.
--     Cassandra message data for these conversations: see Part E.
--     Channels under an OPEN/APPROVED legal hold are deliberately EXCLUDED (the app's
--     own purge job also refuses to destroy held conversations).  Review the
--     result of the SELECT below; if any remain you must resolve the hold first --
--     and note the new build cannot load them (type CHANNEL no longer exists), so
--     change their type to 'GROUP' ONLY if legal agrees, e.g.:
--       UPDATE conversations SET type = 'GROUP' WHERE id IN (<held ids>);
CREATE TEMP TABLE _channel_ids ON COMMIT DROP AS
    SELECT c.id FROM conversations c
     WHERE c.type = 'CHANNEL'
       AND NOT EXISTS (SELECT 1 FROM legal_holds h
                        WHERE h.conversation_id = c.id AND h.status IN ('OPEN','APPROVED'));
SELECT c.id AS held_channel_still_present
  FROM conversations c
 WHERE c.type = 'CHANNEL' AND c.id NOT IN (SELECT id FROM _channel_ids);

DELETE FROM conversation_pins        WHERE conversation_id IN (SELECT id FROM _channel_ids);
DELETE FROM conversation_drafts      WHERE conversation_id IN (SELECT id FROM _channel_ids);
DELETE FROM scheduled_messages       WHERE conversation_id IN (SELECT id FROM _channel_ids);
DELETE FROM message_stars            WHERE conversation_id IN (SELECT id FROM _channel_ids);
DELETE FROM hidden_messages          WHERE conversation_id IN (SELECT id FROM _channel_ids);
DELETE FROM message_requests         WHERE conversation_id IN (SELECT id FROM _channel_ids);
DELETE FROM conversation_invites     WHERE conversation_id IN (SELECT id FROM _channel_ids);
DELETE FROM conversation_join_requests WHERE conversation_id IN (SELECT id FROM _channel_ids);
DELETE FROM conversation_members     WHERE conversation_id IN (SELECT id FROM _channel_ids);

-- Discussion groups that were linked to a channel are ordinary GROUP rows now;
-- they keep working, only the pointer on the channel row disappears with it.
DELETE FROM conversations WHERE id IN (SELECT id FROM _channel_ids);

-- B6. Leftover rows of the previously removed live-stream / call tables (commit
--     a5efacb).  Safe to empty; the tables themselves are dropped in Part C.
--     (Guarded so the script works whether or not the tables exist.)
DO $$
DECLARE t text;
BEGIN
  FOREACH t IN ARRAY ARRAY['stream_viewers','stream_guests','stream_gift_tallies',
                           'live_streams','call_participants','call_sessions']
  LOOP
    IF to_regclass(t) IS NOT NULL THEN
      EXECUTE format('DELETE FROM %I', t);
    END IF;
  END LOOP;
END $$;

-- -----------------------------------------------------------------------------
-- Part D -- enum CHECK constraints for the shrunken enums
--   Drop the stale constraints (they still list the removed values) and recreate
--   them with the CURRENT enum values.  If an enum grows again, drop/recreate the
--   matching constraint (or add it to EnumCheckConstraintReconciler).
--   moderation_cases_entity_type_check is NOT recreated: the reconciler drops it
--   on every boot anyway.
-- -----------------------------------------------------------------------------
ALTER TABLE conversations DROP CONSTRAINT IF EXISTS conversations_type_check;
ALTER TABLE conversations ADD  CONSTRAINT conversations_type_check
    CHECK (type IN ('DIRECT','GROUP'));

ALTER TABLE reports DROP CONSTRAINT IF EXISTS reports_target_type_check;
ALTER TABLE reports ADD  CONSTRAINT reports_target_type_check
    CHECK (target_type IN ('USER', 'POST', 'COMMENT', 'RESEARCH', 'QUESTION', 'ANSWER', 'MESSAGE', 'STORY'));

ALTER TABLE notifications DROP CONSTRAINT IF EXISTS notifications_type_check;
ALTER TABLE notifications ADD  CONSTRAINT notifications_type_check
    CHECK (type IN ('NEW_FOLLOWER', 'UNFOLLOWED', 'BLOCKED', 'UNBLOCKED', 'RESTRICTED', 'CONNECTION_REQUEST', 'CONNECTION_ACCEPTED', 'PUBLICATION_LIKED', 'PUBLICATION_COMMENTED', 'PUBLICATION_COMMENT_REACTED', 'PUBLICATION_CITED', 'RESEARCH_CONTRIBUTOR_ADDED', 'SYSTEM_MESSAGE', 'POST_NEW', 'POST_REACTED', 'POST_COMMENTED', 'POST_COMMENT_REPLIED', 'POST_MENTIONED', 'USER_MENTIONED', 'POST_COMMENT_REACTED', 'POST_SHARED', 'QUESTION_NEW', 'QUESTION_ANSWERED', 'ANSWER_REPLIED', 'ANSWER_REACTED', 'ANSWER_ACCEPTED', 'STORY_PUBLISHED', 'STORY_REACTED', 'STORY_REPLIED', 'SOUND_APPROVED', 'SOUND_REJECTED', 'NEW_MESSAGE', 'MESSAGE_REQUEST', 'ADDED_TO_GROUP', 'MESSAGE_MENTION', 'SYSTEM_ANNOUNCEMENT', 'ACCOUNT_WARNING', 'TRENDING_DIGEST', 'ADMIN_ANOMALY'));

-- -----------------------------------------------------------------------------
-- Review the counts from Part 0 again, then:  COMMIT;  (or ROLLBACK;)
-- -----------------------------------------------------------------------------
-- COMMIT;
ROLLBACK;   -- <-- safety default: change to COMMIT only after review

-- =============================================================================
-- Part C -- DROP orphaned tables / columns        (ALL COMMENTED OUT)
--   Run in a separate transaction, later, once nothing needs the data.
-- =============================================================================
-- Live streaming / calls (code removed in a5efacb):
-- DROP TABLE IF EXISTS stream_viewers, stream_guests, stream_gift_tallies,
--                      live_streams, call_participants, call_sessions CASCADE;
--
-- Channels:
-- DROP TABLE IF EXISTS conversation_join_requests;
-- ALTER TABLE conversations
--     DROP COLUMN IF EXISTS handle,
--     DROP COLUMN IF EXISTS is_public,
--     DROP COLUMN IF EXISTS cover_key,
--     DROP COLUMN IF EXISTS verified,
--     DROP COLUMN IF EXISTS category,
--     DROP COLUMN IF EXISTS post_count,
--     DROP COLUMN IF EXISTS channel_settings,
--     DROP COLUMN IF EXISTS linked_group_id;
-- ALTER TABLE conversation_members DROP COLUMN IF EXISTS admin_rights;
-- ALTER TABLE conversation_invites DROP COLUMN IF EXISTS requires_approval;
-- ALTER TABLE feed_ranking_config
--     DROP COLUMN IF EXISTS half_life_channel,
--     DROP COLUMN IF EXISTS damp_channel;

-- =============================================================================
-- Part E -- Cassandra (cqlsh)                      (ALL COMMENTED OUT)
--   Keyspace = the one configured in application.yaml.  Cassandra cannot delete
--   across partitions, so channel data is removed per conversation / post id.
--   Export the ids first from Postgres BEFORE running Part B / COMMIT:
--     \copy (SELECT id FROM conversations WHERE type = 'CHANNEL') TO 'channel_ids.csv'
--   then, for every <channel_conversation_id> and every <post_message_id> /
--   <bucket> of those channels:
-- =============================================================================
-- Orphaned tables / columns (safe to drop once the new build is live):
-- DROP TABLE IF EXISTS chat_comments_by_post;                     -- channel discussion comment index
-- ALTER TABLE messages_by_conversation DROP author_signature;     -- channel "sign messages"
-- ALTER TABLE message_by_id            DROP author_signature;
-- ALTER TABLE messages_by_conversation DROP tags;                 -- chat hashtag search (removed)
-- ALTER TABLE message_by_id            DROP tags;
--
-- Channel message log (per channel; iterate buckets 10-day windows from created_at):
-- DELETE FROM messages_by_conversation WHERE conversation_id = <channel_id> AND bucket = <bucket>;
-- DELETE FROM message_by_id            WHERE message_id = <message_id>;           -- one per post
-- DELETE FROM media_by_conversation    WHERE conversation_id = <channel_id> AND kind = '<IMAGE|VIDEO|AUDIO|FILE|LINK|...>';
-- DELETE FROM chat_comments_by_post    WHERE post_message_id = <post_message_id>;  -- before dropping the table
--
-- Channel stories (visibility = 'CHANNEL', author_id = channel conversation id).
-- Stories carry a 24h TTL, so they have already expired; if any remain:
-- DELETE FROM stories_by_author WHERE author_id = <channel_id>;
-- DELETE FROM story_lookup      WHERE story_id  = <story_id>;
--
-- Notifications of removed kinds (Cassandra notifications_by_user.type text):
-- these cannot be deleted by column value without a full scan.  The app ignores
-- unknown types on read; let them age out, or script a per-user sweep:
--   SELECT user_id, created_at, notification_id, type FROM notifications_by_user;  -- filter client-side for
--   type IN ('CHANNEL_NEW_POST','CHANNEL_JOIN_REQUEST','CHANNEL_JOIN_APPROVED','CALL_MISSED','STREAM_STARTED')
--   DELETE FROM notifications_by_user WHERE user_id = ? AND created_at = ? AND notification_id = ?;
--
-- Elasticsearch (not SQL): delete the dead index:
--   DELETE /irc-channels
