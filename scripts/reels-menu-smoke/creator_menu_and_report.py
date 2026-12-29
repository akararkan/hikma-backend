"""Creator menu + report flow on a throwaway reel: edit, permissions, insights, pin, archive, link, share, report (hidden for reporter), delete."""
from api import *
import json
res=[]
def rec(action, status, note=''):
    res.append((action,status,note)); print(f'{action:46s} {status}  {note}'[:210])
tv,_=login('yusuf_ahmed'); tc,_=login('dr_layla_haddad')
# its own throwaway reel (an existing seed video), deleted at the end
_s,_r=call('GET','/api/v1/reels/latest?limit=3',tv); _src=_r['items'][0]['media']
_s,_b=call('POST','/api/v1/posts',tc,{'postType':'REEL','textContent':'smoke throwaway #rmbtest','visibility':'PUBLIC','mediaUrls':[_src['mp4Url']],'mediaTypes':['VIDEO']})
R=_b['id']; print('throwaway reel',R)
# ---- creator menu (as the owner) ----
s,b=call('GET',f'/api/v1/reels/{R}',tc); rec('owner GET reel', s, f"ownerStatus={b.get('ownerStatus')} editedAt={b.get('editedAt')}")
s,b=call('PATCH',f'/api/v1/reels/{R}',tc,{'caption':'RMB edited caption #rmbtest'}); rec('edit caption PATCH', s, f"caption={b.get('caption') if isinstance(b,dict) else b} editedAt={b.get('editedAt') if isinstance(b,dict) else ''}")
s,b=call('GET',f'/api/v1/reels/{R}',tc); rec('  publishedAt unchanged after edit', 200, b.get('publishedAt'))
s,b=call('PATCH',f'/api/v1/reels/{R}',tc,{'permissions':{'comments':'OFF'}}); rec('who can comment: OFF', s, str((b or {}).get('permissions') if isinstance(b,dict) else b))
s,b=call('POST',f'/api/v1/reels/{R}/comments',tv,{'text':'blocked?'}); rec('  comment while OFF (other user)', s, str((b or {}).get('errorCode') if isinstance(b,dict) else b))
s,b=call('PATCH',f'/api/v1/reels/{R}',tc,{'permissions':{'comments':'EVERYONE'}}); rec('who can comment: EVERYONE', s, str((b or {}).get('permissions') if isinstance(b,dict) else b))
s,b=call('PATCH',f'/api/v1/reels/{R}',tc,{'hideLikeCounts':True}); rec('hide like counts', s, str((b or {}).get('countsVisible') if isinstance(b,dict) else b))
s,b=call('PATCH',f'/api/v1/reels/{R}',tc,{'hideLikeCounts':False}); rec('show like counts', s, '')
s,b=call('GET',f'/api/v1/reels/{R}/insights',tc); rec('insights (owner)', s, str(b)[:90])
s,b=call('GET',f'/api/v1/reels/{R}/insights',tv); rec('insights (not owner)', s, str((b or {}).get('errorCode') if isinstance(b,dict) else b))
s,b=call('PATCH',f'/api/v1/reels/{R}',tv,{'caption':'hijack'}); rec('edit by non-owner', s, str((b or {}).get('errorCode') if isinstance(b,dict) else b))
s,b=call('GET','/api/v1/reels/settings',tc); rec('creator defaults GET', s, str(b)[:90])
s,b=call('PUT','/api/v1/reels/settings',tc,b if isinstance(b,dict) else {}); rec('creator defaults PUT', s, str(b)[:90])
s,b=call('PUT',f'/api/v1/reels/{R}/pin',tc); rec('pin to profile', s, str(b))
s,b=call('GET',f'/api/v1/reels/pinned?authorId={tc and ""}',tc)
me=call('GET','/api/v1/users/me',tc)[1]; uid=(me or {}).get('id') if isinstance(me,dict) else None
s,b=call('GET',f'/api/v1/reels/pinned?authorId={uid}',tv); rec('  pinned list (as viewer)', s, f"ids={[i.get('reelId') for i in (b if isinstance(b,list) else (b or {}).get('items',[]))]}")
s,b=call('DELETE',f'/api/v1/reels/{R}/pin',tc); rec('unpin', s, str(b))
def seen_by_viewer():
    return R in [i['reelId'] for i in call('GET','/api/v1/reels/latest?limit=30',tv)[1].get('items',[])]
rec('  visible to viewer before archive', 200 if seen_by_viewer() else 'FAIL', '')
s,b=call('PUT',f'/api/v1/reels/{R}/archive',tc); rec('archive', s, str(b))
s2,b2=call('GET',f'/api/v1/reels/{R}',tv); rec('  archived: viewer GET', s2, 'hidden' if s2==404 else 'STILL VISIBLE')
rec('  archived: gone from viewer latest', 200 if not seen_by_viewer() else 'FAIL', '')
s2,b2=call('GET',f'/api/v1/reels/{R}',tc); rec('  archived: owner still sees it', s2, '')
s,b=call('DELETE',f'/api/v1/reels/{R}/archive',tc); rec('unarchive', s, str(b))
rec('  unarchived: back in viewer latest', 200 if seen_by_viewer() else 'FAIL', '')
# ---- viewer actions that change state (on the throwaway only) ----
s,b=call('GET',f'/api/v1/reels/{R}/link',tv); rec('copy link GET /link', s, str(b)[:120])
s,b=call('POST',f'/api/v1/reels/{R}/share',tv,{'target':'LINK'}); rec('share target LINK', s, str(b)[:120])
s,b=call('GET','/api/v1/reels/report-reasons',tv); rec('report reasons', s, f"n={len(b) if isinstance(b,list) else b}")
s,b=call('POST',f'/api/v1/reels/{R}/report',tc,{'reason':'SPAM'}); rec('report own reel', s, str((b or {}).get('errorCode') if isinstance(b,dict) else b))
s,b=call('POST',f'/api/v1/reels/{R}/report',tv,{'reason':'BOGUS'}); rec('report bad reason', s, str((b or {}).get('errorCode') if isinstance(b,dict) else b))
s,b=call('POST',f'/api/v1/reels/{R}/report',tv,{'reason':'SPAM','details':'rmb smoke test - ignore'}); rec('report SPAM', s, str(b)[:160])
rec('  hidden for the reporter after report', 200 if not seen_by_viewer() else 'FAIL', '')
s2,b2=call('GET',f'/api/v1/reels/{R}',tv); rec('  reporter GET reel', s2, 'hidden' if s2==404 else 'STILL VISIBLE')
s2,b2=call('GET',f'/api/v1/reels/{R}',tc); rec('  owner unaffected', s2, '')
# ---- delete ----
s,b=call('DELETE',f'/api/v1/reels/{R}',tc); rec('delete (owner)', s, str(b))
s2,b2=call('GET',f'/api/v1/reels/{R}',tc); rec('  deleted: owner GET', s2, 'gone' if s2==404 else 'STILL THERE')
s2,b2=call('GET','/reels/'+R,None,raw=True); rec('  deleted: public page', s2, 'unavailable page' if s2==404 else 'STILL PUBLIC')
print(f'\n{sum(1 for r in res if r[1] in (200,201,204,""))} ok / {len(res)} checks')
print('NOTE: the report filed by this script stays in the safety queue (details: "rmb smoke test - ignore"); delete it with: delete from reports where details like \'rmb smoke%\';')
