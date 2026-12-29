# test_sql.py — runs guest.sql, queries.sql and rollback.sql on a THROWAWAY database (it DROPS the public schema, then builds a small "existing" schema).
# It refuses to start unless the database name contains test, tmp, scratch or throwaway. It also creates (and at the end drops) the cluster-wide role guest_reader.
# Needs: pip install psycopg2-binary pglast.  Connection: standard PG* environment variables. Needs golden.json (node out/golden.js > golden.json) next to this file or GOLDEN=path.
# Usage: python3 test_sql.py            run the checks
#        python3 test_sql.py --mutants  break the SQL on purpose; every break must be caught
import os, re, sys, json, random, datetime as dt
import psycopg2, psycopg2.extras, psycopg2.errors as E, pglast

HERE = os.path.dirname(os.path.abspath(__file__))
def read(n): return open(os.path.join(HERE, n)).read()
GOLD = json.load(open(os.environ.get('GOLDEN', os.path.join(HERE, 'golden.json'))))

BASE = """
DROP SCHEMA public CASCADE; CREATE SCHEMA public;
DO $$ BEGIN IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'guest_reader') THEN DROP OWNED BY guest_reader; DROP ROLE guest_reader; END IF; END $$;
CREATE TABLE users (id bigserial PRIMARY KEY, created_at timestamptz NOT NULL DEFAULT now(), username text, display_name text, avatar_url text, bio text, verified boolean NOT NULL DEFAULT false,
  suspended boolean NOT NULL DEFAULT false, deleted_at timestamptz, is_private boolean NOT NULL DEFAULT false, age_group text NOT NULL DEFAULT 'adult' CHECK (age_group IN ('minor','adult')),
  followers_count int NOT NULL DEFAULT 0, following_count int NOT NULL DEFAULT 0, posts_count int NOT NULL DEFAULT 0,
  phone_hmac bytea, birth_date date, email text, last_seen timestamptz);
CREATE UNIQUE INDEX users_username_lower_uq ON users (lower(username));
CREATE TABLE posts (id bigserial PRIMARY KEY, user_id bigint NOT NULL REFERENCES users(id) ON DELETE CASCADE, kind text NOT NULL CHECK (kind IN ('post','reel')),
  status text NOT NULL DEFAULT 'published', moderation_status text NOT NULL DEFAULT 'clean', audience text NOT NULL DEFAULT 'everyone', age_restricted boolean NOT NULL DEFAULT false,
  caption text, language text, like_count int NOT NULL DEFAULT 0, comment_count int NOT NULL DEFAULT 0,
  published_at timestamptz, expires_at timestamptz, deleted_at timestamptz, created_at timestamptz NOT NULL DEFAULT now(), updated_at timestamptz NOT NULL DEFAULT now());
CREATE TABLE post_media (id bigserial PRIMARY KEY, post_id bigint NOT NULL REFERENCES posts(id) ON DELETE CASCADE, position int NOT NULL, kind text NOT NULL, object_key text NOT NULL,
  width int, height int, duration_ms int, ready boolean NOT NULL DEFAULT false, moderation_status text NOT NULL DEFAULT 'pending');
CREATE TABLE post_tags (post_id bigint NOT NULL REFERENCES posts(id) ON DELETE CASCADE, tag text NOT NULL, PRIMARY KEY (post_id, tag));
CREATE TABLE comments (id bigserial PRIMARY KEY, post_id bigint NOT NULL REFERENCES posts(id) ON DELETE CASCADE, user_id bigint NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  parent_id bigint, body text NOT NULL, status text NOT NULL DEFAULT 'visible', deleted_at timestamptz, created_at timestamptz NOT NULL DEFAULT now());
CREATE TABLE products (id bigserial PRIMARY KEY, seller_id bigint NOT NULL REFERENCES users(id) ON DELETE CASCADE, title text NOT NULL, price numeric(12,2), currency text,
  status text NOT NULL DEFAULT 'active', moderation_status text NOT NULL DEFAULT 'clean', age_restricted boolean NOT NULL DEFAULT false,
  published_at timestamptz, expires_at timestamptz, deleted_at timestamptz, updated_at timestamptz NOT NULL DEFAULT now());
-- accounts and content that existed BEFORE the migration
INSERT INTO users (username, display_name) VALUES ('legacy_public', 'Legacy Public');
INSERT INTO users (username, is_private) VALUES ('legacy_private', true);
INSERT INTO users (username, suspended) VALUES ('legacy_suspended', true);
INSERT INTO posts (user_id, kind, published_at, caption) VALUES (1, 'reel', now() - interval '1 day', 'legacy reel'), (2, 'reel', now() - interval '1 day', 'private reel');
INSERT INTO products (seller_id, title, published_at) VALUES (1, 'legacy product', now() - interval '1 day');
"""

def blocks(src):
    out = {}
    for m in re.finditer(r'-- (G\d+[ab]?)\..*?(?=\n-- G\d+[ab]?\.|\Z)', src, re.S):
        out[m.group(1)] = '\n'.join(l for l in m.group(0).splitlines() if not l.lstrip().startswith('--')).strip().rstrip(';')
    return out
def bind(sql): return re.sub(r'(?<!:):([a-z_]+)\b', r'%(\1)s', sql)
def connect(auto=True):
    c = psycopg2.connect(''); c.autocommit = auto; return c
LABELS = ['G1', 'G2', 'G3', 'G4', 'G5', 'G6', 'G7', 'G8', 'G9', 'G10', 'G11', 'G12', 'G13', 'G14']
FIRST = dict(cursor_time='infinity', cursor_score=float('inf'), cursor_id=9223372036854775807)
SENSITIVE = {'phone_hmac', 'birth_date', 'email', 'last_seen', 'age_group', 'suspended', 'is_private', 'deleted_at', 'guest_visible', 'profile_flagged', 'moderation_status', 'audience', 'age_restricted', 'password_hash', 'phone_enc'}

# an independent description of the rules, written for this test only (the views are what is under test)
def ref_owner(o): return (not o['suspended']) and (not o['deleted']) and (not o['isPrivate']) and o['guestVisible'] and (not o['flagged']) and o['ageGroup'] == 'adult'
def ref_item(o, i):
    if not ref_owner(o): return False
    live = i['status'] in ('active', 'sold_out') if i['kind'] == 'product' else i['status'] == 'published'
    pub, exp = i['publishedAt'], i['expiresAt']
    return bool(live and not i['deleted'] and i['moderation'] == 'clean' and i['audience'] == 'everyone' and not i['ageRestricted']
                and pub is not None and pub <= 0 and (exp is None or exp > 0))

def run(B, verbose=False):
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
    def guest(text, **p):
        cur.execute('SET ROLE guest_reader')
        try: return sql(text, **p)
        finally: cur.execute('RESET ROLE')
    def q(key, **p):
        base = dict(limit=50, **FIRST); base.update(p)
        used = {k: v for k, v in base.items() if re.search(r'(?<!:):%s\b' % k, B[key])}
        return guest(bind(B[key]), **used)
    def fails(text, exc=psycopg2.Error, **p):
        try: sql(text, **p); return False
        except exc: return True
    def fails_as_guest(text, exc=psycopg2.Error):
        try: guest(text); return False
        except exc: return True
    def val(text, **p): r = sql(text, **p); return list(r[0].values())[0] if r else None
    ids = lambda rows, k='id': [r[k] for r in rows]

    cur.execute(BASE)
    check('before the migration there is no guest_users', val("SELECT to_regclass('guest_users')") is None)
    cur.execute(read('guest.sql'))
    check('migration twice is fine', not fails(read('guest.sql')))
    raw = ';\n'.join(re.sub(r'(?<!:):[a-z_]+\b', '1', b) for b in B.values())
    check('parse all queries', len(pglast.parse_sql(raw)) == len(B), f'{len(B)} blocks')
    check('block labels', list(B) == LABELS, str(list(B)))

    # ───────── existing data: the migration exposes only what was already public ─────────
    check('legacy: only the public adult account is visible to guests', ids(sql('SELECT id FROM guest_users ORDER BY id')) == [1])
    check('legacy: only its published reel and product are visible', ids(sql('SELECT id FROM guest_posts')) == [1] and ids(sql('SELECT id FROM guest_products')) == [1])
    check('legacy: defaults are on for guest_visible and search_indexable, off for flagged and noindex',
          sql("SELECT guest_visible, search_indexable, profile_flagged FROM users WHERE id = 1")[0] == dict(guest_visible=True, search_indexable=True, profile_flagged=False)
          and sql('SELECT noindex FROM posts WHERE id = 1')[0]['noindex'] is False and sql('SELECT noindex FROM products WHERE id = 1')[0]['noindex'] is False)

    # ───────── the views expose an allow-list of columns, never a secret ─────────
    cols = {v: [r['column_name'] for r in sql("SELECT column_name FROM information_schema.columns WHERE table_schema = 'public' AND table_name = %(t)s ORDER BY ordinal_position", t=v)]
            for v in ('guest_users', 'guest_posts', 'guest_post_media', 'guest_post_tags', 'guest_comments', 'guest_products')}
    check('guest_users columns', cols['guest_users'] == ['id', 'username', 'display_name', 'avatar_url', 'bio', 'verified', 'followers_count', 'following_count', 'search_indexable'], str(cols['guest_users']))
    check('guest_posts columns', cols['guest_posts'] == ['id', 'user_id', 'kind', 'caption', 'language', 'like_count', 'comment_count', 'published_at', 'updated_at', 'noindex', 'owner_search_indexable'], str(cols['guest_posts']))
    check('guest_post_media columns', cols['guest_post_media'] == ['post_id', 'position', 'kind', 'object_key', 'width', 'height', 'duration_ms'])
    check('guest_post_tags columns', cols['guest_post_tags'] == ['post_id', 'tag'])
    check('guest_comments columns', cols['guest_comments'] == ['id', 'post_id', 'user_id', 'parent_id', 'body', 'created_at', 'username', 'display_name', 'avatar_url'])
    check('guest_products columns', cols['guest_products'] == ['id', 'seller_id', 'title', 'price', 'currency', 'status', 'published_at', 'updated_at', 'noindex', 'owner_search_indexable'])
    check('no sensitive column in any guest view', not any(c in SENSITIVE for v in cols.values() for c in v))
    check('all views are security barriers', val("SELECT count(*) FROM pg_class WHERE relname LIKE 'guest\\_%%' AND relkind = 'v' AND coalesce(reloptions::text, '') LIKE '%%security_barrier=true%%'") == 6)

    # ───────── the guest role can read the views and nothing else ─────────
    for t in ('guest_users', 'guest_posts', 'guest_post_media', 'guest_post_tags', 'guest_comments', 'guest_products', 'guest_reel_rank'):
        check('guest_reader may read ' + t, not fails_as_guest(f'SELECT 1 FROM {t} LIMIT 1'))
    for t in ('users', 'posts', 'post_media', 'post_tags', 'comments', 'products'):
        check('guest_reader may NOT read ' + t, fails_as_guest(f'SELECT 1 FROM {t} LIMIT 1', E.InsufficientPrivilege))
    check('guest_reader may not write', fails_as_guest("INSERT INTO posts (user_id, kind) VALUES (1, 'reel')", E.InsufficientPrivilege) and fails_as_guest('UPDATE guest_users SET bio = $$x$$', E.InsufficientPrivilege)
          and fails_as_guest('DELETE FROM guest_reel_rank', E.InsufficientPrivilege) and fails_as_guest("INSERT INTO guest_reel_rank VALUES ($$x$$, 1, 1)", E.InsufficientPrivilege))

    check('the new switches can never be NULL', all(fails(f'UPDATE users SET {c} = NULL WHERE id = 1', E.NotNullViolation) for c in ('guest_visible', 'search_indexable', 'profile_flagged'))
          and fails('UPDATE posts SET noindex = NULL WHERE id = 1', E.NotNullViolation) and fails('UPDATE products SET noindex = NULL WHERE id = 1', E.NotNullViolation))

    # ───────── every case from golden.json (the TypeScript rules) against the views ─────────
    tx = connect(auto=False); tc = tx.cursor(cursor_factory=psycopg2.extras.RealDictCursor)
    seq = [0]
    def make_case(c, owner, item):
        seq[0] += 1; n = seq[0]
        tc.execute("""INSERT INTO users (username, suspended, deleted_at, is_private, guest_visible, age_group, profile_flagged, search_indexable)
                      VALUES (%(u)s, %(s)s, CASE WHEN %(d)s THEN now() END, %(p)s, %(g)s, %(a)s, %(f)s, %(i)s) RETURNING id""",
                    dict(u='case_%d' % n, s=owner['suspended'], d=owner['deleted'], p=owner['isPrivate'], g=owner['guestVisible'], a=owner['ageGroup'], f=owner['flagged'], i=owner['searchIndexable']))
        uid = tc.fetchone()['id']
        t = lambda k: item[k]
        tm = dict(pub=t('publishedAt'), exp=t('expiresAt'))
        if item['kind'] == 'product':
            tc.execute("""INSERT INTO products (seller_id, title, status, moderation_status, age_restricted, published_at, expires_at, deleted_at, noindex)
                          VALUES (%(u)s, 'p', %(st)s, %(m)s, %(ar)s, CASE WHEN %(pub)s::int IS NULL THEN NULL ELSE now() + %(pub)s::int * interval '1 second' END,
                                  CASE WHEN %(exp)s::int IS NULL THEN NULL ELSE now() + %(exp)s::int * interval '1 second' END, CASE WHEN %(d)s THEN now() END, %(ni)s) RETURNING id""",
                        dict(u=uid, st=item['status'], m=item['moderation'], ar=item['ageRestricted'], d=item['deleted'], ni=item['noindex'], **tm))
        else:
            tc.execute("""INSERT INTO posts (user_id, kind, status, moderation_status, audience, age_restricted, published_at, expires_at, deleted_at, noindex)
                          VALUES (%(u)s, %(k)s, %(st)s, %(m)s, %(au)s, %(ar)s, CASE WHEN %(pub)s::int IS NULL THEN NULL ELSE now() + %(pub)s::int * interval '1 second' END,
                                  CASE WHEN %(exp)s::int IS NULL THEN NULL ELSE now() + %(exp)s::int * interval '1 second' END, CASE WHEN %(d)s THEN now() END, %(ni)s) RETURNING id""",
                        dict(u=uid, k=item['kind'], st=item['status'], m=item['moderation'], au=item['audience'], ar=item['ageRestricted'], d=item['deleted'], ni=item['noindex'], **tm))
        return uid, tc.fetchone()['id']
    def seen(uid, iid, kind):
        view = 'guest_products' if kind == 'product' else 'guest_posts'
        tc.execute(f'SELECT owner_search_indexable AND NOT noindex AS idx FROM {view} WHERE id = %(i)s', dict(i=iid)); r = tc.fetchall()
        tc.execute('SELECT 1 FROM guest_users WHERE id = %(u)s', dict(u=uid)); o = tc.fetchall()
        return bool(r), (r[0]['idx'] if r else False), bool(o)
    bad = []
    for c in GOLD['visibility']:
        uid, iid = make_case(c, c['owner'], c['item'])
        vis, idx, ov = seen(uid, iid, c['item']['kind'])
        if (vis, idx, ov) != (c['visible'], c['indexable'], c['ownerVisible']): bad.append((c['name'], (vis, idx, ov), (c['visible'], c['indexable'], c['ownerVisible'])))
        tx.rollback()
    check('golden: %d visibility cases agree with TypeScript' % len(GOLD['visibility']), not bad, str(bad[:3]))
    check('golden: the cases cover both outcomes', 0 < GOLD['visibilityCounts']['visible'] < len(GOLD['visibility']) and GOLD['visibilityCounts']['indexable'] > 0)

    # ───────── a second opinion: random combinations against an independent description of the rules ─────────
    rnd = random.Random(20261229); bad = []
    for n in range(300):
        o = dict(suspended=rnd.random() < .1, deleted=rnd.random() < .1, isPrivate=rnd.random() < .15, guestVisible=rnd.random() > .15, flagged=rnd.random() < .08,
                 ageGroup=rnd.choice(['adult'] * 5 + ['minor']), searchIndexable=rnd.random() > .2)
        kind = rnd.choice(['reel', 'post', 'product'])
        status = rnd.choice(['active', 'sold_out', 'draft', 'removed', 'published'] if kind == 'product' else ['published'] * 5 + ['pending', 'rejected', 'removed', 'draft', 'active'])
        i = dict(kind=kind, status=status, moderation=rnd.choice(['clean'] * 6 + ['nsfw', 'unknown']), audience='everyone' if kind == 'product' else rnd.choice(['everyone'] * 4 + ['followers', 'private']),
                 ageRestricted=rnd.random() < .1, publishedAt=rnd.choice([None, -86400, -1, 0, 1, 3600]), expiresAt=rnd.choice([None, None, -5, 0, 5, 86400]), deleted=rnd.random() < .1, noindex=rnd.random() < .2)
        uid, iid = make_case(None, o, i); vis, idx, ov = seen(uid, iid, kind)
        want = ref_item(o, i)
        if vis != want or ov != ref_owner(o) or (vis and idx != (o['searchIndexable'] and not i['noindex'])): bad.append((o, i, vis, want))
        tx.rollback()
    check('random: 300 combinations agree with the independent rules', not bad, str(bad[:2]))
    tx.close()

    # ───────── fixtures for the queries ─────────
    def mku(name, **kw):
        c = dict(username=name, display_name=kw.pop('display_name', name.replace('_', ' ').title())); c.update(kw)
        r = sql('INSERT INTO users (%s) VALUES (%s) RETURNING id' % (','.join(c), ','.join('%%(%s)s' % k for k in c)), **c); return r[0]['id']
    A = mku('aso.karim', display_name='Aso Karim', followers_count=50, verified=True, bio='Bio of Aso', avatar_url='https://cdn.example.test/a.jpg', phone_hmac=psycopg2.Binary(b'secret'), email='aso@example.test', birth_date='1990-01-01', posts_count=999)
    B_ = mku('private_one', is_private=True); C = mku('minor_one', age_group='minor'); D = mku('suspended_one', suspended=True); Eo = mku('opted_out', guest_visible=False)
    F = mku('noindex_one', search_indexable=False, followers_count=5); G = mku('gina', display_name='Ali Reza', followers_count=10, verified=False); H = mku('flagged_one', profile_flagged=True)
    ANN = mku('annie', display_name='Annie', followers_count=500)
    I = mku('deleted_one', deleted_at=dt.datetime(2026, 1, 1, tzinfo=dt.timezone.utc)); G2 = mku('gina_two', display_name='Gina Two', followers_count=10)
    def mkp(uid, kind='reel', minutes=10, **kw):
        c = dict(user_id=uid, kind=kind, caption=kw.pop('caption', 'c'), language='ckb'); c.update(kw); cols = list(c)
        return sql("INSERT INTO posts (%s, published_at) VALUES (%s, now() - %%(m)s * interval '1 minute') RETURNING id" % (','.join(cols), ','.join('%%(%s)s' % k for k in cols)), m=minutes, **c)[0]['id']
    a_reels = [mkp(A, minutes=10 + i, caption='aso reel %d' % i) for i in range(6)]
    a_post = mkp(A, 'post', minutes=3, caption='aso post'); g_reels = [mkp(G, minutes=30 + i) for i in range(3)]; f_reel = mkp(F, minutes=40); g2_reel = mkp(G2, minutes=41)
    hidden = {
        'pending': mkp(A, status='pending'), 'nsfw': mkp(A, moderation_status='nsfw'), 'followers': mkp(A, audience='followers'), 'age_restricted': mkp(A, age_restricted=True),
        'deleted': mkp(A), 'private_owner': mkp(B_), 'minor_owner': mkp(C), 'suspended_owner': mkp(D), 'opted_out_owner': mkp(Eo), 'flagged_owner': mkp(H), 'deleted_owner': mkp(I),
    }
    sql("UPDATE posts SET deleted_at = now() WHERE id = %(i)s", i=hidden['deleted'])
    scheduled = sql("INSERT INTO posts (user_id, kind, published_at, language) VALUES (%(u)s, 'reel', now() + interval '1 hour', 'ckb') RETURNING id", u=A)[0]['id']
    expired = sql("INSERT INTO posts (user_id, kind, published_at, expires_at, language) VALUES (%(u)s, 'reel', now() - interval '2 hours', now() - interval '1 hour', 'ckb') RETURNING id", u=A)[0]['id']
    hidden['scheduled'] = scheduled; hidden['expired'] = expired
    visible_reels = a_reels + g_reels + [f_reel, g2_reel]
    # rank: hidden reels get the BEST scores on purpose; the 6 reels of A come next, so the author cap matters
    rank_ckb = {}
    for k, pid in hidden.items(): rank_ckb[pid] = 500.0 + pid
    for i, pid in enumerate(a_reels): rank_ckb[pid] = 100.0 - i
    for i, pid in enumerate(g_reels): rank_ckb[pid] = 90.0 - i
    rank_ckb[f_reel] = 70.0; rank_ckb[g2_reel] = 70.0
    for pid, s in rank_ckb.items(): sql("INSERT INTO guest_reel_rank (language, post_id, score) VALUES ('ckb', %(p)s, %(s)s)", p=pid, s=s)
    sql("INSERT INTO guest_reel_rank (language, post_id, score) VALUES ('ar', %(p)s, 1), ('all', %(p)s, 2)", p=g_reels[0])
    sql("INSERT INTO guest_reel_rank (language, post_id, score) VALUES ('ckb', %(p)s, 300)", p=a_post)      # a post that is not a reel, with the best score of all

    # G1
    def page(lang, limit, cs=float('inf'), cid=9223372036854775807, kind='reel'): return q('G1', language=lang, limit=limit, cursor_score=cs, cursor_id=cid, kind=kind)
    ref = sorted([(rank_ckb[p], p) for p in visible_reels], reverse=True)
    def ref_page(rows, limit):
        cand = rows[:limit * 4]; seen_n = {}; out = []
        owner = {p: sql('SELECT user_id FROM posts WHERE id=%(p)s', p=p)[0]['user_id'] for _, p in cand}
        for s, p in cand:
            seen_n[owner[p]] = seen_n.get(owner[p], 0) + 1
            if seen_n[owner[p]] <= 2: out.append((s, p))
        return out[:limit]
    p1 = page('ckb', 5)
    check('G1 first page = best visible reels, 2 per author, hidden ones never', [(r['score'], r['post_id']) for r in p1] == ref_page(ref, 5), str([(r['score'], r['post_id']) for r in p1]))
    check('G1 no hidden reel in the first page even with the best scores', not set(ids(p1, 'post_id')) & set(hidden.values()))
    check('G1 the author cap holds', sorted(ids(p1, 'user_id')).count(A) == 2)
    allp = []; cs, cid = float('inf'), 9223372036854775807
    for _ in range(10):
        r = page('ckb', 3, cs, cid)
        if not r: break
        allp += ids(r, 'post_id'); cs, cid = r[-1]['score'], r[-1]['post_id']
    check('G1 paging never repeats and never shows a hidden reel', len(allp) == len(set(allp)) and not set(allp) & set(hidden.values()), str(allp))
    check('G1 paging reaches reels from other authors', {g_reels[0], f_reel, g2_reel} <= set(allp), str(allp))
    check('G1 a language with no rows is empty', page('xx', 10) == [])
    check('G1 other languages are separate lists', ids(page('ar', 10), 'post_id') == [g_reels[0]] and ids(page('all', 10), 'post_id') == [g_reels[0]])
    check('G1 limit is respected and the best come first', ids(page('ckb', 1), 'post_id') == [a_reels[0]] and ids(page('ckb', 2), 'post_id') == [a_reels[0], a_reels[1]])
    check('G1 a post (not a reel) never appears in the reels list', a_post not in allp and a_post not in ids(page('ckb', 50), 'post_id'))
    check('G1 the Explore list (kind post) holds posts only, and no reel', ids(page('ckb', 50, kind='post'), 'post_id') == [a_post])
    sql('UPDATE posts SET audience = $$followers$$ WHERE id = %(p)s', p=g_reels[1])
    check('G1 a reel that turns private disappears at once, before the rank job runs', g_reels[1] not in ids(page('ckb', 50), 'post_id'))
    sql('UPDATE posts SET audience = $$everyone$$ WHERE id = %(p)s', p=g_reels[1])
    sql('UPDATE users SET guest_visible = false WHERE id = %(u)s', u=G)
    check('G1 an owner who opts out disappears at once', not set(ids(page('ckb', 50), 'post_id')) & set(g_reels))
    sql('UPDATE users SET guest_visible = true WHERE id = %(u)s', u=G)
    check('G1 ...and comes back when they opt in again', g_reels[0] in ids(page('ckb', 50), 'post_id'))

    # G2
    r = q('G2', id=a_reels[0])
    check('G2 a visible reel with its author card', len(r) == 1 and r[0]['username'] == 'aso.karim' and r[0]['verified'] is True and r[0]['kind'] == 'reel')
    check('G2 no secret in the answer', not (set(r[0]) & SENSITIVE) and not any(isinstance(v, (bytes, memoryview)) for v in r[0].values()))
    check('G2 every hidden post looks exactly like a missing one', all(q('G2', id=p) == [] for p in list(hidden.values()) + [999999]))
    check('G2 a post (not a reel) is served too', len(q('G2', id=a_post)) == 1)

    # G3
    sql("INSERT INTO post_media (post_id, position, kind, object_key, ready, moderation_status) VALUES (%(a)s, 1, 'video', 'k/1', true, 'clean'), (%(a)s, 2, 'image', 'k/2', true, 'clean'), (%(a)s, 3, 'image', 'k/pending', false, 'clean'), (%(a)s, 4, 'image', 'k/nsfw', true, 'nsfw'), (%(a)s, 5, 'image', 'k/unmod', true, 'pending'), (%(h)s, 1, 'video', 'k/hidden', true, 'clean'), (%(g)s, 1, 'image', 'k/g', true, 'clean')",
        a=a_reels[0], h=hidden['pending'], g=g_reels[0])
    m = q('G3', ids=[a_reels[0], hidden['pending'], g_reels[0]])
    check('G3 only finished, clean media of visible posts, in order', [(x['post_id'], x['position'], x['object_key']) for x in m] == [(a_reels[0], 1, 'k/1'), (a_reels[0], 2, 'k/2'), (g_reels[0], 1, 'k/g')], str(m))
    check('G3 an empty list is empty', q('G3', ids=[]) == [])

    # G4
    p = q('G4', username='ASO.Karim')
    check('G4 profile by username, any letter case', len(p) == 1 and p[0]['id'] == A and p[0]['bio'] == 'Bio of Aso' and p[0]['followers_count'] == 50 and p[0]['verified'] is True)
    check('G4 the post count is what a guest can see, not the stored counter', p[0]['posts_count'] == 7 and val('SELECT posts_count FROM users WHERE id = %(u)s', u=A) == 999, str(p[0]['posts_count']))
    check('G4 no secret in the answer', not (set(p[0]) & SENSITIVE))
    for name in ('private_one', 'minor_one', 'suspended_one', 'opted_out', 'flagged_one', 'deleted_one', 'nobody_here'):
        check('G4 hidden or missing profile is empty: ' + name, q('G4', username=name) == [])

    # G5
    pp = q('G5', user_id=A, limit=3); allp = []; ct, ci = 'infinity', 9223372036854775807
    for _ in range(10):
        r = q('G5', user_id=A, limit=3, cursor_time=ct, cursor_id=ci)
        if not r: break
        allp += ids(r); ct, ci = r[-1]['published_at'], r[-1]['id']
    check('G5 profile posts newest first, paged, with nothing hidden', len(allp) == 7 and len(set(allp)) == 7 and set(allp) == set(a_reels + [a_post]) and allp[0] == a_post, str(allp))
    check('G5 the first page is newest first', ids(pp) == allp[:3])
    check('G5 a private account has no posts for guests even though it has some', q('G5', user_id=B_) == [] and val('SELECT count(*) FROM posts WHERE user_id = %(u)s', u=B_) > 0)
    for u in (C, D, Eo, H, I): check('G5 hidden owner %d has none' % u, q('G5', user_id=u) == [])

    # products
    def mkprod(seller, title, minutes, **kw):
        c = dict(seller_id=seller, title=title); c.update(kw)
        return sql("INSERT INTO products (%s, published_at, price, currency) VALUES (%s, now() - %%(m)s * interval '1 minute', 10, 'IQD') RETURNING id" % (','.join(c), ','.join('%%(%s)s' % k for k in c)), m=minutes, **c)[0]['id']
    pr = [mkprod(A, 'stone %d' % i, 5 + i) for i in range(4)]; pr_g = mkprod(G, 'gina product', 2); pr_sold = mkprod(A, 'sold out', 1, status='sold_out')
    pr_hidden = [mkprod(A, 'draft', 1, status='draft'), mkprod(A, 'nsfw', 1, moderation_status='nsfw'), mkprod(B_, 'private seller', 1), mkprod(C, 'minor seller', 1), mkprod(A, 'age', 1, age_restricted=True), mkprod(Eo, 'opted out', 1), mkprod(A, 'removed', 1, status='removed')]
    allp = []; ct, ci = 'infinity', 9223372036854775807
    for _ in range(10):
        r = q('G6', seller_id=None, limit=3, cursor_time=ct, cursor_id=ci)
        if not r: break
        allp += ids(r); ct, ci = r[-1]['published_at'], r[-1]['id']
    check('G6 products newest first, paged, nothing hidden', allp[0] == pr_sold and set(allp) == set(pr + [pr_g, pr_sold, 1]) and len(allp) == len(set(allp)) and not set(allp) & set(pr_hidden), str(allp))
    check('G6 one store only', set(ids(q('G6', seller_id=G))) == {pr_g} and set(ids(q('G6', seller_id=A))) == set(pr + [pr_sold]))
    check('G6 a hidden seller has no products', q('G6', seller_id=B_) == [] and q('G6', seller_id=C) == [])
    d = q('G7', id=pr[0])
    check('G7 product with seller card', len(d) == 1 and d[0]['username'] == 'aso.karim' and d[0]['title'] == 'stone 0')
    check('G7 a sold-out product is still shown', q('G7', id=pr_sold)[0]['status'] == 'sold_out')
    check('G7 hidden and missing products look the same', all(q('G7', id=x) == [] for x in pr_hidden + [999999]))

    # tags
    sql("INSERT INTO post_tags VALUES (%(a)s, 'نبراس'), (%(b)s, 'نبراس'), (%(h)s, 'نبراس'), (%(g)s, 'نبراس'), (%(a)s, 'food')", a=a_reels[0], b=a_post, h=hidden['private_owner'], g=g_reels[0])
    check('guest_post_tags itself hides tags of hidden posts', guest('SELECT count(*) AS n FROM guest_post_tags WHERE post_id = %(h)s', h=hidden['private_owner'])[0]['n'] == 0
          and guest("SELECT count(*) AS n FROM guest_post_tags WHERE tag = $$نبراس$$")[0]['n'] == 3)
    allp = []; ct, ci = 'infinity', 9223372036854775807
    for _ in range(10):
        r = q('G8', tag='نبراس', limit=2, cursor_time=ct, cursor_id=ci)
        if not r: break
        allp += ids(r); ct, ci = r[-1]['published_at'], r[-1]['id']
    check('G8 tag page: visible posts only, newest first, paged', allp == [a_post, a_reels[0], g_reels[0]], str(allp))
    check('G8 an unknown tag is empty and the exact tag is matched, not a prefix', q('G8', tag='nope') == [] and q('G8', tag='fo') == [] and q('G8', tag='FOOD') == [] and ids(q('G8', tag='food')) == [a_reels[0]])

    # comments
    def mkc(post, user, body, minutes, **kw):
        c = dict(post_id=post, user_id=user, body=body); c.update(kw)
        return sql("INSERT INTO comments (%s, created_at) VALUES (%s, now() - %%(m)s * interval '1 minute') RETURNING id" % (','.join(c), ','.join('%%(%s)s' % k for k in c)), m=minutes, **c)[0]['id']
    c1 = mkc(a_post, G, 'first', 30); c2 = mkc(a_post, A, 'second', 20); c3 = mkc(a_post, G2, 'third', 10)
    c_reply = mkc(a_post, G, 'a reply', 5, parent_id=c1)
    c_hidden = [mkc(a_post, B_, 'private author', 25), mkc(a_post, C, 'minor author', 24), mkc(a_post, G, 'removed', 23, status='removed'), mkc(a_post, G, 'deleted', 22), mkc(a_post, Eo, 'opted out author', 21)]
    sql('UPDATE comments SET deleted_at = now() WHERE id = %(i)s', i=c_hidden[3]); c_on_hidden = mkc(hidden['pending'], G, 'on a hidden post', 5)
    allc = []; ct, ci = '-infinity', 0
    for _ in range(10):
        r = q('G9', post_id=a_post, limit=2, cursor_time=ct, cursor_id=ci)
        if not r: break
        allc += ids(r); ct, ci = r[-1]['created_at'], r[-1]['id']
    check('G9 comments: oldest first, paged, authors a guest may see, top level only', allc == [c1, c2, c3], str(allc))
    check('G9 the author card is public only', not (set(q('G9', post_id=a_post, cursor_time='-infinity', cursor_id=0)[0]) & SENSITIVE))
    check('G9 a hidden post shows no comments', q('G9', post_id=hidden['pending'], cursor_time='-infinity', cursor_id=0) == [])

    # search
    r = q('G10', q='gina', limit=10)
    check('G10 prefix on username, most followed first, hidden people never', set(ids(r)) == {G, G2} and r[0]['id'] in (G, G2))
    check('G10 prefix on display name', ids(q('G10', q='ali', limit=10)) == [G] and ids(q('G10', q='aso k', limit=10)) == [A])
    check('G10 hidden people are never found', all(q('G10', q=n, limit=10) == [] for n in ('private', 'minor_', 'suspended', 'opted', 'flagged', 'deleted_')))
    check('G10 % and _ are plain characters', q('G10', q='%', limit=10) == [] and q('G10', q='g_na', limit=10) == [] and q('G10', q='g%', limit=10) == [])
    check('G10 order by followers, then id', ids(q('G10', q='a', limit=10)) == [ANN, A, G], str(ids(q('G10', q='a', limit=10))))
    check('G10 limit', len(q('G10', q='g', limit=1)) == 1)

    # popular people (Explore)
    allu = []; cf, ci = 9223372036854775807, 9223372036854775807
    for _ in range(30):
        r = q('G14', limit=2, cursor_followers=cf, cursor_id=ci)
        if not r: break
        allu += ids(r); cf, ci = r[-1]['followers_count'], r[-1]['id']
    pub = guest('SELECT id, followers_count FROM guest_users')
    want = [x['id'] for x in sorted(pub, key=lambda x: (-x['followers_count'], -x['id']))]
    check('G14 popular people: every public person once, most followed first, paged', allu == want and len(want) >= 5, str(allu))
    check('G14 hidden people never appear and the card is public only', not set(allu) & {B_, C, D, Eo, H, I} and not (set(q('G14', limit=1, cursor_followers=cf + 10**12, cursor_id=ci)[0]) & SENSITIVE))
    check('G14 limit', len(q('G14', limit=3, cursor_followers=9223372036854775807, cursor_id=9223372036854775807)) == 3 and ids(q('G14', limit=1, cursor_followers=9223372036854775807, cursor_id=9223372036854775807)) == want[:1])

    # sitemaps
    allp = []; ct, ci = '-infinity', 0
    for _ in range(20):
        r = q('G11', limit=4, cursor_time=ct, cursor_id=ci)
        if not r: break
        allp += ids(r); ct, ci = r[-1]['updated_at'], r[-1]['id']
    check('G11 sitemap posts: indexable only', f_reel not in allp and not set(allp) & set(hidden.values()) and set(a_reels + [a_post] + g_reels + [g2_reel]) <= set(allp) and len(allp) == len(set(allp)), str(allp))
    sql('UPDATE posts SET noindex = true WHERE id = %(p)s', p=a_post)
    check('G11 a noindex post leaves the sitemap', a_post not in ids(q('G11', limit=50, cursor_time='-infinity', cursor_id=0)))
    check('G11 the cursor moves forward only', q('G11', limit=5, cursor_time='infinity', cursor_id=0) == [])
    r = q('G12', limit=50, cursor_id=0)
    check('G12 sitemap profiles: indexable, visible only', set(ids(r)) >= {1, A, G, G2} and F not in ids(r) and not set(ids(r)) & {B_, C, D, Eo, H, I} and ids(r) == sorted(ids(r)))
    check('G12 cursor and limit', ids(q('G12', limit=2, cursor_id=A)) == sorted(i for i in ids(r) if i > A)[:2])
    r = q('G13', limit=50, cursor_time='-infinity', cursor_id=0)
    allp = []; ct, ci = '-infinity', 0
    for _ in range(20):
        x = q('G13', limit=3, cursor_time=ct, cursor_id=ci)
        if not x: break
        allp += ids(x); ct, ci = x[-1]['updated_at'], x[-1]['id']
    check('G13 pages never repeat and cover every indexable product', len(allp) == len(set(allp)) and set(allp) == set(ids(r)), str(allp))
    sql('UPDATE products SET noindex = true WHERE id = %(p)s', p=pr[0])
    check('G13 sitemap products: visible only', set(ids(r)) >= set(pr + [pr_g, pr_sold]) and not set(ids(r)) & set(pr_hidden))
    check('G13 a noindex product leaves the sitemap', pr[0] not in ids(q('G13', limit=50, cursor_time='-infinity', cursor_id=0)))
    sql('UPDATE users SET search_indexable = false WHERE id = %(u)s', u=G)
    check('an owner who turns off search indexing leaves every sitemap but stays visible to guests', G not in ids(q('G12', limit=50, cursor_id=0)) and not set(g_reels) & set(ids(q('G11', limit=50, cursor_time='-infinity', cursor_id=0)))
          and pr_g not in ids(q('G13', limit=50, cursor_time='-infinity', cursor_id=0)) and len(q('G4', username='gina')) == 1 and len(q('G2', id=g_reels[0])) == 1)

    # a deleted post takes its rank row with it
    tmp = mkp(G2, minutes=1); sql("INSERT INTO guest_reel_rank VALUES ('ckb', %(p)s, 1)", p=tmp); sql('DELETE FROM posts WHERE id = %(p)s', p=tmp)
    check('deleting a post deletes its rank row', val("SELECT count(*) FROM guest_reel_rank WHERE post_id = %(p)s", p=tmp) == 0)

    # everything at once: a user opts out, or is suspended
    sql('UPDATE users SET guest_visible = false WHERE id = %(u)s', u=A)
    check('opt-out hides profile, posts, comments, products, tags and search at once',
          q('G4', username='aso.karim') == [] and q('G2', id=a_post) == [] and q('G5', user_id=A) == [] and q('G7', id=pr[1]) == [] and q('G10', q='aso', limit=10) == []
          and q('G8', tag='food') == [] and q('G9', post_id=a_post, cursor_time='-infinity', cursor_id=0) == [] and q('G3', ids=[a_reels[0]]) == [] and not set(a_reels) & set(ids(page('ckb', 50), 'post_id')))
    sql('UPDATE users SET guest_visible = true, suspended = true WHERE id = %(u)s', u=A)
    check('a suspension hides it all at once too', q('G4', username='aso.karim') == [] and q('G2', id=a_post) == [] and q('G6', seller_id=A) == [])
    sql('UPDATE users SET suspended = false WHERE id = %(u)s', u=A)

    # ───────── plan: the profile query uses the partial index ─────────
    sql('SET enable_seqscan = off')
    plan = '\n'.join(r['QUERY PLAN'] for r in sql('EXPLAIN ' + bind(B['G5']), user_id=A, limit=10, **{k: v for k, v in FIRST.items() if k != 'cursor_score'}))
    check('G5 uses the partial profile index', 'posts_guest_profile_idx' in plan, plan)
    sql('RESET enable_seqscan')

    # ───────── rollback ─────────
    cur.execute(read('rollback.sql'))
    check('rollback removes the views, the rank table and the role', val("SELECT count(*) FROM pg_class WHERE relname LIKE 'guest\\_%%'") == 0 and val("SELECT count(*) FROM pg_roles WHERE rolname = 'guest_reader'") == 0)
    check('rollback removes the new columns and keeps the data', val("SELECT count(*) FROM information_schema.columns WHERE column_name IN ('guest_visible', 'search_indexable', 'profile_flagged', 'noindex')") == 0
          and val('SELECT count(*) FROM users') >= 13 and val('SELECT count(*) FROM posts') > 10)
    check('rollback removes the indexes', val("SELECT to_regclass('posts_guest_profile_idx')") is None and val("SELECT to_regclass('products_guest_idx')") is None)
    check('rollback twice is fine', not fails(read('rollback.sql')))
    check('migration again after a rollback works', not fails(read('guest.sql')) and len(sql('SELECT 1 FROM guest_users')) > 0)
    cur.execute(read('rollback.sql'))
    cur.execute("DO $$ BEGIN IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'guest_reader') THEN DROP OWNED BY guest_reader; DROP ROLE guest_reader; END IF; END $$;")
    conn.close()
    print(f"{res['ok']} checks passed, {res['fail']} failed")
    return res['fail']

MUT = [
 # ── views: who a guest may see ──
 ('users: suspended ignored', 'guest.sql', "WHERE u.suspended = false AND", "WHERE true AND"),
 ('users: deleted ignored', 'guest.sql', "u.deleted_at IS NULL AND u.is_private = false AND u.guest_visible = true", "u.is_private = false AND u.guest_visible = true"),
 ('users: private shown', 'guest.sql', "u.is_private = false AND u.guest_visible = true", "u.guest_visible = true"),
 ('users: opt-out ignored', 'guest.sql', "u.guest_visible = true", "true"),
 ('users: flagged shown', 'guest.sql', "   AND u.profile_flagged = false AND u.age_group = 'adult';", "   AND u.age_group = 'adult';"),
 ('users: minors shown', 'guest.sql', "AND u.age_group = 'adult';", "AND true;"),
 ('users: exposes email', 'guest.sql', "u.search_indexable\n  FROM users u", "u.search_indexable, u.email\n  FROM users u"),
 ('users: exposes phone', 'guest.sql', "u.search_indexable\n  FROM users u", "u.search_indexable, u.phone_hmac\n  FROM users u"),
 ('users: exposes birth date', 'guest.sql', "u.search_indexable\n  FROM users u", "u.search_indexable, u.birth_date\n  FROM users u"),
 ('users: exposes age group', 'guest.sql', "u.search_indexable\n  FROM users u", "u.search_indexable, u.age_group\n  FROM users u"),
 ('users: not a barrier', 'guest.sql', "CREATE OR REPLACE VIEW guest_users WITH (security_barrier = true) AS", "CREATE OR REPLACE VIEW guest_users AS"),
 ('posts: status ignored', 'guest.sql', "WHERE p.status = 'published' AND p.deleted_at", "WHERE p.deleted_at"),
 ('posts: pending shown', 'guest.sql', "WHERE p.status = 'published' AND", "WHERE p.status IN ('published', 'pending') AND"),
 ('posts: deleted shown', 'guest.sql', "p.deleted_at IS NULL AND p.moderation_status = 'clean'", "p.moderation_status = 'clean'"),
 ('posts: moderation loose', 'guest.sql', "p.moderation_status = 'clean' AND p.audience", "p.moderation_status <> 'nsfw' AND p.audience"),
 ('posts: moderation ignored', 'guest.sql', "p.moderation_status = 'clean' AND p.audience", "true AND p.audience"),
 ('posts: audience loose', 'guest.sql', "p.audience = 'everyone' AND p.age_restricted", "p.audience <> 'private' AND p.age_restricted"),
 ('posts: audience ignored', 'guest.sql', "p.audience = 'everyone' AND p.age_restricted", "true AND p.age_restricted"),
 ('posts: age restricted shown', 'guest.sql', "p.age_restricted = false\n   AND p.published_at", "true\n   AND p.published_at"),
 ('posts: scheduled shown', 'guest.sql', "p.published_at <= now()", "p.published_at IS NOT NULL"),
 ('posts: unpublished shown', 'guest.sql', "p.published_at <= now()", "(p.published_at IS NULL OR p.published_at <= now())"),
 ('posts: published-now hidden', 'guest.sql', "p.published_at <= now()", "p.published_at < now()"),
 ('posts: expiry ignored', 'guest.sql', "(p.expires_at IS NULL OR p.expires_at > now())", "true"),
 ('posts: expiry edge', 'guest.sql', "p.expires_at > now()", "p.expires_at >= now()"),
 ('posts: no-expiry hidden', 'guest.sql', "(p.expires_at IS NULL OR p.expires_at > now())", "(p.expires_at > now())"),
 ('posts: owner not checked', 'guest.sql', "FROM posts p JOIN guest_users u ON u.id = p.user_id", "FROM posts p JOIN users u ON u.id = p.user_id"),
 ('posts: owner search flag', 'guest.sql', "u.search_indexable AS owner_search_indexable\n  FROM posts p", "true AS owner_search_indexable\n  FROM posts p"),
 ('posts: noindex column', 'guest.sql', "p.updated_at, p.noindex, u.search_indexable", "p.updated_at, false AS noindex, u.search_indexable"),
 ('posts: exposes status', 'guest.sql', "SELECT p.id, p.user_id, p.kind, p.caption", "SELECT p.id, p.user_id, p.kind, p.status, p.caption"),
 ('posts: exposes moderation', 'guest.sql', "p.updated_at, p.noindex, u.search_indexable", "p.updated_at, p.noindex, p.moderation_status, u.search_indexable"),
 ('posts: not a barrier', 'guest.sql', "CREATE OR REPLACE VIEW guest_posts WITH (security_barrier = true) AS", "CREATE OR REPLACE VIEW guest_posts AS"),
 ('media: not ready shown', 'guest.sql', "WHERE m.ready = true AND m.moderation_status = 'clean';", "WHERE m.moderation_status = 'clean';"),
 ('media: unmoderated shown', 'guest.sql', "m.ready = true AND m.moderation_status = 'clean'", "m.ready = true"),
 ('media: rejected shown', 'guest.sql', "m.ready = true AND m.moderation_status = 'clean'", "m.ready = true AND m.moderation_status <> 'nsfw'"),
 ('media: post not checked', 'guest.sql', "FROM post_media m JOIN guest_posts p ON p.id = m.post_id", "FROM post_media m JOIN posts p ON p.id = m.post_id"),
 ('tags: post not checked', 'guest.sql', "FROM post_tags t JOIN guest_posts p ON p.id = t.post_id;", "FROM post_tags t JOIN posts p ON p.id = t.post_id;"),
 ('comments: status ignored', 'guest.sql', "WHERE c.status = 'visible' AND c.deleted_at IS NULL;", "WHERE c.deleted_at IS NULL;"),
 ('comments: deleted shown', 'guest.sql', "c.status = 'visible' AND c.deleted_at IS NULL", "c.status = 'visible'"),
 ('comments: post not checked', 'guest.sql', "FROM comments c JOIN guest_posts p ON p.id = c.post_id JOIN guest_users u", "FROM comments c JOIN posts p ON p.id = c.post_id JOIN guest_users u"),
 ('comments: author not checked', 'guest.sql', "JOIN guest_users u ON u.id = c.user_id", "JOIN users u ON u.id = c.user_id"),
 ('comments: exposes email', 'guest.sql', "u.avatar_url\n  FROM comments c", "u.avatar_url, u.email\n  FROM comments c"),
 ('products: status ignored', 'guest.sql', "WHERE pr.status IN ('active', 'sold_out') AND", "WHERE true AND"),
 ('products: sold out hidden', 'guest.sql', "pr.status IN ('active', 'sold_out')", "pr.status = 'active'"),
 ('products: draft shown', 'guest.sql', "pr.status IN ('active', 'sold_out')", "pr.status IN ('active', 'sold_out', 'draft')"),
 ('products: deleted shown', 'guest.sql', "AND pr.deleted_at IS NULL AND pr.moderation_status", "AND pr.moderation_status"),
 ('products: moderation ignored', 'guest.sql', "pr.moderation_status = 'clean' AND pr.age_restricted", "true AND pr.age_restricted"),
 ('products: age restricted shown', 'guest.sql', "pr.age_restricted = false\n   AND pr.published_at", "true\n   AND pr.published_at"),
 ('products: scheduled shown', 'guest.sql', "pr.published_at <= now()", "pr.published_at IS NOT NULL"),
 ('products: expiry ignored', 'guest.sql', "(pr.expires_at IS NULL OR pr.expires_at > now())", "true"),
 ('products: seller not checked', 'guest.sql', "FROM products pr JOIN guest_users u", "FROM products pr JOIN users u"),
 ('products: noindex column', 'guest.sql', "pr.updated_at, pr.noindex, u.search_indexable", "pr.updated_at, false AS noindex, u.search_indexable"),
 ('rank: no cascade', 'guest.sql', "REFERENCES posts(id) ON DELETE CASCADE,\n  score", "REFERENCES posts(id),\n  score"),
 ('index: posts index unusable', 'guest.sql', "AND audience = 'everyone' AND age_restricted = false;", "AND audience = 'everyone' AND age_restricted = false AND language = 'ckb';"),
 ('role: reads users', 'guest.sql', "GRANT SELECT ON guest_users,", "GRANT SELECT ON users, guest_users,"),
 ('role: reads posts', 'guest.sql', "guest_reel_rank TO guest_reader;", "guest_reel_rank, posts TO guest_reader;"),
 ('role: reads comments', 'guest.sql', "guest_reel_rank TO guest_reader;", "guest_reel_rank, comments TO guest_reader;"),
 ('role: writes rank', 'guest.sql', "guest_reel_rank TO guest_reader;", "guest_reel_rank TO guest_reader;\nGRANT INSERT ON guest_reel_rank TO guest_reader;"),
 ('role: products view missing', 'guest.sql', "guest_comments, guest_products, guest_reel_rank TO", "guest_comments, guest_reel_rank TO"),
 ('role: no schema access', 'guest.sql', "GRANT USAGE ON SCHEMA public TO guest_reader;", "SELECT 1;"),
 ('defaults: guest_visible off', 'guest.sql', "guest_visible    boolean NOT NULL DEFAULT true", "guest_visible    boolean NOT NULL DEFAULT false"),
 ('defaults: search_indexable off', 'guest.sql', "search_indexable boolean NOT NULL DEFAULT true", "search_indexable boolean NOT NULL DEFAULT false"),
 ('defaults: flagged on', 'guest.sql', "profile_flagged  boolean NOT NULL DEFAULT false", "profile_flagged  boolean NOT NULL DEFAULT true"),
 ('defaults: posts noindex on', 'guest.sql', "ALTER TABLE posts    ADD COLUMN IF NOT EXISTS noindex boolean NOT NULL DEFAULT false;", "ALTER TABLE posts    ADD COLUMN IF NOT EXISTS noindex boolean NOT NULL DEFAULT true;"),
 ('defaults: products noindex on', 'guest.sql', "ALTER TABLE products ADD COLUMN IF NOT EXISTS noindex boolean NOT NULL DEFAULT false;", "ALTER TABLE products ADD COLUMN IF NOT EXISTS noindex boolean NOT NULL DEFAULT true;"),
 ('defaults: nullable', 'guest.sql', "guest_visible    boolean NOT NULL DEFAULT true", "guest_visible    boolean DEFAULT true"),
 # ── queries ──
 ('G1 language ignored', 'queries.sql', "WHERE r.language = :language AND", "WHERE true AND"),
 ('G1 kind ignored', 'queries.sql', "JOIN guest_posts p ON p.id = r.post_id AND p.kind = :kind::text", "JOIN guest_posts p ON p.id = r.post_id"),
 ('G1 visibility skipped', 'queries.sql', "JOIN guest_posts p ON p.id = r.post_id AND p.kind = :kind::text", "JOIN posts p ON p.id = r.post_id AND p.kind = :kind::text"),
 ('G1 cursor repeats', 'queries.sql', "(r.score, r.post_id) < (:cursor_score::float8, :cursor_id::bigint)", "(r.score, r.post_id) <= (:cursor_score::float8, :cursor_id::bigint)"),
 ('G1 cursor skips ties', 'queries.sql', "(r.score, r.post_id) < (:cursor_score::float8, :cursor_id::bigint)", "r.score < :cursor_score::float8 AND :cursor_id::bigint > 0"),
 ('G1 cursor ignored', 'queries.sql', "(r.score, r.post_id) < (:cursor_score::float8, :cursor_id::bigint)", "(:cursor_score::float8 > 0 AND :cursor_id::bigint > 0)"),
 ('G1 order ascending', 'queries.sql', "ORDER BY r.score DESC, r.post_id DESC\n   LIMIT :limit * 4", "ORDER BY r.score ASC, r.post_id ASC\n   LIMIT :limit * 4"),
 ('G1 window too small', 'queries.sql', "LIMIT :limit * 4", "LIMIT :limit"),
 ('G1 cap 3', 'queries.sql', "WHERE c.rn <= 2", "WHERE c.rn <= 3"),
 ('G1 cap by reel', 'queries.sql', "PARTITION BY c.user_id", "PARTITION BY c.post_id"),
 ('G1 cap off', 'queries.sql', "WHERE c.rn <= 2", "WHERE true"),
 ('G1 cap order', 'queries.sql', "OVER (PARTITION BY c.user_id ORDER BY c.score DESC, c.post_id DESC)", "OVER (PARTITION BY c.user_id ORDER BY c.score ASC, c.post_id ASC)"),
 ('G1 final order', 'queries.sql', "ORDER BY c.score DESC, c.post_id DESC LIMIT :limit;", "ORDER BY c.post_id DESC LIMIT :limit;"),
 ('G1 final limit', 'queries.sql', "c.post_id DESC LIMIT :limit;", "c.post_id DESC LIMIT 1000;"),
 ('G2 id ignored', 'queries.sql', "WHERE p.id = :id;\n\n-- G3", "WHERE true;\n\n-- G3"),
 ('G2 author not checked', 'queries.sql', "FROM guest_posts p JOIN guest_users u ON u.id = p.user_id\n WHERE p.id = :id", "FROM guest_posts p JOIN users u ON u.id = p.user_id\n WHERE p.id = :id"),
 ('G2 raw table', 'queries.sql', "FROM guest_posts p JOIN guest_users u ON u.id = p.user_id\n WHERE p.id = :id", "FROM posts p JOIN guest_users u ON u.id = p.user_id\n WHERE p.id = :id"),
 ('G3 ids ignored', 'queries.sql', "WHERE m.post_id = ANY(:ids::bigint[])", "WHERE true"),
 ('G3 raw table', 'queries.sql', "FROM guest_post_media m\n WHERE m.post_id = ANY", "FROM post_media m\n WHERE m.post_id = ANY"),
 ('G3 order', 'queries.sql', "ORDER BY m.post_id, m.position", "ORDER BY m.position, m.post_id"),
 ('G4 case sensitive', 'queries.sql', "WHERE lower(u.username) = lower(:username);", "WHERE u.username = :username;"),
 ('G4 stored counter', 'queries.sql', "(SELECT count(*) FROM guest_posts gp WHERE gp.user_id = u.id)", "(SELECT count(*) FROM posts gp WHERE gp.user_id = u.id)"),
 ('G4 prefix', 'queries.sql', "WHERE lower(u.username) = lower(:username);", "WHERE lower(u.username) LIKE lower(:username) || '%';"),
 ('G4 raw table', 'queries.sql', "  FROM guest_users u\n WHERE lower(u.username)", "  FROM users u\n WHERE lower(u.username)"),
 ('G5 user ignored', 'queries.sql', "WHERE p.user_id = :user_id AND (p.published_at, p.id) <", "WHERE (p.published_at, p.id) <"),
 ('G5 cursor repeats', 'queries.sql', "WHERE p.user_id = :user_id AND (p.published_at, p.id) <", "WHERE p.user_id = :user_id AND (p.published_at, p.id) <="),
 ('G5 order ascending', 'queries.sql', "(:cursor_time::timestamptz, :cursor_id::bigint)\n ORDER BY p.published_at DESC, p.id DESC\n LIMIT :limit;\n\n-- G6", "(:cursor_time::timestamptz, :cursor_id::bigint)\n ORDER BY p.published_at ASC, p.id ASC\n LIMIT :limit;\n\n-- G6"),
 ('G5 raw table', 'queries.sql', "  FROM guest_posts p\n WHERE p.user_id = :user_id", "  FROM posts p\n WHERE p.user_id = :user_id"),
 ('G5 limit', 'queries.sql', "ORDER BY p.published_at DESC, p.id DESC\n LIMIT :limit;\n\n-- G6", "ORDER BY p.published_at DESC, p.id DESC\n LIMIT 1000;\n\n-- G6"),
 ('G6 seller required', 'queries.sql', "(:seller_id::bigint IS NULL OR pr.seller_id = :seller_id::bigint)", "(pr.seller_id = :seller_id::bigint)"),
 ('G6 seller ignored', 'queries.sql', "(:seller_id::bigint IS NULL OR pr.seller_id = :seller_id::bigint)", "(:seller_id::bigint IS NULL OR true)"),
 ('G6 cursor repeats', 'queries.sql', "(pr.published_at, pr.id) < (", "(pr.published_at, pr.id) <= ("),
 ('G6 order ascending', 'queries.sql', "ORDER BY pr.published_at DESC, pr.id DESC", "ORDER BY pr.published_at ASC, pr.id ASC"),
 ('G6 raw table', 'queries.sql', "  FROM guest_products pr\n WHERE (:seller_id", "  FROM products pr\n WHERE (:seller_id"),
 ('G7 seller not checked', 'queries.sql', "FROM guest_products pr JOIN guest_users u ON u.id = pr.seller_id\n WHERE pr.id = :id", "FROM guest_products pr JOIN users u ON u.id = pr.seller_id\n WHERE pr.id = :id"),
 ('G7 raw table', 'queries.sql', "FROM guest_products pr JOIN guest_users u ON u.id = pr.seller_id\n WHERE pr.id = :id", "FROM products pr JOIN guest_users u ON u.id = pr.seller_id\n WHERE pr.id = :id"),
 ('G7 id ignored', 'queries.sql', "WHERE pr.id = :id;", "WHERE true;"),
 ('G8 tag ignored', 'queries.sql', "WHERE t.tag = :tag AND", "WHERE true AND"),
 ('G8 tag prefix', 'queries.sql', "WHERE t.tag = :tag AND", "WHERE t.tag LIKE :tag || '%' AND"),
 ('G8 tag case', 'queries.sql', "WHERE t.tag = :tag AND", "WHERE lower(t.tag) = lower(:tag) AND"),
 ('G8 raw tags', 'queries.sql', "FROM guest_post_tags t JOIN guest_posts p", "FROM post_tags t JOIN guest_posts p"),
 ('G8 raw posts', 'queries.sql', "FROM guest_post_tags t JOIN guest_posts p", "FROM guest_post_tags t JOIN posts p"),
 ('G8 cursor repeats', 'queries.sql', "WHERE t.tag = :tag AND (p.published_at, p.id) <", "WHERE t.tag = :tag AND (p.published_at, p.id) <="),
 ('G8 order ascending', 'queries.sql', "ORDER BY p.published_at DESC, p.id DESC\n LIMIT :limit;\n\n-- G9", "ORDER BY p.published_at ASC, p.id ASC\n LIMIT :limit;\n\n-- G9"),
 ('G9 replies shown', 'queries.sql', "AND c.parent_id IS NULL", ""),
 ('G9 post ignored', 'queries.sql', "WHERE c.post_id = :post_id AND", "WHERE true AND"),
 ('G9 cursor repeats', 'queries.sql', "(c.created_at, c.id) > (", "(c.created_at, c.id) >= ("),
 ('G9 newest first', 'queries.sql', "ORDER BY c.created_at, c.id", "ORDER BY c.created_at DESC, c.id DESC"),
 ('G9 raw table', 'queries.sql', "  FROM guest_comments c\n WHERE c.post_id", "  FROM comments c\n WHERE c.post_id"),
 ('G10 username missing', 'queries.sql', "WHERE starts_with(lower(u.username), :q) OR starts_with(lower(u.display_name), :q)", "WHERE starts_with(lower(u.display_name), :q)"),
 ('G10 display name missing', 'queries.sql', "WHERE starts_with(lower(u.username), :q) OR starts_with(lower(u.display_name), :q)", "WHERE starts_with(lower(u.username), :q)"),
 ('G10 wildcard', 'queries.sql', "WHERE starts_with(lower(u.username), :q) OR starts_with(lower(u.display_name), :q)", "WHERE lower(u.username) LIKE :q || '%' OR lower(u.display_name) LIKE :q || '%'"),
 ('G10 contains', 'queries.sql', "WHERE starts_with(lower(u.username), :q) OR starts_with(lower(u.display_name), :q)", "WHERE strpos(lower(u.username), :q) > 0 OR strpos(lower(u.display_name), :q) > 0"),
 ('G10 order by id', 'queries.sql', "ORDER BY u.followers_count DESC, u.id\n LIMIT :limit;\n\n-- G11", "ORDER BY u.id\n LIMIT :limit;\n\n-- G11"),
 ('G10 raw table', 'queries.sql', "  FROM guest_users u\n WHERE starts_with", "  FROM users u\n WHERE starts_with"),
 ('G11 owner opt-out ignored', 'queries.sql', "WHERE p.owner_search_indexable AND NOT p.noindex AND", "WHERE NOT p.noindex AND"),
 ('G11 noindex ignored', 'queries.sql', "WHERE p.owner_search_indexable AND NOT p.noindex AND", "WHERE p.owner_search_indexable AND"),
 ('G11 cursor repeats', 'queries.sql', "(p.updated_at, p.id) > (", "(p.updated_at, p.id) >= ("),
 ('G11 order descending', 'queries.sql', "ORDER BY p.updated_at, p.id", "ORDER BY p.updated_at DESC, p.id DESC"),
 ('G11 raw table', 'queries.sql', "  FROM guest_posts p\n WHERE p.owner_search_indexable", "  FROM posts p\n WHERE p.owner_search_indexable"),
 ('G12 opt-out ignored', 'queries.sql', "WHERE u.search_indexable AND u.id >", "WHERE u.id >"),
 ('G12 cursor repeats', 'queries.sql', "AND u.id > :cursor_id::bigint", "AND u.id >= :cursor_id::bigint"),
 ('G12 order descending', 'queries.sql', "ORDER BY u.id\n LIMIT :limit;\n\n-- G13", "ORDER BY u.id DESC\n LIMIT :limit;\n\n-- G13"),
 ('G13 owner opt-out ignored', 'queries.sql', "WHERE pr.owner_search_indexable AND NOT pr.noindex AND", "WHERE NOT pr.noindex AND"),
 ('G13 noindex ignored', 'queries.sql', "WHERE pr.owner_search_indexable AND NOT pr.noindex AND", "WHERE pr.owner_search_indexable AND"),
 ('G13 cursor repeats', 'queries.sql', "(pr.updated_at, pr.id) > (", "(pr.updated_at, pr.id) >= ("),
 ('G14 raw table', 'queries.sql', "  FROM guest_users u\n WHERE (u.followers_count::bigint", "  FROM users u\n WHERE (u.followers_count::bigint"),
 ('G14 order by id', 'queries.sql', "ORDER BY u.followers_count DESC, u.id DESC\n LIMIT :limit;\n", "ORDER BY u.id DESC\n LIMIT :limit;\n"),
 ('G14 ascending', 'queries.sql', "ORDER BY u.followers_count DESC, u.id DESC\n LIMIT :limit;\n", "ORDER BY u.followers_count, u.id\n LIMIT :limit;\n"),
 ('G14 cursor repeats', 'queries.sql', "< (:cursor_followers::bigint", "<= (:cursor_followers::bigint"),
 ('G14 cursor ignored', 'queries.sql', "WHERE (u.followers_count::bigint, u.id) < (:cursor_followers::bigint, :cursor_id::bigint)", "WHERE :cursor_followers::bigint = :cursor_followers::bigint AND :cursor_id::bigint = :cursor_id::bigint"),
 ('G14 limit ignored', 'queries.sql', "ORDER BY u.followers_count DESC, u.id DESC\n LIMIT :limit;\n", "ORDER BY u.followers_count DESC, u.id DESC\n LIMIT :limit * 2;\n"),
 # ── rollback ──
 ('rollback: leaves views', 'rollback.sql', "DROP VIEW IF EXISTS guest_comments;", ""),
 ('rollback: leaves rank table', 'rollback.sql', "DROP TABLE IF EXISTS guest_reel_rank;", ""),
 ('rollback: leaves columns', 'rollback.sql', "ALTER TABLE posts DROP COLUMN IF EXISTS noindex;", ""),
 ('rollback: leaves user columns', 'rollback.sql', "DROP COLUMN IF EXISTS guest_visible;", ";"),
 ('rollback: leaves the role', 'rollback.sql', "    DROP ROLE guest_reader;", "    NULL;"),
 ('rollback: leaves the indexes', 'rollback.sql', "DROP INDEX IF EXISTS posts_guest_profile_idx;", ""),
]

def main():
    if '--mutants' not in sys.argv:
        f = run(blocks(read('queries.sql')), verbose='-v' in sys.argv); print('FAILED' if f else 'ALL PASSED', f); sys.exit(1 if f else 0)
    only = [a for a in sys.argv[1:] if not a.startswith('-')]
    todo = [m for m in MUT if not only or any(o in m[0] for o in only)]
    orig = {n: read(n) for n in ('queries.sql', 'guest.sql', 'rollback.sql')}; caught = 0; bad = []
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
    print(f'{caught} of {len(todo)} mutants caught'); print('SURVIVORS:', bad)
    sys.exit(0 if caught == len(todo) else 1)

if __name__ == '__main__': main()
