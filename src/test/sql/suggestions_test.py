#!/usr/bin/env python3
"""
SQL tests for change set 037 (suggested accounts) and the queries in SuggestionQueries.java.
nibras-mobile docs/suggestions/BRIEF.md Appendix D-G, mapped to the real schema (docs/suggestions/PHASE0_REPORT.md).

It runs the REAL SQL: the table definitions from the baseline and change sets 006/019/024, the 037 change set and its
rollback, and the statements copied out of SuggestionQueries.java at run time (a changed query is what gets tested).
Standard library only; talks to PostgreSQL through `psql`. Synthetic accounts only, no real data.

It creates its OWN throwaway database (nibras_suggestions_test_<pid>) and drops it at the end. It never touches any
other database.  Usage:  python3 -I src/test/sql/suggestions_test.py [--mutants]
"""
import datetime, os, random, re, subprocess, sys, uuid

ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), '..', '..', '..'))
DB = f"nibras_suggestions_test_{os.getpid()}"
OK = FAIL = 0
QUIET = False

def read(rel): return open(os.path.join(ROOT, rel), encoding='utf-8').read()

def psql(script, check=True):
    r = subprocess.run(['psql', '-X', '-q', '-v', 'ON_ERROR_STOP=1', '-At', '-F', '|', '-d', DB, '-f', '-'],
                       input=script, capture_output=True, text=True)
    if check and r.returncode != 0: raise RuntimeError(r.stderr.strip()[:600])
    return r
def rows(script): return [l for l in psql(script).stdout.splitlines() if l != '']
def one(script):
    r = rows(script); return r[0] if r else None

def check(name, cond, extra=''):
    global OK, FAIL
    if cond: OK += 1; QUIET or print('PASS', name)
    else: FAIL += 1; QUIET or print('FAIL', name, extra)

# ── the real SQL ──────────────────────────────────────────────────────────────────────────────────────────────────
base = read('src/main/resources/db/changelog/sql/001-baseline-schema.sql')
def table(name):
    m = re.search(r'    create table %s \((.*?)\n    \);' % name, base, re.S); assert m, name
    return 'create table %s (%s\n);' % (name, m.group(1))
yml = read('src/main/resources/db/changelog/changes/037-suggestions.yaml')
FWD = re.search(r'sql: \|\n(.*?)\n      rollback:', yml, re.S).group(1)
BACK = re.search(r'rollback:.*?sql: \|\n(.*)$', yml, re.S).group(1)
priv = read('src/main/resources/db/changelog/changes/024-private-accounts.yaml')
PRIV = [m for m in re.findall(r'(CREATE TABLE IF NOT EXISTS (?:user_account_privacy|follow_requests) \(.*?\n\s*\);)', priv, re.S)]
JAVA = read('src/main/java/ak/dev/nibras/app/suggestions/data/SuggestionQueries.java')
def q(name):
    m = re.search(r'static final String %s = """\n(.*?)""";' % name, JAVA, re.S); assert m, name; return m.group(1)
Q = {n: q(n) for n in ['S1_FRIENDS_OF_FRIENDS', 'S2_FOLLOW_BACK', 'S3_POPULAR', 'S_INTERESTS', 'S4_DISMISS',
                       'UNDO_DISMISS', 'CLEAR_DISMISSALS', 'S5_LEDGER', 'S6_RECORD', 'FACTS', 'FOLLOWER_COUNTS',
                       'UPSERT_STATS', 'DROP_STALE_STATS', 'UPSERT_SETTINGS', 'SETTINGS', 'S7_FRIEND_JOINED',
                       'S8_AUDIENCE']}

NOW = datetime.datetime.now().replace(microsecond=0)
def ts(dt): return dt.strftime('%Y-%m-%d %H:%M:%S')
def bind(sql, **p):
    p.setdefault('now', ts(NOW))
    def lit(v):
        if v is None: return 'NULL'
        if isinstance(v, bool): return 'true' if v else 'false'
        if isinstance(v, (int, float)): return repr(v)
        if isinstance(v, (list, tuple)): return ', '.join(lit(x) for x in v) if v else 'NULL'
        return "'" + str(v).replace("'", "''") + "'"
    return re.sub(r'(?<![:\w]):([a-z_]+)\b', lambda m: lit(p[m.group(1)]), sql).strip().rstrip(';') + ';'

# ── fixtures (synthetic) ──────────────────────────────────────────────────────────────────────────────────────────
def users(n, age_days=200, avatar=True, **kw):
    ids = [str(uuid.uuid4()) for _ in range(n)]
    vals, prof = [], []
    for u in ids:
        h = u[:8]
        created = ts(NOW - datetime.timedelta(days=age_days))
        vals.append(f"('{u}','u{h}','F','L','{h}@example.test','USER','EN','{created}','{created}',true,true,true,true,true,"
                    f"{str(kw.get('unlocked', True)).lower()},true,{str(kw.get('enabled', True)).lower()},false,"
                    f"{('NULL' if kw.get('suspended_until') is None else repr(ts(kw['suspended_until'])))},"
                    f"{('NULL' if kw.get('deleted') is None else repr(ts(NOW)))})")
        prof.append(f"('{uuid.uuid4()}','{u}',0,false,{str(kw.get('locked', False)).lower()},0,'EN','{created}',0,0,0,'{created}',"
                    f"{('$$https://cdn.example.test/a.jpg$$' if avatar else 'NULL')},{repr(kw['location']) if kw.get('location') else 'NULL'})")
    psql("INSERT INTO users (id,username,fname,lname,email,role,preferred_language,created_at,updated_at,"
         "email_mentions_enabled,email_notifications_enabled,email_social_enabled,email_system_enabled,"
         "is_account_non_expired,is_account_non_locked,is_credentials_non_expired,is_enabled,two_factor_enabled,"
         "suspended_until,deleted_at) VALUES " + ','.join(vals) + ";\n"
         "INSERT INTO user_profiles (id,user_id,fatwa_count,is_for_hire,is_profile_locked,research_count,content_language,"
         "created_at,follower_count,following_count,profile_views,updated_at,avatar_url,location) VALUES " + ','.join(prof) + ';')
    return ids
def user(**kw): return users(1, **kw)[0]

def follow(pairs, at=None):
    if not pairs: return
    vals = []
    for i, (a, b) in enumerate(pairs):
        t = ts(at if at is not None else NOW - datetime.timedelta(seconds=len(pairs) - i))
        vals.append(f"('{t}','{t}','{t}','{a}','{b}')")
    for k in range(0, len(vals), 2000):
        psql("INSERT INTO user_follows (created_at,followed_at,updated_at,follower_id,following_id) VALUES "
             + ','.join(vals[k:k + 2000]) + ' ON CONFLICT DO NOTHING;')
def block(a, b): psql(f"INSERT INTO user_blocks (blocked_at,created_at,updated_at,blocker_id,blocked_id) VALUES (now(),now(),now(),'{a}','{b}');")
def request(a, b): psql(f"INSERT INTO follow_requests (requester_id,target_id) VALUES ('{a}','{b}');")
def opt_out(a): psql(bind(Q['UPSERT_SETTINGS'], me=a, suggest_me=False, follow_back=True, friend_joined=True, weekly=True,
                          popular_pick=False, quiet_start=22, quiet_end=8, time_zone=None))
def dismiss(me, c, forever=False, days_ago=0):
    psql(bind(Q['S4_DISMISS'], me=me, cand=c, forever=forever))
    if days_ago: psql(f"UPDATE suggestion_dismissals SET dismissed_at = now() - interval '{days_ago} days' WHERE user_id='{me}' AND candidate_id='{c}';")
def report(target, n, days_ago=1):
    for _ in range(n):
        psql(f"INSERT INTO reports (id,created_at,updated_at,reporter_id,state,target_type,target_id,reason,group_key) VALUES "
             f"('{uuid.uuid4()}','{ts(NOW - datetime.timedelta(days=days_ago))}',now(),'{uuid.uuid4()}','SUBMITTED','USER','{target}','SPAM','g');")
def stats(u, followers, posts, eng): psql(bind(Q['UPSERT_STATS'], user_id=u, followers=followers, posts=posts, engagement=eng))

def s1(me, n=500, pre=''): return [(r.split('|')[0], int(r.split('|')[1])) for r in rows(pre + bind(Q['S1_FRIENDS_OF_FRIENDS'], me=me, n=n))]
def s1_ids(me): return [c for c, _ in s1(me)]
def s2(me, at=None, cid=None, n=50): return [r.split('|') for r in rows(bind(Q['S2_FOLLOW_BACK'], me=me, cur_at=at, cur_id=cid, n=n))]
def s3(me, cc=None, cid=None, n=20): return [r.split('|') for r in rows(bind(Q['S3_POPULAR'], me=me, cur_count=cc, cur_id=cid, n=n))]
def facts(me, ids):
    cols = ['id', 'created_at', 'suspended', 'opted_out', 'is_private', 'locked', 'has_avatar', 'following', 'follows_viewer',
            'requested', 'blocked', 'restricted', 'dismissed_at', 'forever', 'reports_30d', 'followers', 'posts_30d',
            'engagement_rate', 'location']
    return {r.split('|')[0]: dict(zip(cols, r.split('|'))) for r in rows(bind(Q['FACTS'], me=me, ids=list(ids)))}

def schema():
    psql('\n'.join(table(t) for t in ['users', 'user_profiles', 'user_follows', 'user_blocks', 'user_restrictions',
                                       'reports', 'suggestion_dismissals'])
         + "\nALTER TABLE users ADD COLUMN IF NOT EXISTS suspended_until timestamp(6);\n"
         + "CREATE INDEX idx_follow_follower_at ON user_follows (follower_id, followed_at DESC);\n"
         + "CREATE INDEX idx_follow_following_at ON user_follows (following_id, followed_at DESC);\n"
         + "CREATE INDEX idx_block_blocked ON user_blocks (blocked_id);\n"
         + "CREATE TABLE tags (id bigserial PRIMARY KEY);\n"
         + "CREATE TABLE tag_follows (user_id uuid NOT NULL, tag_id bigint NOT NULL REFERENCES tags(id), created_at timestamptz NOT NULL DEFAULT now(), PRIMARY KEY (user_id, tag_id));\n"
         + '\n'.join(PRIV))

# ── the checks ────────────────────────────────────────────────────────────────────────────────────────────────────
def checks():
    me = user()
    # a small graph: me follows f1..f3; each follows candidates with a known count
    f = users(3); follow([(me, x) for x in f])
    c3, c2, c1 = users(3)
    follow([(f[0], c3), (f[1], c3), (f[2], c3), (f[0], c2), (f[1], c2), (f[0], c1)])
    got = s1(me)
    check('S1 counts mutuals and ranks by them', got[:3] == [(c3, 3), (c2, 2), (c1, 1)], got)
    check('S1 never returns the viewer', me not in s1_ids(me))
    follow([(f[0], me)])
    check('S1 never returns the viewer even when a friend follows them', me not in s1_ids(me))
    check('S1 never returns someone already followed', not set(f) & set(s1_ids(me)))

    def excluded_by(name, make, expect_gone=True):
        c = user(**make.get('user', {}))
        follow([(f[0], c)])
        if 'after' in make: make['after'](c)
        present = c in s1_ids(me)
        check(f'S1 {name}', present != expect_gone, f'present={present}')
        return c
    excluded_by('drops an account the viewer blocked', {'after': lambda c: block(me, c)})
    excluded_by('drops an account that blocked the viewer', {'after': lambda c: block(c, me)})
    excluded_by('drops a pending request', {'after': lambda c: request(me, c)})
    excluded_by('drops a suspended account', {'user': {'suspended_until': NOW + datetime.timedelta(days=3)}})
    excluded_by('keeps an account whose suspension ended', {'user': {'suspended_until': NOW - datetime.timedelta(days=1)}}, expect_gone=False)
    excluded_by('drops a disabled account', {'user': {'enabled': False}})
    excluded_by('drops a locked (banned) account', {'user': {'unlocked': False}})
    excluded_by('drops a deleted account', {'user': {'deleted': True}})
    excluded_by('drops an account that opted out', {'after': opt_out})
    excluded_by('drops an X dismissal from 59 days ago', {'after': lambda c: dismiss(me, c, days_ago=59)})
    excluded_by('brings back an X dismissal after 61 days', {'after': lambda c: dismiss(me, c, days_ago=61)}, expect_gone=False)
    excluded_by('keeps "Don\'t suggest again" forever', {'after': lambda c: dismiss(me, c, forever=True, days_ago=400)})
    excluded_by('a later X never undoes "forever"', {'after': lambda c: (dismiss(me, c, forever=True, days_ago=400), dismiss(me, c, forever=False))})

    # the 500-most-recent rule and a brute-force comparison on a random graph
    random.seed(7)
    v = user(); pool = users(700); cands = users(120)
    old = pool[:200]; recent = pool[200:]
    follow([(v, x) for x in old], at=NOW - datetime.timedelta(days=300))
    follow([(v, x) for x in recent])
    edges = set()
    for x in pool:
        for c in random.sample(cands, random.randint(0, 12)): edges.add((x, c))
    follow(sorted(edges))
    recent500 = set(recent)
    brute = {}
    for (x, c) in edges:
        if x in recent500: brute[c] = brute.get(c, 0) + 1
    expect = sorted(brute.items(), key=lambda kv: (-kv[1], kv[0]))
    got = [(c, n) for c, n in s1(v, n=1000) if c in set(cands)]
    check('S1 equals a brute-force count over the 500 most recent follows', got == expect, f'{got[:3]} vs {expect[:3]}')
    # The same with index scans off: the "500 most recent" must come from the query's ORDER BY, not an index's order.
    noidx = 'SET enable_indexscan = off; SET enable_indexonlyscan = off; SET enable_bitmapscan = off;\n'
    got = [(c, n) for c, n in s1(v, n=1000, pre=noidx) if c in set(cands)]
    check('S1 picks the 500 most recent by its own ORDER BY, whatever the plan', got == expect, f'{got[:3]} vs {expect[:3]}')
    only_old = [c for c in cands if any((x, c) in edges for x in old) and c not in brute]
    check('S1 ignores follows older than the 500 most recent', not set(only_old) & set(s1_ids(v)))

    # S2 follow back: newest first, keyset with equal timestamps, no gap, no duplicate
    w = user(); fans = users(45)
    same = NOW - datetime.timedelta(hours=1)
    follow([(x, w) for x in fans[:30]], at=same)          # 30 with the very same followed_at
    follow([(x, w) for x in fans[30:]])
    follow([(w, fans[0])]); block(fans[1], w); request(w, fans[2])
    seen, at, cid = [], None, None
    while True:
        page = s2(w, at, cid, n=7)
        if not page: break
        seen += [p[0] for p in page]; at, cid = page[-1][1], page[-1][0]
    expect = set(fans) - {fans[0], fans[1], fans[2]}
    check('S2 pages every follower exactly once (equal timestamps)', len(seen) == len(set(seen)) == len(expect) and set(seen) == expect,
          f'{len(seen)} {len(set(seen))} {len(expect)}')
    check('S2 drops people the viewer already follows back, blocked and requested', not {fans[0], fans[1], fans[2]} & set(seen))
    first = s2(w, n=1)[0][0]
    check('S2 is newest first', first in fans[30:])

    # S3 popular: boundaries and keyset
    p = user()
    def famous(name, followers=5000, age=200, posts=10, eng=0.05, avatar=True, expect=True, after=None):
        u = user(age_days=age, avatar=avatar); stats(u, followers, posts, eng)
        if after: after(u)
        present = any(r[0] == u for r in s3(p, n=2000))
        check(f'S3 {name}', present == expect, f'present={present}')
    famous('takes 1,000 followers', followers=1000)
    famous('refuses 999 followers', followers=999, expect=False)
    famous('takes an account 30 days old', age=30)
    famous('refuses an account 29 days old', age=29, expect=False)
    famous('takes 4 posts in 30 days', posts=4)
    famous('refuses 3 posts in 30 days', posts=3, expect=False)
    famous('takes 1% engagement', eng=0.01)
    famous('refuses 0.99% engagement (bought followers)', eng=0.0099, expect=False)
    famous('refuses an account with no avatar', avatar=False, expect=False)
    famous('refuses an account the viewer follows', after=lambda u: follow([(p, u)]), expect=False)
    famous('refuses a blocked account', after=lambda u: block(u, p), expect=False)
    famous('refuses an opted-out account', after=opt_out, expect=False)
    famous('refuses a dismissed account', after=lambda u: dismiss(p, u), expect=False)
    big = users(40)
    for i, u in enumerate(big): stats(u, 2000 if i < 25 else 3000 + i, 10, 0.05)
    seen, cc, cid = [], None, None
    while True:
        page = s3(p, cc, cid, n=6)
        if not page: break
        seen += [r[0] for r in page]; cc, cid = int(page[-1][1]), page[-1][0]
    check('S3 pages with no gap and no duplicate, many equal counts', len(seen) == len(set(seen)) and set(big) <= set(seen), f'{len(seen)} {len(set(seen))}')
    counts = [int(r[1]) for r in s3(p, n=2000)]
    check('S3 is biggest first', counts == sorted(counts, reverse=True))
    plan = '\n'.join(rows('SET enable_seqscan = off; SET enable_sort = off; EXPLAIN ' + bind(Q['S3_POPULAR'], me=p, cur_count=None, cur_id=None, n=20)))
    check('S3 can use idx_user_reach_stats_famous', 'idx_user_reach_stats_famous' in plan, plan[:300])
    plan = '\n'.join(rows('EXPLAIN ' + bind(Q['S1_FRIENDS_OF_FRIENDS'], me=v, n=50)))
    check('S1 reads the viewer\'s follows through idx_follow_follower_at or the primary key',
          'idx_follow_follower_at' in plan or 'uk_user_follows' in plan, plan[:300])

    # S4 / undo / clear
    a, b = user(), user()
    dismiss(a, b); dismiss(a, b)
    check('S4 is safe to repeat (one row)', one(f"SELECT count(*) FROM suggestion_dismissals WHERE user_id='{a}';") == '1')
    dismiss(a, b, forever=True); dismiss(a, b)
    check('S4 forever is sticky', one(f"SELECT forever FROM suggestion_dismissals WHERE user_id='{a}' AND candidate_id='{b}';") == 't')
    psql(bind(Q['UNDO_DISMISS'], me=a, cand=b))
    check('Undo removes the dismissal', one(f"SELECT count(*) FROM suggestion_dismissals WHERE user_id='{a}';") == '0')
    dismiss(a, b); dismiss(a, user()); psql(bind(Q['CLEAR_DISMISSALS'], me=a))
    check('Clear removes only my dismissals', one(f"SELECT count(*) FROM suggestion_dismissals WHERE user_id='{a}';") == '0'
          and int(one('SELECT count(*) FROM suggestion_dismissals;')) > 0)

    # FACTS: the per-page safety re-read
    x, y, z = users(3)
    block(y, me); report(z, 3); report(z, 5, days_ago=40)
    fx = facts(me, [x, y, z, str(uuid.uuid4())])
    check('FACTS sees a block in either direction', fx[y]['blocked'] == 't' and fx[x]['blocked'] == 'f')
    check('FACTS counts reports in the last 30 days only', fx[z]['reports_30d'] == '3', fx[z]['reports_30d'])
    check('FACTS skips an id that does not exist', len(fx) == 3)
    check('FACTS sees follows-you', facts(me, [f[0]])[f[0]]['follows_viewer'] == 't')

    # S5 / S6 ledger
    l = user(); s = user()
    ins = lambda kind, subj=None, key=None: rows(bind(Q['S6_RECORD'], me=l, kind=kind, cand=subj, event_key=key))
    check('S6 records a send', len(ins('weekly_suggestions', key='weekly:2026-52')) == 1)
    check('S6 ignores the same event twice', len(ins('weekly_suggestions', key='weekly:2026-52')) == 0)
    check('S6 sends friend_joined once per person', len(ins('friend_joined', s)) == 1 and len(ins('friend_joined', s)) == 0)
    ins('follow_back', s, 'fb:1'); ins('follow_back', s, 'fb:2')
    led = {r.split('|')[0]: r.split('|') for r in rows(bind(Q['S5_LEDGER'], me=l))}
    check('S5 does not count follow_back against the daily cap', led['follow_back'][1] == '0' and led['follow_back'][2] == '2')
    check('S5 counts suggestion pushes in the last 24 h', led['weekly_suggestions'][1] == '1' and led['friend_joined'][1] == '1')

    # stats job helpers
    hub = user(); follow([(u, hub) for u in users(12)])
    fc = {r.split('|')[0]: int(r.split('|')[1]) for r in rows(bind(Q['FOLLOWER_COUNTS'], min=10))}
    check('FOLLOWER_COUNTS counts followers and honours the minimum', fc.get(hub) == 12 and all(n >= 10 for n in fc.values()))
    started = one('SELECT now();')
    stats(hub, 12, 1, 0.1); psql(bind(Q['DROP_STALE_STATS'], started=started))
    check('DROP_STALE_STATS keeps fresh rows and drops older ones',
          one(f"SELECT count(*) FROM user_reach_stats WHERE user_id='{hub}';") == '1'
          and one(f"SELECT count(*) FROM user_reach_stats WHERE refreshed_at < '{started}';") == '0')
    notify_checks()

def settings_row(u, tz='Asia/Baghdad', friend_joined=True, weekly=False, popular_pick=False, suggest_me=True):
    psql(bind(Q['UPSERT_SETTINGS'], me=u, suggest_me=suggest_me, follow_back=True, friend_joined=friend_joined,
              weekly=weekly, popular_pick=popular_pick, quiet_start=22, quiet_end=8, time_zone=tz))
def restrict(a, b): psql(f"INSERT INTO user_restrictions (created_at,restricted_at,updated_at,restrictor_id,restricted_id) VALUES (now(),now(),now(),'{a}','{b}');")
ZERO = '00000000-0000-0000-0000-000000000000'
def s7(after_v=ZERO, after_j=ZERO, n=1000, min_=3):
    return [tuple(r.split('|')) for r in rows(bind(Q['S7_FRIEND_JOINED'], since=ts(NOW - datetime.timedelta(hours=48)),
                                                  min=min_, after_viewer=after_v, after_joined=after_j, n=n))]
def s8(kind, after=ZERO, n=1000): return [r.split('|')[0] for r in rows(bind(Q['S8_AUDIENCE'], kind=kind, after=after, n=n))]

def notify_checks():
    # friend_joined: a viewer, four people they follow, and new accounts those people follow
    v = user(); settings_row(v)
    f = users(4); follow([(v, x) for x in f])
    def joined(k=3, age_days=1, **kw):
        n = user(age_days=age_days, **kw); follow([(x, n) for x in f[:k]]); return n
    good = joined()
    two = joined(k=2)
    old = joined(age_days=3)
    blocked_by_me, blocks_me, restricted, restricts_me = joined(), joined(), joined(), joined()
    block(v, blocked_by_me); block(blocks_me, v); restrict(v, restricted); restrict(restricts_me, v)
    opted = joined(); opt_out(opted)
    suspended = joined(suspended_until=NOW + datetime.timedelta(days=3))
    followed, asked, dismissed = joined(), joined(), joined()
    follow([(v, followed)]); request(v, asked); dismiss(v, dismissed)
    told = joined(); psql(bind(Q['S6_RECORD'], me=v, kind='friend_joined', cand=told, event_key=None))
    other_kind = joined(); psql(bind(Q['S6_RECORD'], me=v, kind='popular_pick', cand=other_kind, event_key=None))
    got = {(r[0], r[1]): int(r[3]) for r in s7()}
    mine = {j for (vv, j) in got if vv == v}
    check('S7 finds a new account three people I follow follow', (v, good) in got and got[(v, good)] == 3, got.get((v, good)))
    check('S7 needs at least :min mutuals', two not in mine)
    check('S7 only accounts from the last 48 hours', old not in mine)
    for name, x in [('blocked by me', blocked_by_me), ('who blocked me', blocks_me), ('restricted', restricted), ('who restricted me', restricts_me),
                    ('opted out', opted), ('suspended', suspended), ('already followed', followed), ('asked', asked),
                    ('dismissed', dismissed), ('already told about', told)]:
        check(f'S7 never suggests someone {name}', x not in mine)
    check('S7 a different kind about the same person does not count as told', other_kind in mine)
    # viewers who must not get it: no time zone, switch off, no settings row
    no_tz, off, none = users(3)
    settings_row(no_tz, tz=None); settings_row(off, friend_joined=False)
    follow([(w, x) for w in (no_tz, off, none) for x in f])
    viewers = {vv for (vv, _) in got}
    got2 = {(r[0], r[1]) for r in s7()}
    check('S7 skips a viewer without a phone time zone', not any(vv == no_tz for vv, _ in got2))
    check('S7 skips a viewer who switched it off', not any(vv == off for vv, _ in got2))
    check('S7 skips a viewer with no settings row', not any(vv == none for vv, _ in got2))
    # keyset: one row a page, every row exactly once
    seen, av, aj = [], ZERO, ZERO
    for _ in range(200):
        page = s7(av, aj, n=1)
        if not page: break
        seen.append((page[0][0], page[0][1])); av, aj = page[0][0], page[0][1]
    full = [(r[0], r[1]) for r in s7()]
    check('S7 pages every pair exactly once, in order', seen == full and len(set(seen)) == len(seen), f'{len(seen)} vs {len(full)}')

    # audience
    a, b, c, d = users(4)
    settings_row(a, weekly=True); settings_row(b, tz=None, weekly=True); settings_row(c, weekly=False)
    settings_row(d, weekly=False, popular_pick=True)
    mine = {a, b, c, d}
    wk = set(s8('weekly_suggestions')) & mine
    pp = set(s8('popular_pick')) & mine
    check('S8 weekly: switch on and a time zone', wk == {a}, wk)
    check('S8 popular_pick: its own switch', pp == {d}, pp)
    check('S8 an unknown kind matches nobody', not set(s8('friend_joined')) & mine)
    many = users(5)
    for u in many: settings_row(u, weekly=True)
    seen, after = [], ZERO
    for _ in range(100):
        page = s8('weekly_suggestions', after, n=2)
        if not page: break
        seen += page; after = page[-1]
    check('S8 pages everyone exactly once', len(seen) == len(set(seen)) and set(many) <= set(seen))

MUTANTS = [
    ('S1_FRIENDS_OF_FRIENDS', 'OR (b.blocker_id = f2.following_id AND b.blocked_id = :me)', ''),
    ('S1_FRIENDS_OF_FRIENDS', 'AND NOT ss.suggest_me', 'AND false'),
    ('S1_FRIENDS_OF_FRIENDS', "interval '60 days'", "interval '58 days'"),
    ('S1_FRIENDS_OF_FRIENDS', 'd.forever OR ', ''),
    ('S1_FRIENDS_OF_FRIENDS', 'ORDER BY followed_at DESC LIMIT 500', 'LIMIT 500'),
    ('S1_FRIENDS_OF_FRIENDS', 'f2.following_id <> :me', 'true'),
    ('S1_FRIENDS_OF_FRIENDS', 'AND NOT EXISTS (SELECT 1 FROM follow_requests', 'AND EXISTS (SELECT 1 WHERE false) OR NOT EXISTS (SELECT 1 FROM follow_requests'),
    ('S1_FRIENDS_OF_FRIENDS', 'u.suspended_until <= :now', 'true'),
    ('S2_FOLLOW_BACK', '(f.followed_at, f.follower_id) <', 'f.followed_at <'),
    ('S2_FOLLOW_BACK', 'ORDER BY f.followed_at DESC, f.follower_id DESC', 'ORDER BY f.followed_at DESC'),
    ('S3_POPULAR', 's.followers_count >= 1000', 's.followers_count >= 999'),
    ('S3_POPULAR', "interval '30 days'", "interval '29 days'"),
    ('S3_POPULAR', 's.posts_30d >= 4', 's.posts_30d >= 3'),
    ('S3_POPULAR', 's.engagement_rate >= 0.01', 's.engagement_rate >= 0.009'),
    ('S3_POPULAR', "AND p.avatar_url IS NOT NULL AND p.avatar_url <> ''", ''),
    ('S3_POPULAR', '(s.followers_count, s.user_id) <', 's.followers_count <'),
    ('S4_DISMISS', 'suggestion_dismissals.forever OR EXCLUDED.forever', 'EXCLUDED.forever'),
    ('S5_LEDGER', "AND kind <> 'follow_back'", ''),
    ('S6_RECORD', 'ON CONFLICT DO NOTHING', 'ON CONFLICT DO NOTHING RETURNING id;--'),
    ('FACTS', "AND rp.created_at > CAST(:now AS timestamp) - interval '30 days'", ''),
    ('FACTS', 'OR (b.blocker_id = u.id AND b.blocked_id = :me)', ''),
    ('UNDO_DISMISS', 'AND candidate_id = :cand', 'AND candidate_id <> :cand'),
    ('CLEAR_DISMISSALS', 'WHERE user_id = :me', 'WHERE true'),
    ('S7_FRIEND_JOINED', 'OR (b.blocker_id = n.id AND b.blocked_id = v.follower_id)', ''),
    ('S7_FRIEND_JOINED', 'OR (r.restrictor_id = n.id AND r.restricted_id = v.follower_id)', 'OR false'),
    ('S7_FRIEND_JOINED', 'AND s.time_zone IS NOT NULL', ''),
    ('S7_FRIEND_JOINED', 'AND s.notify_friend_joined', ''),
    ('S7_FRIEND_JOINED', 'n.created_at > :since', 'true'),
    ('S7_FRIEND_JOINED', '>= :min', '>= :min - 1'),
    ('S7_FRIEND_JOINED', "AND sn.kind = 'friend_joined'", ''),
    ('S7_FRIEND_JOINED', '(v.follower_id, n.id) > (:after_viewer, :after_joined)', 'v.follower_id >= :after_viewer'),
    ('S7_FRIEND_JOINED', 'WHERE d.user_id = v.follower_id AND d.candidate_id = n.id', 'WHERE false'),
    ('S7_FRIEND_JOINED', 'n.suspended_until <= :now', 'true'),
    ('S8_AUDIENCE', 'WHERE time_zone IS NOT NULL', 'WHERE true'),
    ('S8_AUDIENCE', 'THEN notify_weekly', 'THEN true'),
    ('S8_AUDIENCE', 'user_id > :after', 'user_id >= :after'),
]

def fresh():
    subprocess.run(['dropdb', '--if-exists', DB], check=True, capture_output=True)
    subprocess.run(['createdb', DB], check=True)
    schema(); psql(FWD)

def main():
    global OK, FAIL, QUIET
    try:
        subprocess.run(['createdb', DB], check=True)
        schema()
        # pre-existing dismissals (the old permanent X) must stay permanent
        psql("INSERT INTO suggestion_dismissals (dismissed_at, candidate_id, user_id) VALUES (now() - interval '100 days', gen_random_uuid(), gen_random_uuid());")
        psql(FWD)
        check('037 applies', one("SELECT count(*) FROM pg_tables WHERE tablename IN ('user_suggestion_settings','suggestion_notifications','user_reach_stats');") == '3')
        check('037 keeps the old one-tap dismissals permanent', one('SELECT bool_and(forever) FROM suggestion_dismissals;') == 't')
        psql(FWD); check('037 is re-runnable (IF NOT EXISTS)', True)
        psql(BACK)
        check('rollback removes everything 037 added',
              one("SELECT count(*) FROM pg_tables WHERE tablename IN ('user_suggestion_settings','suggestion_notifications','user_reach_stats');") == '0'
              and one("SELECT count(*) FROM information_schema.columns WHERE table_name='suggestion_dismissals' AND column_name='forever';") == '0'
              and one("SELECT count(*) FROM suggestion_dismissals;") == '1')
        psql(FWD); check('037 re-applies after rollback', True)
        psql('DELETE FROM suggestion_dismissals;')
        checks()
        print(f'\n{OK} passed, {FAIL} failed')
        if FAIL or '--mutants' not in sys.argv: return 1 if FAIL else 0
        caught = 0
        for name, old, new in MUTANTS:
            assert old in Q[name], (name, old)
            keep = Q[name]; Q[name] = keep.replace(old, new, 1)
            OK = FAIL = 0; QUIET = True
            try:
                fresh(); checks(); hit = FAIL > 0
            except Exception: hit = True
            Q[name] = keep
            caught += hit
            print(('CAUGHT ' if hit else 'MISSED ') + f'{name}: {old[:60]!r}')
        print(f'\n{caught} of {len(MUTANTS)} deliberate breaks caught')
        return 0 if caught == len(MUTANTS) else 1
    finally:
        subprocess.run(['dropdb', '--if-exists', DB], capture_output=True)

if __name__ == '__main__':
    sys.exit(main())
