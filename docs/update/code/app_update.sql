-- app_update.sql — where the server keeps the version policy. Illustrative names: map them to your real schema in Phase 1.
-- Additive only. The rollback is rollback.sql. The semantic rules (minSupported <= latest, nextMin <= latest, ...) are NOT repeated here:
-- the admin endpoint runs the Java port of parsePolicy (Appendix A) before it saves, so the database and the app can never disagree.

CREATE TABLE app_version_policy (
  platform               text        PRIMARY KEY CHECK (platform IN ('ios', 'android')),
  latest                 text        NOT NULL,
  recommended            text,
  min_supported          text        NOT NULL,
  blocked                text[]      NOT NULL DEFAULT '{}',
  next_min_version       text,
  next_min_after_ms      bigint,
  min_os                 text,
  rollout_percent        integer     NOT NULL DEFAULT 100,
  require_version_header boolean     NOT NULL DEFAULT false,
  notes                  jsonb       NOT NULL DEFAULT '{}'::jsonb,
  updated_by             text        NOT NULL,
  updated_at             timestamptz NOT NULL DEFAULT now(),
  CONSTRAINT avp_rollout   CHECK (rollout_percent BETWEEN 0 AND 100),
  CONSTRAINT avp_blocked   CHECK (cardinality(blocked) <= 50),
  CONSTRAINT avp_next_pair CHECK ((next_min_version IS NULL) = (next_min_after_ms IS NULL)),
  CONSTRAINT avp_next_time CHECK (next_min_after_ms IS NULL OR next_min_after_ms >= 0),
  CONSTRAINT avp_notes     CHECK (jsonb_typeof(notes) = 'object' AND pg_column_size(notes) <= 8192),
  CONSTRAINT avp_latest    CHECK (latest        ~ '^(0|[1-9][0-9]{0,4})(\.(0|[1-9][0-9]{0,4})){0,3}$'),
  CONSTRAINT avp_min       CHECK (min_supported ~ '^(0|[1-9][0-9]{0,4})(\.(0|[1-9][0-9]{0,4})){0,3}$'),
  CONSTRAINT avp_rec       CHECK (recommended   IS NULL OR recommended ~ '^(0|[1-9][0-9]{0,4})(\.(0|[1-9][0-9]{0,4})){0,3}$'),
  CONSTRAINT avp_next_ver  CHECK (next_min_version IS NULL OR next_min_version ~ '^(0|[1-9][0-9]{0,4})(\.(0|[1-9][0-9]{0,4})){0,3}$'),
  CONSTRAINT avp_min_os    CHECK (min_os IS NULL OR min_os ~ '^(0|[1-9][0-9]{0,4})(\.(0|[1-9][0-9]{0,4})){0,3}$')
);

-- Every change is kept: who, when, before and after. Nobody edits the policy without a trace.
CREATE TABLE app_version_policy_audit (
  id         bigserial   PRIMARY KEY,
  platform   text        NOT NULL,
  changed_at timestamptz NOT NULL DEFAULT now(),
  changed_by text        NOT NULL,
  before     jsonb,
  after      jsonb       NOT NULL
);
CREATE INDEX avp_audit_platform_time ON app_version_policy_audit (platform, changed_at DESC);

-- A starting row per platform: nothing is required, nothing is shown (latest = minSupported = the version you ship today).
-- INSERT INTO app_version_policy (platform, latest, min_supported, updated_by) VALUES ('ios', '1.0.0', '1.0.0', 'migration'), ('android', '1.0.0', '1.0.0', 'migration');
