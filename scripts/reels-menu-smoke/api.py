import json, urllib.request, urllib.error, sys
import os
BASE=os.environ.get('SMOKE_BASE','http://localhost:8080')   # point at any running backend
def call(method, path, token=None, body=None, headers=None, raw=False):
    h={'Content-Type':'application/json'}
    if token: h['Authorization']='Bearer '+token
    if headers: h.update(headers)
    data=json.dumps(body).encode() if body is not None else None
    req=urllib.request.Request(BASE+path, data=data, method=method, headers=h)
    try:
        with urllib.request.urlopen(req, timeout=60) as r:
            b=r.read(); 
            return r.status, (b.decode('utf-8','replace') if raw else (json.loads(b) if b else None))
    except urllib.error.HTTPError as e:
        b=e.read()
        try: return e.code, json.loads(b)
        except Exception: return e.code, b.decode('utf-8','replace')[:300]
def login(user, pw='Nibras!Demo2026'):
    s,b=call('POST','/api/v1/auth/login',body={'username':user,'password':pw})
    if s!=200: raise SystemExit('login failed %s %s'%(s,b))
    return b.get('accessToken') or b.get('token') or (b.get('data') or {}).get('accessToken'), b
