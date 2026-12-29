"""Private account gate (non-follower cannot see a private creator's reel) and the download job."""
from api import *
import json, time, re
res=[]
def rec(a,s,n=''):
    res.append((a,s,n)); print(f'{a:54s} {s}  {n}'[:215])
tc,_=login('ayesha_siddiqui')
tv,_=login('yusuf_ahmed')
s,r=call('GET','/api/v1/reels/latest?limit=3',tv); src=r['items'][0]['media']
asset=re.search(r'/media/([0-9a-f-]{36})/', src['mp4Url']).group(1)
s,b=call('POST','/api/v1/posts',tc,{'postType':'REEL','textContent':'RMB throwaway #rmbtest','visibility':'PUBLIC','mediaUrls':[src['mp4Url']],'mediaTypes':['VIDEO'],'mediaIds':[asset]}); R=b['id']; rec('create throwaway (with linked asset)', s, R)
# find a viewer that does NOT follow layla
tn=tv   # yusuf_ahmed does not follow ayesha_siddiqui (followState NONE)
s,b=call('GET',f'/api/v1/reels/{R}',tn); print('viewer followState:', b['author']['followState'])
tf,_=login('dr_layla_haddad')   # follows? checked below

def vis(tok): return R in [i['reelId'] for i in call('GET','/api/v1/reels/latest?limit=30',tok)[1].get('items',[])]
rec('non-follower sees PUBLIC reel in latest', 200 if vis(tn) else 'FAIL')
s,b=call('PUT','/api/v1/settings/privacy/account',tc,{'accountPrivacy':'PRIVATE'}); rec('owner → private', s)
rec('  private: non-follower latest', 200 if not vis(tn) else 'FAIL')
s2,_=call('GET',f'/api/v1/reels/{R}',tn); rec('  private: non-follower direct GET', s2, 'hidden' if s2==404 else 'LEAK')
s2,_=call('GET','/reels/'+R,None,raw=True); rec('  private: public share page', s2, 'unavailable' if s2==404 else 'LEAK')
s2,_=call('GET',f'/api/v1/reels/{R}',tc); rec('  private: OWNER direct GET', s2, 'visible (correct)' if s2==200 else 'hidden')
s,b=call('PUT','/api/v1/settings/privacy/account',tc,{'accountPrivacy':'PUBLIC'}); rec('owner → public again', s)
# download with a linked asset
s,b=call('PATCH',f'/api/v1/reels/{R}',tc,{'permissions':{'download':True}}); rec('creator allows download', s)
s,b=call('POST',f'/api/v1/reels/{R}/download',tv,{}); rec('download POST (allowed)', s, str(b)[:130])
st=b.get('state') if isinstance(b,dict) else None
for i in range(45):
    if st in ('READY','FAILED'): break
    time.sleep(2); s,b=call('GET',f'/api/v1/reels/{R}/download',tv); st=b.get('state') if isinstance(b,dict) else None
rec('download job final', s, f"state={st} url={'yes' if isinstance(b,dict) and b.get('url') else 'no'} size={b.get('sizeBytes') if isinstance(b,dict) else ''}")
if isinstance(b,dict) and b.get('url'):
    import urllib.request
    try:
        req=urllib.request.Request('http://localhost:8095'+b['url'] if b['url'].startswith('/') else b['url'])
        with urllib.request.urlopen(req,timeout=30) as r2: data=r2.read(64); rec('download file fetch', r2.status, f"bytes={len(data)} mp4={'ftyp' in data[:16].decode('latin1')}")
    except Exception as e: rec('download file fetch', 'ERR', str(e)[:100])
s,b=call('DELETE',f'/api/v1/reels/{R}',tc); rec('cleanup: delete throwaway', s)
print(f'\n{sum(1 for r in res if r[1] in (200,201,204,""))} ok / {len(res)} checks')
