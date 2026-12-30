-- Rollback of "Your activity: manage" (docs/activity-manage/PHASE1_BACKEND.md). Cassandra only; there is no PG change.
-- ORDER MATTERS: first deploy the previous build (it does not know these tables and does not create them), THEN run this.
-- If the new build is still running, spring.cassandra.schema-action=create_if_not_exists re-creates both tables empty at its next start.
-- Nothing else reads them. Dropping loses only the two "mine" indexes; the comments and likes themselves live in other tables.
-- Run with:  cqlsh -k <keyspace> -f docs/activity-manage/rollback.cql
DROP TABLE IF EXISTS comments_by_author;
DROP TABLE IF EXISTS comment_reactions_by_user;
