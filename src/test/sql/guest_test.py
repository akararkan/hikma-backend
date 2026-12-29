#!/usr/bin/env python3
"""
SQL tests for change sets 039 / 039b (guest mode) and the statements in GuestSettingsQueries.java.
docs/guest/BRIEF.md Appendix D/G, mapped to the real schema by docs/guest/DESIGN.md: posts live in Cassandra, so the database holds a
PROJECTION (guest_post_state, guest_post_media_rows, guest_reel_rank) and the views join it with the LIVE owner rules.

It runs the REAL SQL, in this order: the table definitions of the baseline schema and of the change sets that touch them (019, 024, 037, 006),
a few legacy accounts, then the 038 change set and 038b, then 039 and 039b (the forward SQL read out of the YAML at run time), their rollbacks
and a second forward run. Nothing depends on the dev database. Standard library only; talks to PostgreSQL through `psql`. Synthetic data only.

The 249 visibility cases of docs/guest/code/golden.json (written by golden.ts) are checked against the views, reading as the guest_reader role.
The shop cases (no products exist) are compared on the owner rules only. A second, independent description of the rules is checked against 400
random combinations.

It creates its OWN throwaway databases (nibras_guest_test_<pid>, a template copy and, in --mutants mode, one copy per break) and drops them at
the end; it refuses any other name. The cluster-wide role guest_reader is created by the migration; if it did not exist when this started it is
dropped again at the end (and between breaks). It never touches any other database (the dev database `irc` included).

Usage:  python3 -I src/test/sql/guest_test.py              run the checks
        python3 -I src/test/sql/guest_test.py -v           print every check
        python3 -I src/test/sql/guest_test.py --mutants    break the SQL on purpose; every break must be caught
        python3 -I src/test/sql/guest_test.py --mutants V7 only the breaks whose name contains V7
"""
import csv, io, json, os, queue, random, re, subprocess, sys, textwrap, threading, time, uuid

ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), '..', '..', '..'))
PID = os.getpid()
BASE_NAME = 'nibras_guest_test_%d' % PID
DB = BASE_NAME
TPL = BASE_NAME + '_tpl'
NAME_OK = re.compile(r'nibras_guest_test_\d+(_tpl|_m\d+|_s)?')


def safe(name):
    """The only database names this script ever creates or drops."""
    assert NAME_OK.fullmatch(name) and 'test' in name and name != 'irc', name
    return name


safe(DB); safe(TPL)
NULL = '<NULL>'
VERBOSE = '-v' in sys.argv
MUTANT_MODE = False
OK = FAIL = 0
FIRST_FAIL = None
ROLE = 'guest_reader'
ROLE_EXISTED = False


class Killed(Exception):
    pass


def read(rel): return open(os.path.join(ROOT, rel), encoding='utf-8').read()


# ───────────────────────────────── psql plumbing ─────────────────────────────────────────────────────────────────────
class Raw(str):
    """SQL text, inserted as is."""


def lit(v):
    if v is None: return 'NULL'
    if isinstance(v, Raw): return str(v)
    if isinstance(v, bool): return 'true' if v else 'false'
    if isinstance(v, (int, float)): return repr(v)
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
        safe_db = db
        self.p = subprocess.Popen(['psql', '-X', '-q', '-d', safe_db, '-v', 'VERBOSITY=verbose'], stdin=subprocess.PIPE, stdout=subprocess.PIPE,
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


def col(script):
    return [list(r.values())[0] for r in sql(script)]


def fails(script, code=None):
    """True when the script raises an error (with this SQLSTATE, if given)."""
    r = S.run(script)
    return bool(r.code) and (code is None or r.code == code)


def guest_sql(script):
    """Rows of a SELECT run as the guest_reader role (rolled back)."""
    r = S.run('BEGIN;\nSET LOCAL ROLE %s;\n%s;\nROLLBACK' % (ROLE, script.rstrip().rstrip(';')))
    if r.code: raise RuntimeError('guest SQL error %s: %s\n--- %s' % (r.code, r.msg, script[:300]))
    return r.rows


def guest_fails(script, code=None):
    r = S.run('BEGIN;\nSET LOCAL ROLE %s;\n%s;\nROLLBACK' % (ROLE, script.rstrip().rstrip(';')))
    return bool(r.code) and (code is None or r.code == code)


def ddl(db, script, single=False):
    cmd = ['psql', '-X', '-q', '-v', 'ON_ERROR_STOP=1', '-d', safe(db)] + (['-1'] if single else []) + ['-f', '-']
    r = subprocess.run(cmd, input=script, capture_output=True, text=True)
    if r.returncode != 0: raise RuntimeError(r.stderr.strip()[:800])


def tool(*args, check=True):
    return subprocess.run(list(args), capture_output=True, text=True, check=check)


def dropdb(name): tool('dropdb', '--force', '--if-exists', safe(name), check=False)


def createdb(name, template=None): tool('createdb', safe(name), *(['-T', safe(template)] if template else []))


def role_exists(): return tool('psql', '-X', '-At', '-d', 'postgres', '-c', "SELECT 1 FROM pg_roles WHERE rolname = '%s'" % ROLE).stdout.strip() == '1'


def drop_role_if_ours():
    """Called only after the database that used it is gone. A role that existed before this run is never dropped."""
    if not ROLE_EXISTED and role_exists(): tool('psql', '-X', '-q', '-d', 'postgres', '-c', 'DROP ROLE IF EXISTS %s' % ROLE, check=False)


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
    print('FAIL', name, str(extra)[:600])


# ───────────────────────────────── the real SQL ──────────────────────────────────────────────────────────────────────
CH = 'src/main/resources/db/changelog/'
base = read(CH + 'sql/001-baseline-schema.sql')


def table(name):
    m = re.search(r'    create table %s \((.*?)\n    \);' % name, base, re.S); assert m, name
    return 'create table %s (%s\n);' % (name, m.group(1))


def baseline_fks():
    return re.findall(r'alter table if exists (?:user_blocks|user_follows|user_profiles)\s+add constraint \w+\s+foreign key \(\w+\)\s+references users;', base)


def create_stmt(yaml_text, name):
    m = re.search(r'(CREATE TABLE IF NOT EXISTS %s \(.*?\n\s*\);)' % name, yaml_text, re.S); assert m, name
    return textwrap.dedent(m.group(1))


def yaml_sets(rel):
    """{change set id: (forward SQL, rollback SQL)}, dedented."""
    y = read(CH + 'changes/' + rel); out = {}
    for chunk in re.split(r'\n  - changeSet:\n', y)[1:]:
        cid = re.search(r'id: (\S+)', chunk).group(1)
        fw = re.search(r'sql: \|\n(.*?)\n      rollback:', chunk, re.S).group(1)
        bk = re.search(r'rollback:.*?sql: \|\n(.*)$', chunk, re.S).group(1)
        out[cid] = (textwrap.dedent(fw) + '\n', textwrap.dedent(bk) + '\n')
    return out


def strip_comments(t): return '\n'.join(l for l in t.splitlines() if not l.strip().startswith('--'))


S38 = yaml_sets('038-signup-interests-contacts.yaml')
S39 = yaml_sets('039-guest-mode.yaml')
assert list(S39) == ['039-guest-mode', '039b-guest-indexes'], list(S39)
Y0 = {'fwd': S39['039-guest-mode'][0], 'back': S39['039-guest-mode'][1], 'fwdb': S39['039b-guest-indexes'][0], 'backb': S39['039b-guest-indexes'][1]}
S41 = yaml_sets('041-public-reports.yaml')
assert list(S41) == ['041-public-reports', '041b-guest-popular-fallback'], list(S41)
# 041-public-reports touches the reports table (not part of this harness); 041b replaces the view guest_popular_users
Y0['f41'], Y0['b41'] = S41['041b-guest-popular-fallback']
S42 = yaml_sets('042-guest-popular-search-hidden.yaml')
assert list(S42) == ['042-guest-popular-search-hidden'], list(S42)
# 042 (security review): guest_popular_users also drops people hidden from search / not searchable
Y0['f42'], Y0['b42'] = S42['042-guest-popular-search-hidden']
Y = dict(Y0)

JAVA = read('src/main/java/ak/dev/nibras/app/guest/settings/GuestSettingsQueries.java')
Q0 = {k.split('_')[0]: textwrap.dedent(t) for k, t in re.findall(r'public static final String (\w+) = """\n(.*?)""";', JAVA, re.S)}
assert sorted(Q0) == ['S1', 'S2', 'S3', 'S4'], sorted(Q0)
Q = dict(Q0)
GOLD = json.loads(read('src/test/resources/guest/golden.json'))


def mutate(text, old, new):
    """Replace ONE occurrence of `old` (whitespace-insensitive); anything but exactly one match is a broken mutant definition."""
    pat = r'\s+'.join(re.escape(t) for t in old.split())
    ms = list(re.finditer(pat, text))
    if len(ms) != 1: raise ValueError('pattern matched %d times: %s' % (len(ms), old[:80]))
    return text[:ms[0].start()] + new + text[ms[0].end():]


def bind(text, **p):
    def one(m):
        if m.group(1) not in p: raise KeyError('missing parameter :' + m.group(1))
        return lit(p[m.group(1)])
    return re.sub(r'(?<![:\w]):([a-z_]+)\b', one, text).strip().rstrip(';')


def q(key, **p):
    r = S.run(bind(Q[key], **p))
    if r.code: raise RuntimeError('%s failed %s: %s' % (key, r.code, r.msg))
    return r.rows


# ───────────────────────────────── fixtures ──────────────────────────────────────────────────────────────────────────
def insert_sql(tbl, rows, tail=''):
    cols = list(rows[0])
    return 'INSERT INTO %s (%s) VALUES %s %s;' % (tbl, ', '.join(cols), ', '.join('(%s)' % ', '.join(lit(r[c]) for c in cols) for r in rows), tail)


def insert_many(tbl, rows, tail=''):
    for k in range(0, len(rows), 300): sql(insert_sql(tbl, rows[k:k + 300], tail))


def uid(): return str(uuid.uuid4())


def base_user(**kw):
    i = kw.get('id') or uid()
    row = dict(id=i, username='b' + i[:8], fname='F', lname='L', email=i + '@example.test', role='USER', preferred_language='EN',
               created_at=Raw('localtimestamp'), updated_at=Raw('localtimestamp'),
               email_mentions_enabled=True, email_notifications_enabled=True, email_social_enabled=True, email_system_enabled=True,
               is_account_non_expired=True, is_account_non_locked=True, is_credentials_non_expired=True, is_enabled=True, two_factor_enabled=False)
    row.update(kw); return row


def profile_row(user_id, **kw):
    row = dict(id=uid(), user_id=user_id, fatwa_count=0, is_for_hire=False, is_profile_locked=False, research_count=0, content_language='EN',
               created_at=Raw('localtimestamp'), updated_at=Raw('localtimestamp'), follower_count=0, following_count=0, profile_views=0)
    row.update(kw); return row


def follow_rows(pairs):
    return [dict(created_at=Raw('localtimestamp'), followed_at=Raw('localtimestamp'), updated_at=Raw('localtimestamp'), follower_id=a, following_id=b) for a, b in pairs]


def ahead(**kw): return Raw("localtimestamp + interval '%s'" % ', '.join('%s %s' % (v, k) for k, v in kw.items()))
def now_plus(sec): return Raw("now() + interval '%d seconds'" % sec)


# ───────────────────────────────── the database ──────────────────────────────────────────────────────────────────────
LEGACY = {}


def build_template():
    """The state BEFORE 039: baseline tables, 006/019/024/037 additions, a few legacy accounts, then 038 and 038b applied."""
    createdb(TPL)
    priv = read(CH + 'changes/024-private-accounts.yaml')
    t19 = read(CH + 'changes/019-tag-search.yaml')
    s37y = read(CH + 'changes/037-suggestions.yaml')
    fr = create_stmt(priv, 'follow_requests')
    ap = create_stmt(priv, 'user_account_privacy')
    sus = re.search(r'(ALTER TABLE users\s+ADD COLUMN IF NOT EXISTS suspended_until.*?;)', read(CH + 'changes/006-domain-model.yaml'), re.S).group(1)
    s37 = yaml_sets('037-suggestions.yaml')['037-suggestions'][0].split('\n\n')[0]
    pieces = [create_stmt(t19, n) for n in ('tags', 'content_tags', 'search_documents', 'user_search_settings', 'search_people')] + [create_stmt(s37y, 'user_reach_stats')]
    ddl(TPL, '\n'.join(table(t) for t in ['users', 'user_profiles', 'user_follows', 'user_blocks', 'user_discoverability', 'suggestion_dismissals', 'user_contact_hashes']) + '\n'
        + '\n'.join(baseline_fks()) + '\n' + sus + '\n' + fr + '\n' + ap + '\n' + '\n'.join(pieces) + '\n' + s37)
    global S
    S = Session(TPL)
    names = ['legacy_public', 'legacy_private', 'legacy_suspended', 'Legacy_Mixed', 'legacy_noprofile', 'legacy_optout', 'legacy_deleted', 'legacy_disabled', 'legacy_locked',
             'legacy_minor', 'legacy_follower']
    rows = [base_user(username=n, phone_hmac=None) for n in names]
    for r, n in zip(rows, names): LEGACY[n] = r['id']
    insert_many('users', rows)
    sql('UPDATE users SET suspended_until = localtimestamp + interval \'1 day\' WHERE username = \'legacy_suspended\'; UPDATE users SET deleted_at = localtimestamp WHERE username = \'legacy_deleted\'; '
        'UPDATE users SET is_enabled = false WHERE username = \'legacy_disabled\'; UPDATE users SET is_account_non_locked = false WHERE username = \'legacy_locked\'')
    insert_many('user_profiles', [profile_row(LEGACY[n], display_name=n.replace('_', ' ').title(), avatar_url='https://cdn.example.test/%s.jpg' % n, profile_bio='bio of ' + n)
                                  for n in names if n != 'legacy_noprofile'])
    sql("INSERT INTO user_account_privacy (user_id, is_private) VALUES ('%s', true)" % LEGACY['legacy_private'])
    sql("INSERT INTO user_discoverability (user_id, indexable) VALUES ('%s', false)" % LEGACY['legacy_optout'])
    insert_many('user_follows', follow_rows([(LEGACY['legacy_follower'], LEGACY['legacy_public']), (LEGACY['legacy_private'], LEGACY['legacy_public'])]))
    S.close(); S = None
    ddl(TPL, S38['038-signup-interests-contacts'][0], single=True)
    ddl(TPL, S38['038b-signup-indexes'][0])
    ddl(TPL, "UPDATE users SET age_group = 'minor' WHERE username = 'legacy_minor'")


def apply_fwd(db):
    ddl(db, Y['fwd'], single=True)          # Liquibase runs the change set in one transaction
    ddl(db, Y['fwdb'])                      # 039b: CONCURRENTLY, autocommit, not wrapped
    ddl(db, Y['f41'], single=True)          # 041b: guest_popular_users falls back to the live follower count
    ddl(db, Y['f42'], single=True)          # 042: guest_popular_users also drops people hidden from search


def apply_back(db):
    ddl(db, Y['b42'], single=True)
    ddl(db, Y['b41'], single=True)
    ddl(db, Y['backb'])
    ddl(db, Y['back'], single=True)


VIEWS = {
    'guest_users': ['id', 'username', 'display_name', 'avatar_url', 'avatar_thumb_url', 'bio', 'verified', 'followers_count', 'following_count', 'search_indexable'],
    'guest_posts': ['id', 'author_id', 'kind', 'caption', 'language', 'like_count', 'comment_count', 'published_at', 'projected_at', 'noindex', 'owner_search_indexable', 'indexable'],
    'guest_post_media': ['post_id', 'position', 'kind', 'url', 'width', 'height', 'duration_ms'],
    'guest_post_tags': ['post_id', 'tag_id', 'canonical_key', 'display_name', 'position'],
    'guest_reel_rank_v': ['language', 'rank', 'score', 'post_id', 'author_id', 'computed_at'],
    'guest_people_search': ['id', 'username', 'display_name', 'avatar_url', 'avatar_thumb_url', 'verified', 'followers_count', 'handle_key', 'name_strict', 'name_loose'],
    'guest_popular_users': ['id', 'username', 'display_name', 'avatar_url', 'avatar_thumb_url', 'verified', 'followers_count', 'rank_followers'],
}
NEW_TABLES = ['guest_post_state', 'guest_post_media_rows', 'guest_reel_rank']
SENSITIVE = {'email', 'phone_hmac', 'phone_enc', 'phone_e164', 'birth_date', 'age_group', 'password', 'deleted_at', 'suspended_until', 'is_private', 'guest_visible', 'profile_flagged',
             'last_login_at', 'two_factor_secret', 'role', 'fname', 'lname', 'name_search_key', 'is_enabled', 'moderation_status', 'age_restricted', 'visible', 'expires_at',
             'guest_notice_seen_at', 'created_by_ip', 'updated_by_ip', 'timezone', 'orcid_id', 'status'}


def table_columns():
    out = {}
    for r in sql("SELECT table_name, column_name FROM information_schema.columns WHERE table_schema = 'public' AND table_name NOT LIKE 'guest\\_%' ORDER BY 1, ordinal_position"):
        out.setdefault(r['table_name'], []).append(r['column_name'])
    return out


# an independent description of the rules, written for this test only (the views are what is under test)
def ref_owner(o): return (not o['suspended']) and (not o['deleted']) and (not o['isPrivate']) and o['guestVisible'] and (not o['flagged']) and o['ageGroup'] == 'adult'


def proj_visible(i):
    """What the projector decides before the views add the owner rules and the clock: published, not deleted, clean, audience everyone, a post or a reel."""
    return i['kind'] in ('post', 'reel') and i['status'] == 'published' and not i['deleted'] and i['moderation'] == 'clean' and i['audience'] == 'everyone'


def ref_item(o, i):
    pub, exp = i['publishedAt'], i['expiresAt']
    return bool(ref_owner(o) and proj_visible(i) and not i['ageRestricted'] and pub is not None and pub <= 0 and (exp is None or exp > 0))


def case_rows(cases):
    """SQL for a list of (name, owner, item) cases: one user (+profile, +privacy) and one projected post each. Returns (script, [(uid, pid, kind)])."""
    users, profs, privs, posts, meta = [], [], [], [], []
    for n, (name, o, i) in enumerate(cases):
        u = uid(); p = uid()
        users.append(base_user(id=u, username='case_%d' % n, suspended_until=ahead(hour=1) if o['suspended'] else None, deleted_at=Raw('localtimestamp') if o['deleted'] else None,
                               age_group=o['ageGroup'], guest_visible=o['guestVisible'], profile_flagged=o['flagged'], search_indexable=o['searchIndexable']))
        profs.append(profile_row(u, display_name='Case %d' % n))
        if o['isPrivate']: privs.append(dict(user_id=u, is_private=True))
        if i['kind'] != 'product':
            pub, exp = i['publishedAt'], i['expiresAt']
            posts.append(dict(post_id=p, author_id=u, kind=i['kind'].upper(), caption='c', language='ckb', published_at=None if pub is None else now_plus(pub), expires_at=None if exp is None else now_plus(exp),
                              noindex=i['noindex'], age_restricted=i['ageRestricted'], visible=proj_visible(i)))
        meta.append((u, p, i['kind']))
    script = insert_sql('users', users) + insert_sql('user_profiles', profs) + (insert_sql('user_account_privacy', privs) if privs else '') + (insert_sql('guest_post_state', posts) if posts else '')
    return script, meta


def run_cases(cases):
    """Insert the cases and read the views as guest_reader in ONE transaction (so now() is the same everywhere), then roll back."""
    script, meta = case_rows(cases)
    r = S.run('BEGIN;\n' + script + '\nSET LOCAL ROLE %s;\nSELECT \'post\' AS t, id::text AS id, indexable::text AS x FROM guest_posts UNION ALL SELECT \'user\', id::text, search_indexable::text FROM guest_users;\nROLLBACK' % ROLE)
    if r.code: raise RuntimeError('cases failed %s: %s' % (r.code, r.msg))
    posts = {x['id']: x['x'] == 'true' for x in r.rows if x['t'] == 'post'}
    users = {x['id']: x['x'] == 'true' for x in r.rows if x['t'] == 'user'}
    return meta, posts, users


# ───────────────────────────────── the checks ────────────────────────────────────────────────────────────────────────
def checks():
    global S
    S = Session(DB)
    sql('SELECT 1')
    pre_cols = table_columns()
    pre_tabs = set(col("SELECT tablename FROM pg_tables WHERE schemaname = 'public'"))
    pre_users = sql('SELECT id, username, fname, email, age_group FROM users ORDER BY id')
    check('before 039: the template has no guest objects', val("SELECT to_regclass('guest_users')") is None and 'guest_visible' not in pre_cols['users'] and 'scholar_verifications' not in pre_tabs)
    S.close(); apply_fwd(DB); S = Session(DB)
    sql('ALTER TABLE users DISABLE TRIGGER users_username_rules')          # the fixtures use old-style names on purpose

    # ───────── the migration only adds ─────────
    post_cols = table_columns()
    check('039 is additive: no old table lost or changed a column except users, which gained exactly four',
          all(post_cols.get(t) == c for t, c in pre_cols.items() if t != 'users') and post_cols['users'] == pre_cols['users'] + ['guest_visible', 'search_indexable', 'profile_flagged', 'guest_notice_seen_at'],
          [(t, pre_cols[t], post_cols.get(t)) for t in pre_cols if post_cols.get(t) != pre_cols[t]])
    post_tabs = set(col("SELECT tablename FROM pg_tables WHERE schemaname = 'public'"))
    check('039 adds exactly the three projection tables and the scholar_verifications compat table', post_tabs - pre_tabs == set(NEW_TABLES + ['scholar_verifications']), post_tabs - pre_tabs)
    check('039 changes no existing row', sql('SELECT id, username, fname, email, age_group FROM users ORDER BY id') == pre_users)
    types = {r['column_name']: (r['data_type'], r['is_nullable'], r['column_default']) for r in sql("SELECT column_name, data_type, is_nullable, column_default FROM information_schema.columns WHERE table_name = 'users' AND column_name IN ('guest_visible','search_indexable','profile_flagged','guest_notice_seen_at')")}
    check('the four new users columns: types, nullability, defaults', types == {'guest_visible': ('boolean', 'NO', 'true'), 'search_indexable': ('boolean', 'NO', 'true'), 'profile_flagged': ('boolean', 'NO', 'false'),
                                                                                'guest_notice_seen_at': ('timestamp with time zone', 'YES', None)}, types)

    # ───────── legacy accounts: only what was already public becomes visible ─────────
    vis = set(col('SELECT username FROM guest_users'))
    check('legacy: the public adult accounts are visible, in a lower-case valid shape', vis == {'legacy_public', 'legacy_optout', 'legacy_follower'}, vis)
    check('legacy: private, suspended, deleted, disabled, locked, minor, no profile row and mixed-case names are hidden',
          not (vis & {'legacy_private', 'legacy_suspended', 'legacy_deleted', 'legacy_disabled', 'legacy_locked', 'legacy_minor', 'legacy_noprofile', 'Legacy_Mixed'}))
    check('legacy: guest_visible is on, profile_flagged off and the notice unseen for every old account',
          val('SELECT count(*) FROM users WHERE guest_visible AND NOT profile_flagged AND guest_notice_seen_at IS NULL') == str(len(LEGACY)) and val('SELECT count(*) FROM users') == str(len(LEGACY)))
    check('legacy: search_indexable is on for every old account except the one who had switched it off',
          val('SELECT count(*) FROM users WHERE search_indexable') == str(len(LEGACY) - 1))
    check('legacy: the old "no search engines" choice is carried over to users.search_indexable',
          col("SELECT username FROM users WHERE NOT search_indexable") == ['legacy_optout'] and val("SELECT search_indexable FROM guest_users WHERE username = 'legacy_optout'") == 'f'
          and val("SELECT search_indexable FROM guest_users WHERE username = 'legacy_public'") == 't')
    check('legacy: the live counts (followers 2 for legacy_public)', val("SELECT followers_count FROM guest_users WHERE username = 'legacy_public'") == '2' and val("SELECT following_count FROM guest_users WHERE username = 'legacy_follower'") == '1')
    check('legacy: display name falls back to the profile, bio and avatar come from the profile', sql("SELECT display_name, bio, avatar_url FROM guest_users WHERE username = 'legacy_public'")
          == [dict(display_name='Legacy Public', bio='bio of legacy_public', avatar_url='https://cdn.example.test/legacy_public.jpg')])
    check('legacy: the compat scholar_verifications table exists and is empty (nobody verified)', val('SELECT count(*) FROM scholar_verifications') == '0' and val("SELECT verified FROM guest_users WHERE username = 'legacy_public'") == 'f')
    ok = True
    try: S.close(); ddl(DB, Y['fwd'], single=True); ddl(DB, Y['fwdb']); ddl(DB, Y['f41'], single=True); ddl(DB, Y['f42'], single=True)
    except RuntimeError as e: ok = False; print(e)
    S = Session(DB); sql('ALTER TABLE users DISABLE TRIGGER users_username_rules')
    check('039 / 039b applied twice is fine (idempotent)', ok)
    check('the second run changed nothing', vis == set(col('SELECT username FROM guest_users')) and val("SELECT count(*) FROM pg_indexes WHERE indexname = 'users_guest_visible_idx'") == '1')
    check('the legacy opt-out survives a second run', col("SELECT username FROM users WHERE NOT search_indexable") == ['legacy_optout'])

    # ───────── the views expose an allow-list of columns, never a secret ─────────
    cols = {v: col("SELECT column_name FROM information_schema.columns WHERE table_schema = 'public' AND table_name = '%s' ORDER BY ordinal_position" % v) for v in VIEWS}
    for v, want in VIEWS.items(): check('%s columns' % v, cols[v] == want, cols[v])
    check('no sensitive column in any guest view', not any(c in SENSITIVE for cs in cols.values() for c in cs), [(v, c) for v, cs in cols.items() for c in cs if c in SENSITIVE])
    check('all seven views are security barriers', val("SELECT count(*) FROM pg_class WHERE relname LIKE 'guest\\_%' AND relkind = 'v' AND coalesce(reloptions::text, '') LIKE '%security_barrier=true%'") == '7')
    check('there are exactly seven guest views', val("SELECT count(*) FROM pg_class WHERE relname LIKE 'guest\\_%' AND relkind = 'v'") == '7')

    # ───────── the guest role can read the views and nothing else ─────────
    role = sql("SELECT rolcanlogin, rolsuper, rolcreatedb, rolcreaterole, rolreplication, rolbypassrls FROM pg_roles WHERE rolname = '%s'" % ROLE)
    check('guest_reader exists and cannot log in, is not a superuser and has no special rights', role == [dict(rolcanlogin='f', rolsuper='f', rolcreatedb='f', rolcreaterole='f', rolreplication='f', rolbypassrls='f')], role)
    check('guest_reader is a member of no other role', val("SELECT count(*) FROM pg_auth_members m JOIN pg_roles r ON r.oid = m.member WHERE r.rolname = '%s'" % ROLE) == '0')
    for v in VIEWS: check('guest_reader may read ' + v, not guest_fails('SELECT 1 FROM %s LIMIT 1' % v))
    for t in ['users', 'user_profiles', 'user_account_privacy', 'user_discoverability', 'user_follows', 'user_blocks', 'search_people', 'user_search_settings', 'tags', 'content_tags',
              'scholar_verifications', 'user_reach_stats'] + NEW_TABLES:
        check('guest_reader may NOT read ' + t, guest_fails('SELECT 1 FROM %s LIMIT 1' % t, '42501'))
    check('guest_reader: SELECT * FROM users fails with "permission denied"', guest_fails('SELECT * FROM users', '42501'))
    wr = ["INSERT INTO guest_reel_rank (language, post_id, rank, score) VALUES ('ckb', gen_random_uuid(), 1, 1)", "UPDATE guest_users SET bio = 'x'", "DELETE FROM guest_posts",
        "UPDATE users SET guest_visible = false", "DELETE FROM guest_post_state", "INSERT INTO guest_post_media_rows (post_id, position, kind, url) VALUES (gen_random_uuid(), 0, 'IMAGE', 'x')", 'TRUNCATE guest_post_state']
    check('guest_reader may not write a view or a table (a table: permission denied; a join view: not updatable at all)', all(guest_fails(s_) for s_ in wr) and all(guest_fails(s_, '42501') for s_ in wr if 'guest_users' not in s_ and 'FROM guest_posts' not in s_),
          [s_ for s_ in wr if not guest_fails(s_)])
    check('guest_reader may not create or alter anything', guest_fails('CREATE TABLE guest_probe (x int)') and guest_fails('CREATE VIEW guest_probe AS SELECT * FROM users') and guest_fails('ALTER TABLE users ADD COLUMN x int'))
    grants = sorted((r['table_name'], r['privilege_type']) for r in sql("SELECT table_name, privilege_type FROM information_schema.role_table_grants WHERE grantee = '%s'" % ROLE))
    check('guest_reader holds exactly SELECT on the seven views and no other table privilege', grants == sorted((v, 'SELECT') for v in VIEWS), grants)
    check('no PUBLIC grant on the projection tables or the views', val("SELECT count(*) FROM information_schema.role_table_grants WHERE grantee = 'PUBLIC' AND table_name LIKE 'guest\\_%'") == '0')
    check('guest_reader has no column or function privilege either', val("SELECT count(*) FROM information_schema.role_column_grants WHERE grantee = '%s' AND table_name NOT LIKE 'guest\\_%%'" % ROLE) == '0')

    # ───────── constraints and defaults of the projection ─────────
    a = uid(); sql(insert_sql('users', [base_user(id=a, username='proj_author')]) + insert_sql('user_profiles', [profile_row(a)]))
    def state(**kw):
        row = dict(post_id=uid(), author_id=a, kind='REEL', published_at=now_plus(-5), noindex=False, age_restricted=False)
        row.update(kw); return row
    check('projection: kind only POST or REEL', fails(insert_sql('guest_post_state', [state(kind='STORY')]), '23514'))
    check('projection: noindex must be said (no default, no NULL)', fails(insert_sql('guest_post_state', [dict(post_id=uid(), author_id=a, kind='REEL', age_restricted=False)]), '23502') and fails(insert_sql('guest_post_state', [state(noindex=None)]), '23502'))
    check('projection: age_restricted must be said (no default, no NULL)', fails(insert_sql('guest_post_state', [dict(post_id=uid(), author_id=a, kind='REEL', noindex=False)]), '23502') and fails(insert_sql('guest_post_state', [state(age_restricted=None)]), '23502'))
    check('projection: counts cannot be negative', fails(insert_sql('guest_post_state', [state(like_count=-1)]), '23514') and fails(insert_sql('guest_post_state', [state(comment_count=-1)]), '23514'))
    check('projection: a row is hidden by default (visible defaults to false)', val("SELECT column_default FROM information_schema.columns WHERE table_name = 'guest_post_state' AND column_name = 'visible'") == 'false')
    check('projection: the author must exist (foreign key)', fails(insert_sql('guest_post_state', [state(author_id=uid())]), '23503'))
    p0 = uid(); sql(insert_sql('guest_post_state', [state(post_id=p0, visible=True)]))
    check('rank: language only ckb, ar, kmr, en, all', all(not fails("INSERT INTO guest_reel_rank (language, post_id, rank, score) VALUES ('%s', '%s', 1, 1)" % (l, p0)) for l in ('ckb', 'ar', 'kmr', 'en', 'all'))
          and fails("INSERT INTO guest_reel_rank (language, post_id, rank, score) VALUES ('fr', '%s', 1, 1)" % p0, '23514'))
    check('rank: the post must be projected (foreign key) and rank is not negative', fails("INSERT INTO guest_reel_rank (language, post_id, rank, score) VALUES ('en', gen_random_uuid(), 1, 1)", '23503')
          and fails("INSERT INTO guest_reel_rank (language, post_id, rank, score) VALUES ('en', '%s', -1, 1)" % p0, '23514'))
    check('media rows: the post must be projected, size and position cannot be negative', fails("INSERT INTO guest_post_media_rows (post_id, position, kind, url) VALUES (gen_random_uuid(), 0, 'IMAGE', 'u')", '23503')
          and fails("INSERT INTO guest_post_media_rows (post_id, position, kind, url, width) VALUES ('%s', 0, 'IMAGE', 'u', -1)" % p0, '23514')
          and fails("INSERT INTO guest_post_media_rows (post_id, position, kind, url) VALUES ('%s', -1, 'IMAGE', 'u')" % p0, '23514'))
    sql("DELETE FROM guest_post_state WHERE post_id = '%s'" % p0)
    check('deleting a projected post removes its rank rows (cascade)', val('SELECT count(*) FROM guest_reel_rank') == '0')
    sql("INSERT INTO guest_post_state (post_id, author_id, kind, noindex, age_restricted, visible, published_at) VALUES ('%s', '%s', 'REEL', false, false, true, now())" % (p0, a))
    sql("INSERT INTO guest_post_media_rows (post_id, position, kind, url) VALUES ('%s', 0, 'IMAGE', 'u')" % p0)
    sql("DELETE FROM user_profiles WHERE user_id = '%s'; DELETE FROM users WHERE id = '%s'" % (a, a))
    check('deleting the author removes the projection (cascade): post, media and rank', val('SELECT count(*) FROM guest_post_state') == '0' and val('SELECT count(*) FROM guest_post_media_rows') == '0')

    # ───────── every case from golden.json (the Java and TypeScript rules) against the views ─────────
    gcases = [(c['name'], c['owner'], c['item']) for c in GOLD['visibility']]
    gmeta, gposts, gusers = run_cases(gcases)
    bad = []
    for (name, o, i), (u, p, kind), c in zip(gcases, gmeta, GOLD['visibility']):
        owner_seen = u in gusers
        if owner_seen != c['ownerVisible']: bad.append((name, 'owner', owner_seen, c['ownerVisible']))
        if kind == 'product': continue                       # no products exist (DESIGN F): the owner rules are all that can be compared
        vis = p in gposts
        idx = vis and gposts[p]
        if vis != c['visible']: bad.append((name, 'visible', vis, c['visible']))
        if idx != c['indexable']: bad.append((name, 'indexable', idx, c['indexable']))
    check('golden: all %d visibility cases agree (owner rules on every case, post rules on the %d that are not shop items)' % (len(gcases), sum(1 for c in gcases if c[2]['kind'] != 'product')), not bad, bad[:4])
    check('golden: the cases cover both outcomes', 0 < GOLD['visibilityCounts']['visible'] < len(gcases) and GOLD['visibilityCounts']['indexable'] > 0 and GOLD['visibilityCounts']['ownerVisible'] > 0)
    check('golden: the owner rule is seen as visible for exactly the golden number of cases', sum(1 for u in gmeta if u[0] in gusers) == GOLD['visibilityCounts']['ownerVisible'])

    rnd = random.Random(20261229); rc = []
    for n in range(400):
        o = dict(suspended=rnd.random() < .05, deleted=rnd.random() < .05, isPrivate=rnd.random() < .08, guestVisible=rnd.random() > .08, flagged=rnd.random() < .04, ageGroup=rnd.choice(['adult'] * 12 + ['minor']), searchIndexable=rnd.random() > .2)
        kind = rnd.choice(['reel', 'post'])
        i = dict(kind=kind, status=rnd.choice(['published'] * 12 + ['pending', 'rejected', 'removed', 'draft']), moderation=rnd.choice(['clean'] * 12 + ['nsfw', 'unknown']), audience=rnd.choice(['everyone'] * 8 + ['followers', 'private']),
                 ageRestricted=rnd.random() < .05, publishedAt=rnd.choice([None, -86400, -86400, -1, -1, 0, 1, 3600]), expiresAt=rnd.choice([None, None, None, -5, 0, 5, 86400]), deleted=rnd.random() < .05, noindex=rnd.random() < .2)
        rc.append(('rnd %d' % n, o, i))
    rmeta, rposts, rusers = run_cases(rc)
    bad = []
    for (name, o, i), (u, p, kind) in zip(rc, rmeta):
        want = ref_item(o, i); got = p in rposts
        if got != want or (u in rusers) != ref_owner(o) or (got and rposts[p] != (o['searchIndexable'] and not i['noindex'])): bad.append((name, o, i, got, want))
    check('random: 400 combinations agree with the independent rules', not bad, bad[:2])
    nvis = sum(1 for m in rmeta if m[1] in rposts)
    check('random: both outcomes happen', 40 < nvis < 360, nvis)

    # ───────── usernames: the shape of the sign-up rule, lower case only ─────────
    shapes = [('aso.karim', True), ('abc', True), ('a_b', True), ('a1b', True), ('a' * 30, True), ('a.b.c', True), ('ab', False), ('a' * 31, False), ('ADMIN', False), ('Aso.karima', False), ('asO.karimb', False), ('aso.karimC', False), ('a..b', False), ('.abc', False), ('abc.', False),
              ('_abc', False), ('abc_', False), ('a b', False), ('abc\u0301', False), ('\u0639\u0628\u062f', False), ('abc-d', False), ('abc\n', False), ('a@b', False)]
    shapes = shapes + [(c['input'][3:], c['parsed'] is not None) for c in GOLD['routes'] if c['input'].startswith('/u/') and c['input'].count('/') == 2 and c['input'][3:] not in dict(shapes)]
    sh = [uid() for _ in shapes]
    sql(insert_sql('users', [base_user(id=i, username=u) for i, (u, _) in zip(sh, shapes)]) + insert_sql('user_profiles', [profile_row(i) for i in sh]))
    got = set(col('SELECT id FROM guest_users'))
    check('username shape: %d names, the view agrees with every one of them' % len(shapes), all((i in got) == ok for i, (u, ok) in zip(sh, shapes)), [u for i, (u, ok) in zip(sh, shapes) if (i in got) != ok])
    sql('DELETE FROM user_profiles WHERE user_id IN (%s); DELETE FROM users WHERE id IN (%s)' % (', '.join(lit(i) for i in sh), ', '.join(lit(i) for i in sh)))
    routes = [(c['input'][3:], c['parsed'] is not None) for c in GOLD['routes'] if c['input'].startswith('/u/') and c['input'].count('/') == 2]
    check('username shape: the literal list above agrees with the /u/ examples of golden.json', len(routes) >= 3 and all(dict(shapes).get(u, ok) == ok for u, ok in routes), routes)

    # ───────── the world: explicit cases for every column and every join ─────────
    W = {}
    def mk(name, user_kw=None, profile=True, prof_kw=None, private=None, disc=None, search=None):
        user_kw = dict(user_kw or {}); i = uid(); W[name] = i
        sql(insert_sql('users', [base_user(id=i, username=name, **user_kw)]) + (insert_sql('user_profiles', [profile_row(i, **(prof_kw or {}))]) if profile else '') +
            ("INSERT INTO user_account_privacy (user_id, is_private) VALUES ('%s', %s);" % (i, 'true' if private else 'false') if private is not None else '') +
            ("INSERT INTO user_discoverability (user_id, indexable) VALUES ('%s', %s);" % (i, 'true' if disc else 'false') if disc is not None else ''))
        return i
    mk('aso.karim', prof_kw=dict(display_name='Aso Karim', profile_bio='Bio of Aso', avatar_url='https://cdn.example.test/a.jpg', avatar_thumb_url='https://cdn.example.test/a_t.jpg'), user_kw=dict(fname='Aso', lname='K'), private=False)
    for n in ('fol1', 'fol2', 'fol3'): mk(n)
    mk('followed1'); mk('followed2')
    sql(insert_sql('user_follows', follow_rows([(W['fol1'], W['aso.karim']), (W['fol2'], W['aso.karim']), (W['fol3'], W['aso.karim']), (W['aso.karim'], W['followed1']), (W['aso.karim'], W['followed2'])])))
    mk('bela', private=True); mk('cana', user_kw=dict(age_group='minor')); mk('dara', user_kw=dict(suspended_until=ahead(hour=1))); mk('dara_past', user_kw=dict(suspended_until=Raw("localtimestamp - interval '1 hour'")))
    mk('eso', user_kw=dict(guest_visible=False)); mk('fana', user_kw=dict(search_indexable=False)); mk('hana', user_kw=dict(profile_flagged=True)); mk('ila', user_kw=dict(deleted_at=Raw('localtimestamp')))
    mk('jan', user_kw=dict(is_enabled=False)); mk('kay', user_kw=dict(is_account_non_locked=False)); mk('noprof', profile=False); mk('kaz', disc=False); mk('liv', disc=True)
    mk('gina', prof_kw=dict(display_name='   '), user_kw=dict(fname='Gina', lname='Xu')); mk('blank', prof_kw=dict(display_name=''), user_kw=dict(fname=' ', lname=''))
    mk('trimmed', prof_kw=dict(display_name='  Trim Me  ')); mk('priv_false', private=False)
    ver = lambda n, st: sql("INSERT INTO scholar_verifications (id, user_id, status, claimed_tier, created_at, updated_at) VALUES ('%s', '%s', '%s', 'SCHOLAR', now(), now())" % (uid(), W[n], st))
    mk('v_ok'); mk('v_pending'); mk('v_rejected'); mk('v_both')
    ver('v_ok', 'APPROVED'); ver('v_pending', 'PENDING'); ver('v_rejected', 'REJECTED'); ver('v_both', 'REJECTED'); ver('v_both', 'APPROVED'); ver('aso.karim', 'APPROVED')
    gu = {r['username']: r for r in sql('SELECT * FROM guest_users')}
    check('users: visible ones are exactly the clean public adults', {n for n in W} - set(gu) == {'bela', 'cana', 'dara', 'eso', 'hana', 'ila', 'jan', 'kay', 'noprof'}, sorted(set(W) - set(gu)))
    check('users: a suspension in the past no longer hides', 'dara_past' in gu)
    check('users: display name, bio, avatars, counts for the main profile', {k: gu['aso.karim'][k] for k in ('display_name', 'bio', 'avatar_url', 'avatar_thumb_url', 'followers_count', 'following_count', 'verified')} ==
          dict(display_name='Aso Karim', bio='Bio of Aso', avatar_url='https://cdn.example.test/a.jpg', avatar_thumb_url='https://cdn.example.test/a_t.jpg', followers_count='3', following_count='2', verified='t'), gu['aso.karim'])
    check('users: display name falls back to first + last name, then to the username; blanks are trimmed',
          gu['gina']['display_name'] == 'Gina Xu' and gu['blank']['display_name'] == 'blank' and gu['trimmed']['display_name'] == 'Trim Me' and gu['fol1']['display_name'] == 'F L')
    check('users: bio and avatars are NULL when unset (not another column)', gu['fol1']['bio'] is None and gu['fol1']['avatar_url'] is None and gu['fol1']['avatar_thumb_url'] is None)
    check('users: verified only for APPROVED (pending, rejected and none are not)', [gu[n]['verified'] for n in ('v_ok', 'v_pending', 'v_rejected', 'v_both', 'fol1')] == ['t', 'f', 'f', 't', 'f'])
    check('users: counts are live (no follows -> 0)', gu['fol1']['followers_count'] == '0' and gu['fol1']['following_count'] == '1' and gu['followed1']['followers_count'] == '1')
    check('users: an explicit "not private" row and no row both mean public', 'priv_false' in gu and 'fol1' in gu)
    check('users: search_indexable = owner switch AND the old indexable flag (no row = on)', [gu[n]['search_indexable'] for n in ('fol1', 'fana', 'kaz', 'liv')] == ['t', 'f', 'f', 't'])
    sql("UPDATE users SET search_indexable = false WHERE username = 'liv'")
    check('users: the owner switch alone switches search off', val("SELECT search_indexable FROM guest_users WHERE username = 'liv'") == 'f')
    sql("UPDATE users SET guest_visible = false WHERE username = 'fol1'")
    check('users: guest_visible = false hides on the very next read', val("SELECT count(*) FROM guest_users WHERE username = 'fol1'") == '0')
    sql("UPDATE users SET guest_visible = true WHERE username = 'fol1'")
    check('users: hidden = missing (the same empty answer for a hidden and a never-existing name)', col("SELECT id FROM guest_users WHERE username = 'bela'") == col("SELECT id FROM guest_users WHERE username = 'never_existed'") == [])

    # posts
    def post(author, minutes=10, kind='REEL', **kw):
        row = dict(post_id=uid(), author_id=W[author], kind=kind, caption='c', language='ckb', published_at=now_plus(-60 * minutes), noindex=False, age_restricted=False, visible=True, like_count=7, comment_count=3)
        row.update(kw); sql(insert_sql('guest_post_state', [row])); return row['post_id']
    P = {}
    P['a1'] = post('aso.karim', 10); P['a2'] = post('aso.karim', 20); P['apost'] = post('aso.karim', 30, kind='POST'); P['fana1'] = post('fana', 11)
    P['h_novis'] = post('aso.karim', visible=False); P['h_age'] = post('aso.karim', age_restricted=True); P['h_sched'] = post('aso.karim', published_at=now_plus(3600)); P['h_exp'] = post('aso.karim', expires_at=now_plus(-60))
    P['h_nopub'] = post('aso.karim', published_at=None); P['a_noexp'] = post('aso.karim', 40, expires_at=None); P['a_exp_later'] = post('aso.karim', 41, expires_at=now_plus(3600))
    for n in ('bela', 'cana', 'dara', 'eso', 'hana', 'ila', 'jan', 'kay', 'noprof'): P['o_' + n] = post(n)
    P['noidx'] = post('aso.karim', 50, noindex=True)
    gp = {r['id']: r for r in sql('SELECT * FROM guest_posts')}
    shown = {k for k, v in P.items() if v in gp}
    check('posts: exactly the visible ones of visible owners are shown', shown == {'a1', 'a2', 'apost', 'fana1', 'a_noexp', 'a_exp_later', 'noidx'}, shown)
    check('posts: a hidden owner hides every post of theirs at once, with no change to the projection', not any(P['o_' + n] in gp for n in ('bela', 'cana', 'dara', 'eso', 'hana', 'ila', 'jan', 'kay', 'noprof')))
    check('posts: values come through (kind, caption, language, counts, author)', {k: gp[P['a1']][k] for k in ('kind', 'caption', 'language', 'like_count', 'comment_count', 'author_id')} ==
          dict(kind='REEL', caption='c', language='ckb', like_count='7', comment_count='3', author_id=W['aso.karim']))
    check('posts: indexable = owner switch AND not noindex', [gp[P[k]]['indexable'] for k in ('a1', 'fana1', 'noidx')] == ['t', 'f', 'f'] and gp[P['noidx']]['noindex'] == 't' and gp[P['fana1']]['owner_search_indexable'] == 'f')
    mk('late_author'); sql("UPDATE users SET deleted_at = localtimestamp WHERE username = 'late_author'"); a_late = post('late_author')
    check('posts: a post of an author deleted after projection is hidden', a_late not in {r['id'] for r in sql('SELECT id FROM guest_posts')})
    sql("UPDATE users SET guest_visible = false WHERE username = 'aso.karim'")
    check('posts: switching the owner off hides all their posts on the next read', val("SELECT count(*) FROM guest_posts WHERE author_id = '%s'" % W['aso.karim']) == '0')
    sql("UPDATE users SET guest_visible = true WHERE username = 'aso.karim'")
    check('posts: and switching back shows them again', val("SELECT count(*) FROM guest_posts WHERE author_id = '%s'" % W['aso.karim']) == '6')
    sql("UPDATE guest_post_state SET published_at = now() - interval '1 minute' WHERE post_id = '%s'" % P['h_sched'] + "; UPDATE guest_post_state SET visible = true WHERE post_id = '%s'" % P['h_novis'])
    check('posts: once the schedule has passed, or visible is set, they appear', {P['h_sched'], P['h_novis']} <= {r['id'] for r in sql('SELECT id FROM guest_posts')})

    # media
    def media(p, pos, **kw):
        row = dict(post_id=P[p] if p in P else p, position=pos, kind='IMAGE', url='/media/%s_%d' % (p, pos), width=100, height=200, duration_ms=None); row.update(kw); sql(insert_sql('guest_post_media_rows', [row]))
    media('a1', 1, kind='VIDEO', duration_ms=5000); media('a1', 0, url='/media/first'); media('o_bela', 0); media('h_age', 0); media('h_exp', 0)
    gm = sql('SELECT * FROM guest_post_media ORDER BY post_id, position')
    check('media: files of visible posts only, whatever the position order they were written in', [(r['post_id'], r['position']) for r in gm] == [(P['a1'], '0'), (P['a1'], '1')], gm)
    check('media: columns come through', gm[1]['kind'] == 'VIDEO' and gm[1]['duration_ms'] == '5000' and gm[0]['url'] == '/media/first' and gm[0]['width'] == '100' and gm[0]['height'] == '200' and gm[0]['duration_ms'] is None)
    sql("UPDATE users SET guest_visible = false WHERE username = 'aso.karim'")
    check('media: an owner who switches off takes the files with them', val('SELECT count(*) FROM guest_post_media') == '0')
    sql("UPDATE users SET guest_visible = true WHERE username = 'aso.karim'")

    # tags
    tg = {}
    for n, st in (('ok', 'ACTIVE'), ('pending', 'PENDING_REVIEW'), ('hidden', 'HIDDEN'), ('banned', 'BANNED'), ('restricted', 'RESTRICTED')):
        tg[n] = val("INSERT INTO tags (canonical_key, loose_key, display_name, status) VALUES ('%s', '%s', '%s', '%s') RETURNING id" % (n, n, n.title(), st))
    ctag = lambda p, t, ct, pos=0: sql("INSERT INTO content_tags (content_type, content_id, tag_id, position) VALUES ('%s', '%s', %s, %d)" % (ct, P[p], tg[t], pos))
    ctag('a1', 'ok', 'REEL', 1); ctag('a1', 'pending', 'REEL'); ctag('a1', 'hidden', 'REEL'); ctag('a1', 'banned', 'REEL'); ctag('a1', 'restricted', 'REEL'); ctag('a2', 'ok', 'POST')       # wrong content type for a reel
    ctag('apost', 'ok', 'POST', 0); ctag('o_bela', 'ok', 'REEL'); ctag('h_age', 'ok', 'REEL')
    gt = sql('SELECT * FROM guest_post_tags ORDER BY post_id, position')
    check('tags: only ACTIVE tags, on visible posts, with the matching content type', sorted((str(r['post_id']), str(r['canonical_key'])) for r in gt) == sorted([(P['a1'], 'ok'), (P['apost'], 'ok')]), gt)
    check('tags: columns come through', [dict(display_name=r['display_name'], tag_id=r['tag_id']) for r in gt if r['post_id'] == P['a1']] == [dict(display_name='Ok', tag_id=str(tg['ok']))])

    # rank
    rk = lambda lang, p, rank, score=1.0: sql("INSERT INTO guest_reel_rank (language, post_id, rank, score) VALUES ('%s', '%s', %d, %s)" % (lang, P[p], rank, score))
    rk('ckb', 'o_bela', 0, 99); rk('ckb', 'h_age', 1, 98); rk('ckb', 'a2', 2, 50); rk('ckb', 'a1', 3, 40); rk('ckb', 'apost', 4, 30); rk('ckb', 'fana1', 5, 20); rk('ar', 'a1', 0, 5); rk('all', 'a2', 0, 4)
    r1 = sql("SELECT * FROM guest_reel_rank_v WHERE language = 'ckb' ORDER BY rank")
    check('rank: hidden reels and posts that are not reels are never listed, even with the best rank', [r['post_id'] for r in r1] == [P['a2'], P['a1'], P['fana1']], [r['post_id'] for r in r1])
    check('rank: other languages and the all list', [r['post_id'] for r in sql("SELECT * FROM guest_reel_rank_v WHERE language = 'ar'")] == [P['a1']] and [r['post_id'] for r in sql("SELECT * FROM guest_reel_rank_v WHERE language = 'all'")] == [P['a2']])
    check('rank: columns come through (rank, score, author)', (r1[0]['rank'], r1[0]['score'], r1[0]['author_id']) == ('2', '50', W['aso.karim']))
    sql("UPDATE guest_post_state SET visible = false WHERE post_id = '%s'" % P['a2'])
    check('rank: a reel hidden after the rank job ran is gone from the very next read', P['a2'] not in {r['post_id'] for r in sql("SELECT * FROM guest_reel_rank_v WHERE language = 'ckb'")})
    sql("UPDATE guest_post_state SET visible = true WHERE post_id = '%s'" % P['a2'])

    # people search
    sp = lambda n, **kw: sql(insert_sql('search_people', [dict(user_id=W[n], username=n, display_name=n.title(), handle_key=n, name_strict='Strict ' + n, name_loose='loose ' + n, **kw)]))
    for n in ('aso.karim', 'bela', 'cana', 'eso', 'fol1', 'dara', 'noprof', 'ila'): sp(n)
    sp('fol2', searchable=False); sp('fol3'); sql("INSERT INTO user_search_settings (user_id, hidden_from_search) VALUES ('%s', true)" % W['fol3'])
    sp('followed1'); sql("INSERT INTO user_search_settings (user_id, hidden_from_search) VALUES ('%s', false)" % W['followed1'])
    ps = sql('SELECT * FROM guest_people_search ORDER BY username COLLATE "C"')
    check('people search: searchable, not hidden from search, and a guest-visible account', sorted(str(r['username']) for r in ps) == sorted(['aso.karim', 'fol1', 'followed1']), [r['username'] for r in ps])
    check('people search: columns come through', {k: [r for r in ps if r['username'] == 'aso.karim'][0][k] for k in ('display_name', 'verified', 'followers_count', 'handle_key', 'name_loose')} == dict(display_name='Aso Karim', verified='t', followers_count='3', handle_key='aso.karim', name_loose='loose aso.karim'))
    check('people search: a user who was never indexed is simply absent (no row, no result)', 'liv' not in [r['username'] for r in ps])

    # popular
    st = lambda n, c: sql("INSERT INTO user_reach_stats (user_id, followers_count) VALUES ('%s', %d)" % (W[n], c))
    st('aso.karim', 500); st('fol1', 900); st('bela', 10000); st('cana', 5000); st('dara', 4000); st('eso', 3000); st('hana', 2000); st('fol2', 100)
    # 041b: every guest-visible account is listed; the reach score only orders them (0 when there is no stats row), then the live follower count, then the id
    # 042: except people hidden from search (user_search_settings.hidden_from_search) or marked not searchable (search_people.searchable = false)
    gu = set(col('SELECT username FROM guest_users'))
    hidden_pop = {'fol2', 'fol3'} & gu                       # fol2: searchable = false; fol3: hidden_from_search = true
    assert hidden_pop == {'fol2', 'fol3'}, hidden_pop
    expect = gu - hidden_pop
    ORDER = 'ORDER BY rank_followers::bigint DESC, followers_count::bigint DESC, id DESC'
    pu = sql('SELECT * FROM guest_popular_users ' + ORDER)
    names = [r['username'] for r in pu]
    check('popular: exactly the guest-visible accounts that are searchable, with or without a stats row', set(names) == expect and len(names) == len(expect), sorted(set(names) ^ expect))
    check('popular: a person hidden from search (fol3) or not searchable (fol2) stays out even with a stats row', not ({'fol2', 'fol3'} & set(names)))
    check('popular: an explicit hidden_from_search = false (followed1) and a person with no search_people row still appear', 'followed1' in names and any(n in names for n in expect - {'aso.karim', 'fol1', 'followed1'}), names)
    check('popular: a private (bela), a minor (cana), a suspended (dara), a switched-off (eso) and a flagged (hana) account stay out even though they have stats rows', not ({'bela', 'cana', 'dara', 'eso', 'hana'} & set(names)))
    check('popular: accounts with stats come first, ordered by the stats (order unchanged)', names[:2] == ['fol1', 'aso.karim'], names[:5])
    check('popular: the reach score is 0 when there is no stats row', all(r['rank_followers'] == '0' for r in pu[2:]) and all(int(r['rank_followers']) > 0 for r in pu[:2]))
    check('popular: the shown count is the live one, not the stats one', {r['username']: r['followers_count'] for r in pu if r['username'] in ('fol1', 'aso.karim')} == {'fol1': '0', 'aso.karim': '3'})
    rest = [int(r['followers_count']) for r in pu[2:]]
    check('popular: after the stats accounts the live follower count orders the rest', rest == sorted(rest, reverse=True))
    sql("DELETE FROM user_reach_stats WHERE user_id = '%s'" % W['aso.karim'])
    n2 = col('SELECT username FROM guest_popular_users ' + ORDER)
    check('popular: an account with NO reach row but followers appears, ahead of the ones with no followers', n2.index('aso.karim') == 1, n2[:4])
    sql('DELETE FROM user_reach_stats')
    n3 = col('SELECT username FROM guest_popular_users ' + ORDER)
    check('popular: with no stats rows at all the list is still every visible searchable account (fresh install), follower-richest first', set(n3) == expect and n3[0] == 'aso.karim', n3[:3])
    sql("UPDATE search_people SET searchable = true WHERE user_id = '%s'" % W['fol2'])
    sql("UPDATE user_search_settings SET hidden_from_search = false WHERE user_id = '%s'" % W['fol3'])
    check('popular: the moment they are searchable again they are listed again', {'fol2', 'fol3'} <= set(col('SELECT username FROM guest_popular_users')))
    sql("UPDATE search_people SET searchable = false WHERE user_id = '%s'" % W['fol2'])
    sql("UPDATE user_search_settings SET hidden_from_search = true WHERE user_id = '%s'" % W['fol3'])

    # ───────── the guest role reads the very same rows ─────────
    check('as guest_reader the views return what the owner sees', sorted(r['username'] for r in guest_sql('SELECT username FROM guest_users')) == sorted(col('SELECT username FROM guest_users'))
          and sorted(r['id'] for r in guest_sql('SELECT id FROM guest_posts')) == sorted(col('SELECT id FROM guest_posts')))

    # ───────── the owner's switches and the notice (statements of GuestSettingsQueries.java) ─────────
    me = W['fol1']
    check('S1 reads both switches', q('S1', me=me) == [dict(guest_visible='t', search_indexable='t')])
    check('S1 and S2 and S3 and S4 know nothing about a deleted account', q('S1', me=W['ila']) == [] and q('S3', me=W['ila']) == [] and q('S4', me=W['ila']) == [])
    r = q('S2', me=me, guest_visible=False, search_indexable=None)
    check('S2 never touches another account', col('SELECT username FROM users WHERE NOT guest_visible ORDER BY username COLLATE "C"') == ['eso', 'fol1'])
    check('S2 returns its columns in the order the Java code reads them (before, before, after, after)', list((r or [{}])[0].keys()) == ['was_guest_visible', 'was_search_indexable', 'guest_visible', 'search_indexable'], r)
    check('S1, S3 and S4 return their columns in the order the Java code reads them', list((q('S1', me=me) or [{}])[0].keys()) == ['guest_visible', 'search_indexable'] and list((q('S4', me=me) or [{}])[0].keys()) == ['needed'])
    check('S2 changes only the field that is given (null = unchanged) and returns before and after', r == [dict(was_guest_visible='t', was_search_indexable='t', guest_visible='f', search_indexable='t')], r)
    check('S1 reads each switch in its own column', q('S1', me=me) == [dict(guest_visible='f', search_indexable='t')])
    r = q('S2', me=me, guest_visible=None, search_indexable=False)
    check('S2 a second partial update keeps the first', r == [dict(was_guest_visible='f', was_search_indexable='t', guest_visible='f', search_indexable='f')], r)
    check('S2 with both null changes nothing', q('S2', me=me, guest_visible=None, search_indexable=None) == [dict(was_guest_visible='f', was_search_indexable='f', guest_visible='f', search_indexable='f')])
    q('S2', me=me, guest_visible=True, search_indexable=True)
    check('S2 on an unknown or deleted account returns no row and writes nothing', q('S2', me=uid(), guest_visible=False, search_indexable=False) == [] and q('S2', me=W['ila'], guest_visible=False, search_indexable=None) == []
          and val("SELECT guest_visible FROM users WHERE username = 'ila'") == 't')
    check('S4: needed for a public adult who has not closed the card', q('S4', me=me) == [dict(needed='t')])
    check('S4: not needed for a private account, a minor, someone switched off, or an unknown id',
          q('S4', me=W['bela']) == [dict(needed='f')] and q('S4', me=W['cana']) == [dict(needed='f')] and q('S4', me=W['eso']) == [dict(needed='f')] and q('S4', me=uid()) == [])
    first = q('S3', me=me)
    time.sleep(0.05)
    second = q('S3', me=me)
    check('S3 sets guest_notice_seen_at once; asking again keeps the first time (idempotent)', len(first) == 1 and first[0]['guest_notice_seen_at'] is not None and first == second)
    check('S4: after the acknowledgement the card is not needed', q('S4', me=me) == [dict(needed='f')])
    check('S3 on an unknown account changes nothing', q('S3', me=uid()) == [])

    # ───────── the indexes ─────────
    idx = {r['indexname']: r['indexdef'] for r in sql("SELECT indexname, indexdef FROM pg_indexes WHERE indexname IN ('users_guest_visible_idx', 'guest_post_state_author_idx', 'guest_post_state_reels_idx', 'guest_reel_rank_page_idx')")}
    check('039b builds its index CONCURRENTLY (the YAML says runInTransaction: false and the SQL says CONCURRENTLY)', 'CREATE INDEX CONCURRENTLY IF NOT EXISTS users_guest_visible_idx' in Y['fwdb']
          and re.search(r'id: 039b-guest-indexes\n\s+author: nibras\n\s+runInTransaction: false', read(CH + 'changes/039-guest-mode.yaml')) is not None)
    check('indexes exist, are valid, and the partial ones keep their predicate',
          set(idx) == {'users_guest_visible_idx', 'guest_post_state_author_idx', 'guest_post_state_reels_idx', 'guest_reel_rank_page_idx'} and val('SELECT count(*) FROM pg_index WHERE NOT indisvalid') == '0'
          and "guest_visible = true" in idx['users_guest_visible_idx'] and "age_group = 'adult'" in idx['users_guest_visible_idx'] and 'WHERE visible' in idx['guest_post_state_author_idx'] and "kind = 'REEL'" in idx['guest_post_state_reels_idx'], idx)

    # ───────── rollback, then forward again ─────────
    doc = os.path.join(ROOT, 'docs/guest/rollback_039.sql')
    if os.path.exists(doc):
        norm = lambda t: re.sub(r'\s+;', ';', re.sub(r'\s+', ' ', strip_comments(t))).strip().rstrip(';').strip()
        check('docs/guest/rollback_039.sql is exactly the 039b rollback followed by the 039 rollback of the change sets', norm(open(doc, encoding='utf-8').read()) == norm(Y0['backb'] + ';\n' + Y0['back']))
    users_before = sql('SELECT id, username, fname, email, age_group FROM users ORDER BY id'); cols_before = table_columns()
    names_before = set(col('SELECT username FROM guest_users'))
    S.close(); ddl(DB, Y['b42'], single=True); S = Session(DB)
    check('rollback of 042 restores the 041b view: people hidden from search are listed again', {'fol2', 'fol3'} <= set(col('SELECT username FROM guest_popular_users')))
    S.close(); ddl(DB, Y['b41'], single=True); S = Session(DB)
    check('rollback of 041b restores the 039 view: with no reach rows nobody is listed again', val('SELECT count(*) FROM guest_popular_users') == '0')
    S.close(); ddl(DB, Y['backb']); S = Session(DB)
    check('rollback of 039b alone drops the index (before the 039 rollback drops the columns it is built on)', val("SELECT count(*) FROM pg_indexes WHERE indexname = 'users_guest_visible_idx'") == '0')
    S.close(); ddl(DB, Y['back'], single=True); S = Session(DB)
    leftovers = col("SELECT relname FROM pg_class WHERE relname LIKE 'guest\\_%' AND relkind IN ('v', 'r')")
    check('rollback removes every guest view and table', leftovers == [], leftovers)
    check('rollback removes the four columns and leaves every old column as it was', (lambda c: c['users'] == pre_cols['users'] and all(c[t] == pre_cols[t] for t in pre_cols))(table_columns()), table_columns()['users'])
    check('rollback removes the 039b index and keeps the users', val("SELECT count(*) FROM pg_indexes WHERE indexname = 'users_guest_visible_idx'") == '0' and sql('SELECT id, username, fname, email, age_group FROM users ORDER BY id') == users_before)
    check('rollback keeps scholar_verifications (the app reads it)', val("SELECT to_regclass('scholar_verifications') IS NOT NULL") == 't')
    if not ROLE_EXISTED:
        check('rollback drops the role when nothing uses it', not role_exists())
    else:
        check('rollback leaves a role that existed before this run in place, without any grant here', role_exists() and val("SELECT count(*) FROM information_schema.role_table_grants WHERE grantee = '%s' AND table_schema = 'public'" % ROLE) == '0')
    ok = True
    try: S.close(); ddl(DB, Y['backb']); ddl(DB, Y['back'], single=True)
    except RuntimeError as e: ok = False; print(e)
    S = Session(DB)
    check('rollback twice is fine', ok)
    S.close(); apply_fwd(DB); S = Session(DB)
    check('forward again: the same view columns', {v: col("SELECT column_name FROM information_schema.columns WHERE table_name = '%s' ORDER BY ordinal_position" % v) for v in VIEWS} == VIEWS)
    check('forward again: the old accounts are visible again, and so are the two that only the lost switches had hidden; the switches are back to their defaults',
          set(col('SELECT username FROM guest_users')) == names_before | {'eso', 'hana'} and val('SELECT count(*) FROM users WHERE NOT guest_visible OR profile_flagged') == '0' and val('SELECT count(*) FROM guest_posts') == '0')
    check('forward again: the role can read the views again and nothing else', not guest_fails('SELECT 1 FROM guest_users') and guest_fails('SELECT 1 FROM users', '42501'))
    S.close(); S = None


MEMBER_ROLE = 'nibras_guest_test_member_%d' % PID


def stale_role_checks(db):
    """(1) A guest_reader that already holds a grant on a base table (an earlier hand-made setup): the migration must take it away.
    (2) A schema that PUBLIC may not use: the migration's own USAGE grant is what lets the views be read.
    (3) A rollback while a login role is a member of guest_reader: the role must stay."""
    global S
    assert MEMBER_ROLE.startswith('nibras_guest_test_member_')
    tool('psql', '-X', '-q', '-d', 'postgres', '-c', "DO $$ BEGIN IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = '%s') THEN CREATE ROLE %s NOLOGIN; END IF; END $$" % (ROLE, ROLE))
    ddl(db, 'GRANT SELECT ON users, user_profiles TO %s; GRANT INSERT ON user_follows TO %s; REVOKE USAGE ON SCHEMA public FROM PUBLIC' % (ROLE, ROLE))
    apply_fwd(db)
    S = Session(db)
    try:
        check('stale grants: guest_reader can no longer read users or user_profiles', guest_fails('SELECT 1 FROM users', '42501') and guest_fails('SELECT 1 FROM user_profiles', '42501'))
        check('stale grants: guest_reader can no longer write user_follows', guest_fails("INSERT INTO user_follows (created_at, followed_at, updated_at, follower_id, following_id) VALUES (now(), now(), now(), gen_random_uuid(), gen_random_uuid())", '42501'))
        check('locked-down schema: the views are readable because the migration grants USAGE itself', not guest_fails('SELECT 1 FROM guest_users') and not guest_fails('SELECT 1 FROM guest_posts'))
        tool('psql', '-X', '-q', '-d', 'postgres', '-c', 'CREATE ROLE %s NOLOGIN IN ROLE %s' % (MEMBER_ROLE, ROLE))
        S.close(); S = None
        apply_back(db)
        S = Session(db)
        check('rollback keeps guest_reader while a login is a member of it (the login would lose its rights)', role_exists() and val("SELECT count(*) FROM pg_auth_members m JOIN pg_roles r ON r.oid = m.roleid WHERE r.rolname = '%s'" % ROLE) == '1')
    finally:
        if S is not None: S.close(); S = None
        tool('psql', '-X', '-q', '-d', 'postgres', '-c', 'DROP ROLE IF EXISTS %s' % MEMBER_ROLE, check=False)


def run_scenarios():
    createdb(DB, TPL)
    try: checks()
    finally:
        global S
        if S is not None: S.close(); S = None
        dropdb(DB); drop_role_if_ours()
    sdb = BASE_NAME + '_s'
    createdb(sdb, TPL)
    try: stale_role_checks(sdb)
    finally:
        dropdb(sdb); drop_role_if_ours()


# ───────────────────────────────── deliberate breaks ─────────────────────────────────────────────────────────────────
# (name, target, old, new). target: fwd | back | fwdb | backb (the YAML SQL) or S1..S4 (GuestSettingsQueries.java). `old` must occur exactly once (whitespace-insensitive).
M = []


def mu(name, target, old, new): M.append((name, target, old, new))


# ── guest_users: every condition removed or turned around, every join and column ──
mu('U01 users: is_enabled dropped', 'fwd', 'WHERE u.is_enabled = true AND u.is_account_non_locked = true', 'WHERE u.is_account_non_locked = true')
mu('U02 users: is_account_non_locked dropped', 'fwd', 'AND u.is_account_non_locked = true AND u.deleted_at IS NULL', 'AND u.deleted_at IS NULL')
mu('U03 users: deleted_at dropped', 'fwd', 'AND u.deleted_at IS NULL AND (u.suspended_until', 'AND (u.suspended_until')
mu('U04 users: suspension dropped', 'fwd', '(u.suspended_until IS NULL OR u.suspended_until <= localtimestamp)', 'true')
mu('U05 users: suspension <= becomes >=', 'fwd', 'u.suspended_until <= localtimestamp', 'u.suspended_until >= localtimestamp')
mu('U06 users: suspension OR becomes AND', 'fwd', '(u.suspended_until IS NULL OR u.suspended_until <= localtimestamp)', '(u.suspended_until IS NULL AND u.suspended_until <= localtimestamp)')
mu('U07 users: a NULL suspended_until counts as suspended', 'fwd', '(u.suspended_until IS NULL OR u.suspended_until <= localtimestamp)', 'u.suspended_until <= localtimestamp')
mu('U08 users: private dropped', 'fwd', 'AND COALESCE(pr.is_private, false) = false', '')
mu('U09 users: no privacy row counts as private', 'fwd', 'COALESCE(pr.is_private, false) = false', 'COALESCE(pr.is_private, true) = false')
mu('U10 users: private inverted', 'fwd', 'COALESCE(pr.is_private, false) = false', 'COALESCE(pr.is_private, false) = true')
mu('U11 users: guest_visible dropped', 'fwd', 'AND u.guest_visible = true AND u.profile_flagged = false', 'AND u.profile_flagged = false')
mu('U12 users: guest_visible inverted', 'fwd', 'u.guest_visible = true AND', 'u.guest_visible = false AND')
mu('U13 users: profile_flagged dropped', 'fwd', 'u.profile_flagged = false AND u.age_group', 'u.age_group')
mu('U14 users: profile_flagged inverted', 'fwd', 'u.profile_flagged = false AND', 'u.profile_flagged = true AND')
mu('U15 users: age_group dropped', 'fwd', "AND u.age_group = 'adult'\n AND u.username", 'AND u.username')
mu('U16 users: age_group = minor', 'fwd', "u.age_group = 'adult'", "u.age_group = 'minor'")
mu('U17 users: username shape dropped', 'fwd', "AND u.username ~ '^[a-z0-9][a-z0-9._]{1,28}[a-z0-9]$' AND u.username !~ '[.][.]'", '')
mu('U18 users: double dot allowed', 'fwd', "AND u.username !~ '[.][.]'", '')
mu('U19 users: length 31 allowed', 'fwd', '{1,28}', '{1,29}')
mu('U20 users: length 2 allowed', 'fwd', '{1,28}', '{0,28}')
mu('U21 users: length 3 refused', 'fwd', '{1,28}', '{2,28}')
mu('U22 users: leading dot or underscore allowed', 'fwd', "'^[a-z0-9][a-z0-9._]", "'^[a-z0-9._][a-z0-9._]")
mu('U23 users: trailing dot or underscore allowed', 'fwd', "{1,28}[a-z0-9]$'", "{1,28}[a-z0-9._]$'")
mu('U24 users: upper case allowed at the start', 'fwd', "'^[a-z0-9][a-z0-9._]", "'^[a-zA-Z0-9][a-z0-9._]")
mu('U25 users: underscore refused inside', 'fwd', '[a-z0-9._]{1,28}', '[a-z0-9.]{1,28}')
mu('U26 users: dot refused inside', 'fwd', '[a-z0-9._]{1,28}', '[a-z0-9_]{1,28}')
mu('U27 users: start anchor dropped', 'fwd', "'^[a-z0-9][a-z0-9._]", "'[a-z0-9][a-z0-9._]")
mu('U28 users: end anchor dropped', 'fwd', "[a-z0-9]$' AND u.username", "[a-z0-9]' AND u.username")
mu('U29 users: every dot refused', 'fwd', "!~ '[.][.]'", "!~ '[.]'")
mu('U30 users: LEFT JOIN user_profiles', 'fwd', 'JOIN user_profiles p ON p.user_id = u.id', 'LEFT JOIN user_profiles p ON p.user_id = u.id')
mu('U31 users: INNER JOIN user_account_privacy', 'fwd', 'LEFT JOIN user_account_privacy pr', 'JOIN user_account_privacy pr')
mu('U32 users: INNER JOIN user_discoverability', 'fwd', 'LEFT JOIN user_discoverability d', 'JOIN user_discoverability d')
mu('U33 users: indexable ignores the old flag', 'fwd', '(u.search_indexable AND COALESCE(d.indexable, true)) AS', 'u.search_indexable AS')
mu('U34 users: indexable ignores the new switch', 'fwd', '(u.search_indexable AND COALESCE(d.indexable, true)) AS', 'COALESCE(d.indexable, true) AS')
mu('U35 users: no discoverability row counts as off', 'fwd', 'COALESCE(d.indexable, true)', 'COALESCE(d.indexable, false)')
mu('U36 users: indexable OR instead of AND', 'fwd', '(u.search_indexable AND COALESCE(d.indexable, true))', '(u.search_indexable OR COALESCE(d.indexable, true))')
mu('U37 users: verified = anything but REJECTED', 'fwd', "v.status = 'APPROVED'", "v.status <> 'REJECTED'")
mu('U38 users: verified includes PENDING', 'fwd', "v.status = 'APPROVED'", "v.status IN ('APPROVED', 'PENDING')")
mu('U39 users: verified ignores status', 'fwd', "v.user_id = u.id AND v.status = 'APPROVED'", 'v.user_id = u.id')
mu('U40 users: verified is true if anyone is approved', 'fwd', "v.user_id = u.id AND v.status = 'APPROVED'", "v.status = 'APPROVED'")
mu('U41 users: verified inverted', 'fwd', 'EXISTS (SELECT 1 FROM scholar_verifications', 'NOT EXISTS (SELECT 1 FROM scholar_verifications')
mu('U42 users: followers counts who I follow', 'fwd', 'WHERE f.following_id = u.id) AS followers_count', 'WHERE f.follower_id = u.id) AS followers_count')
mu('U43 users: following counts my followers', 'fwd', 'WHERE f.follower_id = u.id) AS following_count', 'WHERE f.following_id = u.id) AS following_count')
mu('U44 users: blank display name not skipped', 'fwd', "COALESCE(NULLIF(btrim(p.display_name), ''), NULLIF", 'COALESCE(p.display_name, NULLIF')
mu('U45 users: no username fallback for the display name', 'fwd', "NULLIF(btrim(u.fname || ' ' || u.lname), ''), u.username)", "NULLIF(btrim(u.fname || ' ' || u.lname), ''))")
mu('U46 users: blank first/last name not skipped', 'fwd', "NULLIF(btrim(u.fname || ' ' || u.lname), '')", "btrim(u.fname || ' ' || u.lname)")
mu('U47 users: display name not trimmed', 'fwd', "NULLIF(btrim(p.display_name), '')", "NULLIF(p.display_name, '')")
mu('U48 users: bio from another column', 'fwd', 'p.profile_bio AS bio', 'p.self_describer AS bio')
mu('U49 users: avatar and thumbnail swapped', 'fwd', 'p.avatar_url,\n p.avatar_thumb_url,', 'p.avatar_thumb_url,\n p.avatar_url,')
mu('U50 users: username column replaced', 'fwd', 'u.username,\n COALESCE(NULLIF(btrim(p.display_name)', 'u.fname AS username,\n COALESCE(NULLIF(btrim(p.display_name)')

# ── guest_posts ──
mu('P01 posts: visible dropped', 'fwd', 'WHERE s.visible = true AND s.age_restricted = false', 'WHERE s.age_restricted = false')
mu('P02 posts: visible inverted', 'fwd', 's.visible = true', 's.visible = false')
mu('P03 posts: age_restricted dropped', 'fwd', "AND s.age_restricted = false AND s.kind IN ('POST', 'REEL')", "AND s.kind IN ('POST', 'REEL')")
mu('P04 posts: age_restricted inverted', 'fwd', 's.age_restricted = false AND', 's.age_restricted = true AND')
mu('P05 posts: published <= becomes <', 'fwd', 's.published_at <= now()', 's.published_at < now()')
mu('P06 posts: published <= becomes >=', 'fwd', 's.published_at <= now()', 's.published_at >= now()')
mu('P07 posts: publish time not required', 'fwd', 'AND s.published_at <= now() AND (s.expires_at', 'AND (s.expires_at')
mu('P08 posts: any non-NULL publish time', 'fwd', 's.published_at <= now()', 's.published_at IS NOT NULL')
mu('P09 posts: expiry > becomes >=', 'fwd', 's.expires_at > now()', 's.expires_at >= now()')
mu('P10 posts: a NULL expiry hides', 'fwd', '(s.expires_at IS NULL OR s.expires_at > now())', 's.expires_at > now()')
mu('P11 posts: expiry dropped', 'fwd', "AND s.published_at <= now() AND (s.expires_at IS NULL OR s.expires_at > now())", 'AND s.published_at <= now()')
mu('P12 posts: expiry OR becomes AND', 'fwd', 's.expires_at IS NULL OR s.expires_at > now()', 's.expires_at IS NULL AND s.expires_at > now()')
mu('P13 posts: expiry inverted', 'fwd', 's.expires_at > now()', 's.expires_at < now()')
mu('P14 posts: LEFT JOIN guest_users', 'fwd', 'FROM guest_post_state s JOIN guest_users u ON u.id = s.author_id', 'FROM guest_post_state s LEFT JOIN guest_users u ON u.id = s.author_id')
mu('P15 posts: join on nothing', 'fwd', 'JOIN guest_users u ON u.id = s.author_id', 'JOIN guest_users u ON true')
mu('P16 posts: indexable ignores noindex', 'fwd', '(u.search_indexable AND s.noindex = false) AS indexable', 'u.search_indexable AS indexable')
mu('P17 posts: indexable ignores the owner switch', 'fwd', '(u.search_indexable AND s.noindex = false) AS indexable', '(s.noindex = false) AS indexable')
mu('P18 posts: indexable OR instead of AND', 'fwd', '(u.search_indexable AND s.noindex = false)', '(u.search_indexable OR s.noindex = false)')
mu('P19 posts: indexable inverted noindex', 'fwd', 's.noindex = false) AS indexable', 's.noindex = true) AS indexable')
mu('P20 posts: owner switch constant', 'fwd', 'u.search_indexable AS owner_search_indexable', 'true AS owner_search_indexable')
mu('P21 posts: noindex constant', 'fwd', 's.noindex, u.search_indexable AS owner', 'false AS noindex, u.search_indexable AS owner')
mu('P22 posts: counts swapped', 'fwd', 's.like_count, s.comment_count', 's.comment_count, s.like_count')
mu('P23 posts: id is the author', 'fwd', 's.post_id AS id, s.author_id', 's.author_id AS id, s.author_id')
mu('P24 posts: caption blanked', 'fwd', 's.kind, s.caption, s.language', 's.kind, NULL::text AS caption, s.language')

# ── media, tags, rank, people, popular ──
mu('M01 media: LEFT JOIN guest_posts', 'fwd', 'FROM guest_post_media_rows m JOIN guest_posts p', 'FROM guest_post_media_rows m LEFT JOIN guest_posts p')
mu('M02 media: join on nothing', 'fwd', 'JOIN guest_posts p ON p.id = m.post_id', 'JOIN guest_posts p ON true')
mu('M03 media: width and height swapped', 'fwd', 'm.url, m.width, m.height,', 'm.url, m.height, m.width,')
mu('M04 media: position and kind swapped', 'fwd', 'SELECT m.post_id, m.position, m.kind, m.url', 'SELECT m.post_id, m.kind AS position, m.position AS kind, m.url')
mu('T01 tags: any status', 'fwd', "JOIN tags t ON t.id = ct.tag_id AND t.status = 'ACTIVE'", 'JOIN tags t ON t.id = ct.tag_id')
mu('T02 tags: all but BANNED', 'fwd', "t.status = 'ACTIVE'", "t.status <> 'BANNED'")
mu('T03 tags: RESTRICTED too', 'fwd', "t.status = 'ACTIVE'", "t.status IN ('ACTIVE', 'RESTRICTED')")
mu('T04 tags: content type ignored', 'fwd', 'AND p.kind = ct.content_type', '')
mu('T05 tags: LEFT JOIN guest_posts', 'fwd', 'JOIN guest_posts p ON p.id = ct.content_id', 'LEFT JOIN guest_posts p ON p.id = ct.content_id')
mu('T06 tags: post not matched by id', 'fwd', 'JOIN guest_posts p ON p.id = ct.content_id AND p.kind = ct.content_type', 'JOIN guest_posts p ON p.kind = ct.content_type')
mu('T07 tags: LEFT JOIN tags', 'fwd', "JOIN tags t ON t.id = ct.tag_id AND t.status = 'ACTIVE'", "LEFT JOIN tags t ON t.id = ct.tag_id AND t.status = 'ACTIVE'")
mu('T08 tags: tag id is the tag key', 'fwd', 't.id AS tag_id, t.canonical_key', 't.topic_id AS tag_id, t.canonical_key')
mu('R01 rank: kind not required', 'fwd', "ON p.id = r.post_id AND p.kind = 'REEL'", 'ON p.id = r.post_id')
mu('R02 rank: POST instead of REEL', 'fwd', "p.kind = 'REEL'", "p.kind = 'POST'")
mu('R03 rank: LEFT JOIN guest_posts', 'fwd', 'FROM guest_reel_rank r JOIN guest_posts p', 'FROM guest_reel_rank r LEFT JOIN guest_posts p')
mu('R04 rank: rank and score swapped', 'fwd', 'SELECT r.language, r.rank, r.score, r.post_id', 'SELECT r.language, r.score AS rank, r.rank AS score, r.post_id')
mu('R05 rank: join on nothing', 'fwd', "ON p.id = r.post_id AND p.kind = 'REEL'", "ON p.kind = 'REEL'")
mu('S01 search: searchable dropped', 'fwd', 'WHERE sp.searchable = true AND COALESCE', 'WHERE COALESCE')
mu('S02 search: searchable inverted', 'fwd', 'sp.searchable = true', 'sp.searchable = false')
mu('S03 search: hidden_from_search dropped', 'fwd', 'AND COALESCE(ss.hidden_from_search, false) = false', '')
mu('S04 search: no settings row counts as hidden', 'fwd', 'COALESCE(ss.hidden_from_search, false)', 'COALESCE(ss.hidden_from_search, true)')
mu('S05 search: hidden_from_search inverted', 'fwd', 'COALESCE(ss.hidden_from_search, false) = false', 'COALESCE(ss.hidden_from_search, false) = true')
mu('S06 search: INNER JOIN user_search_settings', 'fwd', 'LEFT JOIN user_search_settings ss', 'JOIN user_search_settings ss')
mu('S07 search: LEFT JOIN guest_users', 'fwd', 'JOIN guest_users u ON u.id = sp.user_id', 'LEFT JOIN guest_users u ON u.id = sp.user_id')
mu('S08 search: join on nothing', 'fwd', 'JOIN guest_users u ON u.id = sp.user_id', 'JOIN guest_users u ON true')
mu('S09 search: handle and name keys swapped', 'fwd', 'sp.handle_key, sp.name_strict, sp.name_loose', 'sp.name_loose AS handle_key, sp.name_strict, sp.handle_key AS name_loose')
mu('O01 popular: INNER JOIN user_reach_stats again (empty on a fresh install)', 'f42', 'FROM guest_users u LEFT JOIN user_reach_stats st', 'FROM guest_users u JOIN user_reach_stats st')
mu('O02 popular: rank is the live count', 'f42', 'COALESCE(st.followers_count, 0) AS rank_followers', 'u.followers_count AS rank_followers')
mu('O03 popular: the shown count is the stats one', 'f42', 'u.verified, u.followers_count,', 'u.verified, COALESCE(st.followers_count, 0) AS followers_count,')
mu('O04 popular: join on nothing', 'f42', 'LEFT JOIN user_reach_stats st ON st.user_id = u.id', 'LEFT JOIN user_reach_stats st ON true')
mu('O05 popular: missing stats row counts as huge', 'f42', 'COALESCE(st.followers_count, 0)', 'COALESCE(st.followers_count, 1000000)')
mu('O06 popular: not restricted to guest_users', 'f42', 'FROM guest_users u LEFT JOIN', 'FROM users u LEFT JOIN')
mu('O07 popular: hidden_from_search dropped', 'f42', 'WHERE COALESCE(ss.hidden_from_search, false) = false AND', 'WHERE')
mu('O08 popular: searchable dropped', 'f42', 'AND COALESCE(sp.searchable, true) = true', '')
mu('O09 popular: hidden_from_search inverted', 'f42', 'COALESCE(ss.hidden_from_search, false) = false', 'COALESCE(ss.hidden_from_search, false) = true')
mu('O10 popular: a missing settings row counts as hidden', 'f42', 'COALESCE(ss.hidden_from_search, false)', 'COALESCE(ss.hidden_from_search, true)')
mu('O11 popular: a missing search_people row counts as not searchable', 'f42', 'COALESCE(sp.searchable, true)', 'COALESCE(sp.searchable, false)')
mu('O12 popular: searchable inverted', 'f42', 'COALESCE(sp.searchable, true) = true', 'COALESCE(sp.searchable, true) = false')

# ── views must stay security barriers ──
for v in ('guest_users', 'guest_posts', 'guest_post_media', 'guest_post_tags', 'guest_reel_rank_v', 'guest_people_search', 'guest_popular_users'):
    mu('B01 %s without security_barrier' % v, 'fwd', 'CREATE OR REPLACE VIEW %s WITH (security_barrier = true) AS' % v, 'CREATE OR REPLACE VIEW %s AS' % v)

# ── the role ──
ALL = 'guest_users, guest_posts, guest_post_media, guest_post_tags, guest_reel_rank_v, guest_people_search, guest_popular_users'
for v in ALL.split(', '):
    mu('G01 role cannot read %s' % v, 'fwd', 'GRANT SELECT ON ' + ALL + ' TO guest_reader;', 'GRANT SELECT ON ' + ', '.join(x for x in ALL.split(', ') if x != v) + ' TO guest_reader;')
for t in ('users', 'user_profiles', 'guest_post_state', 'search_people', 'scholar_verifications', 'guest_reel_rank'):
    mu('G02 role also reads %s' % t, 'fwd', 'GRANT SELECT ON ' + ALL + ' TO guest_reader;', 'GRANT SELECT ON ' + ALL + ', ' + t + ' TO guest_reader;')
mu('G03 role gets ALL on the views', 'fwd', 'GRANT SELECT ON ' + ALL, 'GRANT ALL ON ' + ALL)
mu('G04 role gets INSERT on the views', 'fwd', 'GRANT SELECT ON ' + ALL + ' TO guest_reader;', 'GRANT SELECT, INSERT ON ' + ALL + ' TO guest_reader;')
mu('G05 no SELECT grant at all', 'fwd', 'GRANT SELECT ON ' + ALL + ' TO guest_reader;', '')
mu('G06 stale grants are not revoked', 'fwd', 'REVOKE ALL ON ALL TABLES IN SCHEMA public FROM guest_reader;\n GRANT USAGE', 'GRANT USAGE')
mu('G07 no schema USAGE grant', 'fwd', 'GRANT USAGE ON SCHEMA public TO guest_reader;', '')
mu('G08 role can log in', 'fwd', 'CREATE ROLE guest_reader NOLOGIN;', 'CREATE ROLE guest_reader LOGIN;')
mu('G09 role is a superuser', 'fwd', 'CREATE ROLE guest_reader NOLOGIN;', 'CREATE ROLE guest_reader NOLOGIN SUPERUSER;')
mu('G10 role may create databases', 'fwd', 'CREATE ROLE guest_reader NOLOGIN;', 'CREATE ROLE guest_reader NOLOGIN CREATEDB;')
mu('G11 role may bypass row security', 'fwd', 'CREATE ROLE guest_reader NOLOGIN;', 'CREATE ROLE guest_reader NOLOGIN BYPASSRLS;')
mu('G12 role created without a guard', 'fwd', "IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'guest_reader') THEN\n CREATE ROLE guest_reader NOLOGIN;\n END IF;", 'CREATE ROLE guest_reader NOLOGIN;')
mu('G13 PUBLIC may read the views', 'fwd', 'GRANT SELECT ON ' + ALL + ' TO guest_reader;', 'GRANT SELECT ON ' + ALL + ' TO guest_reader, PUBLIC;')
mu('G14 PUBLIC may read the projection', 'fwd', 'GRANT SELECT ON ' + ALL + ' TO guest_reader;', 'GRANT SELECT ON ' + ALL + ' TO guest_reader; GRANT SELECT ON guest_post_state TO PUBLIC;')

# ── columns, tables, constraints, defaults ──
mu('D01 noindex nullable', 'fwd', 'noindex boolean NOT NULL,', 'noindex boolean,')
mu('D02 age_restricted nullable', 'fwd', 'age_restricted boolean NOT NULL,', 'age_restricted boolean,')
mu('D03 noindex defaults to false', 'fwd', 'noindex boolean NOT NULL,', 'noindex boolean NOT NULL DEFAULT false,')
mu('D04 age_restricted defaults to false', 'fwd', 'age_restricted boolean NOT NULL,', 'age_restricted boolean NOT NULL DEFAULT false,')
mu('D05 visible defaults to true', 'fwd', 'visible boolean NOT NULL DEFAULT false', 'visible boolean NOT NULL DEFAULT true')
mu('D06 any kind allowed', 'fwd', "kind text NOT NULL CHECK (kind IN ('POST', 'REEL'))", 'kind text NOT NULL')
mu('D07 like_count may be negative', 'fwd', 'CHECK (like_count >= 0)', '')
mu('D08 comment_count may be negative', 'fwd', 'CHECK (comment_count >= 0)', '')
mu('D09 any rank language', 'fwd', "CHECK (language IN ('ckb', 'ar', 'kmr', 'en', 'all'))", '')
mu('D10 rank may be negative', 'fwd', 'CHECK (rank >= 0)', '')
mu('D11 no author foreign key', 'fwd', 'author_id uuid NOT NULL REFERENCES users(id) ON DELETE CASCADE', 'author_id uuid NOT NULL')
mu('D12 author foreign key without cascade', 'fwd', 'author_id uuid NOT NULL REFERENCES users(id) ON DELETE CASCADE', 'author_id uuid NOT NULL REFERENCES users(id)')
mu('D13 media rows without foreign key', 'fwd', 'post_id     uuid    NOT NULL REFERENCES guest_post_state(post_id) ON DELETE CASCADE,\n position', 'post_id uuid NOT NULL,\n position')
mu('D14 media foreign key without cascade', 'fwd', 'post_id     uuid    NOT NULL REFERENCES guest_post_state(post_id) ON DELETE CASCADE,\n position', 'post_id uuid NOT NULL REFERENCES guest_post_state(post_id),\n position')
mu('D15 rank without foreign key', 'fwd', 'post_id     uuid             NOT NULL REFERENCES guest_post_state(post_id) ON DELETE CASCADE,\n rank', 'post_id uuid NOT NULL,\n rank')
mu('D16 rank foreign key without cascade', 'fwd', 'post_id     uuid             NOT NULL REFERENCES guest_post_state(post_id) ON DELETE CASCADE,\n rank', 'post_id uuid NOT NULL REFERENCES guest_post_state(post_id),\n rank')
mu('D17 media width may be negative', 'fwd', 'CHECK (width IS NULL OR width >= 0)', '')
mu('D18 media position may be negative', 'fwd', 'position    integer NOT NULL CHECK (position >= 0)', 'position integer NOT NULL')
mu('D19 guest_visible defaults to off', 'fwd', 'ADD COLUMN IF NOT EXISTS guest_visible boolean NOT NULL DEFAULT true', 'ADD COLUMN IF NOT EXISTS guest_visible boolean NOT NULL DEFAULT false')
mu('D20 search_indexable defaults to off', 'fwd', 'ADD COLUMN IF NOT EXISTS search_indexable boolean NOT NULL DEFAULT true', 'ADD COLUMN IF NOT EXISTS search_indexable boolean NOT NULL DEFAULT false')
mu('D21 profile_flagged defaults to on', 'fwd', 'ADD COLUMN IF NOT EXISTS profile_flagged boolean NOT NULL DEFAULT false', 'ADD COLUMN IF NOT EXISTS profile_flagged boolean NOT NULL DEFAULT true')
mu('D22 notice column required', 'fwd', 'guest_notice_seen_at timestamptz;', 'guest_notice_seen_at timestamptz NOT NULL DEFAULT now();')
mu('D23 guest_visible nullable', 'fwd', 'ADD COLUMN IF NOT EXISTS guest_visible boolean NOT NULL DEFAULT true', 'ADD COLUMN IF NOT EXISTS guest_visible boolean DEFAULT true')
mu('D24 old opt-out not carried over', 'fwd', 'UPDATE users SET search_indexable = false\n WHERE search_indexable AND id IN (SELECT user_id FROM user_discoverability WHERE NOT indexable);', '')
mu('D25 old opt-out carried over backwards', 'fwd', 'FROM user_discoverability WHERE NOT indexable', 'FROM user_discoverability WHERE indexable')
mu('D26 switch column missing', 'fwd', 'ADD COLUMN IF NOT EXISTS guest_visible boolean NOT NULL DEFAULT true,', '')
mu('D27 ADD COLUMN not idempotent', 'fwd', 'ADD COLUMN IF NOT EXISTS guest_visible', 'ADD COLUMN guest_visible')
mu('D28 projection table not idempotent', 'fwd', 'CREATE TABLE IF NOT EXISTS guest_post_state', 'CREATE TABLE guest_post_state')
mu('D29 media table not idempotent', 'fwd', 'CREATE TABLE IF NOT EXISTS guest_post_media_rows', 'CREATE TABLE guest_post_media_rows')
mu('D30 rank table not idempotent', 'fwd', 'CREATE TABLE IF NOT EXISTS guest_reel_rank', 'CREATE TABLE guest_reel_rank')
mu('D31 view not replaceable', 'fwd', 'CREATE OR REPLACE VIEW guest_posts', 'CREATE VIEW guest_posts')
mu('D32 scholar table not idempotent', 'fwd', 'CREATE TABLE IF NOT EXISTS scholar_verifications', 'CREATE TABLE scholar_verifications')
mu('D33 no scholar_verifications compat table', 'fwd', 'CREATE TABLE IF NOT EXISTS scholar_verifications (', 'CREATE TABLE IF NOT EXISTS scholar_verifications_x (')
mu('D34 an old table is touched (users.fname dropped)', 'fwd', 'ADD COLUMN IF NOT EXISTS profile_flagged', 'DROP COLUMN fname, ADD COLUMN IF NOT EXISTS profile_flagged')
mu('D35 a stray column added to an old table', 'fwd', 'ALTER TABLE users\n ADD COLUMN IF NOT EXISTS guest_visible', 'ALTER TABLE user_follows ADD COLUMN IF NOT EXISTS stray int;\n ALTER TABLE users\n ADD COLUMN IF NOT EXISTS guest_visible')

# ── indexes (039 and 039b) ──
mu('I01 users index loses its age predicate', 'fwdb', "AND age_group = 'adult'", '')
mu('I02 users index on the wrong switch value', 'fwdb', 'guest_visible = true AND', 'guest_visible = false AND')
mu('I03 users index not partial', 'fwdb', "WHERE guest_visible = true AND profile_flagged = false AND age_group = 'adult' AND deleted_at IS NULL", '')
mu('I04 users index built inside the transaction', 'fwdb', 'CREATE INDEX CONCURRENTLY', 'CREATE INDEX')
mu('I05 author index not partial', 'fwd', 'post_id DESC)\n WHERE visible;', 'post_id DESC);')
mu('I06 reels index loses its kind', 'fwd', "WHERE visible AND kind = 'REEL'", 'WHERE visible')
mu('I07 rank index missing', 'fwd', 'CREATE INDEX IF NOT EXISTS guest_reel_rank_page_idx ON guest_reel_rank (language, rank, post_id);', '')
mu('I08 users index missing', 'fwdb', 'CREATE INDEX CONCURRENTLY IF NOT EXISTS users_guest_visible_idx ON users (id)', 'CREATE INDEX CONCURRENTLY IF NOT EXISTS users_guest_visible_idx_x ON users (id)')

# ── rollbacks ──
for v in ('guest_popular_users', 'guest_people_search', 'guest_reel_rank_v', 'guest_post_tags', 'guest_post_media', 'guest_posts', 'guest_users'):
    mu('K01 rollback keeps %s' % v, 'back', 'DROP VIEW IF EXISTS %s;' % v, '')
for t in ('guest_reel_rank', 'guest_post_media_rows', 'guest_post_state'):
    mu('K02 rollback keeps %s' % t, 'back', 'DROP TABLE IF EXISTS %s;' % t, '')
for c in ('guest_notice_seen_at', 'profile_flagged', 'search_indexable', 'guest_visible'):
    mu('K03 rollback keeps column %s' % c, 'back', 'DROP COLUMN IF EXISTS %s' % c, 'DROP COLUMN IF EXISTS zz_none')
mu('K04 rollback leaves the role', 'back', 'DROP ROLE guest_reader;', '')
mu('K05 rollback drops a role that has members', 'back', "AND NOT EXISTS (SELECT 1 FROM pg_auth_members m JOIN pg_roles r ON r.oid = m.roleid WHERE r.rolname = 'guest_reader')", '')
mu('K06 rollback not repeatable (view)', 'back', 'DROP VIEW IF EXISTS guest_users;', 'DROP VIEW guest_users;')
mu('K07 rollback not repeatable (table)', 'back', 'DROP TABLE IF EXISTS guest_post_state;', 'DROP TABLE guest_post_state;')
mu('K08 rollback drops scholar_verifications', 'back', 'DROP TABLE IF EXISTS guest_post_state;', 'DROP TABLE IF EXISTS guest_post_state; DROP TABLE IF EXISTS scholar_verifications;')
mu('K09 rollback of 039b keeps the index', 'backb', 'DROP INDEX IF EXISTS users_guest_visible_idx', 'SELECT 1')
mu('K10 rollback of 039b not repeatable', 'backb', 'DROP INDEX IF EXISTS users_guest_visible_idx', 'DROP INDEX users_guest_visible_idx')
mu('K11 rollback removes the 038 columns too', 'back', 'DROP COLUMN IF EXISTS guest_notice_seen_at,', 'DROP COLUMN IF EXISTS age_group, DROP COLUMN IF EXISTS guest_notice_seen_at,')

# ── the owner's switches (GuestSettingsQueries.java) ──
mu('Q01 S1 reads a deleted account', 'S1', 'AND u.deleted_at IS NULL', '')
mu('Q02 S1 columns swapped', 'S1', 'SELECT u.guest_visible, u.search_indexable', 'SELECT u.search_indexable AS guest_visible, u.guest_visible AS search_indexable')
mu('Q03 S2 null overwrites', 'S2', 'COALESCE(CAST(:guest_visible AS boolean), u.guest_visible)', 'CAST(:guest_visible AS boolean)')
mu('Q04 S2 search switch set from the guest switch', 'S2', 'COALESCE(CAST(:search_indexable AS boolean), u.search_indexable)', 'COALESCE(CAST(:guest_visible AS boolean), u.search_indexable)')
mu('Q05 S2 updates every account', 'S2', 'WHERE u.id = old.id', 'WHERE true')
mu('Q06 S2 updates a deleted account', 'S2', 'FROM users WHERE id = CAST(:me AS uuid) AND deleted_at IS NULL FOR UPDATE', 'FROM users WHERE id = CAST(:me AS uuid) FOR UPDATE')
mu('Q07 S2 returns before and after swapped', 'S2', 'RETURNING old.was_guest_visible, old.was_search_indexable, u.guest_visible, u.search_indexable', 'RETURNING u.guest_visible, u.search_indexable, old.was_guest_visible, old.was_search_indexable')
mu('Q08 S3 not idempotent', 'S3', 'COALESCE(guest_notice_seen_at, now())', 'now()')
mu('Q09 S3 acknowledges a deleted account', 'S3', 'AND deleted_at IS NULL', '')
mu('Q10 S4 ignores the acknowledgement', 'S4', 'u.guest_notice_seen_at IS NULL AND u.guest_visible = true', 'u.guest_visible = true')
mu('Q11 S4 ignores the guest switch', 'S4', 'AND u.guest_visible = true AND', 'AND')
mu('Q12 S4 ignores age', 'S4', "AND u.age_group = 'adult'", '')
mu('Q13 S4 ignores private accounts', 'S4', 'AND COALESCE(pr.is_private, false) = false)', ')')
mu('Q14 S4 a missing privacy row gives NULL', 'S4', 'COALESCE(pr.is_private, false) = false', 'pr.is_private = false')
mu('Q15 S4 INNER JOIN privacy', 'S4', 'LEFT JOIN user_account_privacy pr', 'JOIN user_account_privacy pr')
mu('Q16 S4 reads a deleted account', 'S4', 'AND u.deleted_at IS NULL', '')

# Left out as provably equivalent (the result cannot differ for any data the schema allows):
EQUIVALENT = [
    "view guest_posts: dropping  s.kind IN ('POST', 'REEL')  (the table CHECK already allows only those two values)",
    "view guest_users: age_group = 'adult' written as age_group <> 'minor' (the users CHECK allows only adult and minor)",
    'view guest_users: suspended_until <= localtimestamp written as < (a timestamp equal to the same instant to the microsecond cannot be set by any fixture)',
    'view guest_users: COALESCE(pr.is_private, false) = false written as NOT COALESCE(pr.is_private, false) (identical truth table)',
    'view guest_post_tags: JOIN guest_posts written as LEFT JOIN + WHERE p.id IS NOT NULL (identical rows)',
    'GRANT SELECT ... TO guest_reader written twice (a second grant is a no-op)',
]


def run_one(mu, n):
    """Apply one break to the SQL text, run everything, report which check noticed it (or None)."""
    global S, FIRST_FAIL, DB
    name, target, old, new = mu
    saved_y, saved_q = dict(Y), dict(Q)
    FIRST_FAIL = None
    DB = safe('%s_m%d' % (BASE_NAME, n))
    try:
        if target in Y: Y[target] = mutate(Y0[target], old, new)
        else: Q[target] = mutate(Q0[target], old, new)
        try:
            createdb(DB, TPL)
            try: checks()
            finally:
                if S is not None: S.close(); S = None
                dropdb(DB); drop_role_if_ours()
            sdb = BASE_NAME + '_s'
            createdb(sdb, TPL)
            try: stale_role_checks(sdb)
            finally:
                dropdb(sdb); drop_role_if_ours()
        except Killed:
            return FIRST_FAIL
        except (RuntimeError, TypeError, KeyError, IndexError, ValueError) as e:
            return 'error: ' + str(e).replace('\n', ' ')[:90]               # the broken SQL does not even run, or the answer has the wrong shape: the harness noticed
        return None
    finally:
        Y.clear(); Y.update(saved_y); Q.clear(); Q.update(saved_q); DB = BASE_NAME


def main():
    global MUTANT_MODE, OK, FAIL, ROLE_EXISTED
    args = [a for a in sys.argv[1:] if not a.startswith('-')]
    code = 0
    ROLE_EXISTED = role_exists()
    try:
        build_template()
        run_scenarios()
        print('\n%d passed, %d failed%s' % (OK, FAIL, '  (guest_reader existed before this run: the "created by the migration" checks ran against it)' if ROLE_EXISTED else ''))
        if '--mutants' not in sys.argv: return 1 if FAIL else 0
        if FAIL: return 1
        MUTANT_MODE = True
        todo = [mu for mu in M if not args or any(a in mu[0] for a in args)]
        badpat = []
        for mu in todo:                                     # a broken break definition is a harness bug, find it before the long run
            try: mutate((Y0 if mu[1] in Y0 else Q0)[mu[1]], mu[2], mu[3])
            except (ValueError, KeyError) as e: badpat.append('%s: %s' % (mu[0], e))
        if badpat: print('BAD MUTANT PATTERNS:\n  ' + '\n  '.join(badpat)); return 2
        caught = 0; survived = []
        for n, mu in enumerate(todo):
            t = time.time(); how = run_one(mu, n)
            if how: caught += 1
            else: survived.append(mu[0])
            print(('CAUGHT   %-52s by: %s' % (mu[0], how)) if how else ('SURVIVED %s' % mu[0]), '(%.1fs)' % (time.time() - t), flush=True)
        print('\n%d of %d breaks caught' % (caught, len(todo)))
        if EQUIVALENT: print('%d breaks left out as provably equivalent:\n  ' % len(EQUIVALENT) + '\n  '.join(EQUIVALENT))
        if survived: print('SURVIVORS:', ', '.join(survived))
        code = 0 if not survived else 1
    finally:
        if S is not None: S.close()
        for n in (DB, TPL, BASE_NAME + '_s'): dropdb(n)
        drop_role_if_ours()
    return code


if __name__ == '__main__':
    sys.exit(main())
