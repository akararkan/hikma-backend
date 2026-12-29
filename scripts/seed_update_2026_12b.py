#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
Nibras seed update, December 2026 (b): everything has a cover.

    python3 scripts/seed_update_2026_12b.py --dry-run --all      # show what would happen, write nothing
    python3 scripts/seed_update_2026_12b.py --banners            # a banner for every seeded profile without one (and the owner)
    python3 scripts/seed_update_2026_12b.py --corrections        # replace the wrong / poor pictures of the first December seed
    python3 scripts/seed_update_2026_12b.py --research-covers    # a cover photograph for every research paper without one
    python3 scripts/seed_update_2026_12b.py --research           # new research papers: cover, publish, readers
    python3 scripts/seed_update_2026_12b.py --qna                # covers for the older questions without one + new questions with answers
    python3 scripts/seed_update_2026_12b.py --reels              # extra reels (clips from seed_fetch_2026_12b.py)
    python3 scripts/seed_update_2026_12b.py --verify             # counts, and what is still waiting for a photograph
    python3 scripts/seed_update_2026_12b.py --all

Idempotent: run it as often as you like; what exists is skipped. It adds (a cover where there was none, a new paper,
question, answer or reel), never edits text and never deletes a paper, question, answer, post or account.
Pictures are replaced in two cases only:
  · a cover THIS script set, when a better photograph for it has arrived (the lists in seed_data/content_2026_12b.py);
  · --corrections: the handful of wrong or poor pictures the first December seed chose (listed in that file), and only
    while the picture on the profile or question still is that one.
An item whose photograph is not on disk yet is reported as "waiting" and left alone, so NOTHING is ever created
without a cover. Photographs and clips come from scripts/seed_fetch_2026_12b.py.

Everything goes through the running application's HTTP API (default http://localhost:8080), like the other seeds.
`--limit N` stops a phase after N new items (a careful first run).
"""
import argparse
import hashlib
import json
import os
import random
import subprocess
import sys
import time
import urllib.request

HERE = os.path.dirname(os.path.abspath(__file__))
DATA = os.path.join(HERE, "seed_data")
sys.path.insert(0, HERE)
sys.path.insert(0, DATA)

import seed_islamic_world as base          # noqa: E402  (HTTP helpers; importing it runs nothing)
import seed_update_2026_12 as up           # noqa: E402  (login, uploads, image crops)
import people                              # noqa: E402
import content_2026_12b as content         # noqa: E402

log, phase, post, get, patch = base.log, base.phase, base.post, base.get, base.patch
OWNER = people.OWNER["username"]
STATE_FILE = os.path.join(DATA, ".seed_update_2026_12b_state.json")
DRY = up.DRY
LIMIT = [0]
COUNT = dict(banners=0, research_covers=0, papers=0, questions=0, answers=0, question_covers=0, reels=0, replaced=0)
WAITING = []          # (what, title, image key) — no photograph for it on disk yet
UPGRADES = []         # (what, title, image key) — has a cover; a better photograph is planned
READERS = up.READERS + ["noor_fatima", "amadou_diop", "bilal_jalloh", "jiyan_demir", "rawand_karim", "meryem_koc", "sana_malik",
                        "idris_bello", "zainab_tounsi", "ayesha_siddiqui"]
PAPER_COMMENTS = base.PAPER_COMMENTS


# ═══════════════════════════════ helpers ═══════════════════════════════

def load_state():
    st = dict(papers={}, engaged=[], questions={}, research_covers={}, question_covers={}, reels={}, banners=[],
              banner_fixes={}, question_cover_fixes={}, viewed=[])
    if os.path.exists(STATE_FILE):
        st.update(json.load(open(STATE_FILE)))
    return st


def save_state(st):
    if not DRY[0]:
        json.dump(st, open(STATE_FILE, "w"), indent=1, ensure_ascii=False)


def q(sql, **params):
    """Read-only lookup. Values are passed as psql variables (:'name' in the SQL), never pasted into the statement."""
    cmd = ["psql", "-d", base.PG_DB, "-v", "ON_ERROR_STOP=1", "-tA"]
    for k, v in params.items():
        cmd += ["-v", "%s=%s" % (k, v)]
    done = subprocess.run(cmd + ["-f", "-"], input=sql, capture_output=True, text=True, timeout=60)
    if done.returncode != 0:
        log("   !! psql: " + done.stderr.strip()[:200])
    return done.stdout.strip()


def manifest():
    out = {}
    for name in ("images.json", "images_more.json", "images_2026_12b.json"):
        p = os.path.join(DATA, name)
        if os.path.exists(p):
            for d in json.load(open(p)):
                out[d["key"]] = d
    return out


def on_disk(key, man):
    entry = man.get(key)
    return bool(entry) and os.path.exists(os.path.join(DATA, entry["file"]))


def prefs(pref):
    return [pref] if isinstance(pref, str) else list(pref)


def best(pref, man):
    """The first photograph of a preference list that is on disk (None when there is none yet)."""
    return next((k for k in prefs(pref) if on_disk(k, man)), None)


def note(what, title, pref, man):
    """Record what a thing is still waiting for. Returns the picture to use now (or None)."""
    key = best(pref, man)
    first = prefs(pref)[0]
    if key is None:
        WAITING.append((what, title, first))
    elif key != first:
        UPGRADES.append((what, title, first))
    return key


def token(username):
    """Demo accounts share the demo password; the owner account has its own (both live in seed_data/people.py)."""
    if username == OWNER:
        return up.login(username, people.OWNER_PASSWORD)
    return up.login(username)


def limited(n):
    return LIMIT[0] and n >= LIMIT[0]


def wait_published(ids, seconds=150):
    """A paper with a new image is held until the image moderation approves it; give it time to come back."""
    ids = list(ids)
    if DRY[0] or not ids:
        return []
    held = ids
    for _ in range(seconds // 5):
        held = [i for i in ids if q("select status from researches where id = :'i'::uuid", i=i) != "PUBLISHED"]
        if not held:
            break
        time.sleep(5)
    return held


def gray(path, w=32, h=12):
    done = subprocess.run(["ffmpeg", "-loglevel", "error", "-i", path, "-vf", "scale=%d:%d,format=gray" % (w, h), "-f", "rawvideo", "-"],
                          capture_output=True)
    return done.stdout if done.returncode == 0 and len(done.stdout) == w * h else None


def looks_like(url, local_path):
    """Is the picture the application serves at `url` (local application only) the same picture as local_path?"""
    if not url:
        return False
    if url.startswith("/"):
        url = base.BASE_URL + url
    if not url.startswith(base.BASE_URL):
        return False
    tmp = os.path.join(up.WORK, "_current_picture.jpg")
    try:
        with urllib.request.urlopen(urllib.request.Request(url), timeout=30) as r:
            open(tmp, "wb").write(r.read())
    except Exception:
        return False
    a, b = gray(tmp), gray(local_path)
    return bool(a and b) and sum(abs(x - y) for x, y in zip(a, b)) / len(a) < 14


def cover(key, ratio, man):
    """The cover file of a picture: an explicit crop box when the content file gives one, a centre crop otherwise."""
    box = content.CROPS.get((key, ratio))
    if not box:
        return up.cover_file(key, ratio, man)
    return up.jpeg(os.path.join(DATA, man[key]["file"]), os.path.join(DATA, "media", "covers", "%s_%s_c.jpg" % (key, ratio.replace(":", "x"))),
                   crop=box, maxdim=1280)


def ident(key, ratio="16:9"):
    """What the state remembers about a cover: the picture, and whether it was cut with an explicit crop box."""
    return key + "@crop" if key and (key, ratio) in content.CROPS else key


def banner_file(key, man):
    return up.jpeg(os.path.join(DATA, man[key]["file"]), os.path.join(up.WORK, "banner_%s.jpg" % key), ratio=(3, 1), maxdim=1500)


# ═══════════════════════════════ 1 · banners ═══════════════════════════════

def phase_banners(st):
    phase("profile banners")
    man = manifest()
    rows = q("select u.username from users u left join user_profiles p on p.user_id = u.id "
             "where (u.email like :'dom' or u.username = :'owner') and u.username not like 'demo\\_%' "
             "and (p.cover_image_url is null or p.cover_image_url = '') order by u.created_at",
             dom="%@" + base.EMAIL_DOMAIN, owner=OWNER).splitlines()
    keys = [content.BANNER_FIXES.get(k, k) for k in content.BANNER_KEYS_2026_12]
    keys = [k for k in keys if on_disk(k, man)]
    done = 0
    for username in filter(None, rows):
        k = content.OWNER_BANNER if username == OWNER else keys[int(hashlib.md5(username.encode()).hexdigest(), 16) % len(keys)]
        if not on_disk(k, man):
            WAITING.append(("banner", username, k))
            continue
        if DRY[0]:
            log("   [dry] banner %-24s ← %s" % (username, k))
            continue
        tok = token(username)
        if not tok:
            log("   !! could not sign in as %s — banner not set" % username)
            continue
        if up.multipart_image(tok, "/api/v1/users/me/profile/cover", banner_file(k, man), "banner " + username):
            st["banners"].append(username)
            COUNT["banners"] += 1
            done += 1
    save_state(st)
    log("   %d profiles had no banner · %d set this run" % (len([r for r in rows if r]), done))


# ═══════════════════════════════ 2 · corrections of the first December seed ═══════════════════════════════

def phase_corrections(st):
    phase("corrections of the first December seed")
    man = manifest()
    # a) banners that came from a wrong or poor picture
    rows = q("select u.username||'|'||coalesce(p.cover_image_url, '') from users u join user_profiles p on p.user_id = u.id "
             "where u.email like :'dom' and u.username <> :'owner' and u.username not like 'demo\\_%' order by u.created_at",
             dom="%@" + base.EMAIL_DOMAIN, owner=OWNER).splitlines()
    keys = content.BANNER_KEYS_2026_12
    fixed = left = 0
    for row in filter(None, rows):
        username, url = row.split("|", 1)
        old = keys[int(hashlib.md5(username.encode()).hexdigest(), 16) % len(keys)]
        new = content.BANNER_FIXES.get(old)
        if not new or username in st["banner_fixes"] or not on_disk(old, man) or not on_disk(new, man):
            continue
        if not looks_like(url, banner_file(old, man)):
            left += 1
            log("   – %-24s its banner is no longer the '%s' picture: left alone" % (username, old))
            continue
        if DRY[0]:
            log("   [dry] banner %-24s %s → %s" % (username, old, new))
            continue
        tok = token(username)
        if tok and up.multipart_image(tok, "/api/v1/users/me/profile/cover", banner_file(new, man), "banner fix " + username):
            st["banner_fixes"][username] = new
            COUNT["replaced"] += 1
            fixed += 1
            log("   · banner %-24s %s → %s" % (username, old, new))
    # b) question covers that came from a wrong picture
    qfixed = 0
    for prefix, old, new, ratio in content.QUESTION_COVER_FIXES:
        row = q("select q.id||'|'||u.username||'|'||q.title from questions q join users u on u.id = q.author_id "
                "where q.title like :'t' and q.deleted_at is null and q.cover_media_id is not null", t=prefix + "%")
        if not row or not on_disk(old, man) or not on_disk(new, man):
            continue
        qid, author, title = row.splitlines()[0].split("|", 2)
        if qid in st["question_cover_fixes"]:
            continue
        tok = token(author)
        current = ((get("/api/v1/questions/%s" % qid, tok, label="question") or {}).get("cover") or {}).get("url")
        if not looks_like(current, up.cover_file(old, ratio, man)):
            log("   – its cover is no longer the '%s' picture, left alone: %s" % (old, title[:50]))
            continue
        if DRY[0]:
            log("   [dry] question cover %s → %s: %s" % (old, new, title[:50]))
            continue
        mid = up.upload_media(tok, cover(new, ratio, man))
        if mid and patch("/api/v1/questions/%s" % qid, tok, body=dict(coverMediaId=mid), label="cover fix " + title[:30]):
            st["question_cover_fixes"][qid] = new
            COUNT["replaced"] += 1
            qfixed += 1
            log("   · question cover %s → %s: %s" % (old, new, title[:50]))
    save_state(st)
    log("   banners replaced: %d (left alone: %d, done earlier: %d) · question covers replaced: %d" % (
        fixed, left, len(st["banner_fixes"]) - fixed, qfixed))


# ═══════════════════════════════ 3 · research covers ═══════════════════════════════

def cover_plan():
    plan = dict(content.RESEARCH_COVERS)
    plan.update({p["title"]: p["img"] for p in content.NEW_PAPERS})
    return plan


def set_research_cover(rid, author, key, man, title):
    tok = token(author)
    if not tok:
        log("   !! could not sign in as %s — cover not set: %s" % (author, title[:50]))
        return False
    return bool(up.multipart_image(tok, "/api/v1/researches/%s/cover-image" % rid, cover(key, "16:9", man), "research cover " + title[:30]))


def phase_research_covers(st):
    phase("covers for the research papers")
    man = manifest()
    plan = cover_plan()
    rows = q("select r.id||'|'||u.username||'|'||(r.cover_image_url is not null and r.cover_image_url <> '')||'|'||r.status||'|'||r.title "
             "from researches r join users u on u.id = r.researcher_id where r.deleted_at is null order by r.created_at").splitlines()
    done = had = swapped = 0
    touched = []
    for row in filter(None, rows):
        rid, author, has, status, title = row.split("|", 4)
        pref = next((v for k, v in plan.items() if title.startswith(k)), None)
        if not pref:
            if has not in ("t", "true"):
                log("   ?? no photograph planned for: %s" % title[:70])
            continue
        key = note("research cover", title, pref, man)
        if has in ("t", "true"):
            had += 1
            was = st["research_covers"].get(rid)
            if not (was and key and ident(key) != was):   # not ours, or already the best picture there is
                continue
            if DRY[0]:
                log("   [dry] better cover %-45s %s → %s" % (title[:45], was, ident(key)))
                continue
            if set_research_cover(rid, author, key, man, title):
                st["research_covers"][rid] = ident(key)
                COUNT["replaced"] += 1
                swapped += 1
                if status == "PUBLISHED":
                    touched.append(rid)
                log("   ↻ %-58s %s → %s" % (title[:58], was, ident(key)))
                save_state(st)
            continue
        if not key:
            continue
        if limited(done):
            break
        if DRY[0]:
            log("   [dry] cover %-52s ← %s" % (title[:52], key))
            continue
        if set_research_cover(rid, author, key, man, title):
            st["research_covers"][rid] = ident(key)
            COUNT["research_covers"] += 1
            done += 1
            if status == "PUBLISHED":
                touched.append(rid)
            log("   · %-58s ← %s" % (title[:58], key))
            save_state(st)
            time.sleep(0.4)
    held = wait_published(touched)
    log("   %d papers already had a cover · %d set this run · %d replaced by a better photograph · %d waiting for a photograph" % (
        had, done, swapped, sum(1 for w in WAITING if w[0] == "research cover")))
    if held:
        log("   !! %d paper(s) still held by the image moderation (they come back on their own when it approves): %s" % (len(held), ", ".join(held)))


# ═══════════════════════════════ 4 · new research papers ═══════════════════════════════

def person(username):
    row = q("select id||'|'||fname||'|'||lname from users where username = :'u'", u=username)
    return row.split("|", 2) if row else None


def paper_payload(spec):
    _, fname, lname = person(spec["author"])
    contributors = []
    for n, c in enumerate(spec["co"]):
        who = person(c)
        if who:
            contributors.append(dict(userId=who[0], role="CO_AUTHOR" if n == 0 else "REVIEWER", displayOrder=n + 1,
                                     contributionNote="Reviewed the argument and the sources."))
    return dict(title=spec["title"], description=spec["body"], abstractText=spec["abstract"], bodyFormat="MARKDOWN", keywords=spec["keywords"],
                citation="%s, %s. (2026). %s. Nibras Working Papers." % (lname, fname, spec["title"]),
                visibility="PUBLIC", commentsEnabled=True, downloadsEnabled=False, tags=spec["tags"],
                sources=[dict(s, displayOrder=n + 1) for n, s in enumerate(spec["sources"])], contributors=contributors)


def engage_paper(rid, author):
    rnd = random.Random(rid)
    readers = [r for r in READERS if r != author]
    for r in rnd.sample(readers, rnd.randint(9, 20)):
        post("/api/v1/researches/%s/view" % rid, token(r), label="research view", tolerate=(400, 409))
    for r in rnd.sample(readers, rnd.randint(5, 14)):
        post("/api/v1/researches/%s/reactions" % rid, token(r), body=dict(reactionType="LIKE"), label="research like", tolerate=(400, 409))
    for r in rnd.sample(readers, rnd.randint(1, 3)):
        post("/api/v1/researches/%s/comments" % rid, token(r), body=dict(content=rnd.choice(PAPER_COMMENTS)), label="research comment")
    for r in rnd.sample(readers, rnd.randint(2, 6)):
        post("/api/v1/researches/%s/save" % rid, token(r), params=dict(collection="Reading list"), label="research save", tolerate=(409,))


def phase_research(st):
    phase("new research papers")
    man = manifest()
    made = 0
    for spec in content.NEW_PAPERS:
        title = spec["title"]
        if q("select id from researches where title = :'t' and deleted_at is null", t=title):
            continue
        key = note("research paper", title, spec["img"], man)
        if not key:
            continue
        if limited(made):
            break
        if DRY[0]:
            log("   [dry] paper %-58s by %-22s cover=%s" % (title[:58], spec["author"], key))
            continue
        tok = token(spec["author"])
        res = post("/api/v1/researches", tok, label="research: " + title[:40],
                   parts=[("data", None, "application/json", json.dumps(paper_payload(spec)))])
        if not (res and res.get("id")):
            continue
        rid = res["id"]
        st["papers"][title] = rid
        save_state(st)
        if not set_research_cover(rid, spec["author"], key, man, title):
            log("   !! %s was created but its cover failed — left as a draft; run --research-covers, then --research again" % title[:50])
            continue
        st["research_covers"][rid] = ident(key)
        COUNT["research_covers"] += 1
        if post("/api/v1/researches/%s/publish" % rid, tok, label="publish") is not None:
            made += 1
            COUNT["papers"] += 1
            log("   · %s" % title[:90])
        save_state(st)
        base.clear_rate_limits()
    # papers created by an earlier run that stopped before publishing
    for title, rid in list(st["papers"].items()):
        row = q("select status||'|'||coalesce(moderation_status::text,'')||'|'||(cover_image_url is not null) from researches where id = :'i'::uuid", i=rid)
        if row and row.split("|")[0] == "DRAFT" and row.split("|")[1] == "" and row.split("|")[2] in ("t", "true") and not DRY[0]:
            spec = next((p for p in content.NEW_PAPERS if p["title"] == title), None)
            if spec and post("/api/v1/researches/%s/publish" % rid, token(spec["author"]), label="publish") is not None:
                log("   · published (left over from an earlier run): %s" % title[:60])
    held = wait_published(st["papers"].values())
    n = 0
    for spec in content.NEW_PAPERS:
        rid = st["papers"].get(spec["title"])
        if not rid or rid in st["engaged"] or rid in held or DRY[0]:
            continue
        engage_paper(rid, spec["author"])
        st["engaged"].append(rid)
        n += 1
        save_state(st)
        base.clear_rate_limits()
    log("   %d new papers this run · readers added to %d · %d waiting for a photograph" % (
        made, n, sum(1 for w in WAITING if w[0] == "research paper")))
    if held:
        log("   !! %d new paper(s) not public yet (image moderation): %s" % (len(held), ", ".join(held)))


# ═══════════════════════════════ 5 · questions ═══════════════════════════════

def set_question_cover(qid, author, key, ratio, man, title):
    tok = token(author)
    mid = up.upload_media(tok, cover(key, ratio, man)) if tok else None
    return bool(mid and patch("/api/v1/questions/%s" % qid, tok, body=dict(coverMediaId=mid), label="cover " + title[:30]))


def phase_qna(st):
    phase("question covers and new questions")
    man = manifest()
    # a) the older questions that had no cover
    rows = q("select q.id||'|'||u.username||'|'||q.title from questions q join users u on u.id = q.author_id "
             "where q.cover_media_id is null and q.deleted_at is null order by q.created_at").splitlines()
    done = 0
    for row in filter(None, rows):
        qid, author, title = row.split("|", 2)
        plan = next((v for k, v in content.QUESTION_COVERS.items() if title.startswith(k)), None)
        if not plan:
            new = next((n for n in content.NEW_QUESTIONS if n[1] == title), None)
            plan = new[4] if new else None
        if not plan:
            log("   ?? no photograph planned for: %s" % title[:70])
            continue
        key = note("question cover", title, plan[0], man)
        if not key:
            continue
        if DRY[0]:
            log("   [dry] cover %-52s ← %s" % (title[:52], key))
            continue
        if set_question_cover(qid, author, key, plan[1], man, title):
            st["question_covers"][qid] = ident(key, plan[1])
            COUNT["question_covers"] += 1
            done += 1
            log("   · %-58s ← %s" % (title[:58], key))
    log("   older questions without a cover: %d · set this run: %d" % (len([r for r in rows if r]), done))
    # b) new questions
    made = swapped = 0
    for asker, title, body_text, tags, pic, answers in content.NEW_QUESTIONS:
        exists = q("select id from questions where title = :'t' and deleted_at is null", t=title)
        key = note("question", title, pic[0], man)
        if exists:
            was = st["question_covers"].get(exists)
            if was and key and ident(key, pic[1]) != was:  # a cover this script set; a better photograph has arrived
                if DRY[0]:
                    log("   [dry] better cover %-45s %s → %s" % (title[:45], was, key))
                elif set_question_cover(exists, asker, key, pic[1], man, title):
                    st["question_covers"][exists] = ident(key, pic[1])
                    COUNT["replaced"] += 1
                    swapped += 1
                    log("   ↻ %-58s %s → %s" % (title[:58], was, key))
            continue
        if not key:
            continue
        if limited(made):
            break
        if DRY[0]:
            log("   [dry] question %-56s by %-16s (%d answers) cover=%s" % (title[:56], asker, len(answers), key))
            continue
        tok = token(asker)
        mid = up.upload_media(tok, cover(key, pic[1], man)) if tok else None
        if not mid:
            log("   !! cover upload failed, question not created: %s" % title[:60])
            continue
        res = post("/api/v1/questions", tok, body=dict(title=title, body=body_text, tags=tags, keywords=", ".join(tags), coverMediaId=mid),
                   label="question: " + title[:36])
        if not (res and res.get("id")):
            continue
        qid = res["id"]
        st["questions"][title] = qid
        st["question_covers"][qid] = ident(key, pic[1])
        made += 1
        COUNT["questions"] += 1
        COUNT["question_covers"] += 1
        rnd = random.Random(qid)
        for who, text in answers:
            a = post("/api/v1/questions/%s/answers" % qid, token(who), body=dict(body=text), label="answer")
            if a and a.get("id"):
                COUNT["answers"] += 1
                for r in rnd.sample([x for x in READERS if x != who], rnd.randint(2, 9)):
                    post("/api/v1/questions/%s/answers/%s/react" % (qid, a["id"]), token(r), body=dict(reactionType="LIKE"),
                         label="answer like", tolerate=(400, 409))
        for r in rnd.sample([x for x in READERS if x != asker], rnd.randint(2, 6)):
            post("/api/v1/questions/%s/save" % qid, token(r), params=dict(collection="History & places"), label="question save", tolerate=(409,))
        log("   · %s" % title[:90])
        save_state(st)
        base.clear_rate_limits()
    # readers open the new questions (a question counts one view per signed-in reader)
    opened = 0
    for title, qid in st["questions"].items():
        if qid in st["viewed"] or DRY[0]:
            continue
        rnd = random.Random(qid + "views")
        for r in rnd.sample(READERS, rnd.randint(6, 18)):
            get("/api/v1/questions/%s" % qid, token(r), label="question view", tolerate=(404,))
        st["viewed"].append(qid)
        opened += 1
    save_state(st)
    log("   %d new questions this run (%d answers) · readers opened %d · %d covers replaced by a better photograph · %d waiting for a photograph" % (
        made, COUNT["answers"], opened, swapped, sum(1 for w in WAITING if w[0] == "question")))


# ═══════════════════════════════ 6 · reels ═══════════════════════════════

def phase_reels(st):
    phase("more reels")
    p = os.path.join(DATA, "reels_2026_12b.json")
    clips = json.load(open(p)) if os.path.exists(p) else []
    if not clips:
        log("   no new clips on disk — run scripts/seed_fetch_2026_12b.py --local / --videos first (%d captions are ready)" % len(content.NEW_REELS))
        return
    made = 0
    for clip in clips:
        key = clip["key"]
        path = os.path.join(DATA, clip["file"])
        if key in st["reels"] or key not in content.NEW_REELS or not os.path.exists(path):
            continue
        if limited(made):
            break
        author, caption = content.NEW_REELS[key]
        if DRY[0]:
            log("   [dry] reel %-24s by %-22s %s" % (key, author, caption[:50]))
            continue
        res = post("/api/v1/posts", token(author), label="reel " + key,
                   parts=[("postType", None, None, "REEL"), ("visibility", None, None, "PUBLIC"),
                          ("textContent", None, None, caption + "\n\n" + base.credit(clip, "Video")),
                          ("files", key + ".mp4", "video/mp4", open(path, "rb").read())])
        if res and res.get("id"):
            st["reels"][key] = res["id"]
            made += 1
            COUNT["reels"] += 1
            log("   · %s" % key)
            up.engage(st, res["id"], author)
            save_state(st)
            base.clear_rate_limits()
    log("   %d reels uploaded this run (%d clips on disk)" % (made, len(clips)))


# ═══════════════════════════════ verify ═══════════════════════════════

def phase_verify():
    phase("verify")
    log("   research papers: %s · with a cover: %s · published: %s" % (
        q("select count(*) from researches where deleted_at is null"),
        q("select count(*) from researches where deleted_at is null and cover_image_url is not null and cover_image_url <> ''"),
        q("select count(*) from researches where deleted_at is null and status = 'PUBLISHED'")))
    log("   questions: %s · with a cover: %s" % (
        q("select count(*) from questions where deleted_at is null"),
        q("select count(*) from questions where deleted_at is null and cover_media_id is not null")))
    log("   profiles without a banner: %s" % (q(
        "select coalesce(string_agg(u.username, ', '), 'none') from users u left join user_profiles p on p.user_id = u.id "
        "where (p.cover_image_url is null or p.cover_image_url = '')") or "none"))
    log("   reels: %s" % q("select count(*) from reel_meta"))
    viewer = up.login("nibras_news")
    seen = hidden = 0
    for rid in q("select id from researches where deleted_at is null and status = 'PUBLISHED' and cover_image_url is not null").splitlines():
        r = get("/api/v1/researches/%s" % rid, viewer, label="verify research") or {}
        if r.get("coverImageUrl"):
            seen += 1
        else:
            hidden += 1
    log("   research covers another member can see: %d · hidden: %d" % (seen, hidden))
    seen = hidden = 0
    for qid in q("select id from questions where deleted_at is null and cover_media_id is not null").splitlines():
        d = get("/api/v1/questions/%s" % qid, viewer, label="verify question") or {}
        if (d.get("cover") or {}).get("url"):
            seen += 1
        else:
            hidden += 1
    log("   question covers another member can see: %d · hidden: %d" % (seen, hidden))


def report_waiting():
    for rows, head in ((WAITING, "waiting for media (%d) — fetch it with scripts/seed_fetch_2026_12b.py, then run this again:"),
                       (UPGRADES, "have a cover, a better photograph is planned (%d):")):
        seen = set()
        rows = [w for w in rows if not (w in seen or seen.add(w))]
        if rows:
            log("\n   " + head % len(rows))
            for what, title, key in rows:
                log("     %-15s %-22s %s" % (what, key, title[:64]))


def main():
    ap = argparse.ArgumentParser(description="Nibras seed update 2026-12 (b): covers everywhere, more papers, questions and reels.")
    for f in ("banners", "corrections", "research-covers", "research", "qna", "reels", "verify", "all", "dry-run"):
        ap.add_argument("--" + f, action="store_true")
    ap.add_argument("--limit", type=int, default=0, help="stop each phase after N new items")
    a = ap.parse_args()
    if not any([a.banners, a.corrections, a.research_covers, a.research, a.qna, a.reels, a.verify, a.all]):
        ap.print_help()
        return
    DRY[0] = a.dry_run
    LIMIT[0] = a.limit
    try:
        urllib.request.urlopen(base.BASE_URL + "/api/v1/topics", timeout=10)
    except Exception as e:
        log("The application is not reachable at %s (%s). Start it first." % (base.BASE_URL, e))
        sys.exit(1)
    st = load_state()
    started = time.time()
    base.clear_rate_limits()
    if a.all or a.banners:
        phase_banners(st)
    if a.all or a.corrections:
        phase_corrections(st)
    if a.all or a.research_covers:
        phase_research_covers(st)
    if a.all or a.research:
        phase_research(st)
    if a.all or a.qna:
        phase_qna(st)
    if a.all or a.reels:
        phase_reels(st)
    if a.all or a.verify:
        phase_verify()
    report_waiting()
    base.report()
    log("this run: %s" % ", ".join("%s=%d" % kv for kv in COUNT.items()))
    log("done in %d s%s" % (time.time() - started, " (dry run — nothing written)" if DRY[0] else ""))


if __name__ == "__main__":
    main()
