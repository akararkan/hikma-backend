# test_sql.py — runs signup.sql, queries.sql and rollback.sql on a THROWAWAY database (it DROPS the public schema, then builds a small "existing" schema).
# It refuses to start unless the database name contains test, tmp, scratch or throwaway.
# Needs: pip install psycopg2-binary pglast.  Connection: standard PG* environment variables. Needs golden.json (node out/golden.js > golden.json) next to this file or GOLDEN=path.
# Usage: python3 test_sql.py            run the checks
#        python3 test_sql.py --mutants  break the SQL on purpose; every break must be caught
import os, re, sys, json, hmac, hashlib, random, threading, datetime as dt
import psycopg2, psycopg2.extras, psycopg2.errors as E, pglast

HERE = os.path.dirname(os.path.abspath(__file__))
def read(n): return open(os.path.join(HERE, n)).read()
GOLD = json.load(open(os.environ.get('GOLDEN', os.path.join(HERE, 'golden.json'))))
PEPPER = b'test-pepper-v1'

BASE = """
DROP SCHEMA public CASCADE; CREATE SCHEMA public;
CREATE TABLE users (id bigserial PRIMARY KEY, created_at timestamptz NOT NULL DEFAULT now(), followers_count int NOT NULL DEFAULT 0,
  suspended boolean NOT NULL DEFAULT false, suggest_opt_out boolean NOT NULL DEFAULT false,
  age_group text NOT NULL DEFAULT 'adult' CHECK (age_group IN ('minor','adult')), username text, last_seen timestamptz);
CREATE TABLE follows (follower_id bigint NOT NULL REFERENCES users(id) ON DELETE CASCADE, followee_id bigint NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  status text NOT NULL DEFAULT 'accepted', created_at timestamptz NOT NULL DEFAULT now(), PRIMARY KEY (follower_id, followee_id));
CREATE TABLE blocks (blocker_id bigint NOT NULL REFERENCES users(id) ON DELETE CASCADE, blocked_id bigint NOT NULL REFERENCES users(id) ON DELETE CASCADE, PRIMARY KEY (blocker_id, blocked_id));
CREATE TABLE suggestion_dismissals (user_id bigint NOT NULL REFERENCES users(id) ON DELETE CASCADE, candidate_id bigint NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  dismissed_at timestamptz NOT NULL DEFAULT now(), forever boolean NOT NULL DEFAULT false, PRIMARY KEY (user_id, candidate_id));
INSERT INTO users (username) VALUES ('Legacy_User'), ('ADMIN');          -- old accounts: mixed case, and a reserved word that was allowed back then
INSERT INTO users (age_group) VALUES ('minor');
"""

def blocks(src):
    out = {}
    for m in re.finditer(r'-- (C\d+[ab]?)\..*?(?=\n-- C\d+[ab]?\.|\Z)', src, re.S):
        out[m.group(1)] = '\n'.join(l for l in m.group(0).splitlines() if not l.lstrip().startswith('--')).strip().rstrip(';')
    return out
def bind(sql): return re.sub(r'(?<!:):([a-z_]+)\b', r'%(\1)s', sql)
def connect(auto=True):
    c = psycopg2.connect(''); c.autocommit = auto; return c
def H(number, pepper=PEPPER): return hmac.new(pepper, number.encode(), hashlib.sha256).digest()
def phone(i): return '+96475%08d' % i
def adapt(v):
    if isinstance(v, bytes): return psycopg2.Binary(v)
    if isinstance(v, list): return [psycopg2.Binary(x) if isinstance(x, bytes) else x for x in v]
    return v
DEFAULTS = dict(n=500, version=1, max_edges=5000, adult_default='everyone', today='2026-12-29', locale='ckb', password_hash='hash', name_search_key='k')

def run(B, verbose=False, only_fail_names=False):
    conn = connect(); cur = conn.cursor(cursor_factory=psycopg2.extras.RealDictCursor)
    cur.execute('SELECT current_database() AS d'); dbname = cur.fetchone()['d']
    if not re.search(r'(test|tmp|scratch|throwaway)', dbname) and os.environ.get('I_KNOW_THIS_DROPS_EVERYTHING') != 'yes':
        sys.exit(f'Refusing to run: this test DROPS the public schema, and "{dbname}" does not look like a throwaway database (name must contain test, tmp, scratch or throwaway).')
    res = {'ok': 0, 'fail': 0}
    def check(name, cond, extra=''):
        res['ok' if cond else 'fail'] += 1
        if verbose or not cond: print('PASS' if cond else 'FAIL', name, extra)
    def sql(text, **p):
        cur.execute(text, p or None); return cur.fetchall() if cur.description else []
    def q(key, **p):
        base = dict(DEFAULTS); base.update(p)
        cur.execute(bind(B[key]), {k: adapt(v) for k, v in base.items()})
        return cur.fetchall() if cur.description else []
    def fails(text, exc=psycopg2.Error, **p):
        try: sql(text, **p); return False
        except exc: return True
    def val(text, **p): r = sql(text, **p); return list(r[0].values())[0] if r else None

    cur.execute(BASE); cur.execute(read('signup.sql'))
    check('legacy users untouched, nobody discoverable', sql("SELECT count(*) c FROM users WHERE discoverable_by_phone = 'nobody' AND id <= 3")[0]['c'] == 3)
    check('legacy mixed-case username can still be updated', not fails("UPDATE users SET last_seen = now() WHERE username = 'Legacy_User'"))
    check('legacy reserved username can still be updated', not fails("UPDATE users SET last_seen = now() WHERE username = 'ADMIN'"))
    check('an unchanged old username is not re-checked', not fails("UPDATE users SET username = username WHERE username IN ('Legacy_User', 'ADMIN')"))
    check('migration twice is fine', not fails(read('signup.sql')))
    raw = ';\n'.join(re.sub(r'(?<!:):[a-z_]+\b', '1', b) for b in B.values())
    check('parse all queries', len(pglast.parse_sql(raw)) == len(B), f'{len(B)} blocks')
    check('block labels', list(B) == ['C1', 'C2', 'C3a', 'C3b', 'C4', 'C5', 'C6', 'C7', 'C8', 'C9', 'C10', 'C11', 'C12'], str(list(B)))

    nid = [100]
    def mkuser(**kw):
        nid[0] += 1; i = nid[0]
        c = dict(first_name='U%d' % i, username='u_%d' % i, phone_hmac=H(phone(i)), phone_hmac_version=1, age_group='adult', discoverable_by_phone='everyone'); c.update(kw)
        if c['age_group'] == 'minor' and 'discoverable_by_phone' not in kw: c['discoverable_by_phone'] = 'nobody'
        keys = list(c)
        r = sql('INSERT INTO users (%s) VALUES (%s) RETURNING id' % (','.join(keys), ','.join('%%(%s)s' % k for k in keys)), **{k: adapt(v) for k, v in c.items()})
        return r[0]['id'], c

    # ───────── the username rules agree with signup.ts ─────────
    cur.execute('SELECT skeleton FROM reserved_usernames'); got = sorted(r['skeleton'] for r in cur.fetchall())
    check('reserved list equals the TypeScript list', got == GOLD['reservedSkeletons'], f"{len(got)} vs {len(GOLD['reservedSkeletons'])}")
    check('username_skeleton equals TypeScript', all(val('SELECT username_skeleton(%(s)s)', s=x['input']) == x['skeleton'] for x in GOLD['skeletons']))
    for x in GOLD['usernames']:
        n = x['normalized']; accepted = not fails('INSERT INTO users (username) VALUES (%(u)s)', u=n, exc=E.CheckViolation)
        check('username ' + repr(n), accepted == x['result']['ok'], 'ts=' + json.dumps(x['result'], ensure_ascii=False))
    check('official account may take a reserved name in one transaction',
          not fails("BEGIN; SET LOCAL nibras.allow_reserved = 'on'; INSERT INTO users (username) VALUES ('nibras'); COMMIT;") and val("SELECT count(*) FROM users WHERE username = 'nibras'") == 1)
    check('...but not without it', fails("INSERT INTO users (username) VALUES ('nibrasteam')", exc=E.CheckViolation))
    check('changing a username is checked too', fails("UPDATE users SET username = 'a..b' WHERE username = 'Legacy_User'", exc=E.CheckViolation))
    check('username is unique ignoring case', fails("INSERT INTO users (username) VALUES ('legacy_user')", exc=E.UniqueViolation))
    check('minor cannot be discoverable by phone', fails("INSERT INTO users (age_group, discoverable_by_phone) VALUES ('minor', 'everyone')", exc=E.CheckViolation))
    mkuser(phone_hmac=H(phone(5)))
    check('phone number is unique', fails("INSERT INTO users (phone_hmac) VALUES (%(h)s)", exc=E.UniqueViolation, h=psycopg2.Binary(H(phone(5)))))
    for x in GOLD['names']:
        if x['result']['ok']:
            v = x['result']['value']
            uid, _ = mkuser(first_name=v['first'], last_name=v['last'])
            check('full_name ' + v['full'], val('SELECT full_name FROM users WHERE id = %(i)s', i=uid) == v['full'])

    # ───────── sign-up session helpers ─────────
    def session(i, device=None):
        return q('C1', phone_hmac=H(phone(i)), phone_enc=b'enc', device_hash=device)[0]
    def ready(i, first='Aso', last='Karim', birth='1990-05-05', username=None, reserve=True, device=None):
        r = session(i, device=device); sid = str(r['session_id']); username = username or ('new_%d' % i)
        sql('UPDATE signup_sessions SET first_name=%(f)s, last_name=%(l)s, birth_date=%(b)s, username=%(u)s WHERE id=%(s)s::uuid', f=first, l=last, b=birth, u=username, s=sid)
        if reserve:
            q('C3a', sid=sid, username=username); q('C3b', sid=sid, username=username)
        return sid, username

    # C1
    r = session(900)
    check('C1 new session', r['session_id'] is not None and not r['cooling_down'] and not r['account_exists'] and r['expires_at'] is not None)
    first_sid = r['session_id']; r2 = session(900)
    check('C1 replaces the older session for the same number', r2['session_id'] != first_sid and val('SELECT count(*) FROM signup_sessions WHERE phone_hmac = %(h)s', h=psycopg2.Binary(H(phone(900)))) == 1)
    uid, _ = mkuser(phone_hmac=H(phone(901)))
    r = session(901)
    check('C1 refuses a number that already has an account', r['session_id'] is None and r['account_exists'] is True and not r['cooling_down'] and val('SELECT count(*) FROM signup_sessions WHERE phone_hmac = %(h)s', h=psycopg2.Binary(H(phone(901)))) == 0)
    sql("INSERT INTO signup_cooldowns VALUES (%(k)s, 'device', now() + interval '1 hour'), (%(p)s, 'phone', now() - interval '1 hour')", k=psycopg2.Binary(b'dev-A'), p=psycopg2.Binary(H(phone(903))))
    r = session(902, device=b'dev-A')
    check('C1 refuses a device in cooldown', r['session_id'] is None and r['cooling_down'] is True)
    r = session(903)
    check('C1 an expired cooldown does not block', r['session_id'] is not None and not r['cooling_down'])
    check('C1 works without a device id', session(904, device=None)['session_id'] is not None)
    kept = session(906)['session_id']
    sql("INSERT INTO signup_cooldowns VALUES (%(p)s, 'phone', now() + interval '1 hour')", p=psycopg2.Binary(H(phone(906))))
    check('C1 a refused start leaves the older session alone', session(906)['session_id'] is None and val('SELECT count(*) FROM signup_sessions WHERE id = %(s)s::uuid', s=str(kept)) == 1)

    # C2 / C3
    sid_a = str(session(910)['session_id']); sid_b = str(session(911)['session_id'])
    uid, _ = mkuser(username='taken_one')
    check('C3 reserve works', len(q('C3a', sid=sid_a, username='mine_a')) == 0 and len(q('C3b', sid=sid_a, username='mine_a')) == 1)
    check('C3 the hold lasts about 10 minutes', val("SELECT expires_at BETWEEN now() + interval '9 minutes' AND now() + interval '11 minutes' FROM username_reservations WHERE username = 'mine_a'") is True)
    un = q('C2', sid=sid_b, usernames=['taken_one', 'admin', 'a.d.m.i.n', 'mine_a', 'free_name', 'nibrasapp', 'taken_one'])
    check('C2 reasons (admin is taken by an old account, the look-alike is reserved)', [(x['username'], x['why']) for x in un] == [('a.d.m.i.n', 'reserved'), ('admin', 'taken'), ('mine_a', 'held'), ('nibrasapp', 'reserved'), ('taken_one', 'taken')], str(un))
    check('C2 own hold is available to its own session', [x['username'] for x in q('C2', sid=sid_a, usernames=['mine_a', 'free_name'])] == [])
    check('C2 empty list', q('C2', sid=sid_a, usernames=[]) == [])
    q('C3a', sid=sid_b, username='mine_a'); check('C3 another session cannot take a held name', len(q('C3b', sid=sid_b, username='mine_a')) == 0)
    q('C3a', sid=sid_a, username='mine_a2'); check('C3 picking again moves the hold', len(q('C3b', sid=sid_a, username='mine_a2')) == 1
        and val('SELECT count(*) FROM username_reservations WHERE session_id = %(s)s::uuid', s=sid_a) == 1)
    q('C3a', sid=sid_b, username='mine_a'); check('C3 the old name is free again', len(q('C3b', sid=sid_b, username='mine_a')) == 1)
    q('C3a', sid=sid_a, username='mine_a'); check('C3 ...and now taken by the other', len(q('C3b', sid=sid_a, username='mine_a')) == 0)
    sql("UPDATE username_reservations SET expires_at = now() - interval '1 second' WHERE username = 'mine_a'")
    check('C2 an expired hold is not listed', 'mine_a' not in [x['username'] for x in q('C2', sid=sid_a, usernames=['mine_a'])])
    q('C3a', sid=sid_a, username='mine_a'); check('C3 an expired hold can be taken over', len(q('C3b', sid=sid_a, username='mine_a')) == 1)
    q('C3a', sid=sid_a, username='taken_one'); check('C3 a taken name is refused', len(q('C3b', sid=sid_a, username='taken_one')) == 0)
    q('C3a', sid=sid_a, username='admin'); check('C3 a reserved name is refused', len(q('C3b', sid=sid_a, username='admin')) == 0)
    q('C3a', sid=sid_a, username='ad.m1n'); check('C3 a look-alike of a reserved name is refused', len(q('C3b', sid=sid_a, username='ad.m1n')) == 0)
    sql("UPDATE signup_sessions SET expires_at = now() - interval '1 second' WHERE id = %(s)s::uuid", s=sid_a)
    q('C3a', sid=sid_a, username='late_name'); check('C3 an expired session cannot reserve', len(q('C3b', sid=sid_a, username='late_name')) == 0)
    check('C3 unknown session cannot reserve', len(q('C3b', sid='00000000-0000-0000-0000-000000000000', username='ghost_name')) == 0)
    # race: 20 sessions, one name
    for rnd_i in range(3):
        sids = [str(session(1000 + rnd_i * 100 + k)['session_id']) for k in range(20)]
        wins = []; barrier = threading.Barrier(20); lock = threading.Lock()
        name = 'race_%d' % rnd_i
        def worker(s):
            c = connect(False); cc = c.cursor(cursor_factory=psycopg2.extras.RealDictCursor)
            barrier.wait()
            cc.execute(bind(B['C3a']), {'sid': s, 'username': name}); cc.execute(bind(B['C3b']), {'sid': s, 'username': name}); got = cc.fetchall(); c.commit(); c.close()
            with lock: wins.append(len(got))
        ts = [threading.Thread(target=worker, args=(s,)) for s in sids]; [t.start() for t in ts]; [t.join() for t in ts]
        check('C3 race %d: exactly one winner' % rnd_i, sum(wins) == 1 and len(wins) == 20 and val('SELECT count(*) FROM username_reservations WHERE username = %(u)s', u=name) == 1, str(sum(wins)))

    # C4
    sid, un = ready(1100)
    out = q('C4', sid=sid, today='2026-12-29')
    check('C4 creates the account', len(out) == 1 and out[0]['age_group'] == 'adult' and out[0]['discoverable_by_phone'] == 'everyone')
    row = sql('SELECT * FROM users WHERE id = %(i)s', i=out[0]['user_id'])[0]
    check('C4 copies the session', row['first_name'] == 'Aso' and row['last_name'] == 'Karim' and row['full_name'] == 'Aso Karim' and row['username'] == un and bytes(row['phone_hmac']) == H(phone(1100))
          and row['phone_hmac_version'] == 1 and bytes(row['phone_enc']) == b'enc' and str(row['birth_date']) == '1990-05-05' and row['onboarding_step'] == 'interests'
          and row['password_hash'] == 'hash' and row['locale'] == 'ckb' and row['name_search_key'] == 'k' and not row['contacts_sync_enabled'] and not row['notify_contact_joined'])
    check('C4 removes the session and the reservation', val('SELECT count(*) FROM signup_sessions WHERE id = %(s)s::uuid', s=sid) == 0 and val('SELECT count(*) FROM username_reservations WHERE username = %(u)s', u=un) == 0)
    check('C4 a second call creates nothing', q('C4', sid=sid, today='2026-12-29') == [])
    check('C4 the account can now be found for C1', session(1100)['account_exists'] is True)
    sid, un = ready(1101, last=None); out = q('C4', sid=sid, adult_default='mutual')
    check('C4 adult default is the app setting; no last name', out[0]['discoverable_by_phone'] == 'mutual' and val('SELECT full_name FROM users WHERE id = %(i)s', i=out[0]['user_id']) == 'Aso')
    sid, un = ready(1102, birth='2010-06-01'); out = q('C4', sid=sid, adult_default='everyone')
    check('C4 a minor is never discoverable, whatever the app default says', out[0]['age_group'] == 'minor' and out[0]['discoverable_by_phone'] == 'nobody')
    n = 1200
    for b in GOLD['births']:
        code = b['result'].get('code')
        if code in ('too_old', 'invalid_date'): continue
        n += 1
        try: sid, un = ready(n, birth=b['birth'])
        except psycopg2.Error: check('birth ' + b['birth'], False, 'cannot store'); continue
        out = q('C4', sid=sid, today=b['today'])
        if b['result']['ok']: check('birth %s on %s' % (b['birth'], b['today']), len(out) == 1 and out[0]['age_group'] == b['result']['value']['ageGroup'], str(b['result']))
        else: check('birth %s on %s refused (%s)' % (b['birth'], b['today'], code), out == [] and val('SELECT count(*) FROM signup_sessions WHERE id = %(s)s::uuid', s=sid) == 1)
    sid, un = ready(1300, reserve=False); check('C4 needs the reservation', q('C4', sid=sid) == [] and val('SELECT count(*) FROM signup_sessions WHERE id = %(s)s::uuid', s=sid) == 1)
    sid, un = ready(1301); sql("UPDATE username_reservations SET expires_at = now() - interval '1 second' WHERE username = %(u)s", u=un)
    check('C4 an expired reservation is not enough', q('C4', sid=sid) == [])
    sid, un = ready(1302); sql("UPDATE signup_sessions SET expires_at = now() - interval '1 second' WHERE id = %(s)s::uuid", s=sid)
    check('C4 an expired session is not enough', q('C4', sid=sid) == [])
    sid, un = ready(1303); sql("UPDATE signup_sessions SET first_name = NULL WHERE id = %(s)s::uuid", s=sid)
    check('C4 a missing name is not enough', q('C4', sid=sid) == [])
    sid, un = ready(1304); sql("UPDATE signup_sessions SET username = 'other_name_1' WHERE id = %(s)s::uuid", s=sid)
    check('C4 the username must be the reserved one', q('C4', sid=sid) == [])
    sid, un = ready(1305); mkuser(username=un)           # somebody else got the name by another route after the hold
    check('C4 a taken username fails and keeps the session', fails(bind(B['C4']), exc=E.UniqueViolation, **{k: adapt(v) for k, v in dict(DEFAULTS, sid=sid).items()}) and val('SELECT count(*) FROM signup_sessions WHERE id = %(s)s::uuid', s=sid) == 1)
    sid, un = ready(1306); mkuser(phone_hmac=H(phone(1306)))
    check('C4 a number that got an account meanwhile fails and keeps the session', fails(bind(B['C4']), exc=E.UniqueViolation, **{k: adapt(v) for k, v in dict(DEFAULTS, sid=sid).items()}) and val('SELECT count(*) FROM signup_sessions WHERE id = %(s)s::uuid', s=sid) == 1)

    # C5
    sid, un = ready(1400, birth='2015-01-01', device=b'dev-kid')
    out = q('C5', sid=sid, until=(dt.datetime.now(dt.timezone.utc) + dt.timedelta(hours=24)).isoformat())
    check('C5 blocks phone and device', sorted(x['kind'] for x in out) == ['device', 'phone'])
    check('C5 deletes the session and its reservation', val('SELECT count(*) FROM signup_sessions WHERE id = %(s)s::uuid', s=sid) == 0 and val('SELECT count(*) FROM username_reservations WHERE username = %(u)s', u=un) == 0)
    check('C5 stores no birth date', val("SELECT count(*) FROM information_schema.columns WHERE table_name = 'signup_cooldowns' AND column_name ILIKE '%birth%'") == 0)
    check('C1 the same number is refused afterwards', session(1400)['cooling_down'] is True and session(1400)['session_id'] is None)
    check('C1 the same device with another number is refused', session(1401, device=b'dev-kid')['cooling_down'] is True)
    check('C1 another number and device are fine', session(1402, device=b'dev-other')['session_id'] is not None)
    check('C5 a missing session does nothing', q('C5', sid=sid, until='2030-01-01T00:00:00+00') == [])
    sid, un = ready(1403, birth='2015-01-01'); out = q('C5', sid=sid, until=(dt.datetime.now(dt.timezone.utc) + dt.timedelta(hours=1)).isoformat())
    check('C5 without a device only the number is blocked', [x['kind'] for x in out] == ['phone'])
    before = val('SELECT blocked_until FROM signup_cooldowns WHERE key_hash = %(k)s', k=psycopg2.Binary(H(phone(1403))))
    sql("INSERT INTO signup_sessions (id, phone_hmac, phone_hmac_version, phone_enc) VALUES ('11111111-1111-1111-1111-111111111111', %(p)s, 1, %(e)s)", p=psycopg2.Binary(H(phone(1403))), e=psycopg2.Binary(b'e'))
    q('C5', sid='11111111-1111-1111-1111-111111111111', until='2000-01-01T00:00:00+00')
    check('C5 never shortens an existing block', val('SELECT blocked_until FROM signup_cooldowns WHERE key_hash = %(k)s', k=psycopg2.Binary(H(phone(1403)))) == before)
    sql("INSERT INTO signup_sessions (id, phone_hmac, phone_hmac_version, phone_enc) VALUES ('22222222-2222-2222-2222-222222222222', %(p)s, 1, %(e)s)", p=psycopg2.Binary(H(phone(1403))), e=psycopg2.Binary(b'e'))
    q('C5', sid='22222222-2222-2222-2222-222222222222', until='2099-01-01T00:00:00+00')
    check('C5 can extend a block', str(val('SELECT blocked_until FROM signup_cooldowns WHERE key_hash = %(k)s', k=psycopg2.Binary(H(phone(1403))))).startswith('2099'))

    # C6
    sql("INSERT INTO interest_topics (id, sort_order, active) VALUES ('music',1,true),('food',2,true),('tech',3,true),('sport',4,true),('art',5,true),('travel',6,true),('old_topic',7,false)")
    u1, _ = mkuser(); u2, _ = mkuser()
    def mine(u): return {(x['topic_id'], x['kind']) for x in sql('SELECT topic_id, kind FROM user_interests WHERE user_id = %(u)s', u=u)}
    out = q('C6', me=u1, more=['music', 'food', 'tech'], less=['sport'])
    check('C6 first save', out == [{'saved': 4, 'removed': 0}] and mine(u1) == {('music', 'more'), ('food', 'more'), ('tech', 'more'), ('sport', 'less')}, str(out))
    q('C6', me=u2, more=['art'], less=[])
    out = q('C6', me=u1, more=['music', 'art'], less=['sport', 'tech'])
    check('C6 replaces the old choice', out == [{'saved': 4, 'removed': 1}] and mine(u1) == {('music', 'more'), ('art', 'more'), ('sport', 'less'), ('tech', 'less')}, str(out))
    check('C6 does not touch other people', mine(u2) == {('art', 'more')})
    q('C6', me=u1, more=['music', 'zzz', 'old_topic'], less=[]); check('C6 ignores unknown and inactive topics', mine(u1) == {('music', 'more')})
    q('C6', me=u1, more=['food', 'tech'], less=['food']); check('C6 a topic in both lists is saved as "less"', mine(u1) == {('food', 'less'), ('tech', 'more')})
    q('C6', me=u1, more=['food', 'tech'], less=['food']); check('C6 saving twice changes nothing', mine(u1) == {('food', 'less'), ('tech', 'more')})
    q('C6', me=u1, more=[], less=[]); check('C6 empty lists clear the choice', mine(u1) == set())
    check('C6 more than one copy of a topic is fine', q('C6', me=u1, more=['music', 'music'], less=[])[0]['saved'] == 1)

    # ───────── contacts ─────────
    NOW = dt.datetime.now(dt.timezone.utc)
    def follow(a, b, status='accepted'): sql('INSERT INTO follows (follower_id, followee_id, status) VALUES (%(a)s,%(b)s,%(s)s) ON CONFLICT DO NOTHING', a=a, b=b, s=status)
    def block(a, b): sql('INSERT INTO blocks VALUES (%(a)s,%(b)s) ON CONFLICT DO NOTHING', a=a, b=b)
    def edge(owner, number, seen=None): sql('INSERT INTO contact_edges (owner_id, number_hmac, hmac_version, seen_at) VALUES (%(o)s,%(h)s,1,coalesce(%(s)s, now())) ON CONFLICT DO NOTHING', o=owner, h=psycopg2.Binary(number), s=seen)
    V, vc = mkuser()
    cases = {}
    def cand(name, **kw): uid, c = mkuser(**kw); cases[name] = (uid, c); return uid
    cand('ok_everyone'); cand('self_dummy'); cand('suspended', suspended=True); cand('blocked_by_me'); cand('blocked_me'); cand('following'); cand('requested')
    cand('minor', age_group='minor'); cand('nobody', discoverable_by_phone='nobody'); cand('mutual_no', discoverable_by_phone='mutual'); u_m = cand('mutual_yes', discoverable_by_phone='mutual')
    cand('dismissed_recent'); cand('dismissed_old'); cand('dismissed_forever'); cand('version2', phone_hmac_version=2)
    block(V, cases['blocked_by_me'][0]); block(cases['blocked_me'][0], V); follow(V, cases['following'][0]); follow(V, cases['requested'][0], 'pending')
    edge(u_m, vc['phone_hmac'])
    sql("INSERT INTO suggestion_dismissals (user_id, candidate_id, dismissed_at, forever) VALUES (%(v)s,%(a)s, now() - interval '59 days', false), (%(v)s,%(b)s, now() - interval '61 days', false), (%(v)s,%(c)s, now() - interval '400 days', true)",
        v=V, a=cases['dismissed_recent'][0], b=cases['dismissed_old'][0], c=cases['dismissed_forever'][0])
    names = ['ok_everyone', 'suspended', 'blocked_by_me', 'blocked_me', 'following', 'requested', 'minor', 'nobody', 'mutual_no', 'mutual_yes', 'dismissed_recent', 'dismissed_old', 'dismissed_forever', 'version2']
    unknown = [H(phone(7000 + k)) for k in range(3)]
    lst = [unknown[0], vc['phone_hmac']] + [cases[n][1]['phone_hmac'] for n in names] + [unknown[1]]
    out = q('C7', me=V, hmacs=lst)
    want = [(2 + names.index(n), cases[n][0]) for n in ('ok_everyone', 'mutual_yes', 'dismissed_old')]
    check('C7 who may be shown', [(x['upload_index'], x['candidate_id']) for x in out] == want, str(out))
    check('C7 limit', len(q('C7', me=V, hmacs=lst, n=2)) == 2 and len(q('C7', me=V, hmacs=lst, n=0)) == 0)
    check('C7 empty list', q('C7', me=V, hmacs=[]) == [])
    check('C7 another hmac version finds nobody', q('C7', me=V, hmacs=lst, version=2)[0]['candidate_id'] == cases['version2'][0] and len(q('C7', me=V, hmacs=lst, version=2)) == 1)
    sql('UPDATE users SET suspended = true WHERE id = %(v)s', v=V); check('C7 a suspended viewer finds nobody', q('C7', me=V, hmacs=lst) == []); sql('UPDATE users SET suspended = false WHERE id = %(v)s', v=V)
    M, mc_ = mkuser(age_group='minor'); mm, mmc = mkuser(age_group='minor')
    check('C7 minors find no one (minors are never discoverable)', q('C7', me=M, hmacs=[mmc['phone_hmac'], vc['phone_hmac']]) == [])
    sql("UPDATE users SET discoverable_by_phone = 'everyone' WHERE id = %(i)s", i=V); check('C7 an adult never sees a minor', q('C7', me=V, hmacs=[mmc['phone_hmac']]) == [])
    # property test against a plain-Python reference
    rnd = random.Random(11); NU = 400
    sql("TRUNCATE follows, blocks, suggestion_dismissals, contact_edges")
    sql("DELETE FROM users WHERE id > 100 AND phone_hmac IS NOT NULL")
    U = {}
    for k in range(NU):
        minor = rnd.random() < 0.15
        c = dict(age_group='minor' if minor else 'adult', discoverable_by_phone='nobody' if minor else rnd.choice(['everyone', 'everyone', 'mutual', 'nobody']), suspended=rnd.random() < 0.05, phone_hmac_version=2 if rnd.random() < 0.03 else 1)
        uid, full = mkuser(**{**c})
        U[uid] = dict(c, hm=full['phone_hmac'])
    ids = list(U)
    fo = set()
    for _ in range(1800):
        a, b = rnd.choice(ids), rnd.choice(ids)
        if a != b: fo.add((a, b))
    fo = {(a, b): rnd.choice(['accepted', 'pending']) for a, b in fo}
    bl = {(rnd.choice(ids), rnd.choice(ids)) for _ in range(300)}; bl = {(a, b) for a, b in bl if a != b}
    ds = {}
    for _ in range(400):
        a, b = rnd.choice(ids), rnd.choice(ids)
        if a != b: ds[(a, b)] = (rnd.choice([3, 59, 61, 200]), rnd.random() < 0.1)
    ed = {}
    for o in ids:
        if rnd.random() < 0.5: ed[o] = {U[rnd.choice(ids)]['hm'] for _ in range(40)}
    psycopg2.extras.execute_values(cur, 'INSERT INTO follows (follower_id, followee_id, status) VALUES %s', [(a, b, s) for (a, b), s in fo.items()])
    psycopg2.extras.execute_values(cur, 'INSERT INTO blocks VALUES %s', sorted(bl))
    psycopg2.extras.execute_values(cur, "INSERT INTO suggestion_dismissals (user_id, candidate_id, dismissed_at, forever) VALUES %s", [(a, b, NOW - dt.timedelta(days=d), f) for (a, b), (d, f) in ds.items()])
    psycopg2.extras.execute_values(cur, 'INSERT INTO contact_edges (owner_id, number_hmac, hmac_version) VALUES %s', [(o, psycopg2.Binary(h), 1) for o, hs in ed.items() for h in hs])
    by_hm = {u['hm']: i for i, u in U.items() if u['phone_hmac_version'] == 1}
    def ref(me, lst):
        out = []
        m = U[me]
        for j, h in enumerate(lst):
            c = by_hm.get(h)
            if c is None or m['suspended'] or c == me or U[c]['suspended'] or U[c]['age_group'] != m['age_group'] or U[c]['discoverable_by_phone'] == 'nobody': continue
            if U[c]['discoverable_by_phone'] == 'mutual' and m['hm'] not in ed.get(c, set()): continue
            if (me, c) in fo or (me, c) in bl or (c, me) in bl: continue
            d = ds.get((me, c))
            if d and (d[1] or d[0] < 60): continue
            out.append((j, c))
        return out
    total = 0; bad = 0
    for me in rnd.sample(ids, 60):
        lst = rnd.sample([u['hm'] for u in U.values()], 250) + [H(phone(8000 + k)) for k in range(30)]; rnd.shuffle(lst)
        got = [(x['upload_index'], x['candidate_id']) for x in q('C7', me=me, hmacs=lst)]; exp = ref(me, lst); total += len(exp); bad += got != exp
    check('C7 equals the plain-Python rules for 60 random viewers', bad == 0 and total > 200, f'bad={bad} matches={total}')

    # C8
    sql("TRUNCATE contact_edges"); E1, e1c = mkuser(); nums = [H(phone(9000 + k)) for k in range(10)]
    check('C8 nothing stored while sync is off', q('C8', me=E1, hmacs=nums) == [])
    sql('UPDATE users SET contacts_sync_enabled = true WHERE id = %(i)s', i=E1); check('C8 nothing stored without notify or mutual', q('C8', me=E1, hmacs=nums) == [])
    sql('UPDATE users SET contacts_sync_enabled = false, notify_contact_joined = true WHERE id = %(i)s', i=E1); check('C8 notify alone is not enough: sync must be on', q('C8', me=E1, hmacs=nums) == [])
    sql('UPDATE users SET contacts_sync_enabled = true WHERE id = %(i)s', i=E1)
    out = q('C8', me=E1, hmacs=nums + [e1c['phone_hmac']] + nums[:3])
    check('C8 stores unique numbers and skips the own number', len(out) == 10 and val('SELECT count(*) FROM contact_edges WHERE owner_id = %(i)s', i=E1) == 10)
    sql("UPDATE contact_edges SET seen_at = now() - interval '30 days' WHERE owner_id = %(i)s", i=E1); q('C8', me=E1, hmacs=nums[:2])
    check('C8 syncing again refreshes seen_at', val("SELECT count(*) FROM contact_edges WHERE owner_id = %(i)s AND seen_at > now() - interval '1 day'", i=E1) == 2)
    sql('UPDATE users SET notify_contact_joined = false, discoverable_by_phone = %(d)s WHERE id = %(i)s', i=E1, d='mutual')
    check('C8 "mutual" alone also stores', len(q('C8', me=E1, hmacs=[H(phone(9100))])) == 1)
    sql('UPDATE users SET notify_contact_joined = false, discoverable_by_phone = %(d)s WHERE id = %(i)s', i=E1, d='everyone'); check('C8 "everyone" alone does not', q('C8', me=E1, hmacs=[H(phone(9101))]) == [])
    sql('UPDATE users SET notify_contact_joined = true WHERE id = %(i)s', i=E1); sql("UPDATE users SET suspended = true WHERE id = %(i)s", i=E1); check('C8 suspended people store nothing', q('C8', me=E1, hmacs=[H(phone(9102))]) == []); sql("UPDATE users SET suspended = false WHERE id = %(i)s", i=E1)
    cap = val('SELECT count(*) FROM contact_edges WHERE owner_id = %(i)s', i=E1)
    out = q('C8', me=E1, hmacs=nums[:2] + [H(phone(9200)), H(phone(9201))], max_edges=cap)
    check('C8 at the cap: known numbers refresh, new ones are not added', len(out) == 2 and val('SELECT count(*) FROM contact_edges WHERE owner_id = %(i)s', i=E1) == cap, str(len(out)))
    check('C8 nothing is returned in clear', all(isinstance(bytes(x['number_hmac']), bytes) and len(bytes(x['number_hmac'])) == 32 for x in q('C8', me=E1, hmacs=[H(phone(9300))])))
    cols = {r['column_name'] for r in sql("SELECT column_name FROM information_schema.columns WHERE table_name = 'contact_edges'")}
    check('contact_edges holds no names or numbers', cols == {'owner_id', 'number_hmac', 'hmac_version', 'seen_at'}, str(cols))

    # C9
    sql("TRUNCATE follows, blocks, contact_edges"); sql("DELETE FROM users WHERE id > 100 AND phone_hmac IS NOT NULL AND id NOT IN (%(a)s)", a=E1)
    NW, nwc = mkuser(); O = {}
    def owner(name, edge_seen=None, **kw):
        uid, _ = mkuser(notify_contact_joined=True, **kw); O[name] = uid; edge(uid, nwc['phone_hmac'], edge_seen); return uid
    owner('older', NOW - dt.timedelta(days=5)); owner('newer', NOW - dt.timedelta(days=1))
    uid, _ = mkuser(notify_contact_joined=False); edge(uid, nwc['phone_hmac']); O['no_notify'] = uid
    b1 = owner('blocked'); block(b1, NW); b2 = owner('blocked2'); block(NW, b2); f1 = owner('follows'); follow(f1, NW); owner('suspended', suspended=True); owner('minor', age_group='minor')
    sql('UPDATE users SET notify_contact_joined = true WHERE id = %(i)s', i=O['minor'])
    uid, _ = mkuser(); O['nobody_edge'] = uid
    out = [x['owner_id'] for x in q('C9', new_user=NW)]
    check('C9 who is told, newest contact first', out == [O['newer'], O['older']], str(out))
    check('C9 limit', [x['owner_id'] for x in q('C9', new_user=NW, n=1)] == [O['newer']])
    sql("UPDATE users SET discoverable_by_phone = 'nobody' WHERE id = %(i)s", i=NW); check('C9 a person who chose "nobody" is never announced', q('C9', new_user=NW) == [])
    sql("UPDATE users SET discoverable_by_phone = 'mutual' WHERE id = %(i)s", i=NW); check('C9 "mutual" needs the new person to hold the owner number', q('C9', new_user=NW) == [])
    oh = sql('SELECT phone_hmac FROM users WHERE id = %(i)s', i=O['older'])[0]['phone_hmac']; edge(NW, bytes(oh))
    check('C9 ...and then only that owner', [x['owner_id'] for x in q('C9', new_user=NW)] == [O['older']])
    sql("UPDATE users SET discoverable_by_phone = 'nobody' WHERE id = %(i)s", i=NW); check('C9 "nobody" stays silent even when the person holds the owner number', q('C9', new_user=NW) == [])
    sql("UPDATE users SET discoverable_by_phone = 'everyone' WHERE id = %(i)s", i=NW)

    # C10, C11
    o1 = O['newer']; edge(o1, H(phone(9500))); edge(o1, H(phone(9501)))
    other_before = val('SELECT count(*) FROM contact_edges WHERE owner_id <> %(i)s', i=o1)
    sql('UPDATE users SET contacts_sync_enabled = true, contacts_synced_at = now() WHERE id = %(i)s', i=o1)
    out = q('C10', me=o1)
    check('C10 deletes every number and switches the features off', out == [{'edges_deleted': 3, 'users_updated': 1}] and val('SELECT count(*) FROM contact_edges WHERE owner_id = %(i)s', i=o1) == 0)
    r = sql('SELECT contacts_sync_enabled, contacts_synced_at, notify_contact_joined FROM users WHERE id = %(i)s', i=o1)[0]
    check('C10 resets the flags', r == {'contacts_sync_enabled': False, 'contacts_synced_at': None, 'notify_contact_joined': False})
    check('C10 leaves other people alone', val('SELECT count(*) FROM contact_edges WHERE owner_id <> %(i)s', i=o1) == other_before)
    check('C10 twice is fine', q('C10', me=o1) == [{'edges_deleted': 0, 'users_updated': 1}])
    gone = sorted(x['owner_id'] for x in q('C11', me=NW))
    check('C11 erases other people\'s copies of my number', gone == sorted([O['older'], O['no_notify'], O['blocked'], O['blocked2'], O['follows'], O['suspended'], O['minor']]) and val('SELECT count(*) FROM contact_edges WHERE number_hmac = %(h)s', h=psycopg2.Binary(nwc['phone_hmac'])) == 0, str(gone))
    edge(O['older'], H(phone(9600))); q('C6', me=O['older'], more=['music'], less=['food']); sql('DELETE FROM users WHERE id = %(i)s', i=O['older'])
    check('deleting a user removes their contact numbers and interests', val('SELECT count(*) FROM contact_edges WHERE owner_id = %(i)s', i=O['older']) == 0 and val('SELECT count(*) FROM user_interests WHERE user_id = %(i)s', i=O['older']) == 0)

    # C12
    sql("TRUNCATE signup_sessions CASCADE; TRUNCATE signup_cooldowns; TRUNCATE contact_edges")
    s_old = str(session(2000)['session_id']); s_new = str(session(2001)['session_id'])
    sql("UPDATE signup_sessions SET username = 'old_one' WHERE id = %(s)s::uuid", s=s_old); q('C3a', sid=s_old, username='old_one'); q('C3b', sid=s_old, username='old_one')
    sql("UPDATE signup_sessions SET expires_at = now() - interval '1 minute' WHERE id = %(s)s::uuid", s=s_old)
    sql("INSERT INTO signup_cooldowns VALUES (%(a)s,'phone', now() - interval '2 days'), (%(b)s,'phone', now() - interval '1 hour'), (%(c)s,'phone', now() + interval '1 hour')", a=psycopg2.Binary(b'a'), b=psycopg2.Binary(b'b'), c=psycopg2.Binary(b'c'))
    edge(E1, H(phone(9700)), NOW - dt.timedelta(days=91)); edge(E1, H(phone(9701)), NOW - dt.timedelta(days=89))
    out = q('C12')
    check('C12 counts', out == [{'sessions': 1, 'cooldowns': 1, 'edges': 1}], str(out))
    check('C12 keeps the live ones', val('SELECT count(*) FROM signup_sessions') == 1 and val('SELECT count(*) FROM signup_cooldowns') == 2 and val('SELECT count(*) FROM contact_edges') == 1 and val('SELECT count(*) FROM username_reservations') == 0)

    # rollback
    cur.execute(read('rollback.sql').replace('DROP COLUMN IF EXISTS username, ', ''))      # Phase 0 edit: username existed before signup.sql, so it stays
    cols = {r['column_name'] for r in sql("SELECT column_name FROM information_schema.columns WHERE table_name = 'users'")}
    tabs = {r['table_name'] for r in sql("SELECT table_name FROM information_schema.tables WHERE table_schema = 'public'")}
    check('rollback removes every new table and column', tabs == {'users', 'follows', 'blocks', 'suggestion_dismissals'} and cols == {'id', 'created_at', 'followers_count', 'suspended', 'suggest_opt_out', 'age_group', 'username', 'last_seen'}, str(sorted(cols)))
    check('rollback removes the new indexes', val("SELECT count(*) FROM pg_indexes WHERE indexname IN ('users_username_lower_uq', 'users_phone_hmac_uq')") == 0)
    check('rollback keeps the old accounts', val('SELECT count(*) FROM users WHERE username IN (%(a)s, %(b)s)', a='Legacy_User', b='ADMIN') == 2)
    check('migration can be applied again after rollback', not fails(read('signup.sql')))
    conn.close()
    return res['fail']

MUT = [
 ('C1 cooldown ignored', 'queries.sql', "WHERE c.blocked_until > now() AND c.key_hash IN (:phone_hmac::bytea, :device_hash::bytea)", "WHERE false AND c.key_hash IN (:phone_hmac::bytea, :device_hash::bytea)"),
 ('C1 expired cooldown blocks', 'queries.sql', "c.blocked_until > now() AND", "true AND"),
 ('C1 device not checked', 'queries.sql', "c.key_hash IN (:phone_hmac::bytea, :device_hash::bytea)", "c.key_hash IN (:phone_hmac::bytea)"),
 ('C1 existing account allowed', 'queries.sql', "WHERE NOT EXISTS (SELECT 1 FROM cool) AND NOT EXISTS (SELECT 1 FROM existing)\n  RETURNING id, expires_at", "WHERE NOT EXISTS (SELECT 1 FROM cool)\n  RETURNING id, expires_at"),
 ('C1 old sessions kept', 'queries.sql', "DELETE FROM signup_sessions WHERE phone_hmac = :phone_hmac::bytea\n     AND NOT EXISTS (SELECT 1 FROM cool) AND NOT EXISTS (SELECT 1 FROM existing)", "DELETE FROM signup_sessions WHERE false"),
 ('C1 old sessions deleted while cooling', 'queries.sql', "DELETE FROM signup_sessions WHERE phone_hmac = :phone_hmac::bytea\n     AND NOT EXISTS (SELECT 1 FROM cool) AND NOT EXISTS (SELECT 1 FROM existing)", "DELETE FROM signup_sessions WHERE phone_hmac = :phone_hmac::bytea"),
 ('C2 reserved not listed', 'queries.sql', "WHEN EXISTS (SELECT 1 FROM reserved_usernames r WHERE r.skeleton = username_skeleton(t.u)) THEN 'reserved'", ""),
 ('C2 case sensitive', 'queries.sql', "WHERE lower(x.username) = t.u) THEN 'taken'", "WHERE x.username = t.u) THEN 'taken'"),
 ('C2 own hold listed', 'queries.sql', "AND v.session_id <> :sid::uuid) THEN 'held'", ") THEN 'held'"),
 ('C2 expired hold listed', 'queries.sql', "WHERE v.username = t.u AND v.expires_at > now()", "WHERE v.username = t.u"),
 ('C3a keeps old pick', 'queries.sql', "WHERE session_id = :sid::uuid OR (username = :username AND expires_at <= now())", "WHERE (username = :username AND expires_at <= now())"),
 ('C3a keeps expired hold', 'queries.sql', "OR (username = :username AND expires_at <= now())", "OR false"),
 ('C3b session expiry', 'queries.sql', "WHERE s.id = :sid::uuid AND s.expires_at > now()\n   AND NOT EXISTS (SELECT 1 FROM users x WHERE lower(x.username) = :username)", "WHERE s.id = :sid::uuid\n   AND NOT EXISTS (SELECT 1 FROM users x WHERE lower(x.username) = :username)"),
 ('C3b taken names', 'queries.sql', "   AND NOT EXISTS (SELECT 1 FROM users x WHERE lower(x.username) = :username)\n   AND NOT EXISTS (SELECT 1 FROM reserved_usernames r WHERE r.skeleton = username_skeleton(:username))\nON CONFLICT", "   AND NOT EXISTS (SELECT 1 FROM reserved_usernames r WHERE r.skeleton = username_skeleton(:username))\nON CONFLICT"),
 ('C3b reserved names', 'queries.sql', "   AND NOT EXISTS (SELECT 1 FROM reserved_usernames r WHERE r.skeleton = username_skeleton(:username))\nON CONFLICT", "ON CONFLICT"),
 ('C3b hold is 10 hours', 'queries.sql', "now() + interval '10 minutes'", "now() + interval '10 hours'"),
 ('C4 age 12', 'queries.sql', "birth_date <= :today::date - interval '13 years'", "birth_date <= :today::date - interval '12 years'"),
 ('C4 adult at 17', 'queries.sql', "CASE WHEN s.birth_date <= :today::date - interval '18 years' THEN 'adult'", "CASE WHEN s.birth_date <= :today::date - interval '17 years' THEN 'adult'"),
 ('C4 minor default', 'queries.sql', "THEN :adult_default ELSE 'nobody' END", "THEN :adult_default ELSE :adult_default END"),
 ('C4 reservation ignored', 'queries.sql', "FROM s WHERE EXISTS (SELECT 1 FROM r)", "FROM s"),
 ('C4 reservation expiry ignored', 'queries.sql', "AND v.username = s.username WHERE v.expires_at > now()", "AND v.username = s.username"),
 ('C4 session expiry ignored', 'queries.sql', "WHERE id = :sid::uuid AND expires_at > now() AND first_name", "WHERE id = :sid::uuid AND first_name"),
 ('C4 session kept', 'queries.sql', "DELETE FROM signup_sessions WHERE id = :sid::uuid AND EXISTS (SELECT 1 FROM ins)", "DELETE FROM signup_sessions WHERE false"),
 ('C4 session deleted even without account', 'queries.sql', "DELETE FROM signup_sessions WHERE id = :sid::uuid AND EXISTS (SELECT 1 FROM ins)", "DELETE FROM signup_sessions WHERE id = :sid::uuid"),
 ('C4 username from session not matched', 'queries.sql', "JOIN s ON v.session_id = s.id AND v.username = s.username", "JOIN s ON v.session_id = s.id"),
 ('C5 device not blocked', 'queries.sql', "(VALUES (d.phone_hmac, 'phone'), (d.device_hash, 'device'))", "(VALUES (d.phone_hmac, 'phone'))"),
 ('C5 session kept', 'queries.sql', "DELETE FROM signup_sessions WHERE id = :sid::uuid RETURNING phone_hmac, device_hash\n)\nINSERT INTO signup_cooldowns", "SELECT phone_hmac, device_hash FROM signup_sessions WHERE id = :sid::uuid\n)\nINSERT INTO signup_cooldowns"),
 ('C5 shortens block', 'queries.sql', "GREATEST(signup_cooldowns.blocked_until, EXCLUDED.blocked_until)", "EXCLUDED.blocked_until"),
 ('C6 old topics kept', 'queries.sql', "DELETE FROM user_interests ui WHERE ui.user_id = :me AND NOT EXISTS", "DELETE FROM user_interests ui WHERE false AND NOT EXISTS"),
 ('C6 inactive topics accepted', 'queries.sql', "ON t.id = k.id AND t.active", "ON t.id = k.id"),
 ('C6 more wins', 'queries.sql', "ORDER BY k.id, (k.kind = 'less') DESC", "ORDER BY k.id, (k.kind = 'less') ASC"),
 ('C6 deletes other people', 'queries.sql', "ui.user_id = :me AND NOT EXISTS", "ui.user_id <> :me AND NOT EXISTS"),
 ('C7 suspended shown', 'queries.sql', "WHERE NOT me.suspended AND u.id <> me.id AND NOT u.suspended", "WHERE NOT me.suspended AND u.id <> me.id"),
 ('C7 viewer suspended allowed', 'queries.sql', "WHERE NOT me.suspended AND u.id <> me.id", "WHERE u.id <> me.id"),
 ('C7 self shown', 'queries.sql', "AND u.id <> me.id AND NOT u.suspended", "AND NOT u.suspended"),
 ('C7 age groups mixed', 'queries.sql', "   AND u.age_group = me.age_group\n   AND u.discoverable_by_phone <> 'nobody'", "   AND u.discoverable_by_phone <> 'nobody'"),
 ('C7 nobody shown', 'queries.sql', "   AND u.discoverable_by_phone <> 'nobody'\n   AND (u.discoverable_by_phone = 'everyone'", "   AND (u.discoverable_by_phone = 'everyone'"),
 ('C7 mutual ignored', 'queries.sql', "   AND (u.discoverable_by_phone = 'everyone'\n        OR EXISTS (SELECT 1 FROM contact_edges e WHERE e.owner_id = u.id AND e.number_hmac = me.phone_hmac))", ""),
 ('C7 mutual direction', 'queries.sql', "WHERE e.owner_id = u.id AND e.number_hmac = me.phone_hmac))\n   AND NOT EXISTS (SELECT 1 FROM follows", "WHERE e.owner_id = me.id AND e.number_hmac = u.phone_hmac))\n   AND NOT EXISTS (SELECT 1 FROM follows"),
 ('C7 following shown', 'queries.sql', "   AND NOT EXISTS (SELECT 1 FROM follows f WHERE f.follower_id = me.id AND f.followee_id = u.id)\n   AND NOT EXISTS (SELECT 1 FROM blocks b WHERE (b.blocker_id = me.id", "   AND NOT EXISTS (SELECT 1 FROM blocks b WHERE (b.blocker_id = me.id"),
 ('C7 pending shown', 'queries.sql', "AND NOT EXISTS (SELECT 1 FROM follows f WHERE f.follower_id = me.id AND f.followee_id = u.id)\n   AND NOT EXISTS (SELECT 1 FROM blocks b WHERE (b.blocker_id = me.id", "AND NOT EXISTS (SELECT 1 FROM follows f WHERE f.follower_id = me.id AND f.followee_id = u.id AND f.status = 'accepted')\n   AND NOT EXISTS (SELECT 1 FROM blocks b WHERE (b.blocker_id = me.id"),
 ('C7 one-way block', 'queries.sql', "WHERE (b.blocker_id = me.id AND b.blocked_id = u.id) OR (b.blocker_id = u.id AND b.blocked_id = me.id))\n   AND NOT EXISTS (SELECT 1 FROM suggestion_dismissals", "WHERE (b.blocker_id = me.id AND b.blocked_id = u.id))\n   AND NOT EXISTS (SELECT 1 FROM suggestion_dismissals"),
 ('C7 blocked-me shown', 'queries.sql', "OR (b.blocker_id = u.id AND b.blocked_id = me.id))\n   AND NOT EXISTS (SELECT 1 FROM suggestion_dismissals", ")\n   AND NOT EXISTS (SELECT 1 FROM suggestion_dismissals"),
 ('C7 dismissals ignored', 'queries.sql', "AND (d.forever OR d.dismissed_at > now() - interval '60 days'))\n ORDER BY h.ord", "AND false)\n ORDER BY h.ord"),
 ('C7 dismissal forever', 'queries.sql', "AND (d.forever OR d.dismissed_at > now() - interval '60 days'))\n ORDER BY h.ord", "AND (d.dismissed_at > now() - interval '60 days'))\n ORDER BY h.ord"),
 ('C7 dismissal window', 'queries.sql', "AND (d.forever OR d.dismissed_at > now() - interval '60 days'))\n ORDER BY h.ord", "AND (d.forever))\n ORDER BY h.ord"),
 ('C7 index off by one', 'queries.sql', "(h.ord - 1)::int", "h.ord::int"),
 ('C7 wrong order', 'queries.sql', "ORDER BY h.ord\n LIMIT :n;", "ORDER BY u.id\n LIMIT :n;"),
 ('C7 version ignored', 'queries.sql', "u.phone_hmac = h.hm AND u.phone_hmac_version = :version::smallint", "u.phone_hmac = h.hm"),
 ('C8 flags ignored', 'queries.sql', "   AND (me.notify_contact_joined OR me.discoverable_by_phone = 'mutual')\n", ""),
 ('C8 sync flag ignored', 'queries.sql', "AND NOT me.suspended AND me.contacts_sync_enabled\n", "AND NOT me.suspended\n"),
 ('C8 own number stored', 'queries.sql', "   AND x.h IS DISTINCT FROM me.phone_hmac\n", ""),
 ('C8 cap ignored', 'queries.sql', "OR (SELECT count(*) FROM contact_edges c WHERE c.owner_id = me.id) < :max_edges)", "OR true)"),
 ('C8 cap blocks refresh', 'queries.sql', "(EXISTS (SELECT 1 FROM contact_edges k WHERE k.owner_id = me.id AND k.number_hmac = x.h)          -- numbers we already hold are always refreshed\n        OR (SELECT", "((SELECT"),
 ('C8 no refresh', 'queries.sql', "DO UPDATE SET seen_at = now(), hmac_version = EXCLUDED.hmac_version", "DO UPDATE SET hmac_version = EXCLUDED.hmac_version"),
 ('C9 no notify flag', 'queries.sql', "   AND o.notify_contact_joined AND NOT o.suspended AND NOT n.suspended", "   AND NOT o.suspended AND NOT n.suspended"),
 ('C9 nobody announced', 'queries.sql', "   AND n.discoverable_by_phone <> 'nobody'\n   AND (n.discoverable_by_phone = 'everyone'", "   AND (n.discoverable_by_phone = 'everyone'"),
 ('C9 mutual ignored', 'queries.sql', "        OR EXISTS (SELECT 1 FROM contact_edges back WHERE back.owner_id = n.id AND back.number_hmac = o.phone_hmac))", "        OR true)"),
 ('C9 age groups mixed', 'queries.sql', "   AND o.age_group = n.age_group\n", ""),
 ('C9 follows ignored', 'queries.sql', "   AND NOT EXISTS (SELECT 1 FROM follows f WHERE f.follower_id = o.id AND f.followee_id = n.id)\n", ""),
 ('C9 blocks ignored', 'queries.sql', "   AND NOT EXISTS (SELECT 1 FROM blocks b WHERE (b.blocker_id = o.id AND b.blocked_id = n.id) OR (b.blocker_id = n.id AND b.blocked_id = o.id))\n", ""),
 ('C9 order', 'queries.sql', "ORDER BY e.seen_at DESC, o.id", "ORDER BY e.seen_at ASC, o.id"),
 ('C10 numbers kept', 'queries.sql', "WITH e AS (DELETE FROM contact_edges WHERE owner_id = :me RETURNING 1)", "WITH e AS (SELECT 1 FROM contact_edges WHERE owner_id = :me)"),
 ('C10 flags kept', 'queries.sql', "SET contacts_sync_enabled = false, contacts_synced_at = NULL, notify_contact_joined = false", "SET contacts_sync_enabled = false, contacts_synced_at = NULL"),
 ('C10 deletes everyone', 'queries.sql', "DELETE FROM contact_edges WHERE owner_id = :me RETURNING 1", "DELETE FROM contact_edges RETURNING 1"),
 ('C11 does nothing', 'queries.sql', "DELETE FROM contact_edges WHERE number_hmac = (SELECT phone_hmac FROM users WHERE id = :me) RETURNING owner_id;", "DELETE FROM contact_edges WHERE false RETURNING owner_id;"),
 ('C12 keeps old edges', 'queries.sql', "DELETE FROM contact_edges WHERE seen_at < now() - interval '90 days'", "DELETE FROM contact_edges WHERE false"),
 ('C12 deletes live sessions', 'queries.sql', "DELETE FROM signup_sessions WHERE expires_at < now()", "DELETE FROM signup_sessions WHERE true"),
 ('schema: minors discoverable', 'signup.sql', "CHECK (age_group <> 'minor' OR discoverable_by_phone = 'nobody')", "CHECK (true)"),
 ('schema: default everyone', 'signup.sql', "discoverable_by_phone text NOT NULL DEFAULT 'nobody'", "discoverable_by_phone text NOT NULL DEFAULT 'everyone'"),
 ('schema: username case-sensitive', 'signup.sql', "ON users (lower(username))", "ON users (username)"),
 ('schema: phone not unique', 'signup.sql', "CREATE UNIQUE INDEX IF NOT EXISTS users_phone_hmac_uq", "CREATE INDEX IF NOT EXISTS users_phone_hmac_uq"),
 ('schema: skeleton digits', 'signup.sql', "'01345789i', 'oleastbgl'", "'0134578i', 'oleastbl'"),
 ('schema: skeleton rn', 'signup.sql', ", 'rn', 'm'), 'vv', 'w')", "), 'vv', 'w')"),
 ('schema: reserved list short', 'signup.sql', "'nibras', 'nibrasapp'", "'nibrasapp'"),
 ('schema: username length', 'signup.sql', "'^[a-z0-9._]{3,30}$' AND NEW.username", "'^[a-z0-9._]{2,30}$' AND NEW.username"),
 ('schema: username edge', 'signup.sql', "AND NEW.username !~ '^[._]' AND NEW.username !~ '[._]$'", ""),
 ('schema: double dot', 'signup.sql', "AND NEW.username !~ '\\.\\.'", ""),
 ('schema: digits', 'signup.sql', "<= 6) THEN", "<= 7) THEN"),
 ('schema: bypass always on', 'signup.sql', "coalesce(current_setting('nibras.allow_reserved', true), '') <> 'on'", "true"),
 ('schema: trigger on every update', 'signup.sql', "IF NEW.username IS NULL OR (TG_OP = 'UPDATE' AND NEW.username IS NOT DISTINCT FROM OLD.username) THEN RETURN NEW; END IF;", "IF NEW.username IS NULL THEN RETURN NEW; END IF;"),
 ('schema: full name', 'signup.sql', "first_name || ' ' || last_name END", "first_name || last_name END"),
 ('schema: reservations not cascaded', 'signup.sql', "session_id uuid NOT NULL REFERENCES signup_sessions(id) ON DELETE CASCADE", "session_id uuid NOT NULL REFERENCES signup_sessions(id)"),
 ('schema: edges not cascaded', 'signup.sql', "owner_id     bigint NOT NULL REFERENCES users(id) ON DELETE CASCADE", "owner_id     bigint NOT NULL REFERENCES users(id)"),
 ('schema: interests not cascaded', 'signup.sql', "user_id   bigint NOT NULL REFERENCES users(id) ON DELETE CASCADE", "user_id   bigint NOT NULL REFERENCES users(id)"),
 ('schema: edge has a name column', 'signup.sql', "  hmac_version smallint NOT NULL,\n  seen_at", "  hmac_version smallint NOT NULL, contact_name text,\n  seen_at"),
 ('rollback: leaves tables', 'rollback.sql', "DROP TABLE IF EXISTS contact_edges;", ""),
 ('rollback: leaves columns', 'rollback.sql', "DROP COLUMN IF EXISTS onboarding_step, ", ""),
]

def main():
    if '--mutants' not in sys.argv:
        f = run(blocks(read('queries.sql')), verbose='-v' in sys.argv); print('FAILED' if f else 'ALL PASSED', f); sys.exit(1 if f else 0)
    only = [a for a in sys.argv[1:] if not a.startswith('-')]
    todo = [m for m in MUT if not only or any(o in m[0] for o in only)]
    orig = {n: read(n) for n in ('queries.sql', 'signup.sql', 'rollback.sql')}; caught = 0; bad = []
    try:
        for name, fname, old, new in todo:
            if orig[fname].count(old) != 1: print('BADPATTERN', name, orig[fname].count(old)); bad.append(name); continue
            open(os.path.join(HERE, fname), 'w').write(orig[fname].replace(old, new, 1))
            try: f = run(blocks(read('queries.sql')))
            except Exception as e: f = 1
            if f: caught += 1; print('CAUGHT  ', name, flush=True)
            else: bad.append(name); print('SURVIVED', name, flush=True)
            for n, t in orig.items(): open(os.path.join(HERE, n), 'w').write(t)
    finally:
        for n, t in orig.items(): open(os.path.join(HERE, n), 'w').write(t)
    print(f'{caught} of {len(todo)} mutants caught'); sys.exit(0 if caught == len(todo) else 1)
main()
