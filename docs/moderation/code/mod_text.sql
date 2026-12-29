-- mod_text.sql — where the server keeps the word list, the decision log, the review queue, appeals and strikes. Illustrative names: map them to your real schema in Phase 1.
-- Additive only. The rollback is rollback.sql. The decision rules (levels, thresholds) are NOT repeated here: they live in textmod.ts and its Java port (Appendix A),
-- so the database and the app can never disagree. These tables only refuse rows that could never come from a correct decision.
-- PRIVACY: mod_text_decision has NO text column on purpose. A text copy exists only in mod_text_review, and it expires.

CREATE TABLE mod_lexicon (
  id          bigserial   PRIMARY KEY,
  term        text        NOT NULL,   -- as the reviewer typed it
  skeleton    text        NOT NULL,   -- normalizeForMatch(term).text, written by the app, so the database never has to know the folding rules
  lang        text        NOT NULL CHECK (lang IN ('any', 'ckb', 'kmr', 'ar', 'en', 'other', 'unknown')),
  category    text        NOT NULL CHECK (category IN ('threat', 'hate', 'harassment', 'sexual', 'profanity', 'self_harm', 'minor_sexual')),
  severity    smallint    NOT NULL CHECK (severity BETWEEN 1 AND 3),
  match_kind  text        NOT NULL CHECK (match_kind IN ('word', 'prefix', 'phrase')),
  active      boolean     NOT NULL DEFAULT true,
  added_by    text        NOT NULL,
  approved_by text        NOT NULL,   -- a second person: nothing goes live on one person's word
  added_at    timestamptz NOT NULL DEFAULT now(),
  CONSTRAINT lex_two_people CHECK (added_by <> approved_by),
  CONSTRAINT lex_skeleton   CHECK (skeleton ~ '^[^ ]+( [^ ]+)*$' AND skeleton !~ '[[:cntrl:]]' AND char_length(skeleton) <= 80),
  CONSTRAINT lex_word       CHECK (match_kind <> 'word'   OR (position(' ' IN skeleton) = 0 AND char_length(skeleton) >= 2)),
  CONSTRAINT lex_prefix     CHECK (match_kind <> 'prefix' OR (position(' ' IN skeleton) = 0 AND char_length(skeleton) >= 3)),
  CONSTRAINT lex_phrase     CHECK (match_kind <> 'phrase' OR position(' ' IN skeleton) > 0),
  CONSTRAINT lex_unique     UNIQUE (match_kind, lang, skeleton)
);

-- One row per decision. No text. The exact score is not kept, only a bucket (floor(score x 10)), the hash is keyed so it cannot be reversed.
CREATE TABLE mod_text_decision (
  id             uuid        PRIMARY KEY,
  created_at     timestamptz NOT NULL DEFAULT now(),
  user_id        bigint,                      -- NULL for a guest
  surface        text        NOT NULL CHECK (surface IN ('username', 'display_name', 'tag', 'bio', 'caption', 'comment', 'reply', 'chat', 'search')),
  lang           text        NOT NULL CHECK (lang IN ('ckb', 'kmr', 'ar', 'en', 'other', 'unknown')),
  action         text        NOT NULL CHECK (action IN ('allow', 'nudge', 'limit', 'hold', 'block', 'escalate')),
  reasons        text[]      NOT NULL CHECK (reasons <@ ARRAY['invalid_input', 'bad_score', 'no_score', 'lexicon', 'score', 'targeted', 'strikes', 'identity_strict', 'guard_unsafe', 'guard_controversial', 'guard_safe_lowered', 'profile_cap', 'minor_safety', 'self_harm']::text[]),
  score_bucket   smallint    CHECK (score_bucket BETWEEN 0 AND 10),
  guard_verdict  text        CHECK (guard_verdict IN ('safe', 'controversial', 'unsafe')),
  lexicon_hits   smallint    NOT NULL DEFAULT 0 CHECK (lexicon_hits BETWEEN 0 AND 50),
  review         boolean     NOT NULL,
  appealable     boolean     NOT NULL,
  strike         text        NOT NULL CHECK (strike IN ('none', 'after_review', 'now')),
  support_card   boolean     NOT NULL DEFAULT false,
  rescan         boolean     NOT NULL DEFAULT false,
  model_version  text        NOT NULL CHECK (char_length(model_version) BETWEEN 1 AND 80),
  config_version text        NOT NULL CHECK (char_length(config_version) BETWEEN 1 AND 80),
  text_hash      bytea       CHECK (octet_length(text_hash) = 16),
  CONSTRAINT dec_appeal   CHECK (appealable = (action IN ('limit', 'hold', 'block'))),
  CONSTRAINT dec_escalate CHECK (action <> 'escalate' OR (review AND strike = 'now')),
  CONSTRAINT dec_review   CHECK (action NOT IN ('hold', 'block') OR review),
  CONSTRAINT dec_strike_now    CHECK (strike <> 'now' OR action IN ('block', 'escalate')),
  CONSTRAINT dec_strike_after  CHECK (strike <> 'after_review' OR action IN ('hold', 'block'))
);
CREATE INDEX mod_dec_user_time ON mod_text_decision (user_id, created_at DESC) WHERE user_id IS NOT NULL;

-- The human review queue. The only place a copy of the text lives, and it is deleted when it expires (purge job: see rev_purge below).
CREATE TABLE mod_text_review (
  id            bigserial   PRIMARY KEY,
  decision_id   uuid        NOT NULL UNIQUE REFERENCES mod_text_decision (id) ON DELETE CASCADE,
  priority      smallint    NOT NULL DEFAULT 2 CHECK (priority IN (1, 2, 3)),   -- 1 = child safety, 2 = hold and block, 3 = limit
  text_snapshot text        NOT NULL CHECK (char_length(text_snapshot) BETWEEN 1 AND 6000),
  created_at    timestamptz NOT NULL DEFAULT now(),
  expires_at    timestamptz NOT NULL,
  legal_hold    boolean     NOT NULL DEFAULT false,                              -- only when your lawyer says a report must be kept (decision D10)
  status        text        NOT NULL DEFAULT 'open' CHECK (status IN ('open', 'upheld', 'overturned', 'escalated')),
  reviewer      text,
  resolved_at   timestamptz,
  CONSTRAINT rev_expiry   CHECK (expires_at > created_at AND (legal_hold OR expires_at <= created_at + interval '30 days')),
  CONSTRAINT rev_resolved CHECK ((status = 'open' AND reviewer IS NULL AND resolved_at IS NULL) OR (status <> 'open' AND reviewer IS NOT NULL AND resolved_at IS NOT NULL))
);
CREATE INDEX rev_queue ON mod_text_review (priority, created_at) WHERE status = 'open';
CREATE INDEX rev_purge ON mod_text_review (expires_at) WHERE NOT legal_hold;   -- DELETE FROM mod_text_review WHERE expires_at < now() AND NOT legal_hold;

-- One appeal per decision. The service makes sure the appeal is read by a different person than the first reviewer.
CREATE TABLE mod_text_appeal (
  id          bigserial   PRIMARY KEY,
  decision_id uuid        NOT NULL UNIQUE REFERENCES mod_text_decision (id) ON DELETE CASCADE,
  user_id     bigint      NOT NULL,
  note        text        CHECK (note IS NULL OR char_length(note) <= 500),
  created_at  timestamptz NOT NULL DEFAULT now(),
  status      text        NOT NULL DEFAULT 'open' CHECK (status IN ('open', 'upheld', 'overturned')),
  reviewer    text,
  resolved_at timestamptz,
  CONSTRAINT app_resolved CHECK ((status = 'open' AND reviewer IS NULL AND resolved_at IS NULL) OR (status <> 'open' AND reviewer IS NOT NULL AND resolved_at IS NOT NULL))
);

-- Strikes count only when active. A strike that was overturned on appeal is cancelled, never deleted.
CREATE TABLE mod_text_strike (
  id          bigserial   PRIMARY KEY,
  user_id     bigint      NOT NULL,
  decision_id uuid        NOT NULL UNIQUE REFERENCES mod_text_decision (id) ON DELETE CASCADE,
  state       text        NOT NULL CHECK (state IN ('pending', 'active', 'cancelled')),
  created_at  timestamptz NOT NULL DEFAULT now(),
  active_from timestamptz,
  expires_at  timestamptz,
  CONSTRAINT strike_pending CHECK (state <> 'pending' OR (active_from IS NULL AND expires_at IS NULL)),
  CONSTRAINT strike_active  CHECK (state <> 'active' OR (active_from IS NOT NULL AND expires_at IS NOT NULL AND expires_at > active_from))
);
CREATE INDEX strike_user_active ON mod_text_strike (user_id, expires_at) WHERE state = 'active';
