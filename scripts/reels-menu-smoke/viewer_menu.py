"""Viewer menu: every reversible action on a real demo reel (like, save, collections, translate, why, not-interested + undo, mute, block + undo)."""
from api import *
import json, re, sys
res=[]
def rec(action, status, note=''):
    res.append((action,status,note)); print(f'{action:44s} {status}  {note}'[:200])
t,_=login('yusuf_ahmed')
def ids(path):
    s,r=call('GET',path,t); return [i['reelId'] for i in (r.get('items') or [])] if s==200 else []
s,r=call('GET','/api/v1/reels/latest?limit=20',t)
items=r['items']
# pick a reel whose creator the viewer does not follow
pick=next((i for i in items if i['author']['followState'] in ('NONE',)), items[0])
R=pick['reelId']; C=pick['author']['id']
print('reel',R,'creator',C,pick['author']['handle'],pick['author']['followState'])
# 1 details
s,b=call('GET',f'/api/v1/reels/{R}',t); rec('GET /reels/{id} (details)', s, f"publishedAt={b.get('publishedAt') if isinstance(b,dict) else b}")
s,b=call('GET','/reels/'+R,None,raw=True); rec('public share page GET /reels/{id}', s, 'og:title' in (b or '') and 'og tags' or str(b)[:60])
# like
s,b=call('PUT',f'/api/v1/reels/{R}/like',t); rec('like PUT', s, str(b)); s,b=call('PUT',f'/api/v1/reels/{R}/like',t); rec('like PUT again (idempotent)', s, str(b))
s,b=call('DELETE',f'/api/v1/reels/{R}/like',t); rec('like DELETE', s, str(b))
# save
s,b=call('PUT',f'/api/v1/reels/{R}/save',t,{}); rec('save PUT', s, str(b)); s,b=call('DELETE',f'/api/v1/reels/{R}/save',t); rec('save DELETE', s, str(b))
# collections
s,b=call('POST','/api/v1/me/collections',t,{'name':'rmb-test'}); rec('collection create', s, str(b)[:80])
s,b=call('PUT',f'/api/v1/reels/{R}/save',t,{'collection':'rmb-test'}); rec('save into collection', s, str(b))
s,b=call('GET','/api/v1/me/collections',t); rec('collections list', s, str(b)[:100])
s,b=call('GET','/api/v1/me/collections/rmb-test/items',t); rec('collection items', s, str(b)[:100])
call('DELETE',f'/api/v1/reels/{R}/save',t)
s,b=call('DELETE','/api/v1/me/collections/rmb-test',t); rec('collection delete', s, str(b)[:80])
# translate / why / download / reasons / repost
s,b=call('POST',f'/api/v1/reels/{R}/translate?to=en',t,{}); rec('translate POST', s, str(b)[:120])
s,b=call('GET',f'/api/v1/feed/items/{R}/why-seeing-this',t); rec('why-seeing-this (items path)', s, json.dumps([x['code'] for x in b.get('reasons',[])]) if isinstance(b,dict) else str(b)[:100])
s,b=call('GET',f'/api/v1/posts/{R}/why-seeing-this',t); rec('why-seeing-this (posts path)', s, json.dumps([x['code'] for x in b.get('reasons',[])]) if isinstance(b,dict) else str(b)[:100])
s,b=call('POST',f'/api/v1/reels/{R}/download',t,{}); rec('download POST (not allowed)', s, str(b)[:120])
s,b=call('GET','/api/v1/reels/report-reasons',t); rec('report-reasons', s, str(b)[:80])
s,b=call('PUT',f'/api/v1/reels/{R}/repost',t); rec('repost PUT', s, str(b)); s,b=call('DELETE',f'/api/v1/reels/{R}/repost',t); rec('repost DELETE', s, str(b))
# captions
m=re.search(r'/media/([0-9a-f-]{36})/', pick['media'].get('mp4Url') or pick['media'].get('hlsUrl') or '')
if m:
    s,b=call('GET',f'/api/v1/media/videos/{m.group(1)}/captions',t); rec('captions list', s, str(b)[:100])
# comments
s,b=call('GET',f'/api/v1/reels/{R}/comments?sort=top',t); rec('comments list', s, f"items={len(b.get('items',[])) if isinstance(b,dict) else b}")
s,b=call('POST',f'/api/v1/reels/{R}/comments',t,{'text':'rmb smoke test comment'},{'Idempotency-Key':'rmb-smoke-1'}); rec('comment POST', s, str(b)[:100])
cid=(b or {}).get('id') or (b or {}).get('commentId') if isinstance(b,dict) else None
if cid:
    s,b=call('PATCH',f'/api/v1/reels/{R}/comments/{cid}',t,{'text':'rmb smoke edited'}); rec('comment PATCH (edit own)', s, str(b)[:80])
    s,b=call('DELETE',f'/api/v1/reels/{R}/comments/{cid}',t); rec('comment DELETE (own)', s, str(b)[:80])
# not interested + undo
for scope in ('REEL','CREATOR'):
    s,b=call('POST',f'/api/v1/reels/{R}/not-interested',t,{'scope':scope}); rec(f'not-interested {scope}', s, str(b))
    fid=b.get('feedbackId') if isinstance(b,dict) else None
    gone = {k:(R not in ids(p)) if scope=='REEL' else all(x['author']['id']!=C for x in call('GET',p,t)[1].get('items',[])) for k,p in [('latest','/api/v1/reels/latest?limit=30'),('following','/api/v1/reels/following?limit=30'),('friends','/api/v1/reels/friends?limit=30')]}
    rec(f'  → hidden from feeds after {scope}', 200 if all(gone.values()) else 'FAIL', json.dumps(gone))
    if fid:
        s,b2=call('DELETE',f'/api/v1/feed/feedback/{fid}',t); rec(f'  undo feedback {scope}', s, str(b2)[:60])
# mute / block
for name,on,off in [('mute',('POST',f'/api/v1/settings/privacy/muted/{C}'),('DELETE',f'/api/v1/settings/privacy/muted/{C}')),('block',('POST',f'/api/v1/users/{C}/block'),('DELETE',f'/api/v1/users/{C}/block'))]:
    s,b=call(on[0],on[1],t); rec(f'{name} creator', s, str(b)[:80])
    gone={k:all(x['author']['id']!=C for x in call('GET',p,t)[1].get('items',[])) for k,p in [('latest','/api/v1/reels/latest?limit=30'),('following','/api/v1/reels/following?limit=30'),('friends','/api/v1/reels/friends?limit=30'),('forYou','/api/v1/reels/feed')]}
    s2,b2=call('GET',f'/api/v1/reels/{R}',t); gone['direct']=(s2 in (404,403))
    rec(f'  → creator hidden after {name}', 200 if all(gone.values()) else 'FAIL', json.dumps(gone))
    s,b=call(off[0],off[1],t); rec(f'  un{name}', s, str(b)[:60])
    s2,b2=call('GET',f'/api/v1/reels/{R}',t); rec(f'  reel visible again after un{name}', s2, '')
print(f'\n{sum(1 for r in res if r[1] in (200,201,204,""))} ok / {len(res)} checks')
