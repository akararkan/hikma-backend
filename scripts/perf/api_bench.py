#!/usr/bin/env python3
"""API latency/payload benchmark (spec §2.4-H, §5, §14). Read-only: GET requests only.

Usage:
  python3 scripts/perf/api_bench.py --base http://localhost:8097 --user yusuf_ahmed --out /tmp/bench.json [--n 50] [--label before]

For every endpoint: N sequential requests (identity encoding) -> wall time p50/p95/p99 (ms), raw bytes;
one gzip request -> compressed bytes and Content-Encoding; then a burst of 10 parallel requests x 5 rounds
-> p50/p95. If the server sends `Server-Timing: app;dur=..`, that server-side time is reported too.
The password comes from env PERF_PASSWORD (default: the documented demo password). Tokens are never written out.
"""
import argparse, concurrent.futures as cf, gzip, http.client, json, os, statistics, sys, time, urllib.parse

def pct(v, p):
    if not v: return None
    s = sorted(v); k = max(0, min(len(s) - 1, int(round(p / 100 * len(s) + 0.5)) - 1))
    return round(s[k], 1)

class Client:
    def __init__(self, base):
        u = urllib.parse.urlparse(base); self.host, self.port = u.hostname, u.port or 80
        self.token = None
    def req(self, method, path, body=None, enc='identity', timeout=30):
        c = http.client.HTTPConnection(self.host, self.port, timeout=timeout)
        h = {'Accept-Encoding': enc, 'Accept': 'application/json'}
        if self.token: h['Authorization'] = 'Bearer ' + self.token
        if body is not None: h['Content-Type'] = 'application/json'; body = json.dumps(body)
        t0 = time.perf_counter(); c.request(method, path, body, h); r = c.getresponse(); data = r.read()
        dt = (time.perf_counter() - t0) * 1000
        hd = {k.lower(): v for k, v in r.getheaders()}; c.close()
        return r.status, data, dt, hd

def server_ms(hd):
    st = hd.get('server-timing', '')
    for part in st.split(','):
        part = part.strip()
        if part.startswith('app') and 'dur=' in part:
            try: return float(part.split('dur=')[1].split(';')[0])
            except ValueError: return None
    return None

def main():
    ap = argparse.ArgumentParser(); ap.add_argument('--base', required=True); ap.add_argument('--user', default='yusuf_ahmed')
    ap.add_argument('--out'); ap.add_argument('--n', type=int, default=50); ap.add_argument('--label', default='run')
    a = ap.parse_args(); c = Client(a.base)
    st, data, _, _ = c.req('POST', '/api/v1/auth/login', {'username': a.user, 'password': os.environ.get('PERF_PASSWORD', 'Nibras!Demo2026')})
    if st != 200: sys.exit('login failed %s' % st)
    j = json.loads(data); c.token = j['accessToken']; uid = j['user']['id']; uname = j['user'].get('username', a.user)
    def jget(p):
        s, d, _, _ = c.req('GET', p); return json.loads(d) if s == 200 and d else None
    def first_id(o, keys=('id',)):
        items = o if isinstance(o, list) else (o or {}).get('items') or (o or {}).get('content') or (o or {}).get('results') or []
        for it in items:
            for k in keys:
                if isinstance(it, dict) and it.get(k): return it[k]
            if isinstance(it, dict) and isinstance(it.get('post'), dict) and it['post'].get('id'): return it['post']['id']
        return None
    fy = jget('/api/v1/feed/for-you?limit=15'); post_id = first_id(fy)
    rl = jget('/api/v1/reels/latest?limit=10'); reel_id = first_id(rl)
    eps = [
        ('feed for-you (15)', '/api/v1/feed/for-you?limit=15'),
        ('feed following (15)', '/api/v1/feed/following?limit=15'),
        ('feed trending', '/api/v1/feed/trending?limit=20'),
        ('feed home (legacy)', '/api/v1/posts/feed/home?size=15'),
        ('reels latest (10)', '/api/v1/reels/latest?limit=10'),
        ('reels following (10)', '/api/v1/reels/following?limit=10'),
        ('reels feed (10)', '/api/v1/reels/feed?limit=10'),
        ('stories tray', '/api/v1/stories/tray'),
        ('post detail', '/api/v1/posts/%s' % post_id if post_id else None),
        ('post comments', '/api/v1/posts/%s/comments' % post_id if post_id else None),
        ('reel detail', '/api/v1/reels/%s' % reel_id if reel_id else None),
        ('notifications list', '/api/v1/notifications?size=20'),
        ('notifications unread count', '/api/v1/notifications/unread/count'),
        ('profile me', '/api/v1/users/me/profile'),
        ('profile by username', '/api/v1/users/username/%s' % uname),
        ('who-to-follow', '/api/v1/users/who-to-follow'),
        ('suggestions detailed', '/api/v1/posts/suggestions/detailed'),
        ('search v2 "news"', '/api/v1/search/v2?q=news'),
        ('search suggest', '/api/v1/search/suggest?q=ne'),
        ('search trending', '/api/v1/search/trending'),
        ('conversations list', '/api/v1/conversations'),
        ('messaging unread count', '/api/v1/messaging/unread-count'),
        ('follow-requests count', '/api/v1/users/me/follow-requests/count'),
    ]
    conv = jget('/api/v1/conversations'); cid = first_id(conv)
    if cid: eps.append(('chat messages', '/api/v1/conversations/%s/messages?limit=30' % cid))
    out = {'label': a.label, 'base': a.base, 'n': a.n, 'when': time.strftime('%Y-%m-%d %H:%M:%S'), 'endpoints': {}}
    for name, path in eps:
        if not path: continue
        s, d, _, _ = c.req('GET', path)
        if s != 200:
            out['endpoints'][name] = {'path': path, 'status': s, 'note': 'not measured'}; continue
        times, srv = [], []
        for _ in range(a.n):
            s, d, dt, hd = c.req('GET', path); times.append(dt); sm = server_ms(hd)
            if sm is not None: srv.append(sm)
        raw = len(d)
        s2, g, _, hd2 = c.req('GET', path, enc='gzip')
        enc = hd2.get('content-encoding', 'identity'); gz = len(g) if enc == 'gzip' else len(gzip.compress(d, 6))
        burst = []
        with cf.ThreadPoolExecutor(10) as ex:
            for _ in range(5):
                futs = [ex.submit(c.req, 'GET', path) for _ in range(10)]
                burst += [f.result()[2] for f in futs]
        out['endpoints'][name] = {'path': path.split('?')[0], 'status': 200, 'raw_bytes': raw, 'gzip_bytes': gz,
            'server_compresses': enc == 'gzip', 'p50': pct(times, 50), 'p95': pct(times, 95), 'p99': pct(times, 99),
            'burst10_p50': pct(burst, 50), 'burst10_p95': pct(burst, 95),
            'server_timing_p50': pct(srv, 50) if srv else None, 'etag': 'etag' in hd2, 'cache_control': hd2.get('cache-control')}
        print('%-28s %6d B (gz %6d)  p50 %6.1f  p95 %6.1f  burst p95 %6.1f  %s' % (name, raw, gz, pct(times, 50), pct(times, 95), pct(burst, 95), 'GZIP' if enc == 'gzip' else ''), flush=True)
    if a.out: json.dump(out, open(a.out, 'w'), indent=1)
if __name__ == '__main__': main()
