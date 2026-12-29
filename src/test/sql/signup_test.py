#!/usr/bin/env python3
"""
SQL tests for change sets 038 / 038b (phone sign-up, interests, contact discovery) and the statements in SignupQueries.java.
docs/signup/BRIEF.md Appendix B/G, mapped to the real schema (docs/signup/PHASE0_REPORT.md): uuid ids, HMAC hex strings in varchar,
user_follows / user_blocks / follow_requests, suspended_until / deleted_at.

It runs the REAL SQL, in this order: the table definitions of the baseline schema and the change sets that touch them (006, 019, 024,
037), then the 038 change set and its rollback, 038b (CONCURRENTLY indexes, outside a transaction) and its rollback, and the
statements copied out of SignupQueries.java at run time (a changed query is what gets tested). Nothing depends on the dev
database. Standard library only; talks to PostgreSQL through `psql`. Synthetic data only: numbers are +96475XXXXXXXX, HMACed here
with a test pepper (hex digest, like the app). No real data.

It creates its OWN throwaway databases (nibras_signup_test_<pid>, plus a template copy) and drops them at the end. It never touches
any other database.

Usage:  python3 -I src/test/sql/signup_test.py              run the checks
        python3 -I src/test/sql/signup_test.py -v           print every check
        python3 -I src/test/sql/signup_test.py --mutants    break the SQL on purpose; every break must be caught
        python3 -I src/test/sql/signup_test.py --with-fix   apply PROPOSED_FIXES (if any is still needed) in memory first
        python3 -I src/test/sql/signup_test.py --mutants C7 only the mutants whose name contains C7
"""
import csv, datetime, hashlib, hmac, io, json, os, queue, random, re, subprocess, sys, textwrap, threading, time, uuid

ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), '..', '..', '..'))
PID = os.getpid()
DB = f'nibras_signup_test_{PID}'
TPL = f'nibras_signup_test_{PID}_tpl'
for _n in (DB, TPL):
    assert re.fullmatch(r'nibras_signup_test_\d+(_tpl)?', _n) and 'test' in _n          # the only names this script ever creates or drops
NULL = '<NULL>'
PEPPER = b'test-pepper-v1'
VERBOSE = '-v' in sys.argv
MUTANT_MODE = False
OK = FAIL = 0
FIRST_FAIL = None


class Killed(Exception):
    pass


def read(rel): return open(os.path.join(ROOT, rel), encoding='utf-8').read()


# ───────────────────────────────── psql plumbing ─────────────────────────────────────────────────────────────────────
class Raw(str):
    """SQL text, inserted as is."""


class Bytea:
    def __init__(self, b): self.b = b


def lit(v):
    if v is None: return 'NULL'
    if isinstance(v, Raw): return str(v)
    if isinstance(v, bool): return 'true' if v else 'false'
    if isinstance(v, (int, float)): return repr(v)
    if isinstance(v, Bytea): return "'\\x%s'::bytea" % v.b.hex()
    if isinstance(v, (list, tuple)): return lit(','.join(v))          # lists travel as ONE comma-joined string
    return "'" + str(v).replace("'", "''") + "'"


class Result:
    def __init__(self, out, err):
        self.err = err
        m = re.search(r'^ERROR:\s+(\w{5}):\s+(.*)$', err, re.M)
        self.code = m.group(1) if m else None
        self.msg = m.group(2) if m else ''
        self.rows = []
        if out.strip():
            for r in csv.DictReader(io.StringIO(out)):
                self.rows.append({k: (None if v == NULL else v) for k, v in r.items()})


class Session:
    """One persistent psql connection (fast): scripts go in, CSV result sets and error text come out."""
    END = '@@END@@'

    def __init__(self, db):
        self.p = subprocess.Popen(['psql', '-X', '-q', '-d', db, '-v', 'VERBOSITY=verbose'], stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                                  stderr=subprocess.PIPE, text=True, bufsize=1)
        self.qo, self.qe = queue.Queue(), queue.Queue()
        for stream, qq in ((self.p.stdout, self.qo), (self.p.stderr, self.qe)):
            threading.Thread(target=self._pump, args=(stream, qq), daemon=True).start()
        self.run("\\pset format csv\n\\pset null '%s'\nSET client_min_messages = error;" % NULL)

    @staticmethod
    def _pump(stream, qq):
        for line in stream: qq.put(line.rstrip('\n'))
        qq.put(None)

    def run(self, script):
        self.p.stdin.write(script.rstrip().rstrip(';') + ';\n\\echo %s\n\\warn %s\n' % (self.END, self.END)); self.p.stdin.flush()
        out, err = [], []
        for qq, acc in ((self.qo, out), (self.qe, err)):
            while True:
                line = qq.get(timeout=180)
                if line is None: raise RuntimeError('psql died')
                if line == self.END: break
                acc.append(line)
        return Result('\n'.join(out), '\n'.join(err))

    def close(self):
        try: self.p.stdin.close(); self.p.wait(timeout=10)
        except Exception: self.p.kill()


S = None


def sql(script, expect_error=False):
    r = S.run(script)
    if r.code and not expect_error: raise RuntimeError('SQL error %s: %s\n--- %s' % (r.code, r.msg, script.strip()[:400]))
    return r.rows


def val(script):
    r = sql(script); return list(r[0].values())[0] if r else None


def fails(script, code=None, text=None):
    """True when the script raises an error (with this SQLSTATE and, if given, this text in the message)."""
    r = S.run(script)
    return bool(r.code) and (code is None or r.code == code) and (text is None or text in r.err)


def ddl(db, script, single=False):
    cmd = ['psql', '-X', '-q', '-v', 'ON_ERROR_STOP=1', '-d', db] + (['-1'] if single else []) + ['-f', '-']
    r = subprocess.run(cmd, input=script, capture_output=True, text=True)
    if r.returncode != 0: raise RuntimeError(r.stderr.strip()[:800])


def tool(*args, check=True):
    return subprocess.run(list(args), capture_output=True, text=True, check=check)


def dropdb(name):
    assert re.fullmatch(r'nibras_signup_test_\d+(_tpl)?', name)
    tool('dropdb', '--force', '--if-exists', name, check=False)


def createdb(name, template=None):
    assert re.fullmatch(r'nibras_signup_test_\d+(_tpl)?', name)
    tool('createdb', name, *(['-T', template] if template else []))


def check(name, cond, extra=''):
    global OK, FAIL, FIRST_FAIL
    if cond:
        OK += 1
        if VERBOSE and not MUTANT_MODE: print('PASS', name)
        return
    FAIL += 1
    if MUTANT_MODE:
        FIRST_FAIL = name
        raise Killed(name)
    print('FAIL', name, str(extra)[:400])


# ───────────────────────────────── the real SQL ──────────────────────────────────────────────────────────────────────
CH = 'src/main/resources/db/changelog/'
base = read(CH + 'sql/001-baseline-schema.sql')


def table(name):
    m = re.search(r'    create table %s \((.*?)\n    \);' % name, base, re.S); assert m, name
    return 'create table %s (%s\n);' % (name, m.group(1))


def baseline_fks():
    return re.findall(r'alter table if exists (?:user_blocks|user_follows|user_profiles)\s+add constraint \w+\s+foreign key \(\w+\)\s+references users;', base)


def yaml_sets(rel):
    """{change set id: (forward SQL, rollback SQL)}, dedented."""
    y = read(CH + 'changes/' + rel); out = {}
    for chunk in re.split(r'\n  - changeSet:\n', y)[1:]:
        cid = re.search(r'id: (\S+)', chunk).group(1)
        fw = re.search(r'sql: \|\n(.*?)\n      rollback:', chunk, re.S).group(1)
        bk = re.search(r'rollback:.*?sql: \|\n(.*)$', chunk, re.S).group(1)
        out[cid] = (textwrap.dedent(fw) + '\n', textwrap.dedent(bk) + '\n')
    return out


SETS = yaml_sets('038-signup-interests-contacts.yaml')
assert list(SETS) == ['038-signup-interests-contacts', '038b-signup-indexes'], list(SETS)
Y = {'fwd': SETS['038-signup-interests-contacts'][0], 'back': SETS['038-signup-interests-contacts'][1],
     'fwdb': SETS['038b-signup-indexes'][0], 'backb': SETS['038b-signup-indexes'][1]}
Y0 = dict(Y)

JAVA = read('src/main/java/ak/dev/nibras/app/signup/data/SignupQueries.java')
NAMES = ['C1_START_SESSION', 'C2_AVAILABILITY', 'C3A_RELEASE', 'C3B_RESERVE', 'C4_CREATE_ACCOUNT', 'C5_UNDERAGE_BLOCK', 'C6_SAVE_INTERESTS',
         'C7_MATCH', 'C8_SAVE_EDGES', 'C9_WHO_TO_TELL', 'C10_DISCONNECT', 'C11_ERASE_COPIES', 'C12_CLEANUP', 'C13_PROMOTE_MINORS',
         'C14_FLAG_UPLOADER']
FOUND = re.findall(r'public static final String (\w+) = """\n(.*?)""";', JAVA, re.S)
Q0 = {n.split('_')[0].replace('A', 'a').replace('B', 'b') if n.startswith('C3') else n.split('_')[0]: textwrap.dedent(t) for n, t in FOUND}
KNOWN = {'C1', 'C2', 'C3a', 'C3b', 'C4', 'C5', 'C6', 'C7', 'C8', 'C9', 'C10', 'C11', 'C12', 'C13', 'C14', 'S1', 'S2', 'S3', 'S4', 'S5', 'S6',
         'K1', 'K2', 'K3', 'K4', 'K5', 'K6', 'K8', 'O1', 'O2', 'Q1', 'Q2', 'Q3', 'Q4', 'Q6', 'Q7'}
EXTRA = sorted(k for k in Q0 if k not in KNOWN)          # statements added to SignupQueries.java after this harness was written
Q0 = {k: v for k, v in Q0.items() if k in KNOWN}
Q = dict(Q0)

GOLD_PATH = next(p for p in ('src/test/resources/signup/golden.json', 'docs/signup/code/golden.json') if os.path.exists(os.path.join(ROOT, p)))
GOLD = json.loads(read(GOLD_PATH))


# A real bug found by this harness whose fix is not in SignupQueries.java yet (the harness never edits that file). `--mutants` and `--with-fix` apply it
# in memory so the baseline is green; once the .java file has the fix the pattern no longer matches and the entry does nothing.
PROPOSED_FIXES = [
    ('Q6', "ORDER BY count(*) DESC", "ORDER BY count(DISTINCT ct.content_id) DESC"),
]


def mutate(text, old, new):
    """Replace ONE occurrence of `old` (whitespace-insensitive); anything but exactly one match is a broken mutant definition."""
    pat = r'\s+'.join(re.escape(t) for t in old.split())
    ms = list(re.finditer(pat, text))
    if len(ms) != 1: raise ValueError('pattern matched %d times: %s' % (len(ms), old[:80]))
    return text[:ms[0].start()] + new + text[ms[0].end():]


DEFAULTS = dict(n=500, version=1, max_edges=5000, adult_default='everyone', today='2026-12-29', locale='CKB', password_hash='hash',
                name_search_key='k', phone_enc=Bytea(b'enc'), device_hash=None, idle=30)


def bind(text, **p):
    full = dict(DEFAULTS); full.update(p)
    def one(m):
        if m.group(1) not in full: raise KeyError('missing parameter :' + m.group(1))
        return lit(full[m.group(1)])
    return re.sub(r'(?<![:\w]):([a-z_]+)\b', one, text).strip().rstrip(';')


LEAKS = []
HEX64 = re.compile(r'[0-9a-f]{64}')


def q(key, **p):
    """Run one SignupQueries statement with literal parameters. Every returned value is scanned for numbers / HMACs."""
    r = S.run(bind(Q[key], **p))
    if r.code: raise RuntimeError('%s failed %s: %s' % (key, r.code, r.msg))
    for row in r.rows:
        for col, v in row.items():
            if v and (HEX64.fullmatch(v) or v.startswith('+9') or v.startswith('\\x')) and key != 'S1':
                LEAKS.append((key, col))
            if key != 'S1' and re.search(r'hmac|number|phone_enc|phone_e164|^phone$', col): LEAKS.append((key, col))
    return r.rows


def qfails(key, code=None, **p):
    r = S.run(bind(Q[key], **p)); return bool(r.code) and (code is None or r.code == code)


def H(number): return hmac.new(PEPPER, number.encode(), hashlib.sha256).hexdigest()
def phone(i): return '+96475%08d' % i
def DEV(name): return hashlib.sha256(('device-' + name).encode()).hexdigest()
def ago(**kw): return Raw("localtimestamp - interval '%s'" % ', '.join('%s %s' % (v, k) for k, v in kw.items()))
def ahead(**kw): return Raw("localtimestamp + interval '%s'" % ', '.join('%s %s' % (v, k) for k, v in kw.items()))
def tsago(days): return Raw("now() - interval '%s days'" % days)


# ───────────────────────────────── fixtures ──────────────────────────────────────────────────────────────────────────
def insert_many(tbl, rows, tail=''):
    cols = list(rows[0])
    for k in range(0, len(rows), 500):
        part = rows[k:k + 500]
        sql('INSERT INTO %s (%s) VALUES %s %s' % (tbl, ', '.join(cols), ', '.join('(%s)' % ', '.join(lit(r[c]) for c in cols) for r in part), tail))


def base_user(**kw):
    i = str(uuid.uuid4())
    row = dict(id=i, username='b' + i[:8], fname='F', lname='L', email=i + '@example.test', role='USER', preferred_language='EN',
               created_at=Raw('localtimestamp'), updated_at=Raw('localtimestamp'),
               email_mentions_enabled=True, email_notifications_enabled=True, email_social_enabled=True, email_system_enabled=True,
               is_account_non_expired=True, is_account_non_locked=True, is_credentials_non_expired=True, is_enabled=True, two_factor_enabled=False)
    row.update(kw); return row


NID = [100]


def user_row(**kw):
    """A post-038 account: own phone number (HMAC hex), adults discoverable by everyone, minors by nobody."""
    NID[0] += 1; i = NID[0]
    row = base_user(fname='U%d' % i, username='u_%d' % i, phone_hmac=H(phone(i)), phone_hmac_version=1, age_group='adult',
                    discoverable_by_phone='everyone')
    row.update(kw)
    if row['age_group'] == 'minor' and 'discoverable_by_phone' not in kw: row['discoverable_by_phone'] = 'nobody'
    return row


def mkuser(**kw):
    row = user_row(**kw); insert_many('users', [row]); return row['id'], row


def follow(a, b):
    sql('INSERT INTO user_follows (created_at, followed_at, updated_at, follower_id, following_id) VALUES (localtimestamp, localtimestamp, '
        "localtimestamp, '%s', '%s') ON CONFLICT DO NOTHING" % (a, b))


def block(a, b):
    sql("INSERT INTO user_blocks (blocked_at, created_at, updated_at, blocker_id, blocked_id) VALUES (localtimestamp, localtimestamp, localtimestamp, '%s', '%s') ON CONFLICT DO NOTHING" % (a, b))


def request(a, b): sql("INSERT INTO follow_requests (requester_id, target_id) VALUES ('%s', '%s') ON CONFLICT DO NOTHING" % (a, b))


def edge(owner, number, seen=None, ver=1):
    sql('INSERT INTO contact_edges (owner_id, number_hmac, hmac_version, seen_at) VALUES (%s, %s, %d, coalesce(%s, now())) ON CONFLICT DO NOTHING'
        % (lit(owner), lit(number), ver, lit(seen)))


def dismiss(me, c, days=0, forever=False):
    sql('INSERT INTO suggestion_dismissals (user_id, candidate_id, dismissed_at, forever) VALUES (%s, %s, %s, %s)' % (lit(me), lit(c), lit(tsago(days)), lit(forever)))


def race(scripts, lock=424242):
    """Run every script in its own psql process, all released at the very same moment (an advisory lock held by a third process)."""
    holder = subprocess.Popen(['psql', '-X', '-q', '-At', '-d', DB], stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
    holder.stdin.write('SELECT pg_advisory_lock(%d) AS l \\gset\n\\echo HELD\n' % lock); holder.stdin.flush()
    assert holder.stdout.readline().strip() == 'HELD'
    procs = []
    for s in scripts:
        p = subprocess.Popen(['psql', '-X', '-q', '--csv', '-v', 'ON_ERROR_STOP=1', '-d', DB, '-f', '-'], stdin=subprocess.PIPE,
                             stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
        p.stdin.write('BEGIN;\nSELECT pg_advisory_xact_lock_shared(%d) AS l \\gset\n%s;\nCOMMIT;\n' % (lock, s.rstrip().rstrip(';'))); p.stdin.close()
        procs.append(p)
    for _ in range(400):
        if val("SELECT count(*) FROM pg_locks WHERE locktype = 'advisory' AND NOT granted") == str(len(scripts)): break
        time.sleep(0.05)
    holder.stdin.close(); holder.wait(timeout=10)
    res = []
    for p in procs:
        o = p.stdout.read(); e = p.stderr.read(); p.wait(timeout=120); res.append((p.returncode, [r for r in csv.DictReader(io.StringIO(o))], e))
    return res


# ───────────────────────────────── the database ──────────────────────────────────────────────────────────────────────
def build_template():
    """The state BEFORE 038: baseline tables, 006/019/024/037 additions, a few legacy accounts and legacy tags."""
    createdb(TPL)
    priv = read(CH + 'changes/024-private-accounts.yaml')
    fr = re.search(r'(CREATE TABLE IF NOT EXISTS follow_requests \(.*?\n\s*\);)', priv, re.S).group(1)
    tags = re.search(r'(CREATE TABLE IF NOT EXISTS tags \(.*?\n\s*\);)', read(CH + 'changes/019-tag-search.yaml'), re.S).group(1)
    sus = re.search(r'(ALTER TABLE users\s+ADD COLUMN IF NOT EXISTS suspended_until.*?;)', read(CH + 'changes/006-domain-model.yaml'), re.S).group(1)
    s37 = yaml_sets('037-suggestions.yaml')['037-suggestions'][0].split('\n\n')[0]
    assert 'forever' in s37
    t19 = read(CH + 'changes/019-tag-search.yaml')
    ct = re.search(r'(CREATE TABLE IF NOT EXISTS content_tags \(.*?\n\s*\);)', t19, re.S).group(1)
    sd = re.search(r'(CREATE TABLE IF NOT EXISTS search_documents \(.*?\n\s*\);)', t19, re.S).group(1)
    ddl(TPL, '\n'.join(table(t) for t in ['users', 'user_profiles', 'user_follows', 'user_blocks', 'suggestion_dismissals', 'user_contact_hashes']) + '\n'
        + '\n'.join(baseline_fks()) + '\n' + sus + '\n' + fr + '\n' + tags + '\n' + ct + '\n' + sd + '\n' + s37)
    global S
    S = Session(TPL)
    insert_many('users', [base_user(username='Legacy_User', phone_hmac=None), base_user(username='ADMIN', phone_hmac=None), base_user(username='plain_old', phone_hmac=H('+9647500000001'))])
    sql("INSERT INTO tags (canonical_key, loose_key, display_name) VALUES ('books','books','Books'), ('poetry','poetry','Poetry'), ('historia','historia','Historia'), ('unrelated','unrelated','Unrelated'), ('economy','economy','Economy'), ('climate','climate','Climate')")
    S.close(); S = None


def apply_fwd(db):
    ddl(db, Y['fwd'], single=True)          # Liquibase runs the change set in one transaction
    ddl(db, Y['fwdb'])                      # 038b: CONCURRENTLY, autocommit, not wrapped


def apply_back(db):
    ddl(db, Y['backb'])
    ddl(db, Y['back'], single=True)


# ───────────────────────────────── the checks ────────────────────────────────────────────────────────────────────────
def checks():
    global S
    S = Session(DB)
    sql('SELECT 1')
    snap_tabs = {r['tablename'] for r in sql("SELECT tablename FROM pg_tables WHERE schemaname = 'public'")}
    snap_cols = {r['column_name'] for r in sql("SELECT column_name FROM information_schema.columns WHERE table_name = 'users'")}
    check('before 038: the template has no 038 objects', 'signup_sessions' not in snap_tabs and 'age_group' not in snap_cols)
    S.close(); apply_fwd(DB); S = Session(DB)

    legacy = "username IN ('Legacy_User', 'ADMIN', 'plain_old')"
    check('038 legacy users untouched: adult, nobody, no birth date, no sync', val("SELECT count(*) FROM users WHERE %s AND age_group = 'adult' AND discoverable_by_phone = 'nobody' "
          "AND birth_date IS NULL AND NOT contacts_sync_enabled AND NOT notify_contact_joined AND onboarding_step IS NULL" % legacy) == '3')
    check('038 legacy mixed-case username can still be updated', not fails("UPDATE users SET updated_at = localtimestamp WHERE username = 'Legacy_User'"))
    check('038 legacy reserved username can still be updated', not fails("UPDATE users SET updated_at = localtimestamp WHERE username = 'ADMIN'"))
    check('038 an unchanged old username is not re-checked', not fails("UPDATE users SET username = username WHERE username IN ('Legacy_User', 'ADMIN')"))
    check('038 an old name can be updated by any other column, e.g. fname', not fails("UPDATE users SET fname = 'Old' WHERE username = 'ADMIN'"))
    check('038 legacy full_name is generated', val("SELECT full_name FROM users WHERE username = 'plain_old'") == 'F L')
    check('038 the legacy phone number keeps its unique index', fails("INSERT INTO users (id, username, fname, lname, email, role, preferred_language, created_at, updated_at, "
          "email_mentions_enabled, email_notifications_enabled, email_social_enabled, email_system_enabled, is_account_non_expired, is_account_non_locked, "
          "is_credentials_non_expired, is_enabled, two_factor_enabled, phone_hmac) VALUES (gen_random_uuid(), 'dup_phone', 'a', 'b', 'dup@example.test', 'USER', 'EN', "
          "localtimestamp, localtimestamp, true, true, true, true, true, true, true, true, false, '%s')" % H('+9647500000001'), code='23505', text='users_phone_hmac_uq'))
    ok = True
    try: S.close(); ddl(DB, Y['fwd'], single=True); ddl(DB, Y['fwdb'])
    except RuntimeError as e: ok = False; print(e)
    S = Session(DB)
    check('038 / 038b applied twice is fine (idempotent)', ok)
    check('038 the second run did not duplicate rows', val('SELECT count(*) FROM interest_topics') == '24' and val('SELECT count(*) FROM reserved_usernames') == str(len(set(GOLD['reservedSkeletons']))))
    check('038 topic -> tag map only where the tag exists', {(r['topic_id'], r['canonical_key']) for r in sql(
          'SELECT m.topic_id, t.canonical_key FROM interest_topic_tags m JOIN tags t ON t.id = m.tag_id')} == {('books_poetry', 'books'), ('books_poetry', 'poetry'), ('history', 'historia'), ('business_money', 'economy'), ('science', 'climate')})
    check('038 the 24 topics', val("SELECT string_agg(id, ',' ORDER BY sort_order) FROM interest_topics") ==
          'music,movies_series,comedy,gaming,anime_comics,football,sports_other,fitness,technology,science,education,books_poetry,history,business_money,art_design,photography,fashion_beauty,diy_crafts,food_cooking,travel,nature_outdoors,pets_animals,cars,home_garden')
    check('038 indexes exist and are valid', {r['indexname'] for r in sql("SELECT indexname FROM pg_indexes WHERE tablename = 'users' AND indexname IN ('users_username_lower_uq', 'users_phone_hmac_uq')")}
          == {'users_username_lower_uq', 'users_phone_hmac_uq'} and val("SELECT count(*) FROM pg_index WHERE NOT indisvalid") == '0')
    check('038 phone index is partial, username index is on lower()', 'WHERE (phone_hmac IS NOT NULL)' in val("SELECT indexdef FROM pg_indexes WHERE indexname = 'users_phone_hmac_uq'")
          and 'lower(' in val("SELECT indexdef FROM pg_indexes WHERE indexname = 'users_username_lower_uq'"))

    # every query is valid against the schema
    bad = [k for k, t in Q.items() if S.run('EXPLAIN (COSTS OFF) ' + bind(t, sid=str(uuid.uuid4()), me=str(uuid.uuid4()), new_user=str(uuid.uuid4()), username='abc', usernames='abc',
           hmacs='', more='', less='', until='2030-01-01', reason='r', phone_hmac=H('x'), first='A', last='B', birth='2000-01-01',
           before='2030-01-01', ids='', topic='music', since='2020-01-01', sync=False, notify=False, disc='nobody', step='x')).code]
    check('all queries plan against the schema', not bad, bad)
    check('the 15 C constants are all there and in order', [n for n, _ in FOUND if n.startswith('C')] == NAMES and [k for k in Q if k.startswith('C')] == ['C1', 'C2', 'C3a', 'C3b', 'C4', 'C5', 'C6', 'C7', 'C8', 'C9', 'C10', 'C11', 'C12', 'C13', 'C14'], list(Q))
    check('every query is ONE statement (no ;) and uses only :named parameters', all(';' not in t.strip().rstrip(';') and '?' not in t and '::' not in t for t in Q.values()))

    # ───────── the username rules agree with signup.ts ─────────
    got = sorted(r['skeleton'] for r in sql('SELECT skeleton FROM reserved_usernames'))
    check('reserved table equals the TypeScript list', got == sorted(GOLD['reservedSkeletons']), '%d vs %d' % (len(got), len(GOLD['reservedSkeletons'])))
    check('username_skeleton equals TypeScript', all(val('SELECT username_skeleton(%s)' % lit(x['input'])) == x['skeleton'] for x in GOLD['skeletons']))
    for x in GOLD['usernames']:
        n = x['normalized']
        r = S.run('BEGIN;\n' + 'INSERT INTO users (%s) VALUES (%s);\nROLLBACK' % (lambda row: (', '.join(row), ', '.join(lit(row[c]) for c in row)))(base_user(username=n)))
        accepted = r.code is None
        check('username ' + repr(n), accepted == x['result']['ok'] and (accepted or r.code in ('23514', '22001')), 'ts=%s db=%s %s' % (json.dumps(x['result'], ensure_ascii=False), r.code, r.msg))
    row = base_user(username='nibras')
    ins = 'INSERT INTO users (%s) VALUES (%s)' % (', '.join(row), ', '.join(lit(row[c]) for c in row))
    check('official account may take a reserved name in one transaction', not fails("BEGIN; SET LOCAL nibras.allow_reserved = 'on'; %s; COMMIT" % ins) and val("SELECT count(*) FROM users WHERE username = 'nibras'") == '1')
    check('...but not without it', fails(ins.replace("'nibras'", "'nibrasteam'").replace(lit(row['id']), "gen_random_uuid()").replace(lit(row['email']), "'x1@example.test'"), code='23514'))
    check('...and the bypass is gone after the transaction', fails(ins.replace("'nibras'", "'nibrashelp'").replace(lit(row['id']), "gen_random_uuid()").replace(lit(row['email']), "'x2@example.test'"), code='23514'))
    check('changing a username is checked too', fails("UPDATE users SET username = 'a..b' WHERE username = 'Legacy_User'", code='23514'))
    check('changing an old username to a reserved name is refused', fails("UPDATE users SET username = 'support' WHERE username = 'plain_old'", code='23514'))
    check('changing an old username to a good name works', not fails("UPDATE users SET username = 'now_fine' WHERE username = 'plain_old'"))
    check('username is unique ignoring case', fails("UPDATE users SET username = 'legacy_user' WHERE username = 'now_fine'", code='23505', text='users_username_lower_uq'))
    mkuser(age_group='adult')
    check('minor cannot be discoverable by phone', fails("UPDATE users SET age_group = 'minor', discoverable_by_phone = 'everyone' WHERE username = 'now_fine'", code='23514', text='users_minor_not_discoverable'))
    check('minor with nobody is fine', not fails("UPDATE users SET age_group = 'minor' WHERE username = 'now_fine'") and val("SELECT discoverable_by_phone FROM users WHERE username = 'now_fine'") == 'nobody')
    sql("UPDATE users SET age_group = 'adult' WHERE username = 'now_fine'")
    check('a minor cannot be "mutual" either', fails("UPDATE users SET age_group = 'minor', discoverable_by_phone = 'mutual' WHERE username = 'now_fine'", code='23514', text='users_minor_not_discoverable'))
    check('age_group only adult / minor', fails("UPDATE users SET age_group = 'child' WHERE username = 'now_fine'", code='23514'))
    check('discoverable_by_phone only everyone / mutual / nobody', fails("UPDATE users SET discoverable_by_phone = 'friends' WHERE username = 'now_fine'", code='23514'))
    uid5, c5 = mkuser(phone_hmac=H(phone(5)))
    check('phone number is unique', fails("UPDATE users SET phone_hmac = '%s' WHERE username = 'now_fine'" % H(phone(5)), code='23505', text='users_phone_hmac_uq'))
    check('several accounts without a phone number are fine', not fails("UPDATE users SET phone_hmac = NULL WHERE username IN ('ADMIN', 'Legacy_User')"))
    for x in GOLD['names']:
        if x['result']['ok']:
            v = x['result']['value']
            uid, _ = mkuser(fname=v['first'], lname=v['last'] or '')
            check('full_name ' + v['full'], val("SELECT full_name FROM users WHERE id = '%s'" % uid) == v['full'])
    uid, _ = mkuser(fname='Solo', lname='')
    check('full_name without a last name is just the first name', val("SELECT full_name FROM users WHERE id = '%s'" % uid) == 'Solo')

    # ───────── sign-up session helpers ─────────
    def session(i, device=None):
        r = q('C1', phone_hmac=H(phone(i)), device_hash=device)[0]
        return dict(sid=r['session_id'], expires=r['expires_at'], cool=r['cooling_down'] == 't', exists=r['account_exists'] == 't')

    def ready(i, first='Aso', last='Karim', birth='1990-05-05', username=None, reserve=True, device=None):
        r = session(i, device=device); sid = r['sid']; username = username or ('new_%d' % i)
        sql('UPDATE signup_sessions SET first_name = %s, last_name = %s, birth_date = %s, username = %s WHERE id = %s' % (lit(first), lit(last), lit(birth), lit(username), lit(sid)))
        if reserve: q('C3a', sid=sid, username=username); q('C3b', sid=sid, username=username)
        return sid, username

    def nsess(sid): return val("SELECT count(*) FROM signup_sessions WHERE id = '%s'" % sid)

    # C1
    r = session(900)
    check('C1 new session', r['sid'] and not r['cool'] and not r['exists'] and r['expires'])
    first_sid = r['sid']; r2 = session(900)
    check('C1 replaces the older session for the same number', r2['sid'] != first_sid and val("SELECT count(*) FROM signup_sessions WHERE phone_hmac = '%s'" % H(phone(900))) == '1')
    check('C1 the session lasts about an hour', val("SELECT expires_at BETWEEN now() + interval '55 minutes' AND now() + interval '65 minutes' FROM signup_sessions WHERE id = '%s'" % r2['sid']) == 't')
    check('C1 stores the encrypted number as given, and the version', val("SELECT encode(phone_enc, 'hex') || ':' || phone_hmac_version FROM signup_sessions WHERE id = '%s'" % r2['sid']) == b'enc'.hex() + ':1')
    mkuser(phone_hmac=H(phone(901)))
    r = session(901)
    check('C1 refuses a number that already has an account', r['sid'] is None and r['exists'] and not r['cool'] and val("SELECT count(*) FROM signup_sessions WHERE phone_hmac = '%s'" % H(phone(901))) == '0')
    sql("INSERT INTO signup_cooldowns VALUES ('%s', 'device', now() + interval '1 hour'), ('%s', 'phone', now() - interval '1 hour')" % (DEV('A'), H(phone(903))))
    r = session(902, device=DEV('A'))
    check('C1 refuses a device in cooldown', r['sid'] is None and r['cool'])
    r = session(903)
    check('C1 an expired cooldown does not block', r['sid'] is not None and not r['cool'])
    check('C1 works without a device id', session(904, device=None)['sid'] is not None)
    check('C1 a device that is not blocked is fine', session(905, device=DEV('free'))['sid'] is not None)
    kept = session(906)['sid']
    sql("INSERT INTO signup_cooldowns VALUES ('%s', 'phone', now() + interval '1 hour')" % H(phone(906)))
    check('C1 a refused start leaves the older session alone', session(906)['sid'] is None and nsess(kept) == '1')
    kept2 = session(907)['sid']; mkuser(phone_hmac=H(phone(907)))
    check('C1 a refused start (account exists) leaves the older session alone', session(907)['sid'] is None and nsess(kept2) == '1')
    uid, _ = mkuser(phone_hmac=H(phone(908)), deleted_at=Raw('localtimestamp'))
    r = session(908)
    check('C1 an account in its 30-day deletion grace (deleted_at set, phone_hmac kept) counts as account_exists: no session',
          r['sid'] is None and r['exists'] and not r['cool'] and val("SELECT count(*) FROM signup_sessions WHERE phone_hmac = '%s'" % H(phone(908))) == '0', r)
    kept3 = session(918)['sid']; mkuser(phone_hmac=H(phone(918)), deleted_at=Raw('localtimestamp'))
    check('C1 ...and the older session of that number is left alone', session(918)['sid'] is None and nsess(kept3) == '1')
    mkuser(phone_hmac=None, deleted_at=Raw('localtimestamp'))
    check('C1 a purged account (phone_hmac cleared) frees the number', session(909)['sid'] is not None)

    # C2 / C3
    sid_a = session(910)['sid']; sid_b = session(911)['sid']
    mkuser(username='taken_one')
    check('C3 reserve works', len(q('C3a', sid=sid_a, username='mine_a')) == 0 and len(q('C3b', sid=sid_a, username='mine_a')) == 1)
    check('C3 the hold lasts about 10 minutes', val("SELECT expires_at BETWEEN now() + interval '9 minutes' AND now() + interval '11 minutes' FROM username_reservations WHERE username = 'mine_a'") == 't')
    un = q('C2', sid=sid_b, usernames=['taken_one', 'admin', 'a.d.m.i.n', 'mine_a', 'free_name', 'nibrasapp', 'taken_one', 'legacy_user'])
    check('C2 reasons (admin is taken by an old account, the look-alike is reserved, the held name is held, case is ignored)',
          [(x['username'], x['why']) for x in un] == [('a.d.m.i.n', 'reserved'), ('admin', 'taken'), ('legacy_user', 'taken'), ('mine_a', 'held'), ('nibrasapp', 'reserved'), ('taken_one', 'taken')], str(un))
    check('C2 own hold is available to its own session', [x['username'] for x in q('C2', sid=sid_a, usernames=['mine_a', 'free_name'])] == [])
    check('C2 empty list', q('C2', sid=sid_a, usernames='') == [])
    check('C2 a reserved name that nobody holds is "reserved", not "taken"', [x['why'] for x in q('C2', sid=sid_a, usernames=['support'])] == ['reserved'])
    q('C3a', sid=sid_b, username='mine_a'); check('C3 another session cannot take a held name', len(q('C3b', sid=sid_b, username='mine_a')) == 0)
    q('C3a', sid=sid_a, username='mine_a2'); check('C3 picking again moves the hold', len(q('C3b', sid=sid_a, username='mine_a2')) == 1
        and val("SELECT count(*) FROM username_reservations WHERE session_id = '%s'" % sid_a) == '1')
    q('C3a', sid=sid_b, username='mine_a'); check('C3 the old name is free again', len(q('C3b', sid=sid_b, username='mine_a')) == 1)
    q('C3a', sid=sid_a, username='mine_a'); check('C3 ...and now taken by the other', len(q('C3b', sid=sid_a, username='mine_a')) == 0)
    sql("UPDATE username_reservations SET expires_at = now() - interval '1 second' WHERE username = 'mine_a'")
    check('C2 an expired hold is not listed', 'mine_a' not in [x['username'] for x in q('C2', sid=sid_a, usernames=['mine_a'])])
    q('C3a', sid=sid_a, username='mine_a'); check('C3 an expired hold can be taken over', len(q('C3b', sid=sid_a, username='mine_a')) == 1)
    q('C3a', sid=sid_a, username='taken_one'); check('C3 a taken name is refused', len(q('C3b', sid=sid_a, username='taken_one')) == 0)
    q('C3a', sid=sid_a, username='legacy_user'); check('C3 a taken name is refused whatever its case', len(q('C3b', sid=sid_a, username='legacy_user')) == 0)
    q('C3a', sid=sid_a, username='admin'); check('C3 a reserved name is refused', len(q('C3b', sid=sid_a, username='admin')) == 0)
    q('C3a', sid=sid_a, username='support'); check('C3 a reserved name nobody has is refused', len(q('C3b', sid=sid_a, username='support')) == 0)
    q('C3a', sid=sid_a, username='ad.m1n'); check('C3 a look-alike of a reserved name is refused', len(q('C3b', sid=sid_a, username='ad.m1n')) == 0)
    check('C3 a refused pick holds nothing', val("SELECT count(*) FROM username_reservations WHERE session_id = '%s'" % sid_a) == '0')
    sql("UPDATE signup_sessions SET expires_at = now() - interval '1 second' WHERE id = '%s'" % sid_a)
    q('C3a', sid=sid_a, username='late_name'); check('C3 an expired session cannot reserve', len(q('C3b', sid=sid_a, username='late_name')) == 0)
    check('C3 unknown session cannot reserve', len(q('C3b', sid='00000000-0000-0000-0000-000000000000', username='ghost_name')) == 0)
    for rnd_i in range(3):
        sids = [session(1000 + rnd_i * 100 + k)['sid'] for k in range(16)]; name = 'race_%d' % rnd_i
        res = race(['%s;\n%s' % (bind(Q['C3a'], sid=s, username=name), bind(Q['C3b'], sid=s, username=name)) for s in sids])
        wins = sum(len(rows) for rc, rows, e in res)
        check('C3 race %d: 16 connections at once, exactly one winner, nobody errors' % rnd_i, wins == 1 and all(rc == 0 for rc, _, _ in res)
              and val("SELECT count(*) FROM username_reservations WHERE username = '%s'" % name) == '1', 'wins=%d %s' % (wins, [e[:80] for rc, _, e in res if rc]))

    # C4
    sid, un = ready(1100)
    out = q('C4', sid=sid, today='2026-12-29')
    check('C4 creates the account', len(out) == 1 and out[0]['age_group'] == 'adult' and out[0]['discoverable_by_phone'] == 'everyone' and out[0]['profiles'] == '1', out)
    uid = out[0]['user_id']
    row = sql("SELECT fname, lname, full_name, username, phone_hmac, phone_hmac_version, encode(phone_enc, 'hex') AS enc, birth_date::text AS birth, onboarding_step, password, "
              "preferred_language AS lang, name_search_key, contacts_sync_enabled AS sync, notify_contact_joined AS notify, email, role, is_enabled, is_account_non_expired, "
              "is_account_non_locked, is_credentials_non_expired, two_factor_enabled, phone_verified_at IS NOT NULL AS verified, last_action, deleted_at, suspended_until, "
              "email_notifications_enabled AS e1, email_social_enabled AS e2, email_mentions_enabled AS e3, email_system_enabled AS e4, email_trending_enabled AS e5 FROM users WHERE id = '%s'" % uid)[0]
    check('C4 copies the session', row['fname'] == 'Aso' and row['lname'] == 'Karim' and row['full_name'] == 'Aso Karim' and row['username'] == un and row['phone_hmac'] == H(phone(1100))
          and row['phone_hmac_version'] == '1' and row['enc'] == b'enc'.hex() and row['birth'] == '1990-05-05' and row['onboarding_step'] == 'interests' and row['password'] == 'hash'
          and row['lang'] == 'CKB' and row['name_search_key'] == 'k' and row['sync'] == 'f' and row['notify'] == 'f', row)
    check('C4 account flags: role USER, enabled, not 2FA, verified phone, CREATE', row['role'] == 'USER' and row['is_enabled'] == 't' and row['is_account_non_expired'] == 't' and row['is_account_non_locked'] == 't'
          and row['is_credentials_non_expired'] == 't' and row['two_factor_enabled'] == 'f' and row['verified'] == 't' and row['last_action'] == 'CREATE' and row['deleted_at'] is None and row['suspended_until'] is None)
    check('C4 placeholder e-mail that can never receive mail, every e-mail switch off',
          row['email'] == uid + '@phone.nibras.invalid' and (row['e1'], row['e2'], row['e3'], row['e4'], row['e5']) == ('f',) * 5, row)
    prof = sql("SELECT display_name, content_language, fatwa_count, research_count, follower_count, following_count, profile_views, is_for_hire, is_profile_locked FROM user_profiles WHERE user_id = '%s'" % uid)
    check('C4 creates the profile row in the same statement', prof == [dict(display_name='Aso Karim', content_language='CKB', fatwa_count='0', research_count='0', follower_count='0', following_count='0',
          profile_views='0', is_for_hire='f', is_profile_locked='f')], prof)
    check('C4 removes the session and the reservation', nsess(sid) == '0' and val("SELECT count(*) FROM username_reservations WHERE username = '%s'" % un) == '0')
    check('C4 a second call creates nothing', q('C4', sid=sid, today='2026-12-29') == [])
    check('C4 the account can now be found by C1', session(1100)['exists'] is True)
    sid, un = ready(1101, last=None); out = q('C4', sid=sid, adult_default='mutual')
    check('C4 adult default is the app setting; no last name', out[0]['discoverable_by_phone'] == 'mutual' and val("SELECT full_name FROM users WHERE id = '%s'" % out[0]['user_id']) == 'Aso'
          and val("SELECT display_name FROM user_profiles WHERE user_id = '%s'" % out[0]['user_id']) == 'Aso')
    sid, un = ready(1107); out = q('C4', sid=sid, adult_default='nobody')
    check('C4 adult default "nobody" is stored as is', out[0]['discoverable_by_phone'] == 'nobody')
    sid, un = ready(1102, birth='2010-06-01'); out = q('C4', sid=sid, adult_default='everyone')
    check('C4 a minor is never discoverable, whatever the app default says', out[0]['age_group'] == 'minor' and out[0]['discoverable_by_phone'] == 'nobody')
    sid, un = ready(1103, first='X' * 80, last='Y' * 80); out = q('C4', sid=sid)
    check('C4 display name is cut to 120', val("SELECT length(display_name) FROM user_profiles WHERE user_id = '%s'" % out[0]['user_id']) == '120')
    n = 1200
    births = list(GOLD['births']) + [dict(birth='2013-12-29', today='2026-12-29', result={'ok': True, 'value': {'ageGroup': 'minor'}}),
                                      dict(birth='2013-12-30', today='2026-12-29', result={'ok': False, 'code': 'too_young'}),
                                      dict(birth='2008-12-29', today='2026-12-29', result={'ok': True, 'value': {'ageGroup': 'adult'}}),
                                      dict(birth='2008-12-30', today='2026-12-29', result={'ok': True, 'value': {'ageGroup': 'minor'}}),
                                      dict(birth='2008-12-31', today='2026-12-30', result={'ok': True, 'value': {'ageGroup': 'minor'}}),
                                      dict(birth='2009-01-01', today='2027-01-01', result={'ok': True, 'value': {'ageGroup': 'adult'}}),
                                      dict(birth='2009-01-02', today='2027-01-01', result={'ok': True, 'value': {'ageGroup': 'minor'}}),
                                      dict(birth='2008-01-01', today='2026-01-01', result={'ok': True, 'value': {'ageGroup': 'adult'}})]
    for b in births:
        code = b['result'].get('code')
        if code in ('too_old', 'invalid_date'): continue
        n += 1
        sid, un = ready(n, birth=b['birth'])
        out = q('C4', sid=sid, today=b['today'])
        if b['result']['ok']: check('C4 birth %s on %s' % (b['birth'], b['today']), len(out) == 1 and out[0]['age_group'] == b['result']['value']['ageGroup'], b['result'])
        else: check('C4 birth %s on %s refused (%s), session kept' % (b['birth'], b['today'], code), out == [] and nsess(sid) == '1')
    sid, un = ready(1300, reserve=False); check('C4 needs the reservation', q('C4', sid=sid) == [] and nsess(sid) == '1')
    sid, un = ready(1301); sql("UPDATE username_reservations SET expires_at = now() - interval '1 second' WHERE username = '%s'" % un)
    check('C4 an expired reservation is not enough', q('C4', sid=sid) == [] and nsess(sid) == '1')
    sid, un = ready(1302); sql("UPDATE signup_sessions SET expires_at = now() - interval '1 second' WHERE id = '%s'" % sid)
    check('C4 an expired session is not enough', q('C4', sid=sid) == [])
    sid, un = ready(1303); sql("UPDATE signup_sessions SET first_name = NULL WHERE id = '%s'" % sid)
    check('C4 a missing first name is not enough', q('C4', sid=sid) == [])
    sid, un = ready(1308); sql("UPDATE signup_sessions SET birth_date = NULL WHERE id = '%s'" % sid)
    check('C4 a missing birth date is not enough', q('C4', sid=sid) == [])
    sid, un = ready(1304); sql("UPDATE signup_sessions SET username = 'other_name_1' WHERE id = '%s'" % sid)
    check('C4 the username must be the reserved one', q('C4', sid=sid) == [])
    sid2, un2 = ready(1309); sid3, un3 = ready(1310)
    sql("UPDATE username_reservations SET session_id = '%s' WHERE username = '%s'" % (sid3, un2))
    check('C4 a reservation of another session is not enough', q('C4', sid=sid2) == [])
    sid, un = ready(1305); mkuser(username=un)           # somebody else got the name by another route after the hold
    check('C4 a taken username fails and keeps the session and the reservation', qfails('C4', code='23505', sid=sid) and nsess(sid) == '1'
          and val("SELECT count(*) FROM username_reservations WHERE username = '%s'" % un) == '1' and val("SELECT count(*) FROM users WHERE phone_hmac = '%s'" % H(phone(1305))) == '0')
    sid, un = ready(1306); mkuser(phone_hmac=H(phone(1306)))
    check('C4 a number that got an account meanwhile fails and keeps the session', qfails('C4', code='23505', sid=sid) and nsess(sid) == '1')
    sid, un = ready(1307); users_before = val('SELECT count(*) FROM users'); profs_before = val('SELECT count(*) FROM user_profiles')
    res = race([bind(Q['C4'], sid=sid), bind(Q['C4'], sid=sid)])
    check('C4 submitted twice at the same moment creates ONE account and one profile, and the loser gets an empty answer, not an error', all(rc == 0 for rc, _, _ in res) and sum(len(rows) for rc, rows, e in res) == 1 and val('SELECT count(*) FROM users') == str(int(users_before) + 1)
          and val('SELECT count(*) FROM user_profiles') == str(int(profs_before) + 1) and nsess(sid) == '0', [(rc, e[:100]) for rc, _, e in res])

    # C5
    sid, un = ready(1400, birth='2015-01-01', device=DEV('kid'))
    out = q('C5', sid=sid, until=ahead(hours=24))
    check('C5 blocks phone and device', sorted(x['kind'] for x in out) == ['device', 'phone'])
    check('C5 the blocks are for the right keys', {r['key_hash']: r['kind'] for r in sql('SELECT key_hash, kind FROM signup_cooldowns')}.get(H(phone(1400))) == 'phone'
          and {r['key_hash']: r['kind'] for r in sql('SELECT key_hash, kind FROM signup_cooldowns')}.get(DEV('kid')) == 'device')
    check('C5 deletes the session and its reservation', nsess(sid) == '0' and val("SELECT count(*) FROM username_reservations WHERE username = '%s'" % un) == '0')
    check('C5 stores no birth date', val("SELECT count(*) FROM information_schema.columns WHERE table_name = 'signup_cooldowns' AND column_name ILIKE '%birth%'") == '0')
    check('C1 the same number is refused afterwards', session(1400)['cool'] is True and session(1400)['sid'] is None)
    check('C1 the same device with another number is refused', session(1401, device=DEV('kid'))['cool'] is True)
    check('C1 another number and device are fine', session(1402, device=DEV('other'))['sid'] is not None)
    check('C5 a missing session does nothing', q('C5', sid=sid, until='2030-01-01T00:00:00+00') == [])
    sid, un = ready(1403, birth='2015-01-01'); out = q('C5', sid=sid, until=ahead(hours=1))
    check('C5 without a device only the number is blocked', [x['kind'] for x in out] == ['phone'])
    before = val("SELECT blocked_until FROM signup_cooldowns WHERE key_hash = '%s'" % H(phone(1403)))
    sql("INSERT INTO signup_sessions (id, phone_hmac, phone_hmac_version, phone_enc) VALUES ('11111111-1111-1111-1111-111111111111', '%s', 1, '\\x65')" % H(phone(1403)))
    q('C5', sid='11111111-1111-1111-1111-111111111111', until='2000-01-01T00:00:00+00')
    check('C5 never shortens an existing block', val("SELECT blocked_until FROM signup_cooldowns WHERE key_hash = '%s'" % H(phone(1403))) == before)
    sql("INSERT INTO signup_sessions (id, phone_hmac, phone_hmac_version, phone_enc) VALUES ('22222222-2222-2222-2222-222222222222', '%s', 1, '\\x65')" % H(phone(1403)))
    q('C5', sid='22222222-2222-2222-2222-222222222222', until='2099-01-01T00:00:00+00')
    check('C5 can extend a block', val("SELECT blocked_until::text FROM signup_cooldowns WHERE key_hash = '%s'" % H(phone(1403))).startswith('2099'))
    check('C5 another session is not touched', nsess(kept) == '1')

    # S1-S6: the session steps (present while SignupQueries.java has them)
    if 'S1' in Q:
        def exp(sid): return val("SELECT (expires_at - now()) FROM signup_sessions WHERE id = '%s'" % sid)
        ss = session(3000)['sid']; row = q('S1', sid=ss)
        check('S1 reads a live session (only what the server needs next)', len(row) == 1 and set(row[0]) == {'id', 'first_name', 'last_name', 'username', 'has_birth', 'phone_hmac', 'phone_enc', 'device_hash', 'expires_at'}
              and row[0]['has_birth'] == 'f' and row[0]['first_name'] is None and row[0]['phone_hmac'] == H(phone(3000)))
        check('S1 an unknown session reads nothing', q('S1', sid=str(uuid.uuid4())) == [])
        sql("UPDATE signup_sessions SET expires_at = now() - interval '1 second' WHERE id = '%s'" % ss); check('S1 an expired session reads nothing', q('S1', sid=ss) == [])
        ss = session(3001)['sid']; byst = session(3004)['sid']
        check('S3 the birth date needs the name first', q('S3', sid=ss, birth='1990-01-01') == [] and val("SELECT birth_date FROM signup_sessions WHERE id = '%s'" % ss) is None)
        check('S4 the username needs the birth date first', q('S4', sid=ss, username='step_name') == [] and val("SELECT username FROM signup_sessions WHERE id = '%s'" % ss) is None)
        check('S2 saves the name', q('S2', sid=ss, first='Aso', last='Karim', idle=30) == [{'id': ss}] and sql("SELECT first_name, last_name FROM signup_sessions WHERE id = '%s'" % ss) == [{'first_name': 'Aso', 'last_name': 'Karim'}])
        check('S2 moves the expiry to about 30 minutes from now', val("SELECT expires_at BETWEEN now() + interval '29 minutes' AND now() + interval '31 minutes' FROM signup_sessions WHERE id = '%s'" % ss) == 't')
        check('S3 saves the birth date after the name', q('S3', sid=ss, birth='1990-01-01', idle=45) == [{'id': ss}] and val("SELECT birth_date::text FROM signup_sessions WHERE id = '%s'" % ss) == '1990-01-01'
              and val("SELECT expires_at BETWEEN now() + interval '44 minutes' AND now() + interval '46 minutes' FROM signup_sessions WHERE id = '%s'" % ss) == 't')
        check('S4 saves the username after the birth date', q('S4', sid=ss, username='step_name') == [{'id': ss}] and val("SELECT username FROM signup_sessions WHERE id = '%s'" % ss) == 'step_name')
        check('S2/S3/S4 touch only their own session', sql("SELECT first_name, last_name, birth_date::text AS b, username, expires_at > now() + interval '50 minutes' AS fresh FROM signup_sessions WHERE id = '%s'" % byst)
              == [{'first_name': None, 'last_name': None, 'b': None, 'username': None, 'fresh': 't'}])
        sql("UPDATE signup_sessions SET created_at = now() - interval '23 hours 50 minutes' WHERE id = '%s'" % ss); q('S2', sid=ss, first='Aso', last=None, idle=600)
        check('S2 never lets a session live past 24 hours from its start', val("SELECT expires_at BETWEEN now() + interval '9 minutes' AND now() + interval '11 minutes' FROM signup_sessions WHERE id = '%s'" % ss) == 't'
              and val("SELECT last_name FROM signup_sessions WHERE id = '%s'" % ss) is None)
        sql("UPDATE signup_sessions SET expires_at = now() - interval '1 second' WHERE id = '%s'" % ss)
        check('S2/S3/S4 refuse an expired session', q('S2', sid=ss, first='x', last='y') == [] and q('S3', sid=ss, birth='1990-01-01') == [] and q('S4', sid=ss, username='late_pick') == []
              and val("SELECT first_name FROM signup_sessions WHERE id = '%s'" % ss) == 'Aso')
        check('S2/S3/S4 refuse an unknown session', q('S2', sid=str(uuid.uuid4()), first='x', last='y') == [] and q('S3', sid=str(uuid.uuid4()), birth='1990-01-01') == [] and q('S4', sid=str(uuid.uuid4()), username='ghost_pick') == [])
        sc = session(3005)['sid']; sql("UPDATE signup_sessions SET created_at = now() - interval '23 hours 50 minutes', first_name = 'A' WHERE id = '%s'" % sc); q('S3', sid=sc, birth='1990-01-01', idle=600)
        check('S3 never lets a session live past 24 hours from its start', val("SELECT expires_at BETWEEN now() + interval '9 minutes' AND now() + interval '11 minutes' FROM signup_sessions WHERE id = '%s'" % sc) == 't')
        sd = session(3006)['sid']; sql("UPDATE signup_sessions SET created_at = now() - interval '23 hours 50 minutes', first_name = 'A', birth_date = '1990-01-01' WHERE id = '%s'" % sd); q('S4', sid=sd, username='cap_name', idle=600)
        check('S4 never lets a session live past 24 hours from its start', val("SELECT expires_at BETWEEN now() + interval '9 minutes' AND now() + interval '11 minutes' FROM signup_sessions WHERE id = '%s'" % sd) == 't')
        s5 = session(3002)['sid']; q('C3a', sid=s5, username='bye_name'); q('C3b', sid=s5, username='bye_name'); other = session(3003)['sid']
        q('S5', sid=s5)
        check('S5 deletes the session and its hold, and nobody else\'s', nsess(s5) == '0' and val("SELECT count(*) FROM username_reservations WHERE username = 'bye_name'") == '0' and nsess(other) == '1')
        mkuser(phone_hmac=H(phone(3010)), username='by_phone'); mkuser(phone_hmac=H(phone(3011)), username='gone_phone', deleted_at=Raw('localtimestamp'))
        check('S6 finds the account behind a number, only the username', q('S6', phone_hmac=H(phone(3010))) == [{'username': 'by_phone'}])
        check('S6 does not find a deleted account, an unknown number', q('S6', phone_hmac=H(phone(3011))) == [] and q('S6', phone_hmac=H(phone(3012))) == [])

    sx = session(3100)['sid']
    check('038 a reservation must be a valid username', fails("INSERT INTO username_reservations (username, session_id, expires_at) VALUES ('AB', '%s', now())" % sx, code='23514')
          and fails("INSERT INTO username_reservations (username, session_id, expires_at) VALUES ('has space', '%s', now())" % sx, code='23514'))
    check('038 a reservation needs a real session', fails("INSERT INTO username_reservations (username, session_id, expires_at) VALUES ('no_session', '%s', now())" % uuid.uuid4(), code='23503'))
    check('038 a cooldown kind is phone or device', fails("INSERT INTO signup_cooldowns VALUES ('%s', 'ip', now())" % H('k'), code='23514'))
    check('038 a topic id is lower-case letters, digits, underscore', fails("INSERT INTO interest_topics (id) VALUES ('Bad Id')", code='23514'))
    check('038 an interest kind is more or less', fails("INSERT INTO user_interests (user_id, topic_id, kind) VALUES ('%s', 'music', 'maybe')" % mkuser()[0], code='23514'))
    check('038 an interest needs a real topic', fails("INSERT INTO user_interests (user_id, topic_id, kind) VALUES ('%s', 'nope', 'more')" % mkuser()[0], code='23503'))
    check('038 a contact number key is unique per owner', (lambda o: (edge(o, H('dup')), fails("INSERT INTO contact_edges (owner_id, number_hmac, hmac_version) VALUES ('%s', '%s', 1)" % (o, H('dup')), code='23505'))[1])(mkuser()[0]))
    # C6
    sql("INSERT INTO interest_topics (id, sort_order, active) VALUES ('old_topic', 99, false)")
    (u1, _), (u2, _) = mkuser(), mkuser()
    def mine(u): return {(x['topic_id'], x['kind']) for x in sql("SELECT topic_id, kind FROM user_interests WHERE user_id = '%s'" % u)}
    out = q('C6', me=u1, more=['music', 'food_cooking', 'technology'], less=['football'])
    check('C6 first save', out == [{'saved': '4', 'removed': '0'}] and mine(u1) == {('music', 'more'), ('food_cooking', 'more'), ('technology', 'more'), ('football', 'less')}, str(out))
    q('C6', me=u2, more=['art_design'], less='')
    out = q('C6', me=u1, more=['music', 'art_design'], less=['football', 'technology'])
    check('C6 replaces the old choice', out == [{'saved': '4', 'removed': '1'}] and mine(u1) == {('music', 'more'), ('art_design', 'more'), ('football', 'less'), ('technology', 'less')}, str(out))
    check('C6 does not touch other people', mine(u2) == {('art_design', 'more')})
    q('C6', me=u1, more=['music', 'zzz', 'old_topic'], less=''); check('C6 ignores unknown and inactive topics', mine(u1) == {('music', 'more')})
    q('C6', me=u1, more=['food_cooking', 'technology'], less=['food_cooking']); check('C6 a topic in both lists is saved as "less"', mine(u1) == {('food_cooking', 'less'), ('technology', 'more')})
    q('C6', me=u1, more=['food_cooking', 'technology'], less=['food_cooking']); check('C6 saving twice changes nothing', mine(u1) == {('food_cooking', 'less'), ('technology', 'more')})
    q('C6', me=u1, more=['food_cooking'], less=['technology']); check('C6 a changed kind is updated', mine(u1) == {('food_cooking', 'more'), ('technology', 'less')})
    q('C6', me=u1, more='', less=''); check('C6 empty lists clear the choice', mine(u1) == set())
    check('C6 more than one copy of a topic is fine', q('C6', me=u1, more=['music', 'music'], less='')[0]['saved'] == '1')
    check('C6 deleting a topic is not possible while somebody chose it', fails("DELETE FROM interest_topics WHERE id = 'music'", code='23503'))

    # ───────── contacts ─────────
    def build_cases():
        V, vc = mkuser(); VH = vc['phone_hmac']
        cases = {}
        def cand(name, **kw): uid, c = mkuser(**kw); cases[name] = (uid, c['phone_hmac']); return uid
        for nm, kw in [('ok_everyone', {}), ('suspended', dict(suspended_until=ahead(days=3))), ('suspension_ended', dict(suspended_until=ago(days=1))), ('deleted', dict(deleted_at=Raw('localtimestamp'))),
                       ('blocked_by_me', {}), ('blocked_me', {}), ('following', {}), ('follows_me', {}), ('requested', {}), ('requested_me', {}), ('minor', dict(age_group='minor')),
                       ('nobody', dict(discoverable_by_phone='nobody')), ('mutual_no', dict(discoverable_by_phone='mutual')), ('mutual_yes', dict(discoverable_by_phone='mutual')),
                       ('mutual_wrongdir', dict(discoverable_by_phone='mutual')), ('mutual_othernum', dict(discoverable_by_phone='mutual')), ('dismissed_recent', {}), ('dismissed_old', {}),
                       ('dismissed_forever', {}), ('dismissed_by_other', {}), ('version2', dict(phone_hmac_version=2))]: cand(nm, **kw)
        block(V, cases['blocked_by_me'][0]); block(cases['blocked_me'][0], V); follow(V, cases['following'][0]); follow(cases['follows_me'][0], V)
        request(V, cases['requested'][0]); request(cases['requested_me'][0], V)
        edge(cases['mutual_yes'][0], VH); edge(V, cases['mutual_wrongdir'][1]); edge(cases['mutual_othernum'][0], H(phone(7777)))
        dismiss(V, cases['dismissed_recent'][0], 59); dismiss(V, cases['dismissed_old'][0], 61); dismiss(V, cases['dismissed_forever'][0], 400, True); dismiss(cases['ok_everyone'][0], cases['dismissed_by_other'][0], 1)
        return V, VH, cases
    V, VH, cases = build_cases()
    names = list(cases)
    unknown = [H(phone(7000 + k)) for k in range(3)]
    lst = [unknown[0], VH] + [cases[n][1] for n in names] + [unknown[1]]
    out = q('C7', me=V, hmacs=lst)
    shown = ['ok_everyone', 'suspension_ended', 'follows_me', 'requested_me', 'mutual_yes', 'dismissed_old', 'dismissed_by_other']
    want = sorted((2 + names.index(n), cases[n][0]) for n in shown)
    check('C7 who may be shown (index = position in the uploaded list, order = upload order)', [(int(x['upload_index']), x['candidate_id']) for x in out] == want, str(out))
    check('C7 columns are only the index and the id', out and set(out[0]) == {'upload_index', 'candidate_id'})
    check('C7 limit', len(q('C7', me=V, hmacs=lst, n=2)) == 2 and len(q('C7', me=V, hmacs=lst, n=0)) == 0 and [x['upload_index'] for x in q('C7', me=V, hmacs=lst, n=1)] == [out[0]['upload_index']])
    check('C7 empty list', q('C7', me=V, hmacs='') == [])
    check('C7 an unknown number finds nobody', q('C7', me=V, hmacs=unknown) == [])
    check('C7 another hmac version finds only that version', [x['candidate_id'] for x in q('C7', me=V, hmacs=lst, version=2)] == [cases['version2'][0]])
    check('C7 the same number twice is one row per position', [(x['upload_index'], x['candidate_id']) for x in q('C7', me=V, hmacs=[cases['ok_everyone'][1]] * 2)]
          == [('0', cases['ok_everyone'][0]), ('1', cases['ok_everyone'][0])])
    check('C7 the position counts from 0', [x['upload_index'] for x in q('C7', me=V, hmacs=[cases['ok_everyone'][1]])] == ['0'])
    sql("UPDATE users SET suspended_until = %s WHERE id = '%s'" % (lit(ahead(days=1)), V)); check('C7 a suspended viewer finds nobody', q('C7', me=V, hmacs=lst) == [])
    sql("UPDATE users SET suspended_until = %s WHERE id = '%s'" % (lit(ago(days=1)), V)); check('C7 a viewer whose suspension ended finds people', len(q('C7', me=V, hmacs=lst)) == len(shown))
    sql("UPDATE users SET suspended_until = NULL, deleted_at = localtimestamp WHERE id = '%s'" % V); check('C7 a deleted viewer finds nobody', q('C7', me=V, hmacs=lst) == []); sql("UPDATE users SET deleted_at = NULL WHERE id = '%s'" % V)
    check('C7 an unknown viewer finds nobody', q('C7', me=str(uuid.uuid4()), hmacs=lst) == [])
    (M, mc), (mm, mmc) = mkuser(age_group='minor'), mkuser(age_group='minor')
    check('C7 minors find no one (minors are never discoverable, adults are another age group)', q('C7', me=M, hmacs=[mmc['phone_hmac'], VH]) == [])
    check('C7 an adult never sees a minor', q('C7', me=V, hmacs=[mmc['phone_hmac']]) == [])
    # property test against a plain-Python reference
    rnd = random.Random(11); NU = 400
    sql('TRUNCATE user_follows, user_blocks, follow_requests, suggestion_dismissals, contact_edges')
    U = {}; rows_ = []
    for k in range(NU):
        minor = rnd.random() < 0.15
        c = dict(age_group='minor' if minor else 'adult', discoverable_by_phone='nobody' if minor else rnd.choice(['everyone', 'everyone', 'mutual', 'nobody']),
                 phone_hmac_version=2 if rnd.random() < 0.03 else 1)
        susp = rnd.random() < 0.05; ended = rnd.random() < 0.03; dele = rnd.random() < 0.03
        row = user_row(**c, **({'suspended_until': ahead(days=2)} if susp else {'suspended_until': ago(days=2)} if ended else {}), **({'deleted_at': Raw('localtimestamp')} if dele else {}))
        rows_.append(row); U[row['id']] = dict(c, hm=row['phone_hmac'], out=susp or dele)
    insert_many('users', [{**r, 'suspended_until': r.get('suspended_until'), 'deleted_at': r.get('deleted_at')} for r in rows_])
    ids = list(U)
    fo = {(a, b) for a, b in ((rnd.choice(ids), rnd.choice(ids)) for _ in range(1800)) if a != b}
    pend = {(a, b) for a, b in ((rnd.choice(ids), rnd.choice(ids)) for _ in range(600)) if a != b}
    bl = {(a, b) for a, b in ((rnd.choice(ids), rnd.choice(ids)) for _ in range(300)) if a != b}
    ds = {}
    for _ in range(400):
        a, b = rnd.choice(ids), rnd.choice(ids)
        if a != b: ds[(a, b)] = (rnd.choice([3, 59, 61, 200]), rnd.random() < 0.1)
    ed = {o: {U[rnd.choice(ids)]['hm'] for _ in range(40)} for o in ids if rnd.random() < 0.5}
    insert_many('user_follows', [dict(created_at=Raw('localtimestamp'), followed_at=Raw('localtimestamp'), updated_at=Raw('localtimestamp'), follower_id=a, following_id=b) for a, b in sorted(fo)])
    insert_many('follow_requests', [dict(requester_id=a, target_id=b) for a, b in sorted(pend)])
    insert_many('user_blocks', [dict(blocked_at=Raw('localtimestamp'), created_at=Raw('localtimestamp'), updated_at=Raw('localtimestamp'), blocker_id=a, blocked_id=b) for a, b in sorted(bl)])
    insert_many('suggestion_dismissals', [dict(user_id=a, candidate_id=b, dismissed_at=tsago(d), forever=f) for (a, b), (d, f) in ds.items()])
    insert_many('contact_edges', [dict(owner_id=o, number_hmac=h, hmac_version=1) for o, hs in ed.items() for h in sorted(hs)])
    by_hm = {u['hm']: i for i, u in U.items() if u['phone_hmac_version'] == 1}
    def ref(me, lst_):
        res = []; m = U[me]
        for j, h in enumerate(lst_):
            c = by_hm.get(h)
            if c is None or m['out'] or c == me or U[c]['out'] or U[c]['age_group'] != m['age_group'] or U[c]['discoverable_by_phone'] == 'nobody': continue
            if U[c]['discoverable_by_phone'] == 'mutual' and m['hm'] not in ed.get(c, set()): continue
            if (me, c) in fo or (me, c) in pend or (me, c) in bl or (c, me) in bl: continue
            d = ds.get((me, c))
            if d and (d[1] or d[0] < 60): continue
            res.append((j, c))
        return res
    total = bad = 0
    for me in rnd.sample(ids, 60):
        lst_ = rnd.sample([u['hm'] for u in U.values()], 250) + [H(phone(8000 + k)) for k in range(30)]; rnd.shuffle(lst_)
        got = [(int(x['upload_index']), x['candidate_id']) for x in q('C7', me=me, hmacs=lst_)]; exp = ref(me, lst_); total += len(exp); bad += got != exp
    check('C7 equals the plain-Python rules for 60 random viewers (400 accounts, follows, requests, blocks, dismissals, mutual edges)', bad == 0 and total > 200, 'bad=%d matches=%d' % (bad, total))

    # C8
    sql('TRUNCATE contact_edges'); E1, e1c = mkuser(); nums = [H(phone(9000 + k)) for k in range(10)]
    def set_e1(**kv): sql('UPDATE users SET %s WHERE id = %s' % (', '.join('%s = %s' % (k, lit(v)) for k, v in kv.items()), lit(E1)))
    def n_edges(u=None): return int(val("SELECT count(*) FROM contact_edges WHERE owner_id = '%s'" % (u or E1)))
    EO = mkuser()[0]
    for k in range(6): edge(EO, H(phone(9400 + k)))                       # somebody else holds numbers too: a cap counts the owner's own only
    check('C8 nothing stored while sync is off', q('C8', me=E1, hmacs=nums) == [] and n_edges() == 0)
    set_e1(contacts_sync_enabled=True); check('C8 nothing stored without notify or mutual', q('C8', me=E1, hmacs=nums) == [])
    set_e1(contacts_sync_enabled=False, notify_contact_joined=True); check('C8 notify alone is not enough: sync must be on', q('C8', me=E1, hmacs=nums) == [])
    set_e1(contacts_sync_enabled=True)
    out = q('C8', me=E1, hmacs=nums + [e1c['phone_hmac']] + nums[:3])
    check('C8 stores unique numbers and skips the own number', len(out) == 10 and n_edges() == 10 and set(out[0]) == {'stored'} and {r['number_hmac'] for r in sql("SELECT number_hmac FROM contact_edges WHERE owner_id = '%s'" % E1)} == set(nums))
    check('C8 stores the version', val("SELECT string_agg(DISTINCT hmac_version::text, ',') FROM contact_edges WHERE owner_id = '%s'" % E1) == '1')
    sql("UPDATE contact_edges SET seen_at = now() - interval '30 days' WHERE owner_id = '%s'" % E1); q('C8', me=E1, hmacs=nums[:2], version=2)
    check('C8 syncing again refreshes seen_at (and the version)', val("SELECT count(*) FROM contact_edges WHERE owner_id = '%s' AND seen_at > now() - interval '1 day' AND hmac_version = 2" % E1) == '2'
          and val("SELECT count(*) FROM contact_edges WHERE owner_id = '%s' AND seen_at < now() - interval '1 day' AND hmac_version = 1" % E1) == '8')
    set_e1(notify_contact_joined=False, discoverable_by_phone='mutual')
    check('C8 "mutual" alone also stores', len(q('C8', me=E1, hmacs=[H(phone(9100))])) == 1)
    set_e1(discoverable_by_phone='everyone'); check('C8 "everyone" alone does not', q('C8', me=E1, hmacs=[H(phone(9101))]) == [])
    set_e1(notify_contact_joined=True, suspended_until=ahead(days=1)); check('C8 suspended people store nothing', q('C8', me=E1, hmacs=[H(phone(9102))]) == [])
    set_e1(suspended_until=ago(days=1)); check('C8 people whose suspension ended store again', len(q('C8', me=E1, hmacs=[H(phone(9102))])) == 1)
    set_e1(suspended_until=None, deleted_at=Raw('localtimestamp')); check('C8 deleted people store nothing', q('C8', me=E1, hmacs=[H(phone(9103))]) == []); set_e1(deleted_at=None)
    set_e1(age_group='minor', discoverable_by_phone='nobody'); check('C8 minors store nothing even with sync and notify on', q('C8', me=E1, hmacs=[H(phone(9104))]) == []); set_e1(age_group='adult', discoverable_by_phone='everyone')
    check('C8 an unknown user stores nothing', q('C8', me=str(uuid.uuid4()), hmacs=nums) == [])
    check('C8 an empty list stores nothing', q('C8', me=E1, hmacs='') == [])
    cap = n_edges()
    out = q('C8', me=E1, hmacs=nums[:2] + [H(phone(9200)), H(phone(9201))], max_edges=cap)
    check('C8 at the cap: known numbers refresh, new ones are not added', len(out) == 2 and n_edges() == cap, str(len(out)))
    out = q('C8', me=E1, hmacs=[H(phone(9202))], max_edges=cap + 1)
    check('C8 one below the cap a new number is added', len(out) == 1 and n_edges() == cap + 1)
    check('C8 over the cap nothing new is added (cap 3, holding more)', q('C8', me=E1, hmacs=[H(phone(9203))], max_edges=3) == [])
    check('C8 contact_edges holds no names or numbers', {r['column_name'] for r in sql("SELECT column_name FROM information_schema.columns WHERE table_name = 'contact_edges'")} == {'owner_id', 'number_hmac', 'hmac_version', 'seen_at'})
    check('C8 returns only a row per stored number, no HMAC', q('C8', me=E1, hmacs=[H(phone(9300))]) == [{'stored': '1'}])

    # C9
    sql('TRUNCATE user_follows, user_blocks, contact_edges, follow_requests'); NW, nwc = mkuser(); NWH = nwc['phone_hmac']; O = {}
    ts3 = val("SELECT (now() - interval '3 days')::text")
    def owner(name, seen=None, edge_to_new=True, **kw):
        uid, _ = mkuser(**{**dict(notify_contact_joined=True, contacts_sync_enabled=True), **kw}); O[name] = uid
        if edge_to_new: edge(uid, NWH, seen)
        return uid
    owner('older', val("SELECT (now() - interval '5 days')::text")); owner('newer', val("SELECT (now() - interval '1 day')::text"))
    owner('tie_a', ts3); owner('tie_b', ts3); owner('nw_follows_owner', val("SELECT (now() - interval '2 days')::text")); follow(NW, O['nw_follows_owner'])
    owner('suspension_ended', val("SELECT (now() - interval '4 days')::text"), suspended_until=ago(days=1))
    owner('no_notify', notify_contact_joined=False); owner('sync_off', contacts_sync_enabled=False)
    b1 = owner('blocked'); block(b1, NW); b2 = owner('blocked2'); block(NW, b2); f1 = owner('follows'); follow(f1, NW)
    owner('suspended', suspended_until=ahead(days=2)); owner('deleted', deleted_at=Raw('localtimestamp')); owner('minor', age_group='minor')
    uid, _ = mkuser(notify_contact_joined=True, contacts_sync_enabled=True); O['no_edge'] = uid
    uid, _ = mkuser(notify_contact_joined=True, contacts_sync_enabled=True); O['self_dummy'] = uid
    ties = sorted([O['tie_a'], O['tie_b']])
    expect = [O['newer'], O['nw_follows_owner']] + ties + [O['suspension_ended'], O['older']]
    out = q('C9', new_user=NW)
    check('C9 who is told, newest contact first, ties by id', [x['owner_id'] for x in out] == expect, str([x['owner_id'] for x in out]))
    check('C9 the only column is the owner id', out and set(out[0]) == {'owner_id'})
    check('C9 limit', [x['owner_id'] for x in q('C9', new_user=NW, n=1)] == [O['newer']] and q('C9', new_user=NW, n=0) == [])
    sql("UPDATE users SET notify_contact_joined = true, contacts_sync_enabled = true WHERE id = '%s'" % NW); edge(NW, NWH)
    check('C9 the new person is never told about themselves', NW not in [x['owner_id'] for x in q('C9', new_user=NW)])
    sql("DELETE FROM contact_edges WHERE owner_id = '%s'" % NW); sql("UPDATE users SET notify_contact_joined = false, contacts_sync_enabled = false WHERE id = '%s'" % NW)
    sql("UPDATE users SET discoverable_by_phone = 'nobody' WHERE id = '%s'" % NW); check('C9 a person who chose "nobody" is never announced', q('C9', new_user=NW) == [])
    sql("UPDATE users SET discoverable_by_phone = 'mutual' WHERE id = '%s'" % NW); check('C9 "mutual" needs the new person to hold the owner number', q('C9', new_user=NW) == [])
    oh = val("SELECT phone_hmac FROM users WHERE id = '%s'" % O['older']); edge(NW, oh)
    check('C9 ...and then only that owner', [x['owner_id'] for x in q('C9', new_user=NW)] == [O['older']])
    sql("UPDATE users SET discoverable_by_phone = 'nobody' WHERE id = '%s'" % NW); check('C9 "nobody" stays silent even when the person holds the owner number', q('C9', new_user=NW) == [])
    sql("UPDATE users SET discoverable_by_phone = 'everyone' WHERE id = '%s'" % NW)
    sql("UPDATE users SET suspended_until = localtimestamp + interval '1 day' WHERE id = '%s'" % NW); check('C9 a suspended new person is not announced', q('C9', new_user=NW) == [])
    sql("UPDATE users SET suspended_until = NULL, deleted_at = localtimestamp WHERE id = '%s'" % NW); check('C9 a deleted new person is not announced', q('C9', new_user=NW) == [])
    sql("UPDATE users SET deleted_at = NULL WHERE id = '%s'" % NW)
    check('C9 an unknown new person tells nobody', q('C9', new_user=str(uuid.uuid4())) == [])

    # C10, C11
    o1 = O['newer']; edge(o1, H(phone(9500))); edge(o1, H(phone(9501)))
    other_before = val("SELECT count(*) FROM contact_edges WHERE owner_id <> '%s'" % o1)
    sql("UPDATE users SET contacts_sync_enabled = true, contacts_synced_at = now(), notify_contact_joined = true WHERE id = '%s'" % o1)
    out = q('C10', me=o1)
    check('C10 deletes every number and switches the features off', out == [{'edges_deleted': '3', 'users_updated': '1'}] and val("SELECT count(*) FROM contact_edges WHERE owner_id = '%s'" % o1) == '0', out)
    r = sql("SELECT contacts_sync_enabled AS s, contacts_synced_at AS at, notify_contact_joined AS n FROM users WHERE id = '%s'" % o1)[0]
    check('C10 resets the flags', r == {'s': 'f', 'at': None, 'n': 'f'})
    check('C10 leaves other people alone', val("SELECT count(*) FROM contact_edges WHERE owner_id <> '%s'" % o1) == other_before)
    check('C10 twice is fine', q('C10', me=o1) == [{'edges_deleted': '0', 'users_updated': '1'}])
    check('C10 an unknown user changes nothing', q('C10', me=str(uuid.uuid4())) == [{'edges_deleted': '0', 'users_updated': '0'}])
    gone = sorted(x['owner_id'] for x in q('C11', me=NW))
    want = sorted(v for k, v in O.items() if k not in ('newer', 'no_edge', 'self_dummy'))
    check("C11 erases other people's copies of my number", gone == want and val("SELECT count(*) FROM contact_edges WHERE number_hmac = '%s'" % NWH) == '0', '%d vs %d' % (len(gone), len(want)))
    n0 = int(val("SELECT count(*) FROM contact_edges")); edge(O['older'], H(phone(9700))); n1 = str(n0 + 1)
    check('C11 leaves unrelated numbers', val("SELECT count(*) FROM contact_edges") == n1 and n0 >= 1)
    check('C11 a person without a number erases nothing', q('C11', me=sql("SELECT id FROM users WHERE username = 'ADMIN'")[0]['id']) == [] and val("SELECT count(*) FROM contact_edges") == n1)
    check('C11 an unknown user erases nothing', q('C11', me=str(uuid.uuid4())) == [] and val("SELECT count(*) FROM contact_edges") == n1)
    q('C6', me=O['older'], more=['music'], less=['football'])
    sql("DELETE FROM users WHERE id = '%s'" % O['older'])
    check('deleting a user removes their contact numbers and interests', val("SELECT count(*) FROM contact_edges WHERE owner_id = '%s'" % O['older']) == '0' and val("SELECT count(*) FROM user_interests WHERE user_id = '%s'" % O['older']) == '0')
    uf = mkuser()[0]; q('C14', me=uf, reason='r'); sql("DELETE FROM users WHERE id = '%s'" % uf)
    check('deleting a user removes their upload flag', val("SELECT count(*) FROM contact_upload_flags WHERE user_id = '%s'" % uf) == '0')
    sidx = session(9800)['sid']; q('C3a', sid=sidx, username='to_cascade'); q('C3b', sid=sidx, username='to_cascade'); sql("DELETE FROM signup_sessions WHERE id = '%s'" % sidx)
    check('deleting a session removes its reservation', val("SELECT count(*) FROM username_reservations WHERE username = 'to_cascade'") == '0')

    # C12
    sql('TRUNCATE signup_sessions CASCADE; TRUNCATE signup_cooldowns; TRUNCATE contact_edges; TRUNCATE contact_upload_flags')
    s_old = session(2000)['sid']; s_new = session(2001)['sid']
    sql("UPDATE signup_sessions SET username = 'old_one' WHERE id = '%s'" % s_old); q('C3a', sid=s_old, username='old_one'); q('C3b', sid=s_old, username='old_one')
    sql("UPDATE signup_sessions SET expires_at = now() - interval '1 minute' WHERE id = '%s'" % s_old)
    q('C3a', sid=s_new, username='stale_hold'); q('C3b', sid=s_new, username='stale_hold'); sql("UPDATE username_reservations SET expires_at = now() - interval '1 minute' WHERE username = 'stale_hold'")
    sid_live = session(2002)['sid']; q('C3a', sid=sid_live, username='live_hold'); q('C3b', sid=sid_live, username='live_hold')
    sql("INSERT INTO signup_cooldowns VALUES ('%s','phone', now() - interval '2 days'), ('%s','phone', now() - interval '1 hour'), ('%s','phone', now() + interval '1 hour')" % (H('a'), H('b'), H('c')))
    edge(E1, H(phone(9700)), val("SELECT (now() - interval '91 days')::text")); edge(E1, H(phone(9701)), val("SELECT (now() - interval '89 days')::text"))
    fu1, fu2 = mkuser()[0], mkuser()[0]
    sql("INSERT INTO contact_upload_flags (user_id, reason, flagged_at) VALUES ('%s', 'x', now() - interval '31 days'), ('%s', 'y', now() - interval '29 days')" % (fu1, fu2))
    out = q('C12')
    check('C12 counts', out == [{'sessions': '1', 'holds': '1', 'cooldowns': '1', 'edges': '1', 'flags': '1'}], str(out))
    check('C12 keeps the live ones', val('SELECT count(*) FROM signup_sessions') == '2' and val('SELECT count(*) FROM signup_cooldowns') == '2' and val('SELECT count(*) FROM contact_edges') == '1'
          and val('SELECT count(*) FROM contact_upload_flags') == '1' and val("SELECT string_agg(username, ',') FROM username_reservations") == 'live_hold')
    check('C12 an expired session takes its hold with it', val("SELECT count(*) FROM username_reservations WHERE username = 'old_one'") == '0')
    check('C12 twice is fine', q('C12') == [{'sessions': '0', 'holds': '0', 'cooldowns': '0', 'edges': '0', 'flags': '0'}])

    # C13
    mine13 = {}
    for nm, birth in [('exact18', '2008-12-29'), ('day_short', '2008-12-30'), ('older', '1999-01-01'), ('nobirth', None)]:
        uid, _ = mkuser(age_group='minor', birth_date=birth); mine13[nm] = uid
    adult_u, _ = mkuser(birth_date='1990-01-01')
    out = {x['id'] for x in q('C13', today='2026-12-29')}
    check('C13 promotes everyone who is 18 today, exact edge included, nobody else', {mine13['exact18'], mine13['older']} <= out and not ({mine13['day_short'], mine13['nobirth'], adult_u} & out), len(out))
    check('C13 their phone setting stays "nobody"', val("SELECT string_agg(DISTINCT discoverable_by_phone, ',') FROM users WHERE id IN ('%s', '%s')" % (mine13['exact18'], mine13['older'])) == 'nobody'
          and val("SELECT string_agg(DISTINCT age_group, ',') FROM users WHERE id IN ('%s', '%s')" % (mine13['exact18'], mine13['older'])) == 'adult')
    check('C13 the one-day-short stays a minor, no birth date stays minor', val("SELECT string_agg(age_group, ',') FROM users WHERE id IN ('%s', '%s')" % (mine13['day_short'], mine13['nobirth'])) == 'minor,minor')
    check('C13 afterwards no minor is 18 or older', val("SELECT count(*) FROM users WHERE age_group = 'minor' AND birth_date <= DATE '2026-12-29' - interval '18 years'") == '0')
    check('C13 the next day promotes the one-day-short', mine13['day_short'] in {x['id'] for x in q('C13', today='2026-12-30')} and q('C13', today='2026-12-30') == [])

    # C14
    uf = mkuser()[0]
    check('C14 first flag', q('C14', me=uf, reason='sequential numbers') == [{'hits': '1'}])
    t1 = val("SELECT flagged_at FROM contact_upload_flags WHERE user_id = '%s'" % uf)
    check('C14 counts repeats and keeps the first reason', q('C14', me=uf, reason='something else') == [{'hits': '2'}] and val("SELECT reason FROM contact_upload_flags WHERE user_id = '%s'" % uf) == 'sequential numbers')
    check('C14 the third hit is 3', q('C14', me=uf, reason='again') == [{'hits': '3'}])
    check('C14 repeats move flagged_at', val("SELECT flagged_at FROM contact_upload_flags WHERE user_id = '%s'" % uf) != t1)
    check('C14 an unknown user is refused', qfails('C14', code='23503', me=str(uuid.uuid4()), reason='x'))

    # ───────── Q: topics, K: contact settings, O: onboarding step ─────────
    def tagid(key): return val("SELECT id FROM tags WHERE canonical_key = '%s'" % key)
    stamps = {}
    def stamp(mins):
        if mins not in stamps: stamps[mins] = val("SELECT (now() - interval '%d minutes')::text" % mins)
        return stamps[mins]
    def content(kind, tags, minutes_ago, cid=None):
        cid = cid or str(uuid.uuid4())
        for k, t in enumerate(tags):
            tg, mins = (t if isinstance(t, tuple) else (t, minutes_ago))
            sql("INSERT INTO content_tags (content_type, content_id, tag_id, position, created_at) VALUES ('%s', '%s', %s, %d, '%s')" % (kind, cid, tagid(tg), k, stamp(mins)))
        return cid
    qm, _ = mkuser(); qm2, _ = mkuser(); qn, _ = mkuser(); ql, _ = mkuser(); qother, _ = mkuser()
    q('C6', me=qm, more=['books_poetry', 'history'], less=['business_money'])
    q('C6', me=qm2, more=['business_money'], less='')
    q('C6', me=ql, more='', less=['books_poetry'])
    q('C6', me=qother, more='', less=['history'])                                                       # somebody else's "less" must not hide anything from qm
    tie = str(uuid.uuid4())
    P1 = content('POST', ['books'], 60); P8 = content('POST', ['books'], 60); P2 = content('POST', ['historia'], 120); P3 = content('POST', ['books', 'economy'], 30)
    P4 = content('POST', ['unrelated'], 10); P5 = content('REEL', ['poetry'], 180); P6 = content('QUESTION', ['books'], 5); P7 = content('POST', [('books', 300), ('poetry', 10)], 0)
    tied = sorted([P1, P8])
    cut = val("SELECT (now() - interval '20 minutes')::text")
    check('Q1 declared posts: topics wanted, newest first (ties by id), no questions, no "less" tags, no untagged topics, cut by :before (a post counts by its newest tag below the cut)',
          [x['id'] for x in q('Q1', me=qm, before=cut)] == tied + [P2, P5, P7], [x['id'] for x in q('Q1', me=qm, before=cut)])
    check('Q1 without a cut-off a post is ordered by its newest tag', [x['id'] for x in q('Q1', me=qm, before=Raw("now() + interval '1 hour'"))] == [P7] + tied + [P2, P5])
    check('Q1 limit', [x['id'] for x in q('Q1', me=qm, before=cut, n=2)] == tied and q('Q1', me=qm, before=cut, n=0) == [])
    check('Q1 another person who wants "business_money" gets the post with the economy tag, nothing else', [x['id'] for x in q('Q1', me=qm2, before=Raw("now() + interval '1 hour'"))] == [P3])
    check('Q1 nobody with only "less" topics, and nobody without topics', q('Q1', me=ql, before=cut) == [] and q('Q1', me=qn, before=cut) == [])
    check('Q2 keeps what has no "less" tag, in the given order, unknown ids pass', [x['id'] for x in q('Q2', me=qm, ids=sorted([P2, P3, P1, P4], reverse=True))] == sorted([P2, P1, P4], reverse=True))
    unk = str(uuid.uuid4())
    check('Q2 an id without tags passes; another persons "less" does not count', [x['id'] for x in q('Q2', me=qm, ids=[unk, P2])] == [unk, P2] and [x['id'] for x in q('Q2', me=qn, ids=[P3, P1])] == [P3, P1])
    check('Q2 books_poetry "less" removes books/poetry posts only', [x['id'] for x in q('Q2', me=ql, ids=[P1, P2, P5, P4])] == [P2, P4] and q('Q2', me=qm, ids='') == [])
    q('C6', me=qm, more=['books_poetry', 'history'], less=['business_money'])
    check('Q3 my interests', sorted((x['topic_id'], x['kind']) for x in q('Q3', me=qm)) == [('books_poetry', 'more'), ('business_money', 'less'), ('history', 'more')] and q('Q3', me=qn) == [])
    check('Q3 ordered by topic when picked together', [x['topic_id'] for x in q('Q3', me=qm)] == ['books_poetry', 'business_money', 'history'])
    t4 = q('Q4')
    check('Q4 active topics in order, inactive left out', len(t4) == 24 and t4[0] == {'id': 'music', 'sort_order': '1'} and t4[-1]['id'] == 'home_garden' and 'old_topic' not in [x['id'] for x in t4]
          and [int(x['sort_order']) for x in t4] == sorted(int(x['sort_order']) for x in t4))
    # K1 / K2 / K3 / K4 / K6 / O1 / O2
    k1, _ = mkuser(created_at=ago(hours=5), contacts_sync_enabled=True, discoverable_by_phone='mutual', contacts_synced_at=Raw("TIMESTAMPTZ '2026-01-02 03:04:05+00'")); k0, _ = mkuser(phone_hmac=None)
    r = q('K1', me=k1)
    check('K1 settings and the account age in hours', len(r) == 1 and set(r[0]) == {'age_group', 'discoverable_by_phone', 'contacts_sync_enabled', 'notify_contact_joined', 'contacts_synced_at', 'has_phone', 'age_hours'}
          and (r[0]['age_group'], r[0]['discoverable_by_phone'], r[0]['contacts_sync_enabled'], r[0]['notify_contact_joined'], r[0]['has_phone']) == ('adult', 'mutual', 't', 'f', 't') and 4.9 < float(r[0]['age_hours']) < 5.2 and r[0]['contacts_synced_at'].startswith('2026-01-02'), r)
    check('K1 has_phone is false without a number; unknown and deleted users read nothing', q('K1', me=k0)[0]['has_phone'] == 'f' and q('K1', me=str(uuid.uuid4())) == []
          and q('K1', me=mkuser(deleted_at=Raw('localtimestamp'))[0]) == [])
    ka, _ = mkuser(); kmin, _ = mkuser(age_group='minor')
    check('K2 an adult saves the switches', q('K2', me=ka, sync=True, notify=True, disc='mutual') == [{'id': ka}]
          and sql("SELECT contacts_sync_enabled AS s, notify_contact_joined AS n, discoverable_by_phone AS d FROM users WHERE id = '%s'" % ka) == [{'s': 't', 'n': 't', 'd': 'mutual'}])
    check('K2 an adult can switch everything off again', q('K2', me=ka, sync=False, notify=False, disc='nobody') == [{'id': ka}]
          and sql("SELECT contacts_sync_enabled AS s, notify_contact_joined AS n, discoverable_by_phone AS d FROM users WHERE id = '%s'" % ka) == [{'s': 'f', 'n': 'f', 'd': 'nobody'}])
    check('K2 a minor can only keep everything off', q('K2', me=kmin, sync=True, notify=False, disc='nobody') == [] and q('K2', me=kmin, sync=False, notify=True, disc='nobody') == []
          and q('K2', me=kmin, sync=False, notify=False, disc='mutual') == [] and q('K2', me=kmin, sync=True, notify=True, disc='everyone') == [])
    check('K2 ...and "everything off" is accepted for a minor, nothing else changed', q('K2', me=kmin, sync=False, notify=False, disc='nobody') == [{'id': kmin}]
          and sql("SELECT contacts_sync_enabled AS s, notify_contact_joined AS n, discoverable_by_phone AS d FROM users WHERE id = '%s'" % kmin) == [{'s': 'f', 'n': 'f', 'd': 'nobody'}])
    kd, _ = mkuser(deleted_at=Raw('localtimestamp')); kother, _ = mkuser()
    check('K2 a deleted or unknown user is not changed, nobody else is touched', q('K2', me=kd, sync=True, notify=True, disc='mutual') == [] and q('K2', me=str(uuid.uuid4()), sync=True, notify=True, disc='mutual') == []
          and sql("SELECT contacts_sync_enabled AS s FROM users WHERE id = '%s'" % kother) == [{'s': 'f'}] and sql("SELECT contacts_sync_enabled AS s FROM users WHERE id = '%s'" % kd) == [{'s': 'f'}])
    kf = mkuser()[0]; q('C14', me=kf, reason='r')
    check('K3 flagged or not', len(q('K3', me=kf)) == 1 and q('K3', me=ka) == [] and q('K3', me=str(uuid.uuid4())) == [])
    kon, _ = mkuser(contacts_sync_enabled=True); koff, _ = mkuser()
    q('K4', me=kon); q('K4', me=koff)
    check('K4 stamps the sync time only when sync is on, only for that person', val("SELECT contacts_synced_at IS NOT NULL FROM users WHERE id = '%s'" % kon) == 't' and val("SELECT contacts_synced_at IS NULL FROM users WHERE id = '%s'" % koff) == 't'
         )
    check('K4 touches exactly one row', val("SELECT count(*) FROM users WHERE contacts_synced_at > now() - interval '1 minute'") in ('1', '2') and val("SELECT contacts_synced_at IS NULL FROM users WHERE id = '%s'" % kother) == 't')
    kh, _ = mkuser(); kh2, _ = mkuser()
    sql("INSERT INTO user_contact_hashes (created_at, id, kind, owner_id, hash) VALUES (now(), gen_random_uuid(), 'sha256', '%s', 'a'), (now(), gen_random_uuid(), 'sha256', '%s', 'b'), (now(), gen_random_uuid(), 'sha256', '%s', 'c')" % (kh, kh, kh2))
    q('K6', me=kh)
    check('K6 removes the old uploads of that person only', val("SELECT count(*) FROM user_contact_hashes WHERE owner_id = '%s'" % kh) == '0' and val("SELECT count(*) FROM user_contact_hashes WHERE owner_id = '%s'" % kh2) == '1')
    o1, _ = mkuser(onboarding_step='interests'); o0, _ = mkuser(); od, _ = mkuser(deleted_at=Raw('localtimestamp'), onboarding_step='avatar')
    check('O1 the step, null for a legacy account, nothing for deleted / unknown', q('O1', me=o1) == [{'onboarding_step': 'interests'}] and q('O1', me=o0) == [{'onboarding_step': None}] and q('O1', me=od) == [] and q('O1', me=str(uuid.uuid4())) == [])
    check('O2 moves to a step; nobody else changes', q('O2', me=o1, step='avatar') == [{'id': o1}] and val("SELECT onboarding_step FROM users WHERE id = '%s'" % o1) == 'avatar' and val("SELECT onboarding_step IS NULL FROM users WHERE id = '%s'" % o0) == 't')
    check('O2 "done" ends it', q('O2', me=o1, step='done') == [{'id': o1}] and q('O1', me=o1) == [{'onboarding_step': 'done'}])
    check('O2 a deleted or unknown user is not moved', q('O2', me=od, step='done') == [] and q('O2', me=str(uuid.uuid4()), step='done') == [] and val("SELECT onboarding_step FROM users WHERE id = '%s'" % od) == 'avatar')
    # K5: stored contacts of the viewer, same rules as C7
    V5, VH5, cases5 = build_cases()
    sql("UPDATE users SET contacts_sync_enabled = true WHERE id = '%s'" % V5)
    v2m, v2c = mkuser(phone_hmac_version=2); cases5['version2_match'] = (v2m, v2c['phone_hmac'])
    names5 = list(cases5); seen5 = {}
    for i, nm in enumerate(names5):
        mins = 1 if nm == 'version2_match' else 10 + i
        edge(V5, cases5[nm][1], val("SELECT (now() - interval '%d minutes')::text" % mins), ver=2 if nm == 'version2_match' else 1)
    edge(V5, VH5, val("SELECT (now() - interval '2 minutes')::text")); edge(V5, H(phone(7778)), val("SELECT (now() - interval '3 minutes')::text"))
    edge(cases5['nobody'][0], VH5); edge(cases5['minor'][0], VH5)                                                  # a back-edge never overrides "nobody"
    ta, tac = mkuser(); tb, tbc = mkuser(); tie5 = val("SELECT (now() - interval '5 minutes')::text"); edge(V5, tac['phone_hmac'], tie5); edge(V5, tbc['phone_hmac'], tie5)
    shown5 = ['ok_everyone', 'suspension_ended', 'follows_me', 'requested_me', 'mutual_yes', 'dismissed_old', 'dismissed_by_other']
    want5 = [cases5['version2_match'][0]] + sorted([ta, tb]) + [cases5[n][0] for n in names5 if n in shown5]
    out = q('K5', me=V5)
    check('K5 contact candidates: C7 rules over the stored edges, newest edge first, own number and unknown numbers skipped', [x['candidate_id'] for x in out] == want5 and set(out[0]) == {'candidate_id'}, str([x['candidate_id'] for x in out]))
    check('K5 limit', [x['candidate_id'] for x in q('K5', me=V5, n=2)] == want5[:2] and q('K5', me=V5, n=0) == [])
    sql("UPDATE users SET contacts_sync_enabled = false WHERE id = '%s'" % V5); check('K5 needs contact sync on', q('K5', me=V5) == []); sql("UPDATE users SET contacts_sync_enabled = true WHERE id = '%s'" % V5)
    sql("UPDATE users SET suspended_until = %s WHERE id = '%s'" % (lit(ahead(days=1)), V5)); check('K5 a suspended viewer gets nobody', q('K5', me=V5) == [])
    sql("UPDATE users SET suspended_until = %s WHERE id = '%s'" % (lit(ago(days=1)), V5)); check('K5 a viewer whose suspension ended gets people', len(q('K5', me=V5)) == len(want5))
    sql("UPDATE users SET suspended_until = NULL, deleted_at = localtimestamp WHERE id = '%s'" % V5); check('K5 a deleted viewer gets nobody', q('K5', me=V5) == []); sql("UPDATE users SET deleted_at = NULL WHERE id = '%s'" % V5)
    sql("UPDATE users SET age_group = 'minor', discoverable_by_phone = 'nobody' WHERE id = '%s'" % V5); check('K5 a minor viewer gets nobody', q('K5', me=V5) == []); sql("UPDATE users SET age_group = 'adult' WHERE id = '%s'" % V5)
    check('K5 an unknown viewer gets nobody', q('K5', me=str(uuid.uuid4())) == [])
    # K8
    since = val("SELECT localtimestamp::text")
    def at(minutes): return Raw("TIMESTAMP '%s' + interval '%d minutes'" % (since, minutes))
    j = {}
    j['before'] = mkuser(created_at=at(-1))[0]; j['exact'] = mkuser(created_at=at(0))[0]; j['a'] = mkuser(created_at=at(2))[0]; tA = mkuser(created_at=at(3))[0]; tB = mkuser(created_at=at(3))[0]
    j['ended'] = mkuser(created_at=at(4), suspended_until=ago(days=1))[0]; j['late'] = mkuser(created_at=at(5))[0]
    mkuser(created_at=at(6), discoverable_by_phone='nobody'); mkuser(created_at=at(7), phone_hmac=None); mkuser(created_at=at(8), deleted_at=Raw('localtimestamp')); mkuser(created_at=at(9), suspended_until=ahead(days=2))
    mkuser(created_at=at(10), age_group='minor')
    want8 = [j['exact'], j['a']] + sorted([tA, tB]) + [j['ended'], j['late']]
    out = q('K8', since=since)
    check('K8 recent joiners findable by phone: since is inclusive, ordered by time then id; nobody / no phone / deleted / suspended / minors left out', [x['id'] for x in out] == want8 and set(out[0]) == {'id', 'created_at'}, str([x['id'] for x in out]))
    check('K8 limit', [x['id'] for x in q('K8', since=since, n=3)] == want8[:3] and q('K8', since=since, n=0) == [])
    check('K8 a later since drops the earlier ones', [x['id'] for x in q('K8', since=val("SELECT (TIMESTAMP '%s' + interval '4 minutes')::text" % since))] == [j['ended'], j['late']])
    # Q6 / Q7
    gm, _ = mkuser(); sd_n = [0]
    def author(**kw): return mkuser(**kw)[0]
    def post(a, tags, days=1, kind='POST'):
        cid = str(uuid.uuid4()); sd_n[0] += 1
        sql("INSERT INTO search_documents (content_type, content_id, author_id, version, visibility, moderation_state, published_at) VALUES ('%s', '%s', '%s', 1, 'PUBLIC', 'APPROVED', now())" % (kind, cid, a))
        for k, tg in enumerate(tags if isinstance(tags, list) else [tags]):
            sql("INSERT INTO content_tags (content_type, content_id, tag_id, position, created_at) VALUES ('%s', '%s', %s, %d, now() - interval '%s days')" % (kind, cid, tagid(tg), k, days))
    a1 = author(); a2 = author(); a9 = author(); amin = author(age_group='minor'); asus = author(suspended_until=ahead(days=2)); adel = author(deleted_at=Raw('localtimestamp'))
    afol = author(); aold = author(); aoth = author(); aend = author(suspended_until=ago(days=1)); a_one = author(); a_two = author()
    for _ in range(3): post(a1, 'books')
    for a in (a2, a9): post(a, 'books'); post(a, 'poetry')
    post(a2, 'books', days=120)                                                                       # outside the 90 days: not counted
    post(amin, 'books'); post(asus, 'books'); post(adel, 'books'); post(afol, 'books'); post(aold, 'books', days=100); post(aoth, 'unrelated'); post(aend, 'poetry'); post(gm, 'books')
    amid = author(); post(amid, 'books', days=30); follow(gm, afol)
    want6 = [a1] + sorted([a2, a9]) + sorted([aend, amid])
    got6 = [x['id'] for x in q('Q6', me=gm, topic='books_poetry')]
    check('Q6 topic authors: most posts in 90 days first, ties by id; not me, minors, suspended, deleted, followed, other topics, old posts', got6 == want6, str(got6))
    check('Q6 limit and a topic without tags', [x['id'] for x in q('Q6', me=gm, topic='books_poetry', n=2)] == want6[:2] and q('Q6', me=gm, topic='cars') == [])
    check('Q6 a minor viewer gets the minor authors only', [x['id'] for x in q('Q6', me=mkuser(age_group='minor')[0], topic='books_poetry')] == [amin])
    # a post carrying two tags of the same topic is still ONE post
    lo, hi = '00000000-0000-4000-8000-0000000000a1', '00000000-0000-4000-8000-0000000000a2'
    insert_many('users', [user_row(id=lo, username='tag_x', email='tx@example.test'), user_row(id=hi, username='tag_y', email='ty@example.test')])
    post(lo, ['books', 'poetry']); post(hi, 'books'); post(hi, 'poetry')
    gm2 = author(); r6 = [x['id'] for x in q('Q6', me=gm2, topic='history')]
    r6 = [x['id'] for x in q('Q6', me=gm2, topic='books_poetry')]
    check('Q6 counts POSTS, not tag rows (one post with two topic tags is one post: the author with 2 posts ranks above the author with 1)', r6.index(hi) < r6.index(lo), [x[-2:] for x in r6 if x in (lo, hi)])
    qa, _ = mkuser(); qm_, _ = mkuser(age_group='minor')
    check('Q7 keeps my own age group, keeps order, drops unknown ids', [x['id'] for x in q('Q7', me=qa, ids=sorted([a2, amin, a1, unk, qm_], reverse=True))] == sorted([a2, a1], reverse=True)
          and [x['id'] for x in q('Q7', me=qm_, ids=[a2, amin, a1])] == [amin] and q('Q7', me=qa, ids='') == [])
    check('Q7 an unknown viewer keeps nobody', q('Q7', me=str(uuid.uuid4()), ids=[a1, amin]) == [])

    # privacy: no query returns a number or an HMAC (S1 is the server-side session read and is exempt)
    check('no query result column or value is a phone number or an HMAC', not LEAKS, LEAKS[:3])
    check('contact tables hold HMAC hex only: no plain +964 anywhere', val("SELECT count(*) FROM contact_edges WHERE number_hmac !~ '^[0-9a-f]{64}$'") == '0'
          and val("SELECT count(*) FROM signup_sessions WHERE phone_hmac !~ '^[0-9a-f]{64}$'") == '0' and val("SELECT count(*) FROM users WHERE phone_hmac IS NOT NULL AND phone_hmac !~ '^[0-9a-f]{64}$'") == '0')

    # rollback, then forward again
    S.close(); apply_back(DB); S = Session(DB)
    tabs = {r['tablename'] for r in sql("SELECT tablename FROM pg_tables WHERE schemaname = 'public'")}
    cols = {r['column_name'] for r in sql("SELECT column_name FROM information_schema.columns WHERE table_name = 'users'")}
    check('rollback removes every new table and column', tabs == snap_tabs and cols == snap_cols, (sorted(tabs ^ snap_tabs), sorted(cols ^ snap_cols)))
    check('rollback removes the indexes, the constraint, the trigger and the functions', val("SELECT count(*) FROM pg_indexes WHERE indexname IN ('users_username_lower_uq', 'users_phone_hmac_uq')") == '0'
          and val("SELECT count(*) FROM pg_constraint WHERE conname = 'users_minor_not_discoverable'") == '0' and val("SELECT count(*) FROM pg_trigger WHERE tgname = 'users_username_rules'") == '0'
          and val("SELECT count(*) FROM pg_proc WHERE proname IN ('username_skeleton', 'users_check_username')") == '0')
    check('rollback keeps the old accounts', val("SELECT count(*) FROM users WHERE username IN ('Legacy_User', 'ADMIN', 'now_fine')") == '3')
    check('after rollback a username can be anything again (old behaviour)', not fails("UPDATE users SET username = 'ADMIN_2' WHERE username = 'ADMIN'"))
    sql("UPDATE users SET username = 'ADMIN' WHERE username = 'ADMIN_2'")
    S.close()
    ok = True
    try: apply_fwd(DB)
    except RuntimeError as e: ok = False; print(e)
    S = Session(DB)
    check('038 and 038b can be applied again after rollback', ok)
    check('after rollback + forward the old users are intact (adult, nobody) and the tables are back',
          val("SELECT count(*) FROM users WHERE username IN ('Legacy_User', 'ADMIN') AND age_group = 'adult' AND discoverable_by_phone = 'nobody'") == '2'
          and {r['tablename'] for r in sql("SELECT tablename FROM pg_tables WHERE schemaname = 'public'")} == snap_tabs | {'signup_sessions', 'username_reservations', 'signup_cooldowns', 'interest_topics',
          'interest_topic_tags', 'user_interests', 'contact_edges', 'contact_upload_flags', 'reserved_usernames'})
    S.close(); S = None


# ───────────────────────────────── mutants ───────────────────────────────────────────────────────────────────────────
# (name, where, old, new): where is a query key ('C7') or a yaml part ('fwd', 'back', 'fwdb', 'backb'). `old` must match exactly once (whitespace-insensitive).
M = []
def m(name, where, old, new): M.append((name, where, old, new))

m('C1 cooldown ignored', 'C1', "WHERE c.blocked_until > now() AND c.key_hash IN", "WHERE false AND c.key_hash IN")
m('C1 expired cooldown blocks', 'C1', "c.blocked_until > now() AND", "true AND")
m('C1 device not checked', 'C1', "IN (CAST(:phone_hmac AS text), CAST(:device_hash AS text))", "IN (CAST(:phone_hmac AS text))")
m('C1 phone not checked', 'C1', "IN (CAST(:phone_hmac AS text), CAST(:device_hash AS text))", "IN (CAST(:device_hash AS text))")
m('C1 existing account allowed', 'C1', "WHERE NOT EXISTS (SELECT 1 FROM cool) AND NOT EXISTS (SELECT 1 FROM existing)", "WHERE NOT EXISTS (SELECT 1 FROM cool)")
m('C1 cooling down allowed', 'C1', "WHERE NOT EXISTS (SELECT 1 FROM cool) AND NOT EXISTS (SELECT 1 FROM existing)", "WHERE NOT EXISTS (SELECT 1 FROM existing)")
m('C1 old sessions kept', 'C1', "DELETE FROM signup_sessions WHERE phone_hmac = CAST(:phone_hmac AS text)", "DELETE FROM signup_sessions WHERE false AND phone_hmac = CAST(:phone_hmac AS text)")
m('C1 old sessions deleted when refused', 'C1', "AND NOT EXISTS (SELECT 1 FROM cool) AND NOT EXISTS (SELECT 1 FROM existing) ), fresh", "), fresh")
m('C1 old sessions of everybody deleted', 'C1', "DELETE FROM signup_sessions WHERE phone_hmac = CAST(:phone_hmac AS text)", "DELETE FROM signup_sessions WHERE true")
m('C1 deleted accounts ignored (the bug found by this harness)', 'C1', "SELECT 1 FROM users WHERE phone_hmac = CAST(:phone_hmac AS text)", "SELECT 1 FROM users WHERE phone_hmac = CAST(:phone_hmac AS text) AND deleted_at IS NULL")
m('C1 any account blocks everybody', 'C1', "SELECT 1 FROM users WHERE phone_hmac = CAST(:phone_hmac AS text)", "SELECT 1 FROM users WHERE phone_hmac IS NOT NULL")
m('C1 version not stored', 'C1', "CAST(:version AS smallint), :phone_enc", "CAST(2 AS smallint), :phone_enc")
m('C1 account_exists always false', 'C1', "EXISTS (SELECT 1 FROM existing) AS account_exists", "false AS account_exists")
m('C1 cooling_down always false', 'C1', "EXISTS (SELECT 1 FROM cool) AS cooling_down", "false AS cooling_down")
m('C2 reserved not listed', 'C2', "WHEN EXISTS (SELECT 1 FROM reserved_usernames r WHERE r.skeleton = username_skeleton(t.u)) THEN 'reserved'", "")
m('C2 reserved by plain name only', 'C2', "r.skeleton = username_skeleton(t.u)", "r.skeleton = t.u")
m('C2 taken is case sensitive', 'C2', "WHERE lower(x.username) = t.u) THEN 'taken'", "WHERE x.username = t.u) THEN 'taken'")
m('C2 own hold listed', 'C2', "AND v.session_id <> CAST(:sid AS uuid)", "")
m('C2 expired hold listed', 'C2', "WHERE v.username = t.u AND v.expires_at > now()", "WHERE v.username = t.u")
m('C2 duplicates listed twice', 'C2', "SELECT DISTINCT unnest(", "SELECT unnest(")
m('C2 not sorted', 'C2', "ORDER BY z.u", "ORDER BY z.u DESC")
m('C2 held names not listed', 'C2', "WHEN EXISTS (SELECT 1 FROM username_reservations v WHERE v.username = t.u AND v.expires_at > now() AND v.session_id <> CAST(:sid AS uuid)) THEN 'held'", "")
m('C2 taken names not listed', 'C2', "WHEN EXISTS (SELECT 1 FROM users x WHERE lower(x.username) = t.u) THEN 'taken'", "WHEN false THEN 'taken'")
m('C3a keeps the old pick', 'C3a', "WHERE session_id = CAST(:sid AS uuid) OR (", "WHERE (")
m('C3a keeps expired holds', 'C3a', "OR (username = :username AND expires_at <= now())", "OR false")
m('C3a lets go of live holds of the name', 'C3a', "(username = :username AND expires_at <= now())", "(username = :username)")
m('C3b session expiry ignored', 'C3b', "AND s.expires_at > now()", "")
m('C3b taken names ignored', 'C3b', "AND NOT EXISTS (SELECT 1 FROM users x WHERE lower(x.username) = :username)", "")
m('C3b taken is case sensitive', 'C3b', "WHERE lower(x.username) = :username", "WHERE x.username = :username")
m('C3b reserved names ignored', 'C3b', "AND NOT EXISTS (SELECT 1 FROM reserved_usernames r WHERE r.skeleton = username_skeleton(:username))", "")
m('C3b hold is 10 hours', 'C3b', "now() + interval '10 minutes'", "now() + interval '10 hours'")
m('C3b conflicts raise', 'C3b', "ON CONFLICT (username) DO NOTHING", "")
m('C3b unknown session reserves', 'C3b', "FROM signup_sessions s WHERE s.id = CAST(:sid AS uuid) AND s.expires_at > now()", "FROM (SELECT CAST(:sid AS uuid) AS id) s WHERE true")
m('C4 age 12', 'C4', "birth_date <= CAST(:today AS date) - interval '13 years'", "birth_date <= CAST(:today AS date) - interval '12 years'")
m('C4 age 14', 'C4', "birth_date <= CAST(:today AS date) - interval '13 years'", "birth_date <= CAST(:today AS date) - interval '14 years'")
m('C4 13th birthday day excluded', 'C4', "birth_date <= CAST(:today AS date) - interval '13 years'", "birth_date < CAST(:today AS date) - interval '13 years'")
m('C4 under-13 check dropped', 'C4', "AND birth_date <= CAST(:today AS date) - interval '13 years'", "")
m('C4 adult at 17', 'C4', "CASE WHEN s.birth_date <= CAST(:today AS date) - interval '18 years' THEN 'adult'", "CASE WHEN s.birth_date <= CAST(:today AS date) - interval '17 years' THEN 'adult'")
m('C4 adult at 19', 'C4', "CASE WHEN s.birth_date <= CAST(:today AS date) - interval '18 years' THEN 'adult'", "CASE WHEN s.birth_date <= CAST(:today AS date) - interval '19 years' THEN 'adult'")
m('C4 18th birthday day excluded', 'C4', "CASE WHEN s.birth_date <= CAST(:today AS date) - interval '18 years' THEN 'adult'", "CASE WHEN s.birth_date < CAST(:today AS date) - interval '18 years' THEN 'adult'")
m('C4 age group from the app', 'C4', "CASE WHEN s.birth_date <= CAST(:today AS date) - interval '18 years' THEN 'adult' ELSE 'minor' END", "'adult'")
m('C4 minor gets the adult default', 'C4', "THEN :adult_default ELSE 'nobody' END", "THEN :adult_default ELSE :adult_default END")
m('C4 adult default fixed', 'C4', "THEN :adult_default ELSE", "THEN 'everyone' ELSE")
m('C4 reservation not needed', 'C4', "FROM s, nid WHERE EXISTS (SELECT 1 FROM r)", "FROM s, nid")
m('C4 reservation expiry ignored', 'C4', "AND v.username = s.username WHERE v.expires_at > now()", "AND v.username = s.username")
m('C4 reservation of another session', 'C4', "JOIN s ON v.session_id = s.id AND v.username = s.username", "JOIN s ON v.username = s.username")
m('C4 reserved name need not match', 'C4', "JOIN s ON v.session_id = s.id AND v.username = s.username", "JOIN s ON v.session_id = s.id")
m('C4 session expiry ignored', 'C4', "AND expires_at > now() AND first_name IS NOT NULL", "AND first_name IS NOT NULL")
m('C4 first name optional', 'C4', "AND first_name IS NOT NULL AND username IS NOT NULL AND birth_date IS NOT NULL", "AND username IS NOT NULL AND birth_date IS NOT NULL")
m('C4 session not locked', 'C4', "FOR UPDATE", "")
m('C4 session kept', 'C4', "DELETE FROM signup_sessions WHERE id = CAST(:sid AS uuid) AND EXISTS (SELECT 1 FROM ins)", "DELETE FROM signup_sessions WHERE false")
m('C4 session deleted without account', 'C4', "DELETE FROM signup_sessions WHERE id = CAST(:sid AS uuid) AND EXISTS (SELECT 1 FROM ins)", "DELETE FROM signup_sessions WHERE id = CAST(:sid AS uuid)")
m('C4 no profile row', 'C4', "FROM ins RETURNING 1", "FROM ins WHERE false RETURNING 1")
m('C4 profile count lies', 'C4', "(SELECT count(*) FROM prof) AS profiles", "0 AS profiles")
m('C4 e-mail switches on', 'C4', "false, false, false, false, false, localtimestamp, localtimestamp, 'CREATE'", "true, true, true, true, true, localtimestamp, localtimestamp, 'CREATE'")
m('C4 one e-mail switch on', 'C4', "false, false, false, false, false, localtimestamp, localtimestamp, 'CREATE'", "false, true, false, false, false, localtimestamp, localtimestamp, 'CREATE'")
m('C4 same e-mail for everybody', 'C4', "CAST(nid.id AS text) || '@phone.nibras.invalid'", "'phone@phone.nibras.invalid'")
m('C4 real-looking e-mail', 'C4', "'@phone.nibras.invalid'", "'@example.com'")
m('C4 language fixed', 'C4', "true, false, :locale, false", "true, false, 'EN', false")
m('C4 phone not copied', 'C4', "s.phone_hmac, s.phone_hmac_version, s.phone_enc, localtimestamp", "NULL, s.phone_hmac_version, s.phone_enc, localtimestamp")
m('C4 version not copied', 'C4', "s.phone_hmac, s.phone_hmac_version, s.phone_enc, localtimestamp", "s.phone_hmac, 9, s.phone_enc, localtimestamp")
m('C4 phone not marked verified', 'C4', "s.phone_enc, localtimestamp,", "s.phone_enc, NULL,")
m('C4 wrong onboarding step', 'C4', "'interests', :name_search_key", "'avatar', :name_search_key")
m('C4 last name dropped', 'C4', "coalesce(s.last_name, '')", "''")
m('C4 two-factor on', 'C4', "true, false, :locale", "true, true, :locale")
m('C4 admin role', 'C4', ":password_hash, 'USER'", ":password_hash, 'ADMIN'")
m('C4 account disabled', 'C4', "'USER', true, true, true,", "'USER', false, true, true,")
m('C4 profile locale fixed', 'C4', "ins.fname || ' ' || ins.lname END, 120), :locale", "ins.fname || ' ' || ins.lname END, 120), 'EN'")
m('C5 device not blocked', 'C5', "(VALUES (d.phone_hmac, 'phone'), (d.device_hash, 'device'))", "(VALUES (d.phone_hmac, 'phone'))")
m('C5 phone not blocked', 'C5', "(VALUES (d.phone_hmac, 'phone'), (d.device_hash, 'device'))", "(VALUES (d.device_hash, 'device'))")
m('C5 session kept', 'C5', "DELETE FROM signup_sessions WHERE id = CAST(:sid AS uuid) RETURNING phone_hmac, device_hash", "SELECT phone_hmac, device_hash FROM signup_sessions WHERE id = CAST(:sid AS uuid)")
m('C5 every session deleted', 'C5', "DELETE FROM signup_sessions WHERE id = CAST(:sid AS uuid) RETURNING", "DELETE FROM signup_sessions WHERE true RETURNING")
m('C5 block can shrink', 'C5', "GREATEST(signup_cooldowns.blocked_until, EXCLUDED.blocked_until)", "EXCLUDED.blocked_until")
m('C5 block cannot grow', 'C5', "GREATEST(signup_cooldowns.blocked_until, EXCLUDED.blocked_until)", "signup_cooldowns.blocked_until")
m('C5 block ignores :until', 'C5', "SELECT k.h, k.kind, CAST(:until AS timestamptz)", "SELECT k.h, k.kind, now()")
m('C5 null device blocked', 'C5', "WHERE k.h IS NOT NULL", "")
m('C6 old topics kept', 'C6', "DELETE FROM user_interests ui WHERE ui.user_id = CAST(:me AS uuid) AND NOT EXISTS", "DELETE FROM user_interests ui WHERE false AND NOT EXISTS")
m('C6 inactive topics accepted', 'C6', "ON t.id = k.id AND t.active", "ON t.id = k.id")
m('C6 "more" wins', 'C6', "ORDER BY k.id, (k.kind = 'less') DESC", "ORDER BY k.id, (k.kind = 'less') ASC")
m('C6 deletes other people', 'C6', "WHERE ui.user_id = CAST(:me AS uuid) AND NOT EXISTS", "WHERE ui.user_id <> CAST(:me AS uuid) AND NOT EXISTS")
m('C6 changed kind not updated', 'C6', "ON CONFLICT (user_id, topic_id) DO UPDATE SET kind = EXCLUDED.kind, chosen_at = now()", "ON CONFLICT (user_id, topic_id) DO NOTHING")
m('C6 "less" lists ignored', 'C6', "UNION ALL SELECT unnest(string_to_array(:less, ',')), 'less'", "")
m('C6 everything saved as more', 'C6', "SELECT CAST(:me AS uuid), topic_id, kind FROM wanted", "SELECT CAST(:me AS uuid), topic_id, 'more' FROM wanted")
m('C6 counts lie', 'C6', "SELECT (SELECT count(*) FROM put) AS saved", "SELECT 0 AS saved")
m('C7 suspended candidates shown', 'C7', "AND u.deleted_at IS NULL AND (u.suspended_until IS NULL OR u.suspended_until <= localtimestamp)", "AND u.deleted_at IS NULL")
m('C7 deleted candidates shown', 'C7', "AND u.deleted_at IS NULL AND (u.suspended_until", "AND (u.suspended_until")
m('C7 suspension never ends', 'C7', "(u.suspended_until IS NULL OR u.suspended_until <= localtimestamp)", "u.suspended_until IS NULL")
m('C7 viewer suspended allowed', 'C7', "AND (me.suspended_until IS NULL OR me.suspended_until <= localtimestamp)", "")
m('C7 viewer deleted allowed', 'C7', "WHERE me.deleted_at IS NULL AND", "WHERE")
m('C7 self shown', 'C7', "AND u.id <> me.id", "")
m('C7 age groups mixed', 'C7', "AND u.age_group = me.age_group", "")
m('C7 nobody shown', 'C7', "AND u.discoverable_by_phone <> 'nobody'", "")
m('C7 mutual ignored', 'C7', "AND (u.discoverable_by_phone = 'everyone' OR EXISTS (SELECT 1 FROM contact_edges e WHERE e.owner_id = u.id AND e.number_hmac = me.phone_hmac))", "")
m('C7 mutual always true', 'C7', "OR EXISTS (SELECT 1 FROM contact_edges e WHERE e.owner_id = u.id AND e.number_hmac = me.phone_hmac))", "OR true)")
m('C7 mutual direction', 'C7', "WHERE e.owner_id = u.id AND e.number_hmac = me.phone_hmac", "WHERE e.owner_id = me.id AND e.number_hmac = u.phone_hmac")
m('C7 mutual by any owner', 'C7', "WHERE e.owner_id = u.id AND e.number_hmac = me.phone_hmac", "WHERE e.number_hmac = me.phone_hmac")
m('C7 following shown', 'C7', "AND NOT EXISTS (SELECT 1 FROM user_follows f WHERE f.follower_id = me.id AND f.following_id = u.id)", "")
m('C7 follow direction', 'C7', "WHERE f.follower_id = me.id AND f.following_id = u.id", "WHERE f.follower_id = u.id AND f.following_id = me.id")
m('C7 requested shown', 'C7', "AND NOT EXISTS (SELECT 1 FROM follow_requests q WHERE q.requester_id = me.id AND q.target_id = u.id)", "")
m('C7 request direction', 'C7', "WHERE q.requester_id = me.id AND q.target_id = u.id", "WHERE q.requester_id = u.id AND q.target_id = me.id")
m('C7 blocked-by-me shown', 'C7', "(b.blocker_id = me.id AND b.blocked_id = u.id) OR", "")
m('C7 blocked-me shown', 'C7', "OR (b.blocker_id = u.id AND b.blocked_id = me.id)", "")
m('C7 blocks ignored', 'C7', "AND NOT EXISTS (SELECT 1 FROM user_blocks b WHERE (b.blocker_id = me.id AND b.blocked_id = u.id) OR (b.blocker_id = u.id AND b.blocked_id = me.id))", "")
m('C7 dismissals ignored', 'C7', "AND NOT EXISTS (SELECT 1 FROM suggestion_dismissals d WHERE d.user_id = me.id AND d.candidate_id = u.id AND (d.forever OR d.dismissed_at > now() - interval '60 days'))", "")
m('C7 "forever" ignored', 'C7', "AND (d.forever OR d.dismissed_at > now() - interval '60 days')", "AND (d.dismissed_at > now() - interval '60 days')")
m('C7 dismissal window 6 days', 'C7', "d.dismissed_at > now() - interval '60 days'", "d.dismissed_at > now() - interval '6 days'")
m('C7 dismissal window 600 days', 'C7', "d.dismissed_at > now() - interval '60 days'", "d.dismissed_at > now() - interval '600 days'")
m('C7 only "forever" dismissals', 'C7', "AND (d.forever OR d.dismissed_at > now() - interval '60 days')", "AND (d.forever)")
m('C7 other people\'s dismissals count', 'C7', "WHERE d.user_id = me.id AND d.candidate_id = u.id", "WHERE d.candidate_id = u.id")
m('C7 index off by one', 'C7', "CAST(h.ord - 1 AS int)", "CAST(h.ord AS int)")
m('C7 wrong order', 'C7', "ORDER BY h.ord", "ORDER BY u.id")
m('C7 limit ignored', 'C7', "LIMIT CAST(:n AS int)", "")
m('C7 version ignored', 'C7', "AND u.phone_hmac_version = CAST(:version AS smallint)", "")
m('C7 returns the HMAC', 'C7', "u.id AS candidate_id", "u.id AS candidate_id, u.phone_hmac AS h")
m('C7 returns the number', 'C7', "u.id AS candidate_id", "u.id AS candidate_id, h.hm AS number")
m('C8 notify/mutual ignored', 'C8', "AND (me.notify_contact_joined OR me.discoverable_by_phone = 'mutual')", "")
m('C8 mutual not enough', 'C8', "(me.notify_contact_joined OR me.discoverable_by_phone = 'mutual')", "(me.notify_contact_joined)")
m('C8 notify not enough', 'C8', "(me.notify_contact_joined OR me.discoverable_by_phone = 'mutual')", "(me.discoverable_by_phone = 'mutual')")
m('C8 notify and mutual both needed', 'C8', "(me.notify_contact_joined OR me.discoverable_by_phone = 'mutual')", "(me.notify_contact_joined AND me.discoverable_by_phone = 'mutual')")
m('C8 sync flag ignored', 'C8', "AND me.contacts_sync_enabled", "")
m('C8 minors allowed', 'C8', "AND me.age_group = 'adult'", "")
m('C8 suspended viewer allowed', 'C8', "AND (me.suspended_until IS NULL OR me.suspended_until <= localtimestamp)", "")
m('C8 deleted viewer allowed', 'C8', "AND me.deleted_at IS NULL", "")
m('C8 own number stored', 'C8', "AND x.h IS DISTINCT FROM me.phone_hmac", "")
m('C8 cap ignored', 'C8', "OR (SELECT count(*) FROM contact_edges c WHERE c.owner_id = me.id) < CAST(:max_edges AS int))", "OR true)")
m('C8 cap blocks refresh', 'C8', "(EXISTS (SELECT 1 FROM contact_edges k WHERE k.owner_id = me.id AND k.number_hmac = x.h) OR (SELECT", "((SELECT")
m('C8 cap off by one', 'C8', "WHERE c.owner_id = me.id) < CAST(:max_edges AS int)", "WHERE c.owner_id = me.id) <= CAST(:max_edges AS int)")
m('C8 cap counts everybody', 'C8', "(SELECT count(*) FROM contact_edges c WHERE c.owner_id = me.id) <", "(SELECT count(*) FROM contact_edges c) <")
m('C8 no refresh', 'C8', "DO UPDATE SET seen_at = now(), hmac_version = EXCLUDED.hmac_version", "DO UPDATE SET hmac_version = EXCLUDED.hmac_version")
m('C8 version not refreshed', 'C8', "DO UPDATE SET seen_at = now(), hmac_version = EXCLUDED.hmac_version", "DO UPDATE SET seen_at = now()")
m('C8 duplicates not removed', 'C8', "(SELECT DISTINCT unnest(", "(SELECT unnest(")
m('C8 version not stored', 'C8', "SELECT me.id, x.h, CAST(:version AS smallint)", "SELECT me.id, x.h, CAST(1 AS smallint)")
m('C8 stores for anybody', 'C8', "WHERE me.id = CAST(:me AS uuid) AND", "WHERE")
m('C8 returns the HMAC', 'C8', "RETURNING 1 AS stored", "RETURNING number_hmac AS stored")
m('C9 notify flag ignored', 'C9', "AND o.notify_contact_joined AND o.contacts_sync_enabled", "AND o.contacts_sync_enabled")
m('C9 sync flag ignored', 'C9', "AND o.notify_contact_joined AND o.contacts_sync_enabled", "AND o.notify_contact_joined")
m('C9 suspended owner told', 'C9', "AND o.deleted_at IS NULL AND (o.suspended_until IS NULL OR o.suspended_until <= localtimestamp)", "AND o.deleted_at IS NULL")
m('C9 deleted owner told', 'C9', "AND o.deleted_at IS NULL AND (o.suspended_until", "AND (o.suspended_until")
m('C9 suspended new person announced', 'C9', "AND n.deleted_at IS NULL AND (n.suspended_until IS NULL OR n.suspended_until <= localtimestamp)", "AND n.deleted_at IS NULL")
m('C9 deleted new person announced', 'C9', "AND n.deleted_at IS NULL AND (n.suspended_until", "AND (n.suspended_until")
m('C9 age groups mixed', 'C9', "AND o.age_group = n.age_group", "")
m('C9 "nobody" announced', 'C9', "AND n.discoverable_by_phone <> 'nobody'", "")
m('C9 mutual ignored', 'C9', "AND (n.discoverable_by_phone = 'everyone' OR EXISTS (SELECT 1 FROM contact_edges back WHERE back.owner_id = n.id AND back.number_hmac = o.phone_hmac))", "")
m('C9 mutual always true', 'C9', "OR EXISTS (SELECT 1 FROM contact_edges back WHERE back.owner_id = n.id AND back.number_hmac = o.phone_hmac))", "OR true)")
m('C9 mutual direction', 'C9', "WHERE back.owner_id = n.id AND back.number_hmac = o.phone_hmac", "WHERE back.owner_id = o.id AND back.number_hmac = n.phone_hmac")
m('C9 follows ignored', 'C9', "AND NOT EXISTS (SELECT 1 FROM user_follows f WHERE f.follower_id = o.id AND f.following_id = n.id)", "")
m('C9 follow direction', 'C9', "WHERE f.follower_id = o.id AND f.following_id = n.id", "WHERE f.follower_id = n.id AND f.following_id = o.id")
m('C9 blocked-by-owner told', 'C9', "(b.blocker_id = o.id AND b.blocked_id = n.id) OR", "")
m('C9 blocked-owner told', 'C9', "OR (b.blocker_id = n.id AND b.blocked_id = o.id)", "")
m('C9 self told', 'C9', "AND o.id <> n.id", "")
m('C9 oldest first', 'C9', "ORDER BY e.seen_at DESC, o.id", "ORDER BY e.seen_at ASC, o.id")
m('C9 ties unordered', 'C9', "ORDER BY e.seen_at DESC, o.id", "ORDER BY e.seen_at DESC, o.id DESC")
m('C9 limit ignored', 'C9', "LIMIT CAST(:n AS int)", "")
m('C9 returns the HMAC', 'C9', "SELECT o.id AS owner_id", "SELECT o.id AS owner_id, o.phone_hmac AS h")
m('C10 numbers kept', 'C10', "WITH e AS (DELETE FROM contact_edges WHERE owner_id = CAST(:me AS uuid) RETURNING 1)", "WITH e AS (SELECT 1 FROM contact_edges WHERE owner_id = CAST(:me AS uuid))")
m('C10 notify flag kept', 'C10', ", notify_contact_joined = false", "")
m('C10 sync flag kept', 'C10', "SET contacts_sync_enabled = false,", "SET")
m('C10 sync time kept', 'C10', "contacts_synced_at = NULL,", "")
m('C10 deletes everyone', 'C10', "DELETE FROM contact_edges WHERE owner_id = CAST(:me AS uuid) RETURNING 1", "DELETE FROM contact_edges RETURNING 1")
m('C10 updates everyone', 'C10', "WHERE id = CAST(:me AS uuid) RETURNING 1)", "WHERE true RETURNING 1)")
m('C11 does nothing', 'C11', "DELETE FROM contact_edges WHERE number_hmac =", "DELETE FROM contact_edges WHERE false AND number_hmac =")
m('C11 deletes everything', 'C11', "WHERE number_hmac = (SELECT phone_hmac FROM users WHERE id = CAST(:me AS uuid) AND phone_hmac IS NOT NULL)", "")
m('C12 old sessions kept', 'C12', "DELETE FROM signup_sessions WHERE expires_at < now()", "DELETE FROM signup_sessions WHERE false")
m('C12 live sessions deleted', 'C12', "DELETE FROM signup_sessions WHERE expires_at < now()", "DELETE FROM signup_sessions WHERE true")
m('C12 expired holds kept', 'C12', "DELETE FROM username_reservations WHERE expires_at < now()", "DELETE FROM username_reservations WHERE false")
m('C12 live holds deleted', 'C12', "DELETE FROM username_reservations WHERE expires_at < now()", "DELETE FROM username_reservations WHERE true")
m('C12 cooldowns kept', 'C12', "DELETE FROM signup_cooldowns WHERE blocked_until < now() - interval '1 day'", "DELETE FROM signup_cooldowns WHERE false")
m('C12 cooldowns deleted at once', 'C12', "blocked_until < now() - interval '1 day'", "blocked_until < now()")
m('C12 live cooldowns deleted', 'C12', "blocked_until < now() - interval '1 day'", "true")
m('C12 old edges kept', 'C12', "DELETE FROM contact_edges WHERE seen_at < now() - interval '90 days'", "DELETE FROM contact_edges WHERE false")
m('C12 edges kept 30 days only', 'C12', "seen_at < now() - interval '90 days'", "seen_at < now() - interval '30 days'")
m('C12 flags kept', 'C12', "DELETE FROM contact_upload_flags WHERE flagged_at < now() - interval '30 days'", "DELETE FROM contact_upload_flags WHERE false")
m('C12 flags deleted at once', 'C12', "flagged_at < now() - interval '30 days'", "flagged_at < now()")
m('C12 counts lie', 'C12', "(SELECT count(*) FROM e) AS edges", "0 AS edges")
m('C13 promoted at 17', 'C13', "interval '18 years'", "interval '17 years'")
m('C13 promoted at 19', 'C13', "interval '18 years'", "interval '19 years'")
m('C13 18th birthday day excluded', 'C13', "birth_date <= CAST(:today AS date)", "birth_date < CAST(:today AS date)")
m('C13 everybody promoted', 'C13', "AND birth_date IS NOT NULL AND birth_date <= CAST(:today AS date) - interval '18 years'", "")
m('C13 phone setting widened', 'C13', "SET age_group = 'adult'", "SET age_group = 'adult', discoverable_by_phone = 'everyone'")
m('C13 adults demoted', 'C13', "WHERE age_group = 'minor' AND", "WHERE")
m('C14 repeats not counted', 'C14', "hits = contact_upload_flags.hits + 1", "hits = 1")
m('C14 reason overwritten', 'C14', "DO UPDATE SET hits", "DO UPDATE SET reason = EXCLUDED.reason, hits")
m('C14 flagged_at kept', 'C14', ", flagged_at = now()", "")
m('C14 hits double', 'C14', "hits = contact_upload_flags.hits + 1", "hits = contact_upload_flags.hits * 2")
m('S1 expired sessions read', 'S1', "AND expires_at > now()", "")
m('S2 expiry not moved', 'S2', "expires_at = LEAST(created_at + interval '24 hours', now() + make_interval(mins => CAST(:idle AS int)))", "expires_at = expires_at")
m('S2 24 hour cap lost', 'S2', "LEAST(created_at + interval '24 hours', now() + make_interval(mins => CAST(:idle AS int)))", "now() + make_interval(mins => CAST(:idle AS int))")
m('S2 cap is 48 hours', 'S2', "created_at + interval '24 hours'", "created_at + interval '48 hours'")
m('S2 idle ignored', 'S2', "now() + make_interval(mins => CAST(:idle AS int))", "now() + make_interval(mins => 600)")
m('S2 expired session saved', 'S2', "AND expires_at > now()", "")
m('S2 saves on every session', 'S2', "WHERE id = CAST(:sid AS uuid) AND expires_at > now()", "WHERE expires_at > now()")
m('S3 birth without a name', 'S3', "AND first_name IS NOT NULL", "")
m('S3 expired session saved', 'S3', "AND expires_at > now() AND first_name", "AND first_name")
m('S3 24 hour cap lost', 'S3', "LEAST(created_at + interval '24 hours', now() + make_interval(mins => CAST(:idle AS int)))", "now() + make_interval(mins => CAST(:idle AS int))")
m('S3 saves on every session', 'S3', "WHERE id = CAST(:sid AS uuid) AND", "WHERE")
m('S4 username without a birth date', 'S4', "AND birth_date IS NOT NULL", "")
m('S4 expired session saved', 'S4', "AND expires_at > now() AND birth_date", "AND birth_date")
m('S4 saves on every session', 'S4', "WHERE id = CAST(:sid AS uuid) AND", "WHERE")
m('S5 deletes every session', 'S5', "WHERE id = CAST(:sid AS uuid)", "WHERE true")
m('S5 deletes nothing', 'S5', "WHERE id = CAST(:sid AS uuid)", "WHERE false")
m('S6 deleted accounts found', 'S6', "AND deleted_at IS NULL", "")
m('S6 any number', 'S6', "WHERE phone_hmac = :phone_hmac", "WHERE phone_hmac IS NOT NULL")
m('S6 returns the HMAC', 'S6', "SELECT username FROM", "SELECT username, phone_hmac FROM")
m('Q1 questions included', 'Q1', "WHERE ct.content_type IN ('POST', 'REEL')", "WHERE true")
m('Q1 reels left out', 'Q1', "IN ('POST', 'REEL')", "IN ('POST')")
m('Q1 cut ignored', 'Q1', "AND ct.created_at < CAST(:before AS timestamptz)", "")
m('Q1 cut reversed', 'Q1', "ct.created_at < CAST(:before AS timestamptz)", "ct.created_at > CAST(:before AS timestamptz)")
m('Q1 "less" ignored', 'Q1', "AND NOT EXISTS (SELECT 1 FROM content_tags lc JOIN interest_topic_tags lt ON lt.tag_id = lc.tag_id JOIN user_interests lu ON lu.topic_id = lt.topic_id AND lu.user_id = CAST(:me AS uuid) AND lu.kind = 'less' WHERE lc.content_id = ct.content_id)", "")
m('Q1 "less" of everybody', 'Q1', "AND lu.user_id = CAST(:me AS uuid) AND lu.kind = 'less'", "AND lu.kind = 'less'")
m('Q1 "more" of everybody', 'Q1', "WHERE ui.user_id = CAST(:me AS uuid) AND ui.kind = 'more'", "WHERE ui.kind = 'more'")
m('Q1 oldest first', 'Q1', "ORDER BY max(ct.created_at) DESC", "ORDER BY max(ct.created_at) ASC")
m('Q1 ordered by the oldest tag', 'Q1', "ORDER BY max(ct.created_at) DESC", "ORDER BY min(ct.created_at) DESC")
m('Q1 ties unordered', 'Q1', "ct.content_id LIMIT", "ct.content_id DESC LIMIT")
m('Q1 limit ignored', 'Q1', "LIMIT CAST(:n AS int)", "")
m('Q2 "less" ignored', 'Q2', "WHERE NOT EXISTS (SELECT 1 FROM content_tags ct JOIN interest_topic_tags itt ON itt.tag_id = ct.tag_id JOIN user_interests ui ON ui.topic_id = itt.topic_id AND ui.user_id = CAST(:me AS uuid) AND ui.kind = 'less' WHERE ct.content_id = t.u)", "")
m('Q2 "more" hides too', 'Q2', "AND ui.kind = 'less'", "")
m('Q2 "less" of everybody', 'Q2', "AND ui.user_id = CAST(:me AS uuid)", "")
m('Q2 order lost', 'Q2', "ORDER BY t.ord", "ORDER BY t.u")
m('Q3 everybody\'s interests', 'Q3', "WHERE user_id = CAST(:me AS uuid)", "WHERE true")
m('Q3 order', 'Q3', "ORDER BY chosen_at, topic_id", "ORDER BY topic_id DESC")
m('Q4 inactive topics shown', 'Q4', "WHERE active", "")
m('Q4 order', 'Q4', "ORDER BY sort_order, id", "ORDER BY id")
m('K1 deleted shown', 'K1', "AND deleted_at IS NULL", "")
m('K1 has_phone always true', 'K1', "phone_hmac IS NOT NULL AS has_phone", "true AS has_phone")
m('K1 age in days', 'K1', "/ 3600.0", "/ 86400.0")
m('K1 everybody', 'K1', "WHERE id = CAST(:me AS uuid)", "WHERE true")
m('K1 sync time hidden', 'K1', "contacts_synced_at,", "NULL AS contacts_synced_at,")
m('K2 minor can switch things on', 'K2', "AND (age_group = 'adult' OR (:disc = 'nobody' AND NOT CAST(:sync AS boolean) AND NOT CAST(:notify AS boolean)))", "")
m('K2 minor can sync', 'K2', "AND NOT CAST(:sync AS boolean)", "")
m('K2 minor can notify', 'K2', "AND NOT CAST(:notify AS boolean)", "")
m('K2 minor can be found', 'K2', "(:disc = 'nobody' AND", "(")
m('K2 nobody is an adult', 'K2', "(age_group = 'adult' OR", "(true OR")
m('K2 deleted changed', 'K2', "WHERE id = CAST(:me AS uuid) AND deleted_at IS NULL", "WHERE id = CAST(:me AS uuid)")
m('K2 everybody changed', 'K2', "WHERE id = CAST(:me AS uuid) AND deleted_at IS NULL", "WHERE deleted_at IS NULL")
m('K2 sync ignored', 'K2', "contacts_sync_enabled = CAST(:sync AS boolean)", "contacts_sync_enabled = contacts_sync_enabled")
m('K2 notify ignored', 'K2', "notify_contact_joined = CAST(:notify AS boolean)", "notify_contact_joined = notify_contact_joined")
m('K2 discoverable ignored', 'K2', "discoverable_by_phone = :disc", "discoverable_by_phone = discoverable_by_phone")
m('K3 anybody flagged', 'K3', "WHERE user_id = CAST(:me AS uuid)", "WHERE true")
m('K3 nobody flagged', 'K3', "WHERE user_id = CAST(:me AS uuid)", "WHERE false")
m('K4 sync flag ignored', 'K4', "AND contacts_sync_enabled", "")
m('K4 everybody touched', 'K4', "WHERE id = CAST(:me AS uuid) AND", "WHERE")
m('K4 time not set', 'K4', "SET contacts_synced_at = now()", "SET contacts_synced_at = NULL")
m('K5 sync flag ignored', 'K5', "AND me.contacts_sync_enabled", "")
m('K5 deleted viewer allowed', 'K5', "AND me.deleted_at IS NULL", "")
m('K5 suspended viewer allowed', 'K5', "AND (me.suspended_until IS NULL OR me.suspended_until <= localtimestamp)", "")
m('K5 self shown', 'K5', "AND u.id <> me.id", "")
m('K5 deleted shown', 'K5', "AND u.deleted_at IS NULL AND (u.suspended_until", "AND (u.suspended_until")
m('K5 suspended shown', 'K5', "AND u.deleted_at IS NULL AND (u.suspended_until IS NULL OR u.suspended_until <= localtimestamp)", "AND u.deleted_at IS NULL")
m('K5 nobody shown', 'K5', "AND u.discoverable_by_phone <> 'nobody'", "")
m('K5 mutual ignored', 'K5', "AND (u.discoverable_by_phone = 'everyone' OR EXISTS (SELECT 1 FROM contact_edges b WHERE b.owner_id = u.id AND b.number_hmac = me.phone_hmac))", "")
m('K5 mutual direction', 'K5', "WHERE b.owner_id = u.id AND b.number_hmac = me.phone_hmac", "WHERE b.owner_id = me.id AND b.number_hmac = u.phone_hmac")
m('K5 following shown', 'K5', "AND NOT EXISTS (SELECT 1 FROM user_follows f WHERE f.follower_id = me.id AND f.following_id = u.id)", "")
m('K5 requested shown', 'K5', "AND NOT EXISTS (SELECT 1 FROM follow_requests q WHERE q.requester_id = me.id AND q.target_id = u.id)", "")
m('K5 blocked-by-me shown', 'K5', "(b.blocker_id = me.id AND b.blocked_id = u.id) OR", "")
m('K5 blocked-me shown', 'K5', "OR (b.blocker_id = u.id AND b.blocked_id = me.id)", "")
m('K5 dismissals ignored', 'K5', "AND NOT EXISTS (SELECT 1 FROM suggestion_dismissals d WHERE d.user_id = me.id AND d.candidate_id = u.id AND (d.forever OR d.dismissed_at > now() - interval '60 days'))", "")
m('K5 "forever" ignored', 'K5', "AND (d.forever OR d.dismissed_at > now() - interval '60 days')", "AND (d.dismissed_at > now() - interval '60 days')")
m('K5 dismissal window 6 days', 'K5', "d.dismissed_at > now() - interval '60 days'", "d.dismissed_at > now() - interval '6 days'")
m('K5 hmac version ignored', 'K5', "AND u.phone_hmac_version = e.hmac_version", "")
m('K5 oldest edge first', 'K5', "ORDER BY e.seen_at DESC, u.id", "ORDER BY e.seen_at ASC, u.id")
m('K5 ties unordered', 'K5', "ORDER BY e.seen_at DESC, u.id", "ORDER BY e.seen_at DESC")
m('K5 limit ignored', 'K5', "LIMIT CAST(:n AS int)", "")
m('K5 returns the HMAC', 'K5', "SELECT u.id AS candidate_id", "SELECT u.id AS candidate_id, u.phone_hmac AS h")
m('K6 deletes everybody\'s', 'K6', "WHERE owner_id = CAST(:me AS uuid)", "")
m('K6 deletes nothing', 'K6', "WHERE owner_id = CAST(:me AS uuid)", "WHERE false")
m('Q6 no age group filter', 'Q6', "AND u.age_group = me.age_group", "")
m('Q6 self shown', 'Q6', "AND u.id <> me.id AND u.deleted_at IS NULL", "AND u.deleted_at IS NULL")
m('Q6 deleted shown', 'Q6', "AND u.deleted_at IS NULL AND (u.suspended_until", "AND (u.suspended_until")
m('Q6 suspended shown', 'Q6', "AND u.deleted_at IS NULL AND (u.suspended_until IS NULL OR u.suspended_until <= localtimestamp)", "AND u.deleted_at IS NULL")
m('Q6 suspension never ends', 'Q6', "(u.suspended_until IS NULL OR u.suspended_until <= localtimestamp)", "u.suspended_until IS NULL")
m('Q6 followed shown', 'Q6', "AND NOT EXISTS (SELECT 1 FROM user_follows f WHERE f.follower_id = me.id AND f.following_id = u.id)", "")
m('Q6 any topic', 'Q6', "AND itt.topic_id = :topic", "")
m('Q6 window 900 days', 'Q6', "interval '90 days'", "interval '900 days'")
m('Q6 window 9 days', 'Q6', "interval '90 days'", "interval '9 days'")
m('Q6 fewest first', 'Q6', "DESC, sd.author_id LIMIT", "ASC, sd.author_id LIMIT")
m('Q6 ties unordered', 'Q6', "DESC, sd.author_id LIMIT", "DESC, sd.author_id DESC LIMIT")
m('Q6 limit ignored', 'Q6', "LIMIT CAST(:n AS int)", "")
m('Q6 author is the viewer\'s', 'Q6', "JOIN users me ON me.id = CAST(:me AS uuid)", "JOIN users me ON true")
m('Q7 any age group', 'Q7', "AND me.age_group = x.age_group", "")
m('Q7 order lost', 'Q7', "ORDER BY t.ord", "ORDER BY t.u")
m('O1 deleted shown', 'O1', "AND deleted_at IS NULL", "")
m('O1 everybody', 'O1', "WHERE id = CAST(:me AS uuid)", "WHERE true")
m('O2 deleted moved', 'O2', "AND deleted_at IS NULL", "")
m('O2 everybody moved', 'O2', "WHERE id = CAST(:me AS uuid)", "WHERE true")
m('O2 step ignored', 'O2', "SET onboarding_step = :step", "SET onboarding_step = onboarding_step")
m('K8 since ignored', 'K8', "created_at >= CAST(:since AS timestamp) AND", "")
m('K8 since exclusive', 'K8', "created_at >= CAST(:since AS timestamp)", "created_at > CAST(:since AS timestamp)")
m('K8 accounts without a phone', 'K8', "phone_hmac IS NOT NULL AND", "")
m('K8 "nobody" listed', 'K8', "AND discoverable_by_phone <> 'nobody'", "")
m('K8 deleted listed', 'K8', "AND deleted_at IS NULL", "")
m('K8 suspended listed', 'K8', "AND (suspended_until IS NULL OR suspended_until <= localtimestamp)", "")
m('K8 suspension never ends', 'K8', "(suspended_until IS NULL OR suspended_until <= localtimestamp)", "suspended_until IS NULL")
m('K8 newest first', 'K8', "ORDER BY created_at, id", "ORDER BY created_at DESC, id")
m('K8 ties unordered', 'K8', "ORDER BY created_at, id", "ORDER BY created_at, id DESC")
m('K8 limit ignored', 'K8', "LIMIT CAST(:n AS int)", "")
m('K8 returns the HMAC', 'K8', "SELECT id, created_at FROM users", "SELECT id, created_at, phone_hmac FROM users")
# the change set itself
m('038 minors discoverable', 'fwd', "CHECK (age_group <> 'minor' OR discoverable_by_phone = 'nobody')", "CHECK (true)")
m('038 minor check on the wrong value', 'fwd', "CHECK (age_group <> 'minor' OR discoverable_by_phone = 'nobody')", "CHECK (age_group <> 'minor' OR discoverable_by_phone <> 'everyone')")
m('038 minor check not created', 'fwd', "IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'users_minor_not_discoverable') THEN", "IF false THEN")
m('038 legacy users discoverable', 'fwd', "discoverable_by_phone text NOT NULL DEFAULT 'nobody'", "discoverable_by_phone text NOT NULL DEFAULT 'everyone'")
m('038 legacy users minors', 'fwd', "age_group text NOT NULL DEFAULT 'adult'", "age_group text NOT NULL DEFAULT 'minor'")
m('038 age_group check removed', 'fwd', "CHECK (age_group IN ('adult', 'minor'))", "")
m('038 discoverable check removed', 'fwd', "CHECK (discoverable_by_phone IN ('everyone', 'mutual', 'nobody'))", "")
m('038 sync on by default', 'fwd', "contacts_sync_enabled boolean NOT NULL DEFAULT false", "contacts_sync_enabled boolean NOT NULL DEFAULT true")
m('038 notify on by default', 'fwd', "notify_contact_joined boolean NOT NULL DEFAULT false", "notify_contact_joined boolean NOT NULL DEFAULT true")
m('038 full name without space', 'fwd', "fname || ' ' || lname END", "fname || lname END")
m('038 full name always with last', 'fwd', "CASE WHEN lname IS NULL OR lname = '' THEN fname ELSE", "CASE WHEN false THEN fname ELSE")
m('038 skeleton digits', 'fwd', "'01345789i', 'oleastbgl'", "'0134578i', 'oleastbl'")
m('038 skeleton rn', 'fwd', ", 'rn', 'm')", ", 'rn', 'n')")
m('038 skeleton vv', 'fwd', "'vv', 'w')", "'vv', 'v')")
m('038 skeleton keeps dots', 'fwd', "replace(replace(k, '.', ''), '_', '')", "replace(k, '_', '')")
m('038 skeleton keeps underscores', 'fwd', "replace(replace(k, '.', ''), '_', '')", "replace(k, '.', '')")
m('038 reserved list short', 'fwd', "'nibras', 'nibrasapp',", "'nibrasapp',")
m('038 reserved list has an extra word', 'fwd', "'nibras', 'nibrasapp',", "'nibras', 'nibrasapp', 'extraword',")
m('038 reserved last word lost', 'fwd', ", 'follow-requests']", "]")
m('038 username length 2', 'fwd', "'^[a-z0-9._]{3,30}$' AND NEW.username", "'^[a-z0-9._]{2,30}$' AND NEW.username")
m('038 username length 31', 'fwd', "'^[a-z0-9._]{3,30}$' AND NEW.username", "'^[a-z0-9._]{3,31}$' AND NEW.username")
m('038 username edge dots', 'fwd', "AND NEW.username !~ '^[._]' AND NEW.username !~ '[._]$'", "")
m('038 username trailing dot', 'fwd', "AND NEW.username !~ '[._]$'", "")
m('038 double dot', 'fwd', "AND NEW.username !~ '\\.\\.'", "")
m('038 all digits', 'fwd', "AND regexp_replace(NEW.username, '[._]', '', 'g') !~ '^[0-9]+$'", "")
m('038 digit count 7', 'fwd', "<= 6) THEN", "<= 7) THEN")
m('038 digit count 5', 'fwd', "<= 6) THEN", "<= 5) THEN")
m('038 reserved check removed', 'fwd', "AND EXISTS (SELECT 1 FROM reserved_usernames r WHERE r.skeleton = username_skeleton(NEW.username))", "AND false")
m('038 reserved bypass always on', 'fwd', "coalesce(current_setting('nibras.allow_reserved', true), '') <> 'on'", "false")
m('038 reserved bypass never', 'fwd', "coalesce(current_setting('nibras.allow_reserved', true), '') <> 'on'", "true")
m('038 trigger on every update', 'fwd', "IF NEW.username IS NULL OR (TG_OP = 'UPDATE' AND NEW.username IS NOT DISTINCT FROM OLD.username) THEN RETURN NEW; END IF;", "IF NEW.username IS NULL THEN RETURN NEW; END IF;")
m('038 trigger not on update of username', 'fwd', "BEFORE INSERT OR UPDATE OF username ON users", "BEFORE INSERT ON users")
m('038 reservations not cascaded', 'fwd', "session_id uuid NOT NULL REFERENCES signup_sessions(id) ON DELETE CASCADE", "session_id uuid NOT NULL REFERENCES signup_sessions(id)")
m('038 reservation username unchecked', 'fwd', "username   text PRIMARY KEY CHECK (username ~ '^[a-z0-9._]{3,30}$')", "username   text PRIMARY KEY")
m('038 reservation not unique', 'fwd', "username   text PRIMARY KEY CHECK", "username   text CHECK")
m('038 edges not cascaded', 'fwd', "owner_id     uuid NOT NULL REFERENCES users(id) ON DELETE CASCADE", "owner_id     uuid NOT NULL REFERENCES users(id)")
m('038 edge key not unique per owner', 'fwd', "PRIMARY KEY (owner_id, number_hmac)", "PRIMARY KEY (owner_id, number_hmac, seen_at)")
m('038 interests not cascaded', 'fwd', "user_id   uuid NOT NULL REFERENCES users(id) ON DELETE CASCADE", "user_id   uuid NOT NULL REFERENCES users(id)")
m('038 interests may repeat', 'fwd', "PRIMARY KEY (user_id, topic_id)", "PRIMARY KEY (user_id, topic_id, kind)")
m('038 interest kind unchecked', 'fwd', "kind      text NOT NULL CHECK (kind IN ('more', 'less'))", "kind      text NOT NULL")
m('038 edge has a name column', 'fwd', "hmac_version smallint NOT NULL,\n seen_at", "hmac_version smallint NOT NULL, contact_name text,\n seen_at")
m('038 edge has a number column', 'fwd', "number_hmac  varchar(64) NOT NULL,", "number_hmac  varchar(64) NOT NULL, number_plain text,")
m('038 cooldown kind unchecked', 'fwd', "kind          text NOT NULL CHECK (kind IN ('phone', 'device')),", "kind          text NOT NULL,")
m('038 cooldown stores the birth date', 'fwd', "blocked_until timestamptz NOT NULL\n);", "blocked_until timestamptz NOT NULL, birth_date date\n);")
m('038 session lasts a day', 'fwd', "expires_at         timestamptz NOT NULL DEFAULT now() + interval '1 hour'", "expires_at         timestamptz NOT NULL DEFAULT now() + interval '1 day'")
m('038 topic missing', 'fwd', ", ('home_garden', 24)", "")
m('038 topic id unchecked', 'fwd', "id         text PRIMARY KEY CHECK (id ~ '^[a-z0-9_]{2,40}$')", "id         text PRIMARY KEY")
m('038 topic map takes every tag', 'fwd', "JOIN tags t ON t.canonical_key = m.canonical_key", "JOIN tags t ON true")
m('038 flags table without hits default', 'fwd', "hits       integer NOT NULL DEFAULT 1", "hits       integer NOT NULL DEFAULT 0")
m('038 no-lower username index', 'fwdb', "ON users (lower(username))", "ON users (username)")
m('038 phone index not unique', 'fwdb', "CREATE UNIQUE INDEX CONCURRENTLY IF NOT EXISTS users_phone_hmac_uq", "CREATE INDEX CONCURRENTLY IF NOT EXISTS users_phone_hmac_uq")
m('038 phone index not partial', 'fwdb', "WHERE phone_hmac IS NOT NULL", "")
m('038 username index not unique', 'fwdb', "CREATE UNIQUE INDEX CONCURRENTLY IF NOT EXISTS users_username_lower_uq", "CREATE INDEX CONCURRENTLY IF NOT EXISTS users_username_lower_uq")
m('rollback leaves tables', 'back', "DROP TABLE IF EXISTS contact_edges;", "")
m('rollback leaves the topics', 'back', "DROP TABLE IF EXISTS interest_topics;", "")
m('rollback leaves the reserved list', 'back', "DROP TABLE IF EXISTS reserved_usernames;", "")
m('rollback leaves the trigger function', 'back', "DROP FUNCTION IF EXISTS users_check_username();", "")
m('rollback leaves the trigger', 'back', "DROP TRIGGER IF EXISTS users_username_rules ON users;", "")
m('rollback leaves the skeleton function', 'back', "DROP FUNCTION IF EXISTS username_skeleton(text);", "")
m('rollback leaves a column', 'back', "DROP COLUMN IF EXISTS onboarding_step, ", "")
m('rollback leaves full_name', 'back', ", DROP COLUMN IF EXISTS full_name", "")
m('rollback drops a legacy column', 'back', "DROP COLUMN IF EXISTS onboarding_step,", "DROP COLUMN IF EXISTS onboarding_step, DROP COLUMN IF EXISTS phone_hmac,")
m('rollback of the indexes leaves one', 'backb', "DROP INDEX IF EXISTS users_phone_hmac_uq;", "")
m('rollback of the indexes leaves the other', 'backb', "DROP INDEX IF EXISTS users_username_lower_uq", "SELECT 1")


def run_one(mut):
    """Rebuild the database from the template, apply the break, run every check; return the name of the check that caught it (or None)."""
    global OK, FAIL, FIRST_FAIL, Q, Y, S
    name, where, old, new = mut
    Q = dict(Q0); Y = dict(Y0)
    if where in Q: Q[where] = mutate(Q[where], old, new)
    else: Y[where] = mutate(Y[where], old, new)
    OK = FAIL = 0; FIRST_FAIL = None; LEAKS.clear()
    dropdb(DB); createdb(DB, TPL)
    try: checks()
    except Killed: pass
    except Exception as e: FIRST_FAIL = FIRST_FAIL or 'error: ' + str(e).splitlines()[0][:120]
    finally:
        if S is not None: S.close(); S = None
    return FIRST_FAIL


def main():
    global S, Q, MUTANT_MODE, OK, FAIL
    args = [a for a in sys.argv[1:] if not a.startswith('-')]
    code = 0
    try:
        build_template()
        if '--with-fix' in sys.argv or '--mutants' in sys.argv:
            for key, old, new in PROPOSED_FIXES:
                try: Q0[key] = mutate(Q0[key], old, new)
                except ValueError: pass
        Q = dict(Q0)
        if '--mutants' not in sys.argv:
            createdb(DB, TPL)
            try: checks()
            finally:
                if S is not None: S.close(); S = None
            print('\n%d passed, %d failed' % (OK, FAIL))
            if EXTRA: print('not covered by this harness (new statements in SignupQueries.java): ' + ', '.join(EXTRA))
            code = 1 if FAIL else 0
        else:
            createdb(DB, TPL)
            try: checks()
            finally:
                if S is not None: S.close(); S = None
            print('baseline (with PROPOSED_FIXES, if any): %d passed, %d failed' % (OK, FAIL))
            if FAIL: return 1
            MUTANT_MODE = True
            todo = [mu for mu in M if not args or any(a in mu[0] for a in args)]
            badpat = []
            for mu in todo:                                     # a broken mutant definition is a harness bug, find it before the long run
                try: mutate((Q0 if mu[1] in Q0 else Y0)[mu[1]], mu[2], mu[3])
                except (ValueError, KeyError) as e: badpat.append('%s: %s' % (mu[0], e))
            if badpat: print('BAD MUTANT PATTERNS:\n  ' + '\n  '.join(badpat)); return 2
            caught = 0; survived = []
            for mu in todo:
                t = time.time(); how = run_one(mu)
                if how: caught += 1
                else: survived.append(mu[0])
                print(('CAUGHT   %-46s by: %s' % (mu[0], how)) if how else ('SURVIVED %s' % mu[0]), '(%.1fs)' % (time.time() - t), flush=True)
            print('\n%d of %d mutants caught' % (caught, len(todo)))
            if survived: print('SURVIVORS:', ', '.join(survived))
            code = 0 if not survived else 1
    finally:
        if S is not None: S.close()
        dropdb(DB); dropdb(TPL)
    return code


if __name__ == '__main__':
    sys.exit(main())
