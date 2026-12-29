"""test_sql.py — runs mod_text.sql on a THROWAWAY database, checks every constraint with good and bad rows, tries the purge, the cascade and the rollback.
Usage: PGDATABASE=<a database whose name contains test, tmp, scratch or throwaway> python3 test_sql.py   (add --mutants to break the SQL on purpose)
Needs: pip install psycopg2-binary.  It creates and drops its five tables only, and refuses to start on any other database name."""
import os, re, sys, pathlib
import psycopg2

HERE = pathlib.Path(__file__).parent
DB = os.environ.get('PGDATABASE', '')
if not re.search(r'test|tmp|scratch|throwaway', DB):
    sys.exit('refusing to run: PGDATABASE must contain test, tmp, scratch or throwaway')
SQL = (HERE / 'mod_text.sql').read_text()
ROLLBACK = (HERE / 'rollback.sql').read_text()
TABLES = ['mod_lexicon', 'mod_text_decision', 'mod_text_review', 'mod_text_appeal', 'mod_text_strike']
D1 = "'00000000-0000-0000-0000-000000000001'"

def ins(table, base, **o):
    d = {**base, **o}
    return f"INSERT INTO {table} ({', '.join(d)}) VALUES ({', '.join(d.values())})"

LEX = dict(term="'alpha'", skeleton="'alpha'", lang="'any'", category="'profanity'", severity='1', match_kind="'word'", added_by="'a'", approved_by="'b'")
DEC = dict(id=D1, surface="'comment'", lang="'en'", action="'allow'", reasons="'{}'", review='false', appealable='false', strike="'none'", model_version="'xlmr-v2'", config_version="'c1'")
REV = dict(decision_id=D1, text_snapshot="'x'", expires_at="now() + interval '7 days'")
APP = dict(decision_id=D1, user_id='1')
STK = dict(decision_id=D1, user_id='1', state="'pending'")
lex = lambda **o: ins('mod_lexicon', LEX, **o)
dec = lambda **o: ins('mod_text_decision', DEC, **o)
rev = lambda **o: ins('mod_text_review', REV, **o)
app = lambda **o: ins('mod_text_appeal', APP, **o)
stk = lambda **o: ins('mod_text_strike', STK, **o)
S = lambda n: "'" + 's' * n + "'"
THIRTY = dict(created_at="'2026-01-01'", expires_at="'2026-01-31'")
OPEN_OK = dict(status="'upheld'", reviewer="'r'", resolved_at='now()')

# (table, name, sql, needs_decision)
GOOD = [
  ('lex', 'plain word', lex()), ('lex', 'prefix of 3', lex(match_kind="'prefix'", skeleton="'abc'")), ('lex', 'phrase', lex(match_kind="'phrase'", skeleton="'beta gamma'")),
  ('lex', 'word of 2', lex(skeleton="'ab'")), ('lex', 'Sorani word', lex(skeleton="E'\\u0633\\u06CC\\u0628'", lang="'ckb'")), ('lex', '80 characters', lex(skeleton=S(80))),
  ('lex', 'every category', None), ('lex', 'severity 3', lex(severity='3')), ('lex', 'inactive', lex(active='false')),
  ('dec', 'allow', dec()), ('dec', 'nudge', dec(action="'nudge'")), ('dec', 'limit', dec(action="'limit'", appealable='true')), ('dec', 'hold with review', dec(action="'hold'", appealable='true', review='true')),
  ('dec', 'hold, strike after review', dec(action="'hold'", appealable='true', review='true', strike="'after_review'")), ('dec', 'block, strike after review', dec(action="'block'", appealable='true', review='true', strike="'after_review'")),
  ('dec', 'block, strike now', dec(action="'block'", appealable='true', review='true', strike="'now'")), ('dec', 'escalate', dec(action="'escalate'", review='true', strike="'now'")),
  ('dec', 'guest', dec(user_id='NULL')), ('dec', 'score bucket 0 and 10', None), ('dec', 'all reasons', dec(reasons="ARRAY['invalid_input','bad_score','no_score','lexicon','score','targeted','strikes','identity_strict','guard_unsafe','guard_controversial','guard_safe_lowered','profile_cap','minor_safety','self_harm']")),
  ('dec', 'guard verdict', dec(guard_verdict="'unsafe'")), ('dec', 'hash of 16 bytes', dec(text_hash="decode('00112233445566778899aabbccddeeff', 'hex')")), ('dec', 'kurdish search', dec(surface="'search'", lang="'ckb'")),
  ('rev', 'plain', rev()), ('rev', 'priority 1', rev(priority='1')), ('rev', 'priority 3', rev(priority='3')), ('rev', '6000 characters', rev(text_snapshot="repeat('x', 6000)")), ('rev', 'exactly 30 days', rev(**THIRTY)),
  ('rev', 'legal hold 60 days', rev(created_at="'2026-01-01'", expires_at="'2026-03-02'", legal_hold='true')), ('rev', 'upheld', rev(**OPEN_OK)), ('rev', 'escalated', rev(status="'escalated'", reviewer="'r'", resolved_at='now()')),
  ('app', 'plain', app()), ('app', 'note of 500', app(note="repeat('n', 500)")), ('app', 'overturned', app(status="'overturned'", reviewer="'r'", resolved_at='now()')),
  ('stk', 'pending', stk()), ('stk', 'active', stk(state="'active'", active_from='now()', expires_at="now() + interval '90 days'")), ('stk', 'cancelled', stk(state="'cancelled'")),
  ('stk', 'cancelled with dates', stk(state="'cancelled'", active_from='now()', expires_at="now() + interval '1 day'")),
]
BAD = [
  ('lex', 'language fr', lex(lang="'fr'")), ('lex', 'category rude', lex(category="'rude'")), ('lex', 'severity 0', lex(severity='0')), ('lex', 'severity 4', lex(severity='4')), ('lex', 'match regex', lex(match_kind="'regex'")),
  ('lex', 'one person', lex(approved_by="'a'")), ('lex', 'empty skeleton', lex(skeleton="''")), ('lex', 'leading space', lex(skeleton="' alpha'")), ('lex', 'trailing space', lex(skeleton="'alpha '")), ('lex', 'double space', lex(match_kind="'phrase'", skeleton="'beta  gamma'")),
  ('lex', 'tab inside', lex(skeleton="E'al\\tpha'")), ('lex', '81 characters', lex(skeleton=S(81))), ('lex', 'word with a space', lex(skeleton="'beta gamma'")), ('lex', 'word of 1', lex(skeleton="'a'")),
  ('lex', 'prefix of 2', lex(match_kind="'prefix'", skeleton="'ab'")), ('lex', 'prefix with a space', lex(match_kind="'prefix'", skeleton="'abc def'")), ('lex', 'phrase without a space', lex(match_kind="'phrase'", skeleton="'alpha'")),
  ('lex', 'term null', lex(term='NULL')), ('lex', 'skeleton null', lex(skeleton='NULL')), ('lex', 'added_by null', lex(added_by='NULL')), ('lex', 'approved_by null', lex(approved_by='NULL')), ('lex', 'lang null', lex(lang='NULL')),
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
  ('rev', 'priority 4', rev(priority='4')), ('rev', 'priority 0', rev(priority='0')), ('rev', 'empty text', rev(text_snapshot="''")), ('rev', '6001 characters', rev(text_snapshot="repeat('x', 6001)")), ('rev', 'text null', rev(text_snapshot='NULL')),
  ('rev', 'expires before created', rev(created_at="'2026-01-02'", expires_at="'2026-01-01'")), ('rev', 'expires at created', rev(created_at="'2026-01-02'", expires_at="'2026-01-02'")), ('rev', '31 days', rev(created_at="'2026-01-01'", expires_at="'2026-02-01'")),
  ('rev', 'expires null', rev(expires_at='NULL')), ('rev', 'status maybe', rev(status="'maybe'", reviewer="'r'", resolved_at='now()')), ('rev', 'open with reviewer', rev(reviewer="'r'")), ('rev', 'open with time', rev(resolved_at='now()')),
  ('rev', 'upheld without reviewer', rev(status="'upheld'", resolved_at='now()')), ('rev', 'upheld without time', rev(status="'upheld'", reviewer="'r'")), ('rev', 'no decision', rev(decision_id="'00000000-0000-0000-0000-0000000000ff'")),
  ('app', 'note of 501', app(note="repeat('n', 501)")), ('app', 'status x', app(status="'x'", reviewer="'r'", resolved_at='now()')), ('app', 'open with reviewer', app(reviewer="'r'")), ('app', 'open with time', app(resolved_at='now()')), ('app', 'resolved without reviewer', app(status="'upheld'", resolved_at='now()')),
  ('app', 'resolved without time', app(status="'upheld'", reviewer="'r'")), ('app', 'user null', app(user_id='NULL')), ('app', 'no decision', app(decision_id="'00000000-0000-0000-0000-0000000000ff'")),
  ('stk', 'state x', stk(state="'x'")), ('stk', 'pending with start', stk(active_from='now()')), ('stk', 'pending with end', stk(expires_at='now()')), ('stk', 'active without dates', stk(state="'active'")),
  ('stk', 'active without end', stk(state="'active'", active_from='now()')), ('stk', 'active without start', stk(state="'active'", expires_at='now()')), ('stk', 'active ends at start', stk(state="'active'", active_from="'2026-01-01'", expires_at="'2026-01-01'")),
  ('stk', 'active ends before start', stk(state="'active'", active_from="'2026-01-02'", expires_at="'2026-01-01'")), ('stk', 'user null', stk(user_id='NULL')), ('stk', 'no decision', stk(decision_id="'00000000-0000-0000-0000-0000000000ff'")),
]
CATEGORIES = ['threat', 'hate', 'harassment', 'sexual', 'profanity', 'self_harm', 'minor_sexual']
LANGS_ALL = ['any', 'ckb', 'kmr', 'ar', 'en', 'other', 'unknown']
CLEAN = ['DELETE FROM mod_text_strike', 'DELETE FROM mod_text_appeal', 'DELETE FROM mod_text_review', 'DELETE FROM mod_text_decision', 'DELETE FROM mod_lexicon']

def first(e): return str(e).splitlines()[0]

def run(sql_text, rollback_text, quiet=False):
    """Returns a list of failures (empty = all good)."""
    fails = []
    con = psycopg2.connect(''); con.autocommit = True; cur = con.cursor()
    cur.execute(rollback_text)
    try: cur.execute(sql_text)
    except Exception as e: con.close(); return [f'SQL does not run: {first(e)}']
    def clean():
        for c in CLEAN: cur.execute(c)
    def prep(kind):
        if kind in ('rev', 'app', 'stk'): cur.execute(dec())
    def good(kind, name, q):
        clean()
        try: prep(kind); cur.execute(q)
        except Exception as e: fails.append(f'good row refused: {kind} {name}: {first(e)}')
    def bad(kind, name, q):
        clean()
        try: prep(kind)
        except Exception as e: fails.append(f'setup failed for {kind} {name}: {first(e)}'); return
        try: cur.execute(q); fails.append(f'bad row accepted: {kind} {name}')
        except psycopg2.Error: pass
    for kind, name, q in GOOD:
        if q is None:
            if name == 'every category':
                for c in CATEGORIES: good(kind, 'category ' + c, lex(category=f"'{c}'"))
                for l in LANGS_ALL: good(kind, 'lang ' + l, lex(lang=f"'{l}'"))
                for m, s in [('word', 'alpha'), ('prefix', 'alp'), ('phrase', 'al pha')]: good(kind, 'kind ' + m, lex(match_kind=f"'{m}'", skeleton=f"'{s}'"))
            else:
                for b in (0, 10): good(kind, f'score bucket {b}', dec(score_bucket=str(b)))
            continue
        good(kind, name, q)
    for kind, name, q in BAD: bad(kind, name, q)
    try:
        # uniqueness
        clean(); cur.execute(lex())
        try: cur.execute(lex(term="'again'")); fails.append('the same word, kind and language twice accepted')
        except psycopg2.Error: pass
        try: cur.execute(lex(lang="'ckb'")); cur.execute(lex(match_kind="'prefix'", skeleton="'alpha'"))
        except psycopg2.Error as e: fails.append(f'the same word for another language or kind is refused: {first(e)}')
        for kind, make in (('rev', rev), ('app', app), ('stk', stk)):
            clean(); cur.execute(dec()); cur.execute(make())
            try: cur.execute(make()); fails.append(f'two {kind} rows for one decision accepted')
            except psycopg2.Error: pass
        # cascade: deleting a decision removes everything that hangs on it
        clean(); cur.execute(dec()); cur.execute(rev()); cur.execute(app()); cur.execute(stk()); cur.execute('DELETE FROM mod_text_decision')
        for t in ('mod_text_review', 'mod_text_appeal', 'mod_text_strike'):
            cur.execute(f'SELECT count(*) FROM {t}')
            if cur.fetchone()[0] != 0: fails.append(f'{t} row survived the deletion of its decision')
        # purge: expired rows go, a legal hold stays, a row that has not expired stays
        clean(); cur.execute(dec()); cur.execute(dec(id="'00000000-0000-0000-0000-000000000002'")); cur.execute(dec(id="'00000000-0000-0000-0000-000000000003'"))
        cur.execute(rev(created_at="now() - interval '40 days'", expires_at="now() - interval '10 days'"))
        cur.execute(rev(decision_id="'00000000-0000-0000-0000-000000000002'", created_at="now() - interval '40 days'", expires_at="now() - interval '10 days'", legal_hold='true'))
        cur.execute(rev(decision_id="'00000000-0000-0000-0000-000000000003'"))
        cur.execute('DELETE FROM mod_text_review WHERE expires_at < now() AND NOT legal_hold'); cur.execute('SELECT count(*) FROM mod_text_review')
        if cur.fetchone()[0] != 2: fails.append('the purge statement did not leave exactly the held row and the fresh row')
        clean()
    except psycopg2.Error as e: fails.append(f'a check that must work crashed: {first(e)}')
    clean()
    # structure: no column in the decision log can hold the text, and the indexes exist
    cur.execute("SELECT count(*) FROM information_schema.columns WHERE table_name = 'mod_text_decision' AND column_name ~ '(text|body|content|message|snapshot)' AND column_name <> 'text_hash'")
    if cur.fetchone()[0] != 0: fails.append('the decision log has a column that could hold the text')
    cur.execute("SELECT count(*) FROM information_schema.columns WHERE table_name = 'mod_text_decision' AND column_name = 'score'")
    if cur.fetchone()[0] != 0: fails.append('the decision log keeps the exact score')
    for ix in ('mod_dec_user_time', 'rev_queue', 'rev_purge', 'strike_user_active'):
        cur.execute('SELECT count(*) FROM pg_indexes WHERE indexname = %s', (ix,))
        if cur.fetchone()[0] != 1: fails.append(f'index missing: {ix}')
    cur.execute(rollback_text)
    cur.execute("SELECT count(*) FROM information_schema.tables WHERE table_name = ANY(%s)", (TABLES,))
    if cur.fetchone()[0] != 0: fails.append('rollback left a table behind')
    con.close()
    if not quiet: print(f'{len(GOOD)} good rows (more inside the category and score groups), {len(BAD)} bad rows, uniqueness, cascade, purge and structure checks:', 'all pass' if not fails else fails)
    return fails

MUTANTS = []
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
mu('lex added null', "added_by    text        NOT NULL", "added_by    text")
mu('lex approved null', "approved_by text        NOT NULL", "approved_by text")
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
mu('app decision unique', "decision_id uuid        NOT NULL UNIQUE REFERENCES mod_text_decision (id) ON DELETE CASCADE,\n  user_id     bigint      NOT NULL,\n  note", "decision_id uuid        NOT NULL REFERENCES mod_text_decision (id) ON DELETE CASCADE,\n  user_id     bigint      NOT NULL,\n  note")
mu('app cascade', "ON DELETE CASCADE,\n  user_id     bigint      NOT NULL,\n  note", ",\n  user_id     bigint      NOT NULL,\n  note")
mu('app user null', "user_id     bigint      NOT NULL,\n  note", "user_id     bigint,\n  note")
mu('app note', "CHECK (note IS NULL OR char_length(note) <= 500)", "CHECK (note IS NULL OR char_length(note) <= 501)")
mu('app note gone', "CHECK (note IS NULL OR char_length(note) <= 500)", "")
mu('app status', "CHECK (status IN ('open', 'upheld', 'overturned'))", "")
mu('app resolved rule', ",\n  CONSTRAINT app_resolved CHECK ((status = 'open' AND reviewer IS NULL AND resolved_at IS NULL) OR (status <> 'open' AND reviewer IS NOT NULL AND resolved_at IS NOT NULL))", "")
mu('app resolved open reviewer', "CONSTRAINT app_resolved CHECK ((status = 'open' AND reviewer IS NULL AND resolved_at IS NULL)", "CONSTRAINT app_resolved CHECK ((status = 'open' AND resolved_at IS NULL)")
mu('app resolved closed time', "(status <> 'open' AND reviewer IS NOT NULL AND resolved_at IS NOT NULL))\n);\n\n-- Strikes", "(status <> 'open' AND reviewer IS NOT NULL))\n);\n\n-- Strikes")
mu('app resolved closed reviewer', "(status <> 'open' AND reviewer IS NOT NULL AND resolved_at IS NOT NULL))\n);\n\n-- Strikes", "(status <> 'open' AND resolved_at IS NOT NULL))\n);\n\n-- Strikes")
mu('stk decision unique', "decision_id uuid        NOT NULL UNIQUE REFERENCES mod_text_decision (id) ON DELETE CASCADE,\n  state", "decision_id uuid        NOT NULL REFERENCES mod_text_decision (id) ON DELETE CASCADE,\n  state")
mu('stk cascade', "ON DELETE CASCADE,\n  state", ",\n  state")
mu('stk user null', "user_id     bigint      NOT NULL,\n  decision_id uuid        NOT NULL UNIQUE REFERENCES mod_text_decision (id) ON DELETE CASCADE,\n  state", "user_id     bigint,\n  decision_id uuid        NOT NULL UNIQUE REFERENCES mod_text_decision (id) ON DELETE CASCADE,\n  state")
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
MUTANTS = [m_ for m_ in MUTANTS if m_ is not None]

if __name__ == '__main__':
    if '--mutants' not in sys.argv:
        sys.exit(1 if run(SQL, ROLLBACK) else 0)
    base = run(SQL, ROLLBACK, quiet=True)
    if base: sys.exit(f'the real SQL fails: {base}')
    surv = []
    for name, old, new in MUTANTS:
        if SQL.count(old) != 1: print('BADPATTERN', name, SQL.count(old)); surv.append(name); continue
        f = run(SQL.replace(old, new, 1), ROLLBACK, quiet=True)
        print('CAUGHT  ' if f else 'SURVIVED', name)
        if not f: surv.append(name)
    con = psycopg2.connect(''); con.autocommit = True; con.cursor().execute(ROLLBACK); con.close()
    print(f'{len(MUTANTS) - len(surv)} of {len(MUTANTS)} caught', 'SURVIVORS:' if surv else '', surv or '')
    sys.exit(1 if surv else 0)
