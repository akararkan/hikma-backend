#!/usr/bin/env python3
"""
SQL tests for change set 044 (text moderation v2: mod_lexicon, mod_text_decision, mod_text_review, mod_text_appeal, mod_text_strike,
mod_text_config, mod_text_config_audit), docs/moderation/BRIEF.md Appendix D/E/F, adapted to this schema (uuid person ids, entity columns, config tables).

It runs the REAL migration text: the CREATE statements are read out of src/main/resources/db/changelog/changes/044-text-moderation.yaml
(and its rollback block), then every good row must be accepted, every bad row refused (CHECK / NOT NULL / key / foreign key), uniqueness, cascade,
purge, seed and structure checks must hold, and the rollback must remove all seven tables and ONLY them. With --mutants the SQL is broken on
purpose (every break must be caught). It also checks that the YAML has the same layout as the change set of 043.

It creates and drops ONLY the seven moderation tables, in the database named by PGDATABASE, and REFUSES to start unless that name contains
test, tmp, scratch or throwaway (and never on the development database `irc`). Use a database of its own, because the tables are dropped at the end.
Standard library only; talks to PostgreSQL through `psql` (PGHOST / PGPORT / PGUSER as usual). A table or an index that already exists in that database
under another name is never touched.

Usage:  PGDATABASE=nibras_modtext_be_test python3 -I src/test/sql/mod_text_test.py
        PGDATABASE=nibras_modtext_be_test python3 -I src/test/sql/mod_text_test.py --mutants
"""
import os, re, subprocess, sys, pathlib

HERE = pathlib.Path(__file__).resolve().parent
ROOT = HERE.parent.parent.parent
DB = os.environ.get('PGDATABASE', '')
if not re.search(r'test|tmp|scratch|throwaway', DB) or DB in ('irc', 'postgres', 'template0', 'template1'):
    sys.exit('refusing to run: PGDATABASE must contain test, tmp, scratch or throwaway (and is never irc)')

CHANGE = ROOT / 'src/main/resources/db/changelog/changes/044-text-moderation.yaml'
CHANGE_043 = ROOT / 'src/main/resources/db/changelog/changes/043-app-version-policy.yaml'
MASTER = ROOT / 'src/main/resources/db/changelog/db.changelog-master.yaml'


def blocks(text):
    """The `sql: |` blocks of the change set: (the migration, the rollback). Plain text reading, no YAML library."""
    out, cur, ind = [], None, 0
    for line in text.split('\n'):
        if cur is None:
            m = re.match(r'^(\s*)sql: \|\s*$', line)
            if m: cur, ind = [], len(m.group(1)) + 2
        elif line.strip() == '' or len(line) - len(line.lstrip()) >= ind:
            cur.append(line[ind:] if line.strip() else '')
        else:
            out.append('\n'.join(cur).strip('\n') + '\n'); cur = None
            m = re.match(r'^(\s*)sql: \|\s*$', line)
            if m: cur, ind = [], len(m.group(1)) + 2
    if cur is not None: out.append('\n'.join(cur).strip('\n') + '\n')
    return out


def shape(text):
    """The YAML keys of a change set outside its sql blocks, with their indentation: the layout that Liquibase reads."""
    out, ind = [], None
    for line in text.split('\n'):
        if ind is not None:
            if line.strip() == '' or len(line) - len(line.lstrip()) >= ind: continue
            ind = None
        if re.match(r'^\s*#', line) or not line.strip(): continue
        m = re.match(r'^(\s*)(- )?([A-Za-z]+):(.*)$', line)
        if not m: out.append(('?', line)); continue
        out.append((len(m.group(1)) + (2 if m.group(2) else 0), m.group(3)))
        if re.match(r'^\s*\|\s*$', m.group(4)): ind = len(m.group(1)) + (2 if m.group(2) else 0) + 2
    return out


_b = blocks(CHANGE.read_text())
assert len(_b) == 2, 'expected the migration block and the rollback block in 044'
SQL, ROLLBACK = _b
TABLES = ['mod_lexicon', 'mod_text_decision', 'mod_text_review', 'mod_text_appeal', 'mod_text_strike', 'mod_text_config', 'mod_text_config_audit']


def psql(sql):
    """Runs one script; returns (ok, first error line, stdout)."""
    p = subprocess.run(['psql', '-X', '-q', '-t', '-A', '-v', 'ON_ERROR_STOP=1', '-d', DB, '-f', '-'], input=sql, capture_output=True, text=True)
    err = (p.stderr or '').strip().splitlines()
    return p.returncode == 0, (err[0] if err else ''), p.stdout.strip()


def count(sql):
    ok, err, out = psql(sql)
    if not ok: raise RuntimeError(err)
    return int(out.splitlines()[0]) if out else 0


D1 = "'00000000-0000-0000-0000-000000000001'"
U1 = "'00000000-0000-0000-0000-0000000000a1'"       # a person
A1 = "'00000000-0000-0000-0000-0000000000b1'"       # an admin
A2 = "'00000000-0000-0000-0000-0000000000b2'"       # another admin
NOPE = "'00000000-0000-0000-0000-0000000000ff'"


def ins(table, base, **o):
    d = {**base, **o}
    return f"INSERT INTO {table} ({', '.join(d)}) VALUES ({', '.join(d.values())})"

LEX = dict(term="'alpha'", skeleton="'alpha'", lang="'any'", category="'profanity'", severity='1', match_kind="'word'", added_by=A1, approved_by=A2)
DEC = dict(id=D1, surface="'comment'", lang="'en'", action="'allow'", reasons="'{}'", review='false', appealable='false', strike="'none'", model_version="'xlmr-v2'", config_version="'c1'")
REV = dict(decision_id=D1, text_snapshot="'x'", expires_at="now() + interval '7 days'")
APP = dict(decision_id=D1, user_id=U1)
STK = dict(decision_id=D1, user_id=U1, state="'pending'")
CFG = dict(scope="'chat'")
GCFG = dict(scope="'*'", guard_enabled='true', guard_all_uncovered='true', guard_from='0.5', strike_days='90')
AUD = dict(scope="'chat'", after="'{}'::jsonb")
lex = lambda **o: ins('mod_lexicon', LEX, **o)
dec = lambda **o: ins('mod_text_decision', DEC, **o)
rev = lambda **o: ins('mod_text_review', REV, **o)
app = lambda **o: ins('mod_text_appeal', APP, **o)
stk = lambda **o: ins('mod_text_strike', STK, **o)
cfg = lambda **o: ins('mod_text_config', CFG, **o)
gcfg = lambda **o: ins('mod_text_config', GCFG, **o)
aud = lambda **o: ins('mod_text_config_audit', AUD, **o)
S = lambda n: "'" + 's' * n + "'"
THIRTY = dict(created_at="'2026-01-01'", expires_at="'2026-01-31'")
OPEN_OK = dict(status="'upheld'", reviewer=A1, resolved_at='now()')

# (kind, name, sql)
GOOD = [
  ('lex', 'plain word', lex()), ('lex', 'prefix of 3', lex(match_kind="'prefix'", skeleton="'abc'")), ('lex', 'phrase', lex(match_kind="'phrase'", skeleton="'beta gamma'")),
  ('lex', 'word of 2', lex(skeleton="'ab'")), ('lex', 'Sorani word', lex(skeleton="E'\\u0633\\u06CC\\u0628'", lang="'ckb'")), ('lex', '80 characters', lex(skeleton=S(80))),
  ('lex', 'every category', None), ('lex', 'severity 3', lex(severity='3')), ('lex', 'inactive', lex(active='false')),
  ('dec', 'allow', dec()), ('dec', 'nudge', dec(action="'nudge'")), ('dec', 'limit', dec(action="'limit'", appealable='true')), ('dec', 'hold with review', dec(action="'hold'", appealable='true', review='true')),
  ('dec', 'hold, strike after review', dec(action="'hold'", appealable='true', review='true', strike="'after_review'")), ('dec', 'block, strike after review', dec(action="'block'", appealable='true', review='true', strike="'after_review'")),
  ('dec', 'block, strike now', dec(action="'block'", appealable='true', review='true', strike="'now'")), ('dec', 'escalate', dec(action="'escalate'", review='true', strike="'now'")),
  ('dec', 'guest', dec(user_id='NULL')), ('dec', 'a person (uuid)', dec(user_id=U1)), ('dec', 'score bucket 0 and 10', None),
  ('dec', 'all reasons', dec(reasons="ARRAY['invalid_input','bad_score','no_score','lexicon','score','targeted','strikes','identity_strict','guard_unsafe','guard_controversial','guard_safe_lowered','profile_cap','minor_safety','self_harm']")),
  ('dec', 'guard verdict', dec(guard_verdict="'unsafe'")), ('dec', 'hash of 16 bytes', dec(text_hash="decode('00112233445566778899aabbccddeeff', 'hex')")), ('dec', 'kurdish search', dec(surface="'search'", lang="'ckb'")),
  ('dec', 'item of a post', dec(entity_type="'POST'", entity_ref="'7d1c9e2a-0000-0000-0000-000000000001'", revision='0')), ('dec', 'item without revision', dec(entity_type="'POST_COMMENT'", entity_ref="'x'")),
  ('dec', 'item of 30 and 64 characters', dec(entity_type=S(30), entity_ref=S(64), revision='3')), ('dec', 'case id', dec(case_id=NOPE)), ('dec', 'item and case', dec(entity_type="'POST'", entity_ref="'x'", revision='1', case_id=NOPE)),
  ('rev', 'plain', rev()), ('rev', 'priority 1', rev(priority='1')), ('rev', 'priority 3', rev(priority='3')), ('rev', '6000 characters', rev(text_snapshot="repeat('x', 6000)")), ('rev', 'exactly 30 days', rev(**THIRTY)),
  ('rev', 'legal hold 60 days', rev(created_at="'2026-01-01'", expires_at="'2026-03-02'", legal_hold='true')), ('rev', 'upheld', rev(**OPEN_OK)), ('rev', 'escalated', rev(status="'escalated'", reviewer=A1, resolved_at='now()')),
  ('app', 'plain', app()), ('app', 'note of 500', app(note="repeat('n', 500)")), ('app', 'overturned', app(status="'overturned'", reviewer=A1, resolved_at='now()')),
  ('stk', 'pending', stk()), ('stk', 'active', stk(state="'active'", active_from='now()', expires_at="now() + interval '90 days'")), ('stk', 'cancelled', stk(state="'cancelled'")),
  ('stk', 'cancelled with dates', stk(state="'cancelled'", active_from='now()', expires_at="now() + interval '1 day'")),
  ('cfg', 'a surface with the defaults', cfg()), ('cfg', 'every mode', None), ('cfg', 'every scope', None), ('cfg', 'rollout 0 and 100', None), ('cfg', 'thresholds object', cfg(thresholds='\'{"public":{}}\'::jsonb')),
  ('cfg', 'guard from 0 and 1', None), ('cfg', 'strike days 1 and 365', None), ('cfg', 'version 7 by an admin', cfg(config_version='7', updated_by=A1)), ('cfg', 'surface overrides', cfg(guard_enabled='false', guard_all_uncovered='false', guard_from='0.9', strike_days='30')),
  ('cfg', 'global row', gcfg()), ('cfg', 'global row with thresholds', gcfg(thresholds='\'{}\'::jsonb')),
  ('aud', 'first change', aud()), ('aud', 'change with before', aud(before="'{\"mode\":\"off\"}'::jsonb", changed_by=A1)),
]
BAD = [
  ('lex', 'language fr', lex(lang="'fr'")), ('lex', 'category rude', lex(category="'rude'")), ('lex', 'severity 0', lex(severity='0')), ('lex', 'severity 4', lex(severity='4')), ('lex', 'match regex', lex(match_kind="'regex'")),
  ('lex', 'one person', lex(approved_by=A1)), ('lex', 'empty skeleton', lex(skeleton="''")), ('lex', 'leading space', lex(skeleton="' alpha'")), ('lex', 'trailing space', lex(skeleton="'alpha '")), ('lex', 'double space', lex(match_kind="'phrase'", skeleton="'beta  gamma'")),
  ('lex', 'tab inside', lex(skeleton="E'al\\tpha'")), ('lex', '81 characters', lex(skeleton=S(81))), ('lex', 'word with a space', lex(skeleton="'beta gamma'")), ('lex', 'word of 1', lex(skeleton="'a'")),
  ('lex', 'prefix of 2', lex(match_kind="'prefix'", skeleton="'ab'")), ('lex', 'prefix with a space', lex(match_kind="'prefix'", skeleton="'abc def'")), ('lex', 'phrase without a space', lex(match_kind="'phrase'", skeleton="'alpha'")),
  ('lex', 'term null', lex(term='NULL')), ('lex', 'skeleton null', lex(skeleton='NULL')), ('lex', 'added_by null', lex(added_by='NULL')), ('lex', 'approved_by null', lex(approved_by='NULL')), ('lex', 'lang null', lex(lang='NULL')),
  ('lex', 'added_by not a uuid', lex(added_by="'alice'")), ('lex', 'approved_by not a uuid', lex(approved_by="'bob'")),
  ('dec', 'surface post', dec(surface="'post'")), ('dec', 'lang fr', dec(lang="'fr'")), ('dec', 'lang any', dec(lang="'any'")), ('dec', 'action ban', dec(action="'ban'")), ('dec', 'reason unknown', dec(reasons="ARRAY['x']")),
  ('dec', 'score bucket 11', dec(score_bucket='11')), ('dec', 'score bucket -1', dec(score_bucket='-1')), ('dec', 'guard maybe', dec(guard_verdict="'maybe'")), ('dec', 'hits 51', dec(lexicon_hits='51')), ('dec', 'hits -1', dec(lexicon_hits='-1')),
  ('dec', 'allow appealable', dec(appealable='true')), ('dec', 'nudge appealable', dec(action="'nudge'", appealable='true')), ('dec', 'limit not appealable', dec(action="'limit'")), ('dec', 'hold not appealable', dec(action="'hold'", review='true')),
  ('dec', 'block not appealable', dec(action="'block'", review='true')), ('dec', 'escalate appealable', dec(action="'escalate'", appealable='true', review='true', strike="'now'")), ('dec', 'escalate without review', dec(action="'escalate'", strike="'now'")),
  ('dec', 'escalate strike after', dec(action="'escalate'", review='true', strike="'after_review'")), ('dec', 'escalate strike none', dec(action="'escalate'", review='true')),
  ('dec', 'hold without review', dec(action="'hold'", appealable='true')), ('dec', 'block without review', dec(action="'block'", appealable='true')),
  ('dec', 'limit strike now', dec(action="'limit'", appealable='true', strike="'now'")), ('dec', 'hold strike now', dec(action="'hold'", appealable='true', review='true', strike="'now'")), ('dec', 'allow strike after', dec(strike="'after_review'")),
  ('dec', 'limit strike after', dec(action="'limit'", appealable='true', strike="'after_review'")), ('dec', 'escalate strike after review', dec(action="'escalate'", review='true', strike="'after_review'")),
  ('dec', 'model empty', dec(model_version="''")), ('dec', 'model 81', dec(model_version=S(81))), ('dec', 'config empty', dec(config_version="''")), ('dec', 'config 81', dec(config_version=S(81))),
  ('dec', 'hash of 8 bytes', dec(text_hash="decode('0011223344556677', 'hex')")), ('dec', 'review null', dec(review='NULL')), ('dec', 'appealable null', dec(appealable='NULL')), ('dec', 'strike later', dec(strike="'later'")), ('dec', 'reasons null', dec(reasons='NULL')), ('dec', 'id null', dec(id='NULL')),
  ('dec', 'user not a uuid', dec(user_id="'12'")), ('dec', 'case id not a uuid', dec(case_id="'x'")),
  ('dec', 'item type without ref', dec(entity_type="'POST'")), ('dec', 'item ref without type', dec(entity_ref="'x'")), ('dec', 'item type empty', dec(entity_type="''", entity_ref="'x'")), ('dec', 'item ref empty', dec(entity_type="'POST'", entity_ref="''")),
  ('dec', 'item type 31', dec(entity_type=S(31), entity_ref="'x'")), ('dec', 'item ref 65', dec(entity_type="'POST'", entity_ref=S(65))), ('dec', 'revision -1', dec(entity_type="'POST'", entity_ref="'x'", revision='-1')),
  ('dec', 'revision without item', dec(revision='0')),
  ('rev', 'priority 4', rev(priority='4')), ('rev', 'priority 0', rev(priority='0')), ('rev', 'empty text', rev(text_snapshot="''")), ('rev', '6001 characters', rev(text_snapshot="repeat('x', 6001)")), ('rev', 'text null', rev(text_snapshot='NULL')),
  ('rev', 'expires before created', rev(created_at="'2026-01-02'", expires_at="'2026-01-01'")), ('rev', 'expires at created', rev(created_at="'2026-01-02'", expires_at="'2026-01-02'")), ('rev', '31 days', rev(created_at="'2026-01-01'", expires_at="'2026-02-01'")),
  ('rev', 'expires null', rev(expires_at='NULL')), ('rev', 'status maybe', rev(status="'maybe'", reviewer=A1, resolved_at='now()')), ('rev', 'open with reviewer', rev(reviewer=A1)), ('rev', 'open with time', rev(resolved_at='now()')),
  ('rev', 'upheld without reviewer', rev(status="'upheld'", resolved_at='now()')), ('rev', 'upheld without time', rev(status="'upheld'", reviewer=A1)), ('rev', 'no decision', rev(decision_id=NOPE)),
  ('rev', 'reviewer not a uuid', rev(status="'upheld'", reviewer="'carol'", resolved_at='now()')),
  ('app', 'note of 501', app(note="repeat('n', 501)")), ('app', 'status x', app(status="'x'", reviewer=A1, resolved_at='now()')), ('app', 'open with reviewer', app(reviewer=A1)), ('app', 'open with time', app(resolved_at='now()')), ('app', 'resolved without reviewer', app(status="'upheld'", resolved_at='now()')),
  ('app', 'resolved without time', app(status="'upheld'", reviewer=A1)), ('app', 'user null', app(user_id='NULL')), ('app', 'no decision', app(decision_id=NOPE)), ('app', 'user not a uuid', app(user_id="'7'")),
  ('stk', 'state x', stk(state="'x'")), ('stk', 'pending with start', stk(active_from='now()')), ('stk', 'pending with end', stk(expires_at='now()')), ('stk', 'active without dates', stk(state="'active'")),
  ('stk', 'active without end', stk(state="'active'", active_from='now()')), ('stk', 'active without start', stk(state="'active'", expires_at='now()')), ('stk', 'active ends at start', stk(state="'active'", active_from="'2026-01-01'", expires_at="'2026-01-01'")),
  ('stk', 'active ends before start', stk(state="'active'", active_from="'2026-01-02'", expires_at="'2026-01-01'")), ('stk', 'user null', stk(user_id='NULL')), ('stk', 'no decision', stk(decision_id=NOPE)), ('stk', 'user not a uuid', stk(user_id="'7'")),
  ('cfg', 'scope post', cfg(scope="'post'")), ('cfg', 'scope null', cfg(scope='NULL')), ('cfg', 'mode on', cfg(mode="'on'")), ('cfg', 'mode null', cfg(mode='NULL')), ('cfg', 'rollout 101', cfg(rollout_percent='101')), ('cfg', 'rollout -1', cfg(rollout_percent='-1')),
  ('cfg', 'rollout null', cfg(rollout_percent='NULL')), ('cfg', 'thresholds an array', cfg(thresholds="'[]'::jsonb")), ('cfg', 'thresholds a number', cfg(thresholds="'1'::jsonb")), ('cfg', 'thresholds too big', cfg(thresholds="jsonb_build_object('x', repeat('x', 9000))")),
  ('cfg', 'guard from 1.5', cfg(guard_from='1.5')), ('cfg', 'guard from -0.1', cfg(guard_from='-0.1')), ('cfg', 'strike days 0', cfg(strike_days='0')), ('cfg', 'strike days 366', cfg(strike_days='366')),
  ('cfg', 'version 0', cfg(config_version='0')), ('cfg', 'version null', cfg(config_version='NULL')), ('cfg', 'updated_by not a uuid', cfg(updated_by="'dave'")),
  ('cfg', 'global row in shadow mode', gcfg(mode="'shadow'")), ('cfg', 'global row with a rollout', gcfg(rollout_percent='10')), ('cfg', 'global row without guard_enabled', gcfg(guard_enabled='NULL')),
  ('cfg', 'global row without guard_all_uncovered', gcfg(guard_all_uncovered='NULL')), ('cfg', 'global row without guard_from', gcfg(guard_from='NULL')), ('cfg', 'global row without strike_days', gcfg(strike_days='NULL')),
  ('aud', 'after null', aud(after='NULL')), ('aud', 'scope null', aud(scope='NULL')), ('aud', 'changed_by not a uuid', aud(changed_by="'erin'")),
]
CATEGORIES = ['threat', 'hate', 'harassment', 'sexual', 'profanity', 'self_harm', 'minor_sexual']
LANGS_ALL = ['any', 'ckb', 'kmr', 'ar', 'en', 'other', 'unknown']
SCOPES = ['*', 'username', 'display_name', 'tag', 'bio', 'caption', 'comment', 'reply', 'chat', 'search']
CLEAN = 'DELETE FROM mod_text_config_audit; DELETE FROM mod_text_strike; DELETE FROM mod_text_appeal; DELETE FROM mod_text_review; DELETE FROM mod_text_decision; DELETE FROM mod_lexicon; DELETE FROM mod_text_config;'
PREP = {'rev': dec(), 'app': dec(), 'stk': dec()}


def first(e): return str(e).splitlines()[0] if str(e) else 'refused'


def run(sql_text, rollback_text, quiet=False):
    """Returns a list of failures (empty = all good)."""
    fails = []
    psql(rollback_text)
    ok, err, _ = psql(sql_text)
    if not ok: psql(rollback_text); return [f'SQL does not run: {err}']
    # the rows that the migration itself writes: every surface off, the global row with the starting numbers
    try:
        if count('SELECT count(*) FROM mod_text_config') != 10: fails.append('the migration must write ten config rows (one global, nine surfaces)')
        if count("SELECT count(*) FROM mod_text_config WHERE mode <> 'off' OR rollout_percent <> 0") != 0: fails.append('a config row does not start at mode off and rollout 0')
        if count("SELECT count(*) FROM mod_text_config WHERE scope = '*' AND strike_days = 90 AND guard_enabled AND guard_all_uncovered AND guard_from = 0.5 AND config_version = 1") != 1: fails.append('the global config row does not start with strike days 90 and the default guard settings')
        if count("SELECT count(*) FROM mod_text_config WHERE scope <> '*' AND thresholds IS NULL AND strike_days IS NULL AND guard_enabled IS NULL AND guard_all_uncovered IS NULL AND guard_from IS NULL") != 9: fails.append('the nine surface rows must follow the global row (NULL columns)')
        if count("SELECT count(DISTINCT scope) FROM mod_text_config WHERE scope IN ('username', 'display_name', 'tag', 'bio', 'caption', 'comment', 'reply', 'chat', 'search')") != 9: fails.append('a surface has no config row')
    except RuntimeError as e: fails.append(f'seed check crashed: {e}')

    def one(kind, name, q, want_ok):
        """Clean, prepare, run. Returns 'setup' when the preparation failed, else whether the row was accepted."""
        prep = PREP.get(kind)
        script = CLEAN + (f' {prep};' if prep else '') + " SELECT 'PREP-OK';\n" + q + ';'
        okk, err, out = psql(script)
        if not okk and 'PREP-OK' not in out: fails.append(f'setup failed for {kind} {name}: {err}'); return
        if want_ok and not okk: fails.append(f'good row refused: {kind} {name}: {err}')
        if not want_ok and okk: fails.append(f'bad row accepted: {kind} {name}')

    for kind, name, q in GOOD:
        if q is None:
            if name == 'every category':
                for c in CATEGORIES: one(kind, 'category ' + c, lex(category=f"'{c}'"), True)
                for l in LANGS_ALL: one(kind, 'lang ' + l, lex(lang=f"'{l}'"), True)
                for m, s in [('word', 'alpha'), ('prefix', 'alp'), ('phrase', 'al pha')]: one(kind, 'kind ' + m, lex(match_kind=f"'{m}'", skeleton=f"'{s}'"), True)
            elif name == 'score bucket 0 and 10':
                for b in (0, 10): one(kind, f'score bucket {b}', dec(score_bucket=str(b)), True)
            elif name == 'every mode':
                for m in ('off', 'shadow', 'lexicon_only', 'enforce'): one(kind, 'mode ' + m, cfg(mode=f"'{m}'"), True)
            elif name == 'every scope':
                for s in SCOPES[1:]: one(kind, 'scope ' + s, cfg(scope=f"'{s}'"), True)
            elif name == 'rollout 0 and 100':
                for r in (0, 100): one(kind, f'rollout {r}', cfg(rollout_percent=str(r)), True)
            elif name == 'guard from 0 and 1':
                for g in ('0', '1', '0.5'): one(kind, f'guard from {g}', cfg(guard_from=g), True)
            elif name == 'strike days 1 and 365':
                for d in (1, 365): one(kind, f'strike days {d}', cfg(strike_days=str(d)), True)
            continue
        one(kind, name, q, True)
    for kind, name, q in BAD: one(kind, name, q, False)

    def two(label, setup, again):
        """The second statement must be refused."""
        okk, err, out = psql(CLEAN + ' ' + setup + " SELECT 'FIRST-OK';\n" + again + ';')
        if okk: fails.append(label)
        elif 'FIRST-OK' not in out: fails.append(f'setup failed for: {label}: {err}')

    # uniqueness
    two('the same word, kind and language twice accepted', lex() + ';', lex(term="'again'"))
    ok2, e2, _ = psql(CLEAN + ' ' + lex() + '; ' + lex(lang="'ckb'") + '; ' + lex(match_kind="'prefix'", skeleton="'alpha'") + ';')
    if not ok2: fails.append(f'the same word for another language or kind is refused: {e2}')
    for kind, make in (('rev', rev), ('app', app), ('stk', stk)):
        two(f'two {kind} rows for one decision accepted', dec() + '; ' + make() + ';', make())
    two('two config rows for one scope accepted', cfg() + ';', cfg())
    # cascade: deleting a decision removes everything that hangs on it
    okc, ec, _ = psql(CLEAN + ' ' + dec() + '; ' + rev() + '; ' + app() + '; ' + stk() + '; DELETE FROM mod_text_decision;')
    if not okc: fails.append(f'cascade check crashed: {ec}')
    for t in ('mod_text_review', 'mod_text_appeal', 'mod_text_strike'):
        if count(f'SELECT count(*) FROM {t}') != 0: fails.append(f'{t} row survived the deletion of its decision')
    # purge: expired rows go, a legal hold stays, a row that has not expired stays
    d2, d3 = "'00000000-0000-0000-0000-000000000002'", "'00000000-0000-0000-0000-000000000003'"
    okp, ep, _ = psql(CLEAN + ' ' + dec() + '; ' + dec(id=d2) + '; ' + dec(id=d3) + '; '
                      + rev(created_at="now() - interval '40 days'", expires_at="now() - interval '10 days'") + '; '
                      + rev(decision_id=d2, created_at="now() - interval '40 days'", expires_at="now() - interval '10 days'", legal_hold='true') + '; '
                      + rev(decision_id=d3) + '; DELETE FROM mod_text_review WHERE expires_at < now() AND NOT legal_hold;')
    if not okp: fails.append(f'purge check crashed: {ep}')
    elif count('SELECT count(*) FROM mod_text_review') != 2: fails.append('the purge statement did not leave exactly the held row and the fresh row')
    psql(CLEAN)

    # structure: no column in the decision log can hold the text, ids are uuid, only three foreign keys, the indexes exist
    try:
        if count("SELECT count(*) FROM information_schema.columns WHERE table_name = 'mod_text_decision' AND column_name ~ '(text|body|content|message|snapshot)' AND column_name <> 'text_hash'") != 0: fails.append('the decision log has a column that could hold the text')
        if count("SELECT count(*) FROM information_schema.columns WHERE table_name = 'mod_text_decision' AND column_name = 'score'") != 0: fails.append('the decision log keeps the exact score')
        if count("SELECT count(*) FROM information_schema.columns WHERE table_name = 'mod_text_decision' AND column_name IN ('entity_type', 'entity_ref', 'revision', 'case_id')") != 4: fails.append('the decision log lacks the item columns')
        if count("SELECT count(*) FROM information_schema.columns WHERE table_name IN ('mod_lexicon','mod_text_decision','mod_text_review','mod_text_appeal','mod_text_strike','mod_text_config','mod_text_config_audit') AND column_name IN ('user_id','added_by','approved_by','reviewer','updated_by','changed_by','case_id','decision_id') AND data_type <> 'uuid'") != 0: fails.append('a person or case id is not a uuid')
        if count("SELECT count(*) FROM information_schema.columns WHERE table_name = 'mod_text_decision' AND column_name = 'user_id' AND is_nullable = 'YES'") != 1: fails.append('mod_text_decision.user_id must allow NULL (guest, sign-up name)')
        if count("SELECT count(*) FROM information_schema.columns WHERE table_name = 'mod_text_decision' AND column_name = 'case_id' AND is_nullable = 'YES'") != 1: fails.append('mod_text_decision.case_id must allow NULL')
        if count("SELECT count(*) FROM information_schema.table_constraints WHERE constraint_type = 'FOREIGN KEY' AND table_name IN ('mod_lexicon','mod_text_decision','mod_text_review','mod_text_appeal','mod_text_strike','mod_text_config','mod_text_config_audit')") != 3: fails.append('exactly three foreign keys are expected (review, appeal, strike to the decision)')
        for ix in ('mod_dec_user_time', 'mod_dec_entity', 'mod_dec_case', 'rev_queue', 'rev_purge', 'strike_user_active', 'mod_cfg_audit_scope_time'):
            if count(f"SELECT count(*) FROM pg_indexes WHERE indexname = '{ix}'") != 1: fails.append(f'index missing: {ix}')
    except RuntimeError as e: fails.append(f'structure check crashed: {e}')
    psql(rollback_text)
    if count("SELECT count(*) FROM information_schema.tables WHERE table_name IN ('mod_lexicon','mod_text_decision','mod_text_review','mod_text_appeal','mod_text_strike','mod_text_config','mod_text_config_audit')") != 0: fails.append('rollback left a table behind')
    if not quiet: print(f'{len(GOOD)} good rows (more inside the grouped ones), {len(BAD)} bad rows, seed, uniqueness, cascade, purge, structure and rollback checks:', 'all pass' if not fails else fails)
    return fails

MUTANTS = []
PREFIX_TABLE = {'lex': 'mod_lexicon', 'dec': 'mod_text_decision', 'rev': 'mod_text_review', 'app': 'mod_text_appeal', 'stk': 'mod_text_strike', 'cfg': 'mod_text_config', 'seed': 'mod_text_config', 'aud': 'mod_text_config_audit'}
def mu(name, old, new): MUTANTS.append((name, old, new))
mu('lex lang list', "CHECK (lang IN ('any', 'ckb', 'kmr', 'ar', 'en', 'other', 'unknown'))", "CHECK (lang IN ('any', 'ckb', 'kmr', 'ar', 'en', 'other', 'unknown', 'fr'))")
mu('lex lang gone', "CHECK (lang IN ('any', 'ckb', 'kmr', 'ar', 'en', 'other', 'unknown'))", "")
mu('lex lang missing ckb', "CHECK (lang IN ('any', 'ckb', 'kmr'", "CHECK (lang IN ('any', 'kmr'")
mu('lex category gone', "CHECK (category IN ('threat', 'hate', 'harassment', 'sexual', 'profanity', 'self_harm', 'minor_sexual'))", "")
mu('lex category extra', "CHECK (category IN ('threat', 'hate', 'harassment', 'sexual', 'profanity', 'self_harm', 'minor_sexual'))", "CHECK (category IN ('threat', 'hate', 'harassment', 'sexual', 'profanity', 'self_harm', 'minor_sexual', 'rude'))")
mu('lex category missing hate', "CHECK (category IN ('threat', 'hate',", "CHECK (category IN ('threat',")
mu('lex severity low', "CHECK (severity BETWEEN 1 AND 3)", "CHECK (severity BETWEEN 0 AND 3)")
mu('lex severity high', "CHECK (severity BETWEEN 1 AND 3)", "CHECK (severity BETWEEN 1 AND 4)")
mu('lex severity gone', "CHECK (severity BETWEEN 1 AND 3)", "")
mu('lex kind gone', "CHECK (match_kind IN ('word', 'prefix', 'phrase'))", "")
mu('lex kind extra', "CHECK (match_kind IN ('word', 'prefix', 'phrase'))", "CHECK (match_kind IN ('word', 'prefix', 'phrase', 'regex'))")
mu('lex kind missing prefix', "CHECK (match_kind IN ('word', 'prefix', 'phrase'))", "CHECK (match_kind IN ('word', 'phrase'))")
mu('lex two people', "CONSTRAINT lex_two_people CHECK (added_by <> approved_by),\n", "")
mu('lex skeleton shape', "skeleton ~ '^[^ ]+( [^ ]+)*$' AND ", "")
mu('lex skeleton start', "'^[^ ]+( [^ ]+)*$'", "'[^ ]+( [^ ]+)*$'")
mu('lex skeleton end', "'^[^ ]+( [^ ]+)*$'", "'^[^ ]+( [^ ]+)*'")
mu('lex skeleton single space', "'^[^ ]+( [^ ]+)*$'", "'^[^ ]+( +[^ ]+)*$'")
mu('lex skeleton control', " AND skeleton !~ '[[:cntrl:]]'", "")
mu('lex skeleton 80', "char_length(skeleton) <= 80", "char_length(skeleton) <= 81")
mu('lex skeleton 80 low', "char_length(skeleton) <= 80", "char_length(skeleton) <= 79")
mu('lex skeleton length gone', " AND char_length(skeleton) <= 80", "")
mu('lex word space', "OR (position(' ' IN skeleton) = 0 AND char_length(skeleton) >= 2))", "OR (char_length(skeleton) >= 2))")
mu('lex word length', "char_length(skeleton) >= 2", "char_length(skeleton) >= 1")
mu('lex word length high', "char_length(skeleton) >= 2", "char_length(skeleton) >= 3")
mu('lex prefix space', "OR (position(' ' IN skeleton) = 0 AND char_length(skeleton) >= 3))", "OR (char_length(skeleton) >= 3))")
mu('lex prefix length', "char_length(skeleton) >= 3", "char_length(skeleton) >= 2")
mu('lex prefix length high', "char_length(skeleton) >= 3", "char_length(skeleton) >= 4")
mu('lex phrase space', "position(' ' IN skeleton) > 0)", "true)")
mu('lex unique', ",\n  CONSTRAINT lex_unique     UNIQUE (match_kind, lang, skeleton)", "")
mu('lex unique lang', "UNIQUE (match_kind, lang, skeleton)", "UNIQUE (match_kind, skeleton)")
mu('lex unique kind', "UNIQUE (match_kind, lang, skeleton)", "UNIQUE (lang, skeleton)")
mu('lex term null', "term        text        NOT NULL", "term        text")
mu('lex skeleton null', "skeleton    text        NOT NULL", "skeleton    text")
mu('lex added null', "added_by    uuid        NOT NULL", "added_by    uuid")
mu('lex approved null', "approved_by uuid        NOT NULL", "approved_by uuid")
mu('lex lang null', "lang        text        NOT NULL CHECK (lang IN ('any'", "lang        text        CHECK (lang IN ('any'")
mu('dec surface gone', "CHECK (surface IN ('username', 'display_name', 'tag', 'bio', 'caption', 'comment', 'reply', 'chat', 'search'))", "")
mu('dec surface extra', "'chat', 'search'))", "'chat', 'search', 'post'))")
mu('dec lang any', "CHECK (lang IN ('ckb', 'kmr', 'ar', 'en', 'other', 'unknown'))", "CHECK (lang IN ('any', 'ckb', 'kmr', 'ar', 'en', 'other', 'unknown'))")
mu('dec lang gone', "CHECK (lang IN ('ckb', 'kmr', 'ar', 'en', 'other', 'unknown'))", "")
mu('dec action gone', "CHECK (action IN ('allow', 'nudge', 'limit', 'hold', 'block', 'escalate'))", "")
mu('dec action extra', "CHECK (action IN ('allow', 'nudge', 'limit', 'hold', 'block', 'escalate'))", "CHECK (action IN ('allow', 'nudge', 'limit', 'hold', 'block', 'escalate', 'ban'))")
mu('dec reasons gone', "CHECK (reasons <@ ARRAY[", "CHECK (true OR reasons <@ ARRAY[")
mu('dec reasons subset', "reasons <@ ARRAY[", "reasons && ARRAY[")
mu('dec reasons missing self_harm', "'minor_safety', 'self_harm']::text[]", "'minor_safety']::text[]")
mu('dec reasons missing first', "ARRAY['invalid_input', ", "ARRAY[")
mu('dec score bucket high', "CHECK (score_bucket BETWEEN 0 AND 10)", "CHECK (score_bucket BETWEEN 0 AND 11)")
mu('dec score bucket low', "CHECK (score_bucket BETWEEN 0 AND 10)", "CHECK (score_bucket BETWEEN -1 AND 10)")
mu('dec score bucket zero', "CHECK (score_bucket BETWEEN 0 AND 10)", "CHECK (score_bucket BETWEEN 1 AND 10)")
mu('dec score bucket gone', "CHECK (score_bucket BETWEEN 0 AND 10)", "")
mu('dec guard gone', "CHECK (guard_verdict IN ('safe', 'controversial', 'unsafe'))", "")
mu('dec hits high', "CHECK (lexicon_hits BETWEEN 0 AND 50)", "CHECK (lexicon_hits BETWEEN 0 AND 51)")
mu('dec hits low', "CHECK (lexicon_hits BETWEEN 0 AND 50)", "CHECK (lexicon_hits BETWEEN -1 AND 50)")
mu('dec strike list', "CHECK (strike IN ('none', 'after_review', 'now'))", "")
mu('dec model high', "CHECK (char_length(model_version) BETWEEN 1 AND 80)", "CHECK (char_length(model_version) BETWEEN 1 AND 81)")
mu('dec model low', "CHECK (char_length(model_version) BETWEEN 1 AND 80)", "CHECK (char_length(model_version) BETWEEN 0 AND 80)")
mu('dec config high', "CHECK (char_length(config_version) BETWEEN 1 AND 80)", "CHECK (char_length(config_version) BETWEEN 1 AND 81)")
mu('dec config low', "CHECK (char_length(config_version) BETWEEN 1 AND 80)", "CHECK (char_length(config_version) BETWEEN 0 AND 80)")
mu('dec hash length', "octet_length(text_hash) = 16", "octet_length(text_hash) >= 8")
mu('dec appeal rule', "CONSTRAINT dec_appeal   CHECK (appealable = (action IN ('limit', 'hold', 'block'))),\n", "")
mu('dec appeal missing limit', "appealable = (action IN ('limit', 'hold', 'block'))", "appealable = (action IN ('hold', 'block'))")
mu('dec appeal extra nudge', "appealable = (action IN ('limit', 'hold', 'block'))", "appealable = (action IN ('nudge', 'limit', 'hold', 'block'))")
mu('dec escalate rule', "CONSTRAINT dec_escalate CHECK (action <> 'escalate' OR (review AND strike = 'now')),\n", "")
mu('dec escalate review', "(review AND strike = 'now')", "(strike = 'now')")
mu('dec escalate strike', "(review AND strike = 'now')", "(review)")
mu('dec review rule', "CONSTRAINT dec_review   CHECK (action NOT IN ('hold', 'block') OR review),\n", "")
mu('dec review hold only', "action NOT IN ('hold', 'block') OR review", "action NOT IN ('hold') OR review")
mu('dec review block only', "action NOT IN ('hold', 'block') OR review", "action NOT IN ('block') OR review")
mu('dec strike now rule', "CONSTRAINT dec_strike_now    CHECK (strike <> 'now' OR action IN ('block', 'escalate')),\n", "")
mu('dec strike now escalate', "action IN ('block', 'escalate')),", "action IN ('block')),")
mu('dec strike now hold', "action IN ('block', 'escalate')),", "action IN ('hold', 'block', 'escalate')),")
mu('dec strike after rule', ",\n  CONSTRAINT dec_strike_after  CHECK (strike <> 'after_review' OR action IN ('hold', 'block'))", "")
mu('dec strike after block', "strike <> 'after_review' OR action IN ('hold', 'block')", "strike <> 'after_review' OR action IN ('hold')")
mu('dec strike after hold', "strike <> 'after_review' OR action IN ('hold', 'block')", "strike <> 'after_review' OR action IN ('block')")
mu('dec strike after limit', "strike <> 'after_review' OR action IN ('hold', 'block')", "strike <> 'after_review' OR action IN ('limit', 'hold', 'block')")
mu('dec review null', "review         boolean     NOT NULL", "review         boolean")
mu('dec appealable null', "appealable     boolean     NOT NULL", "appealable     boolean")
mu('dec reasons null', "reasons        text[]      NOT NULL", "reasons        text[]")
mu('dec user index', "CREATE INDEX mod_dec_user_time ON mod_text_decision (user_id, created_at DESC) WHERE user_id IS NOT NULL;", "")
mu('rev decision unique', "decision_id   uuid        NOT NULL UNIQUE REFERENCES", "decision_id   uuid        NOT NULL REFERENCES")
mu('rev decision cascade', "REFERENCES mod_text_decision (id) ON DELETE CASCADE,\n  priority", "REFERENCES mod_text_decision (id),\n  priority")
mu('rev decision fk', "NOT NULL UNIQUE REFERENCES mod_text_decision (id) ON DELETE CASCADE,\n  priority", "NOT NULL UNIQUE,\n  priority")
mu('rev priority', "CHECK (priority IN (1, 2, 3))", "CHECK (priority IN (1, 2, 3, 4))")
mu('rev priority gone', "CHECK (priority IN (1, 2, 3))", "")
mu('rev text high', "CHECK (char_length(text_snapshot) BETWEEN 1 AND 6000)", "CHECK (char_length(text_snapshot) BETWEEN 1 AND 6001)")
mu('rev text low', "CHECK (char_length(text_snapshot) BETWEEN 1 AND 6000)", "CHECK (char_length(text_snapshot) BETWEEN 0 AND 6000)")
mu('rev text high low', "CHECK (char_length(text_snapshot) BETWEEN 1 AND 6000)", "CHECK (char_length(text_snapshot) BETWEEN 1 AND 5999)")
mu('rev expires null', "expires_at    timestamptz NOT NULL,", "expires_at    timestamptz,")
mu('rev expiry order', "expires_at > created_at AND", "expires_at >= created_at AND")
mu('rev expiry order gone', "expires_at > created_at AND ", "")
mu('rev expiry 30', "interval '30 days'", "interval '31 days'")
mu('rev expiry 30 low', "interval '30 days'", "interval '29 days'")
mu('rev expiry hold gone', "(legal_hold OR expires_at <= created_at + interval '30 days')", "(expires_at <= created_at + interval '30 days')")
mu('rev expiry limit gone', "(legal_hold OR expires_at <= created_at + interval '30 days')", "true")
mu('rev status', "CHECK (status IN ('open', 'upheld', 'overturned', 'escalated'))", "")
mu('rev resolved rule', ",\n  CONSTRAINT rev_resolved CHECK ((status = 'open' AND reviewer IS NULL AND resolved_at IS NULL) OR (status <> 'open' AND reviewer IS NOT NULL AND resolved_at IS NOT NULL))", "")
mu('rev resolved open reviewer', "(status = 'open' AND reviewer IS NULL AND resolved_at IS NULL) OR (status <> 'open' AND reviewer IS NOT NULL AND resolved_at IS NOT NULL))\n);\nCREATE INDEX rev_queue", "(status = 'open' AND resolved_at IS NULL) OR (status <> 'open' AND reviewer IS NOT NULL AND resolved_at IS NOT NULL))\n);\nCREATE INDEX rev_queue")
mu('rev resolved open time', "(status = 'open' AND reviewer IS NULL AND resolved_at IS NULL) OR (status <> 'open' AND reviewer IS NOT NULL AND resolved_at IS NOT NULL))\n);\nCREATE INDEX rev_queue", "(status = 'open' AND reviewer IS NULL) OR (status <> 'open' AND reviewer IS NOT NULL AND resolved_at IS NOT NULL))\n);\nCREATE INDEX rev_queue")
mu('rev resolved closed reviewer', "(status <> 'open' AND reviewer IS NOT NULL AND resolved_at IS NOT NULL))\n);\nCREATE INDEX rev_queue", "(status <> 'open' AND resolved_at IS NOT NULL))\n);\nCREATE INDEX rev_queue")
mu('rev resolved closed time', "(status <> 'open' AND reviewer IS NOT NULL AND resolved_at IS NOT NULL))\n);\nCREATE INDEX rev_queue", "(status <> 'open' AND reviewer IS NOT NULL))\n);\nCREATE INDEX rev_queue")
mu('rev queue index', "CREATE INDEX rev_queue ON mod_text_review (priority, created_at) WHERE status = 'open';\n", "")
mu('rev purge index', "CREATE INDEX rev_purge ON mod_text_review (expires_at) WHERE NOT legal_hold;", "")
mu('rev text null', "text_snapshot text        NOT NULL", "text_snapshot text")
mu('app decision unique', "decision_id uuid        NOT NULL UNIQUE REFERENCES", "decision_id uuid        NOT NULL REFERENCES")
mu('app cascade', "REFERENCES mod_text_decision (id) ON DELETE CASCADE,", "REFERENCES mod_text_decision (id),")
mu('app user null', "user_id     uuid        NOT NULL,", "user_id     uuid,")
mu('app note', "CHECK (note IS NULL OR char_length(note) <= 500)", "CHECK (note IS NULL OR char_length(note) <= 501)")
mu('app note gone', "CHECK (note IS NULL OR char_length(note) <= 500)", "")
mu('app status', "CHECK (status IN ('open', 'upheld', 'overturned'))", "")
mu('app resolved rule', ",\n  CONSTRAINT app_resolved CHECK ((status = 'open' AND reviewer IS NULL AND resolved_at IS NULL) OR (status <> 'open' AND reviewer IS NOT NULL AND resolved_at IS NOT NULL))", "")
mu('app resolved open reviewer', "CONSTRAINT app_resolved CHECK ((status = 'open' AND reviewer IS NULL AND resolved_at IS NULL)", "CONSTRAINT app_resolved CHECK ((status = 'open' AND resolved_at IS NULL)")
mu('app resolved closed time', "(status <> 'open' AND reviewer IS NOT NULL AND resolved_at IS NOT NULL))\n);\n\n-- Strikes", "(status <> 'open' AND reviewer IS NOT NULL))\n);\n\n-- Strikes")
mu('app resolved closed reviewer', "(status <> 'open' AND reviewer IS NOT NULL AND resolved_at IS NOT NULL))\n);\n\n-- Strikes", "(status <> 'open' AND resolved_at IS NOT NULL))\n);\n\n-- Strikes")
mu('stk decision unique', "decision_id uuid        NOT NULL UNIQUE REFERENCES", "decision_id uuid        NOT NULL REFERENCES")
mu('stk cascade', "ON DELETE CASCADE,", ",")
mu('stk user null', "user_id     uuid        NOT NULL,", "user_id     uuid,")
mu('stk state', "CHECK (state IN ('pending', 'active', 'cancelled'))", "")
mu('stk pending rule', "CONSTRAINT strike_pending CHECK (state <> 'pending' OR (active_from IS NULL AND expires_at IS NULL)),\n", "")
mu('stk pending start', "(active_from IS NULL AND expires_at IS NULL)", "(expires_at IS NULL)")
mu('stk pending end', "(active_from IS NULL AND expires_at IS NULL)", "(active_from IS NULL)")
mu('stk active rule', ",\n  CONSTRAINT strike_active  CHECK (state <> 'active' OR (active_from IS NOT NULL AND expires_at IS NOT NULL AND expires_at > active_from))", "")
mu('stk active start', "(active_from IS NOT NULL AND expires_at IS NOT NULL AND expires_at > active_from)", "(expires_at IS NOT NULL AND expires_at > active_from)")
mu('stk active end', "(active_from IS NOT NULL AND expires_at IS NOT NULL AND expires_at > active_from)", "(active_from IS NOT NULL AND expires_at > active_from)")
mu('stk active order', "expires_at > active_from))", "expires_at >= active_from))")
mu('stk active order gone', "AND expires_at > active_from))", "))")
mu('stk index', "CREATE INDEX strike_user_active ON mod_text_strike (user_id, expires_at) WHERE state = 'active';", "")

# ── new tests of what this schema adds: item columns, uuid ids, config tables ──
mu('dec entity pair', "  CONSTRAINT dec_entity_pair   CHECK ((entity_type IS NULL) = (entity_ref IS NULL)),\n", "")
mu('dec entity pair one-sided', "(entity_type IS NULL) = (entity_ref IS NULL)", "(entity_type IS NULL) OR (entity_ref IS NULL)")
mu('dec entity type high', "char_length(entity_type) BETWEEN 1 AND 30", "char_length(entity_type) BETWEEN 1 AND 31")
mu('dec entity type low', "char_length(entity_type) BETWEEN 1 AND 30", "char_length(entity_type) BETWEEN 0 AND 30")
mu('dec entity ref high', "char_length(entity_ref) BETWEEN 1 AND 64", "char_length(entity_ref) BETWEEN 1 AND 65")
mu('dec entity ref low', "char_length(entity_ref) BETWEEN 1 AND 64", "char_length(entity_ref) BETWEEN 0 AND 64")
mu('dec entity length rule', "  CONSTRAINT dec_entity_len    CHECK (entity_type IS NULL OR (char_length(entity_type) BETWEEN 1 AND 30 AND char_length(entity_ref) BETWEEN 1 AND 64)),\n", "")
mu('dec revision negative', "revision >= 0", "revision >= -1")
mu('dec revision needs an item', "(entity_type IS NOT NULL AND revision >= 0)", "revision >= 0")
mu('dec revision rule', ",\n  CONSTRAINT dec_revision      CHECK (revision IS NULL OR (entity_type IS NOT NULL AND revision >= 0))", "")
mu('dec entity index', "CREATE INDEX mod_dec_entity ON mod_text_decision (entity_type, entity_ref) WHERE entity_type IS NOT NULL;", "")
mu('dec case index', "CREATE INDEX mod_dec_case ON mod_text_decision (case_id) WHERE case_id IS NOT NULL;", "")
mu('dec user is not uuid', "user_id        uuid,", "user_id        bigint,")
mu('dec user not null', "user_id        uuid,", "user_id        uuid NOT NULL,")
mu('dec case is not uuid', "case_id        uuid,", "case_id        text,")
mu('dec no entity columns', "  entity_type    text,", "  entity_type_x  text,")
mu('lex added is not uuid', "added_by    uuid        NOT NULL", "added_by    text        NOT NULL")
mu('lex approved is not uuid', "approved_by uuid        NOT NULL", "approved_by text        NOT NULL")
mu('rev reviewer is not uuid', "reviewer      uuid,", "reviewer      text,")
mu('app reviewer is not uuid', "reviewer    uuid,", "reviewer    text,")
mu('app user is not uuid', "user_id     uuid        NOT NULL,", "user_id     bigint      NOT NULL,")
mu('stk user is not uuid', "user_id     uuid        NOT NULL,", "user_id     bigint      NOT NULL,")
mu('cfg primary key', "text        PRIMARY KEY CHECK (scope", "text        CHECK (scope")
mu('cfg scope list', "'chat', 'search'))", "'chat', 'search', 'post'))")
mu('cfg scope gone', " CHECK (scope IN ('*', 'username', 'display_name', 'tag', 'bio', 'caption', 'comment', 'reply', 'chat', 'search'))", "")
mu('cfg mode list', "CHECK (mode IN ('off', 'shadow', 'lexicon_only', 'enforce'))", "CHECK (mode IN ('off', 'shadow', 'lexicon_only', 'enforce', 'on'))")
mu('cfg mode gone', " CHECK (mode IN ('off', 'shadow', 'lexicon_only', 'enforce'))", "")
mu('cfg mode missing shadow', "('off', 'shadow', 'lexicon_only', 'enforce')", "('off', 'lexicon_only', 'enforce')")
mu('cfg mode default', "DEFAULT 'off' CHECK (mode", "DEFAULT 'shadow' CHECK (mode")
mu('cfg mode null', "mode                text        NOT NULL", "mode                text")
mu('cfg rollout default', "DEFAULT 0 CHECK (rollout_percent", "DEFAULT 100 CHECK (rollout_percent")
mu('cfg rollout high', "rollout_percent BETWEEN 0 AND 100", "rollout_percent BETWEEN 0 AND 101")
mu('cfg rollout low', "rollout_percent BETWEEN 0 AND 100", "rollout_percent BETWEEN -1 AND 100")
mu('cfg rollout gone', " CHECK (rollout_percent BETWEEN 0 AND 100)", "")
mu('cfg thresholds object', "jsonb_typeof(thresholds) = 'object'", "true")
mu('cfg thresholds size', "pg_column_size(thresholds) <= 8192", "pg_column_size(thresholds) <= 8192000")
mu('cfg guard from high', "guard_from BETWEEN 0 AND 1", "guard_from BETWEEN 0 AND 2")
mu('cfg guard from low', "guard_from BETWEEN 0 AND 1", "guard_from BETWEEN -1 AND 1")
mu('cfg strike days high', "strike_days BETWEEN 1 AND 365", "strike_days BETWEEN 1 AND 366")
mu('cfg strike days low', "strike_days BETWEEN 1 AND 365", "strike_days BETWEEN 0 AND 365")
mu('cfg version low', "config_version >= 1", "config_version >= 0")
mu('cfg version null', "bigint      NOT NULL DEFAULT 1", "bigint      DEFAULT 1")
mu('cfg updated_by is not uuid', "updated_by          uuid,", "updated_by          text,")
mu('cfg global rule', ",\n  CONSTRAINT cfg_global CHECK (scope <> '*' OR (mode = 'off' AND rollout_percent = 0 AND guard_enabled IS NOT NULL AND guard_all_uncovered IS NOT NULL AND guard_from IS NOT NULL AND strike_days IS NOT NULL))", "")
mu('cfg global mode', "(mode = 'off' AND rollout_percent = 0 AND", "(rollout_percent = 0 AND")
mu('cfg global rollout', "AND rollout_percent = 0 AND guard_enabled", "AND guard_enabled")
mu('cfg global guard enabled', "AND guard_enabled IS NOT NULL", "")
mu('cfg global guard all uncovered', "AND guard_all_uncovered IS NOT NULL", "")
mu('cfg global guard from', "AND guard_from IS NOT NULL", "")
mu('cfg global strike days', "AND strike_days IS NOT NULL))", "))")
mu('seed global row', "INSERT INTO mod_text_config (scope, guard_enabled, guard_all_uncovered, guard_from, strike_days) VALUES ('*', true, true, 0.5, 90);", "")
mu('seed strike days', "VALUES ('*', true, true, 0.5, 90)", "VALUES ('*', true, true, 0.5, 30)")
mu('seed guard from', "VALUES ('*', true, true, 0.5, 90)", "VALUES ('*', true, true, 0.7, 90)")
mu('seed guard enabled', "VALUES ('*', true, true, 0.5, 90)", "VALUES ('*', false, true, 0.5, 90)")
mu('seed guard all uncovered', "VALUES ('*', true, true, 0.5, 90)", "VALUES ('*', true, false, 0.5, 90)")
mu('seed a surface missing', "'chat', 'search']) AS s", "'chat']) AS s")
mu('aud after null', "after      jsonb       NOT NULL", "after      jsonb")
mu('aud scope null', "scope      text        NOT NULL", "scope      text")
mu('aud changed_by is not uuid', "changed_by uuid,", "changed_by text,")
mu('aud index', "CREATE INDEX mod_cfg_audit_scope_time ON mod_text_config_audit (scope, changed_at DESC);", "")


def mutate(sql, name, old, new):
    """Applies one break inside the CREATE TABLE segment of the table the name starts with. Returns (sql, count of the pattern in that segment)."""
    table = PREFIX_TABLE[name.split()[0]]
    parts = re.split(r'(?m)^(?=CREATE TABLE )', sql)
    idx = [i for i, p in enumerate(parts) if p.startswith(f'CREATE TABLE {table} (')]
    assert len(idx) == 1, table
    seg = parts[idx[0]]
    n = seg.count(old)
    if n == 1: parts[idx[0]] = seg.replace(old, new, 1)
    return ''.join(parts), n


def static_checks():
    """The YAML has the layout of 043, the master changelog includes 044 right after 043, the rollback drops only the seven new tables."""
    problems = []
    if shape(CHANGE.read_text()) != shape(CHANGE_043.read_text()): problems.append(f'the layout of {CHANGE.name} differs from {CHANGE_043.name}: {shape(CHANGE.read_text())} vs {shape(CHANGE_043.read_text())}')
    m = MASTER.read_text()
    if not m.rstrip('\n').endswith('file: db/changelog/changes/043-app-version-policy.yaml\n  - include:\n      file: db/changelog/changes/044-text-moderation.yaml'): problems.append('the master changelog does not end with the includes of 043 and 044')
    if m.count('044-text-moderation.yaml') != 1: problems.append('044 must be included exactly once')
    drops = re.findall(r'(?m)^\s*DROP TABLE IF EXISTS (\w+);', ROLLBACK)
    if sorted(drops) != sorted(TABLES) or len(re.findall(r'(?im)^\s*(DROP|DELETE|TRUNCATE|ALTER)\b', ROLLBACK)) != 7: problems.append(f'the rollback must drop exactly the seven new tables, found {drops}')
    creates = re.findall(r'(?m)^CREATE TABLE (\w+) \(', SQL)
    if sorted(creates) != sorted(TABLES): problems.append(f'the migration must create exactly the seven new tables, found {creates}')
    if re.search(r'(?i)\b(ALTER|DROP|UPDATE|TRUNCATE)\b', re.sub(r'--[^\n]*', '', SQL)): problems.append('the migration must be additive only (no ALTER, DROP, UPDATE, TRUNCATE)')
    return problems


if __name__ == '__main__':
    st = static_checks()
    if st: sys.exit('static checks failed: ' + '; '.join(st))
    print('044 YAML has the layout of 043, is included once after 043, creates and drops exactly the seven new tables, additive only')
    if '--mutants' not in sys.argv:
        sys.exit(1 if run(SQL, ROLLBACK) else 0)
    base = run(SQL, ROLLBACK, quiet=True)
    if base: sys.exit(f'the real SQL fails: {base}')
    surv = []
    for name, old, new in MUTANTS:
        mutated, n = mutate(SQL, name, old, new)
        if n != 1: print('BADPATTERN', name, n); surv.append(name); continue
        f = run(mutated, ROLLBACK, quiet=True)
        trivial = f and f[0].startswith('SQL does not run')
        print(('BROKEN-SQL' if trivial else 'CAUGHT    ') if f else 'SURVIVED  ', name)
        if not f: surv.append(name)
    psql(ROLLBACK)
    print(f'{len(MUTANTS) - len(surv)} of {len(MUTANTS)} caught', 'SURVIVORS:' if surv else '', surv or '')
    sys.exit(1 if surv else 0)
