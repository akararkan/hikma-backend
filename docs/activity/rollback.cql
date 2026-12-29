-- Your Activity v2: rollback of the two Cassandra tables (docs/activity/ACTIVITY_API.md, "New storage").
-- Run in the application keyspace (CASSANDRA_KEYSPACE, default irc_keyspace), e.g.  cqlsh -k irc_keyspace -f rollback.cql
-- Only these two new tables are dropped. The existing activity log, reactions, saves and comments are untouched.
-- The PostgreSQL side (activity_settings) rolls back through Liquibase: change set 033-activity-settings.
-- Note: the app recreates both tables on its next start while the entities exist (schema-action: create_if_not_exists),
-- so roll the code back first.

DROP TABLE IF EXISTS activity_views_by_user;
DROP TABLE IF EXISTS activity_view_state;
