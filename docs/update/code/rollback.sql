-- rollback.sql — undo app_update.sql. Safe to run: only the two tables above are dropped.
DROP TABLE IF EXISTS app_version_policy_audit;
DROP TABLE IF EXISTS app_version_policy;
