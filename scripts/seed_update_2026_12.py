#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
NIBRAS — SEED UPDATE, DECEMBER 2026
═══════════════════════════════════════════════════════════════════════════════
Additive, idempotent top-up for a database that already ran seed_islamic_world.py:

  --avatars   every seeded account gets a real profile picture (monogram) and a banner photo
  --people    clearly-labelled UNOFFICIAL DEMO accounts for heads of state / government and historical figures
              (read the rules at the top of scripts/seed_data/people_figures.py)
  --news      ~28 sourced news / Islamic-activity posts (≈60 % Türkiye) + language variants (tr/ar/ckb/kmr drafts)
  --covers    covers for the existing questions, 15 new Türkiye / Islamic-world questions with answers and covers
  --all       everything above, then --verify
  --verify    read-only checks (profiles without an image, covers, post counts, a few endpoints)
  --dry-run   print what would be done, write nothing
  --remove-public-figures   delete every demo public-figure account created by this script (and their posts)

The application must be running (default http://localhost:8080). Everything goes through its HTTP API, exactly like a
real user's actions; PostgreSQL is touched only to mark seeded e-mail addresses verified and to read ids.
Never modifies the owner account `akar`. Standard library plus macOS `sips` / `qlmanage` (no installs).

State (what was created) is kept in scripts/seed_data/.seed_update_state.json so re-runs add nothing twice.
"""
import argparse
import hashlib
import html
import json
import os
import re
import shutil
import subprocess
import sys
import time
import urllib.parse
import urllib.request

HERE = os.path.dirname(os.path.abspath(__file__))
DATA = os.path.join(HERE, "seed_data")
sys.path.insert(0, HERE)
sys.path.insert(0, DATA)

import seed_islamic_world as base          # noqa: E402  (HTTP helpers; importing it runs nothing)
import people                              # noqa: E402
import people_figures as figs              # noqa: E402
import posts_news_2026_12 as news          # noqa: E402
import qna_covers as qc                    # noqa: E402

log, phase, post, get, patch, psql = base.log, base.phase, base.post, base.get, base.patch, base.psql
PASSWORD = people.DEMO_PASSWORD
OWNER = people.OWNER["username"]
STATE_FILE = os.path.join(DATA, ".seed_update_state.json")
WORK = os.path.join(DATA, "media", "_work")
DRY = [False]
TOK = {}
COUNT = dict(users=0, posts=0, questions=0, answers=0, covers=0, avatars=0, banners=0, held=0)

PALETTES = [("#002147", "#1f5fa8"), ("#0b3d5c", "#2f7f9f"), ("#3b2a5a", "#7a5fb0"), ("#5a1f2e", "#b0485f"),
            ("#243b53", "#627d98"), ("#102a43", "#486581"), ("#4a1f5a", "#a05fb0"), ("#0a3a4a", "#3a8fa8")]
# 2026-12-29: five pictures that made poor banners were swapped in place (same positions, so every other account keeps
# its banner): amedi, hagia_sophia_img, qarawiyyin, umayyad, taj. See seed_data/content_2026_12b.py (BANNER_FIXES).
BANNER_KEYS = ["bosphorus_img", "suleymaniye", "selimiye", "blue_mosque", "istiqlal", "sheikh_zayed", "kaaba", "nabawi",
               "samarkand", "naqsh_jahan", "al_azhar", "kairouan", "wazir_khan", "badshahi", "faisal_mosque", "dome_of_rock",
               "lotfollah", "erbil_citadel", "koutoubia", "hasankeyf", "stari_most", "timbuktu", "djenne", "alhambra",
               "gazi_husrev", "ankara", "mevlana", "nasir_almulk"]


# ═══════════════════════════════ small helpers ═══════════════════════════════

def load_state():
    if os.path.exists(STATE_FILE):
        return json.load(open(STATE_FILE))
    return dict(posts={}, questions={}, avatars=[], banners=[], figures=[], covers={})


def save_state(st):
    if not DRY[0]:
        json.dump(st, open(STATE_FILE, "w"), indent=1, ensure_ascii=False)


def manifest():
    out = {}
    for name in ("images.json", "images_more.json"):
        p = os.path.join(DATA, name)
        if os.path.exists(p):
            for d in json.load(open(p)):
                out[d["key"]] = d
    return out


def sh(*args):
    return subprocess.run(args, capture_output=True, text=True, timeout=120)


def px(path):
    out = sh("sips", "-g", "pixelWidth", "-g", "pixelHeight", path).stdout
    w = int(re.search(r"pixelWidth: (\d+)", out).group(1))
    h = int(re.search(r"pixelHeight: (\d+)", out).group(1))
    return w, h


def jpeg(src, dst, ratio=None, crop=None, maxdim=1280):
    """Copy src→dst as a JPEG, optionally centre-cropped to a ratio (rw, rh) or an explicit (h, w, y, x) box."""
    os.makedirs(os.path.dirname(dst), exist_ok=True)
    if os.path.exists(dst):
        return dst
    sh("cp", src, dst)
    w, h = px(dst)
    if crop and isinstance(crop, tuple):
        ch, cw, y, x = crop
        sh("sips", "-c", str(ch), str(cw), "--cropOffset", str(y), str(x), dst)
    elif ratio:
        rw, rh = ratio
        nw, nh = (int(h * rw / rh), h) if w / h > rw / rh else (w, int(w * rh / rw))
        off_y = int((h - nh) * (0.12 if crop == "top" else 0.5))
        sh("sips", "-c", str(nh), str(nw), "--cropOffset", str(off_y), str((w - nw) // 2), dst)
    sh("sips", "-Z", str(maxdim), "-s", "format", "jpeg", "-s", "formatOptions", "85", dst)
    return dst


def square(src, dst, crop="center"):
    return jpeg(src, dst, ratio=(1, 1), crop=crop, maxdim=640) if not isinstance(crop, tuple) else jpeg(src, dst, crop=crop, maxdim=640)


def monograms(items):
    """items: [(username, fname, lname)] → {username: png path}. Rendered with macOS Quick Look from SVG."""
    os.makedirs(WORK, exist_ok=True)
    todo, out = [], {}
    for username, fn, ln in items:
        png = os.path.join(WORK, "mono_%s.svg.png" % username)
        out[username] = png
        if os.path.exists(png):
            continue
        letters = [re.sub(r"[^A-Za-zÀ-ž]", "", p)[:1].upper() for p in (fn, ln) if re.sub(r"[^A-Za-zÀ-ž]", "", p)]
        text = "".join(letters)[:2] or username[:1].upper()
        c1, c2 = PALETTES[int(hashlib.md5(username.encode()).hexdigest(), 16) % len(PALETTES)]
        svg = ('<svg xmlns="http://www.w3.org/2000/svg" width="512" height="512" viewBox="0 0 512 512"><defs>'
               '<linearGradient id="g" x1="0" y1="0" x2="1" y2="1"><stop offset="0" stop-color="%s"/><stop offset="1" stop-color="%s"/>'
               '</linearGradient></defs><rect width="512" height="512" fill="url(#g)"/>'
               '<text x="256" y="310" font-family="Helvetica Neue, Arial" font-size="200" font-weight="600" fill="#ffffff" '
               'text-anchor="middle">%s</text></svg>') % (c1, c2, html.escape(text))
        path = os.path.join(WORK, "mono_%s.svg" % username)
        open(path, "w", encoding="utf-8").write(svg)
        todo.append(path)
    for i in range(0, len(todo), 12):
        sh("qlmanage", "-t", "-s", "512", "-o", WORK, *todo[i:i + 12])
    return {u: p for u, p in out.items() if os.path.exists(p)}


def clean(html_text):
    return re.sub(r"<[^>]+>", "", html.unescape(html_text or "")).strip()


def credit(entry, what="Photo"):
    return "%s: %s · %s · Wikimedia Commons" % (what, (clean(entry.get("author")) or "Unknown author")[:80], entry.get("license") or "free licence")


# ═══════════════════════════════ API helpers ═══════════════════════════════

def login(username, password=PASSWORD):
    if username in TOK:
        return TOK[username]
    r = post("/api/v1/auth/login", body=dict(username=username, password=password), label="login " + username)
    TOK[username] = (r or {}).get("accessToken")
    return TOK[username]


def uid_of(username):
    return psql("select id from users where username='%s'" % username) or None


def upload_media(tok, path, mime="image/jpeg"):
    """upload-intent → (dedupe | PUT) → complete → wait READY. Returns the media id owned by the uploader."""
    if DRY[0]:
        return "dry-run-media"
    data = open(path, "rb").read()
    sha = hashlib.sha256(data).hexdigest()
    up = post("/api/v1/media/assets/upload-intent", tok, body=dict(mime=mime, sizeBytes=len(data), sha256=sha, type="IMAGE"),
              label="upload-intent " + os.path.basename(path))
    if not up:
        return None
    mid = up["mediaId"]
    if not up.get("deduped") and up.get("presignedPutUrl"):
        req = urllib.request.Request(up["presignedPutUrl"], data=data, method="PUT", headers={"Content-Type": mime})
        try:
            urllib.request.urlopen(req, timeout=180).read()
        except Exception as e:
            log("   !! PUT failed for %s: %s" % (os.path.basename(path), e))
            return None
        post("/api/v1/media/assets/%s/complete" % mid, tok, label="complete upload")
    for _ in range(40):
        v = get("/api/v1/media/assets/%s" % mid, tok, label="media status")
        st = (v or {}).get("status")
        if st == "READY":
            return mid
        if st in ("FAILED", "REJECTED"):
            log("   !! media %s %s (%s)" % (mid, st, (v or {}).get("errorMessage")))
            return None
        time.sleep(2)
    log("   !! media %s never became READY" % mid)
    return None


def multipart_image(tok, endpoint, path, label):
    if DRY[0]:
        return True
    return post(endpoint, tok, parts=[("image", os.path.basename(path), "image/jpeg" if path.endswith((".jpg", ".jpeg")) else "image/png",
                                       open(path, "rb").read())], label=label)


def ensure_account(spec, role_note=""):
    """Register (or find) a demo account, verify its e-mail, sign in, return its token."""
    u = spec["username"]
    email = "%s@%s" % (u, base.EMAIL_DOMAIN)
    if not DRY[0]:
        r = post("/api/v1/auth/register", body=dict(fname=spec["fname"], lname=spec["lname"], username=u, email=email, password=PASSWORD),
                 label="register " + u, tolerate=(409,))
        if r:
            COUNT["users"] += 1
        psql("UPDATE users SET email_verified_at = COALESCE(email_verified_at, LOCALTIMESTAMP) WHERE username='%s'" % u)
        return login(u)
    return "dry-run"


def set_profile(tok, spec, bio):
    body = dict(displayName=("%s %s" % (spec["fname"], spec["lname"])).strip(), profileBio=bio, selfDescriber=spec["title"],
                location=spec["location"], academicTitle=spec["title"], institutionName=spec.get("institution"), isForHire=False,
                isProfileLocked=False)
    if DRY[0]:
        return True
    ok = patch("/api/v1/users/me/profile", tok, body=dict(body, contentLanguage=spec["lang"]), label="profile " + spec["username"], tolerate=(400,))
    if not ok:
        ok = patch("/api/v1/users/me/profile", tok, body=body, label="profile " + spec["username"])
    return ok


def with_marker(spec):
    """Bio = disclaimer (English first, then the account's own language) + intro."""
    d = figs.DISCLAIMER
    lang = spec["lang"]
    parts = [d["en"]] + ([d[lang]] if lang in d and lang != "en" else [])
    return "\n".join(parts + [spec["intro"] + " #SeedPublicFigure"])


# ═══════════════════════════════ phases ═══════════════════════════════

def phase_avatars(st, force=False):
    """Replace every seeded account's gradient placeholder with a monogram avatar and add a banner photo."""
    phase("avatars and banners for every seeded account")
    rows = psql("select username||'|'||fname||'|'||lname from users where email like '%%@%s' and username <> '%s' order by created_at"
                % (base.EMAIL_DOMAIN, OWNER)).splitlines()
    items = [tuple(r.split("|", 2)) for r in rows if r]
    items = [i for i in items if not i[0].startswith("demo_")]            # figure accounts are handled by --people
    mono = monograms(items)
    man = manifest()
    keys = [k for k in BANNER_KEYS if k in man and os.path.exists(os.path.join(DATA, man[k]["file"]))]
    done_a = done_b = 0
    for n, (username, fn, ln) in enumerate(items):
        tok = login(username) if not DRY[0] else "dry"
        if not tok:
            continue
        if (force or username not in st["avatars"]) and username in mono:
            if multipart_image(tok, "/api/v1/users/me/profile/avatar", mono[username], "avatar " + username):
                st["avatars"].append(username)
                COUNT["avatars"] += 1
                done_a += 1
        if force or username not in st["banners"]:
            k = keys[int(hashlib.md5(username.encode()).hexdigest(), 16) % len(keys)]
            banner = jpeg(os.path.join(DATA, man[k]["file"]), os.path.join(WORK, "banner_%s.jpg" % k), ratio=(3, 1), maxdim=1500)
            if multipart_image(tok, "/api/v1/users/me/profile/cover", banner, "banner " + username):
                st["banners"].append(username)
                COUNT["banners"] += 1
                done_b += 1
        if n % 10 == 9:
            save_state(st)
    save_state(st)
    log("   %d avatars · %d banners (of %d seeded accounts)" % (done_a, done_b, len(items)))


def fetch_commons(title, dst):
    """Download an 800 px rendition of a Wikimedia Commons file; return its metadata (licence, author, page)."""
    qs = urllib.parse.urlencode(dict(action="query", titles=title, prop="imageinfo", iiprop="url|extmetadata", iiurlwidth=900, format="json"))
    req = urllib.request.Request("https://commons.wikimedia.org/w/api.php?" + qs, headers={"User-Agent": "NibrasSeedTool/1.0 (demo data builder)"})
    for attempt in range(6):
        try:
            doc = json.load(urllib.request.urlopen(req, timeout=60))
            page = next(iter(doc["query"]["pages"].values()))
            ii = page["imageinfo"][0]
            meta = ii["extmetadata"]
            lic = meta.get("LicenseShortName", {}).get("value", "")
            if not re.match(r"(Public domain|CC0|CC BY(-SA)? )|PD", lic):
                log("   !! licence of %s is %r — not used" % (title, lic))
                return None
            if not os.path.exists(dst):
                img = urllib.request.Request(ii["thumburl"], headers={"User-Agent": "NibrasSeedTool/1.0 (demo data builder)"})
                open(dst, "wb").write(urllib.request.urlopen(img, timeout=120).read())
            return dict(title=title, license=lic, author=clean(meta.get("Artist", {}).get("value")), page=ii.get("descriptionurl"))
        except Exception:
            time.sleep(8 + 6 * attempt)
    return None


def figure_avatar(spec, man, st):
    """Return (png/jpg path, credit dict | None). Real portraits only from verified free licences; else a monogram."""
    p = spec.get("photo")
    u = spec["username"]
    if DRY[0]:
        return None, None
    meta_file = os.path.join(DATA, "figures.json")
    meta = json.load(open(meta_file)) if os.path.exists(meta_file) else {}
    if p and p.get("commons"):
        raw = os.path.join(WORK, "raw_%s.jpg" % u)
        os.makedirs(WORK, exist_ok=True)
        if u not in meta:
            m = fetch_commons(p["commons"], raw)
            if m:
                meta[u] = m
                json.dump(meta, open(meta_file, "w"), indent=1, ensure_ascii=False)
        if u in meta and os.path.exists(raw):
            return square(raw, os.path.join(WORK, "face_%s.jpg" % u), crop="top"), meta[u]
    elif p and p.get("file"):
        src = os.path.join(DATA, p["file"])
        crop = p.get("crop", "center")
        entry = man.get(p.get("credit_key"))
        return square(src, os.path.join(WORK, "face_%s.jpg" % u), crop=crop), entry
    return monograms([(u, spec["fname"], spec["lname"])]).get(u), None


def phase_people(st):
    phase("public-figure and historical demo accounts")
    man = manifest()
    members = {}
    for spec in figs.FIGURES:
        tok = ensure_account(spec)
        if not tok:
            continue
        bio = with_marker(spec)
        set_profile(tok, spec, bio)
        avatar, meta = figure_avatar(spec, man, st)
        if avatar and (spec["username"] not in st["figures"]):
            if multipart_image(tok, "/api/v1/users/me/profile/avatar", avatar, "avatar " + spec["username"]):
                COUNT["avatars"] += 1
        bk = spec["banner"]
        if bk in man and spec["username"] not in st["banners"]:
            banner = jpeg(os.path.join(DATA, man[bk]["file"]), os.path.join(WORK, "banner_%s.jpg" % bk), ratio=(3, 1), maxdim=1500)
            if multipart_image(tok, "/api/v1/users/me/profile/cover", banner, "banner " + spec["username"]):
                st["banners"].append(spec["username"])
                COUNT["banners"] += 1
        if spec["username"] not in st["figures"]:
            st["figures"].append(spec["username"])
        for key, text, src_name, src_url in spec["posts"]:
            full = "%s\n\nSource: %s · %s\n\n#DemoAccount #NotTheRealPerson" % (text, src_name, src_url)
            create_post(st, "fig:" + key, spec["username"], full, region="Türkiye" if spec["key"] in ("erdogan", "fidan") else "World")
        log("   · %-22s %s" % (spec["username"], "portrait" if meta else "monogram"))
        save_state(st)
    log("   %d accounts created this run" % COUNT["users"])


def create_post(st, key, username, text, image_key=None, region=None, man=None):
    if key in st["posts"]:
        return st["posts"][key]
    if DRY[0]:
        log("   [dry] post %-16s by %-18s %s" % (key, username, text[:60].replace("\n", " ")))
        return None
    tok = login(username)
    if not tok:
        return None
    body = dict(postType="TEXT", visibility="PUBLIC", textContent=text)
    if image_key:
        man = man or manifest()
        entry = man.get(image_key)
        path = os.path.join(DATA, entry["file"]) if entry else None
        if path and os.path.exists(path):
            mid = upload_media(tok, path)
            if mid:
                body.update(postType="EMBEDDED", mediaIds=[mid], textContent=text + "\n\n" + credit(entry))
    res = post("/api/v1/posts", tok, body=body, label="post " + key)
    if res and res.get("id"):
        st["posts"][key] = res["id"]
        COUNT["posts"] += 1
        if region in base.REGION_TOPIC:
            topics = {t["nameEn"]: t["id"] for t in (get("/api/v1/topics", tok) or []) if isinstance(t, dict)}
            tid = topics.get(base.REGION_TOPIC[region])
            if tid:
                patch("/api/v1/posts/%s" % res["id"], tok, body=dict(topicId=tid), label="file post", tolerate=(404,))
        time.sleep(0.25)
        return res["id"]
    return None


READERS = ["selin_demir", "emre_celik", "sara_yilmaz", "ahmet_kaplan", "nour_idris", "karim_nasser", "dyar_saeed", "yusuf_ahmed",
           "maryam_khan", "siti_rahmah", "huda_salem", "emina_hadzic", "zehra_aksoy", "ali_demir"]


def engage(st, post_id, author):
    if DRY[0] or not post_id:
        return
    import random
    random.seed(post_id)
    readers = [r for r in READERS if r != author]
    for r in random.sample(readers, random.randint(3, 8)):
        t = login(r)
        if t:
            post("/api/v1/posts/%s/views" % post_id, t, label="view", tolerate=(400, 404, 409))
            post("/api/v1/posts/%s/reactions" % post_id, t, label="like", tolerate=(400, 409))
    for r in random.sample(readers, random.randint(0, 2)):
        t = login(r)
        if t:
            post("/api/v1/posts/%s/comments" % post_id, t, body=dict(text=random.choice(base.COMMENTS["any"])), label="comment")


def phase_news(st):
    phase("news and Islamic-activity posts")
    man = manifest()
    n0 = COUNT["posts"]
    for item in news.NEWS:
        src_name, src_url = item["source"]
        tail = "\n\nSource: %s · %s · %s" % (src_name, item["date"], src_url)
        tag = "\n\n#Türkiye #News" if item["region"] == "Türkiye" else "\n\n#MuslimWorld #News"
        if item["region"] == "Faith":
            tag = "\n\n#Islam #Community"
        pid = create_post(st, "news:%s:en" % item["id"], item["author"], item["en"] + tail + tag, item["image"], item["region"], man)
        engage(st, pid, item["author"])
        for lang in ("tr", "ar", "ckb", "kmr"):
            if lang in item:
                author, text = item[lang]
                create_post(st, "news:%s:%s" % (item["id"], lang), author, text + tail + tag, None, item["region"], man)
        save_state(st)
    log("   %d posts created this run (%d items, %d Türkiye)" % (COUNT["posts"] - n0, len(news.NEWS),
                                                                  sum(1 for i in news.NEWS if i["region"] == "Türkiye")))


RATIOS = {"16:9": (16, 9), "4:3": (4, 3), "1:1": (1, 1), "9:16": (9, 16)}


def cover_file(img_key, ratio, man):
    entry = man[img_key]
    return jpeg(os.path.join(DATA, entry["file"]), os.path.join(DATA, "media", "covers", "%s_%s.jpg" % (img_key, ratio.replace(":", "x"))),
                ratio=RATIOS[ratio], maxdim=1280)


def phase_covers(st):
    phase("Q&A covers and new questions")
    man = manifest()
    # a) covers for the existing questions
    rows = psql("select q.id||'|'||u.username||'|'||q.title||'|'||(q.cover_media_id is not null) from questions q "
                "join users u on u.id=q.author_id order by q.created_at").splitlines()
    done = skipped = 0
    for row in rows:
        qid, author, title, has = row.split("|", 3)
        plan = next((v for k, v in qc.COVER_PLAN.items() if title.startswith(k)), None)
        if not plan or author == OWNER:
            continue
        if has in ("t", "true"):
            skipped += 1
            continue
        if DRY[0]:
            log("   [dry] cover %-34s ← %s %s" % (title[:34], plan[0], plan[1]))
            continue
        tok = login(author)
        mid = upload_media(tok, cover_file(plan[0], plan[1], man)) if tok else None
        if mid and patch("/api/v1/questions/%s" % qid, tok, body=dict(coverMediaId=mid), label="cover " + title[:30]):
            st["covers"][qid] = mid
            COUNT["covers"] += 1
            done += 1
    log("   existing questions: %d covers set, %d already had one" % (done, skipped))
    # b) new questions
    made = 0
    for asker, title, body_text, tags, cover, answers in qc.NEW_QUESTIONS:
        exists = psql("select id from questions where title='%s'" % title.replace("'", "''"))
        if exists:
            continue
        if DRY[0]:
            log("   [dry] question %-50s by %s (%d answers) cover=%s" % (title[:50], asker, len(answers), cover))
            continue
        tok = login(asker)
        payload = dict(title=title, body=body_text, tags=tags, keywords=", ".join(tags))
        if cover:
            mid = upload_media(tok, cover_file(cover[0], cover[1], man))
            if mid:
                payload["coverMediaId"] = mid
        q = post("/api/v1/questions", tok, body=payload, label="question: " + title[:36])
        if not (q and q.get("id")):
            continue
        made += 1
        COUNT["questions"] += 1
        st["questions"][q["id"]] = title
        if payload.get("coverMediaId"):
            COUNT["covers"] += 1
        for who, text in answers:
            a = post("/api/v1/questions/%s/answers" % q["id"], login(who), body=dict(body=text), label="answer")
            if a:
                COUNT["answers"] += 1
        for r in READERS[:4]:
            post("/api/v1/questions/%s/save" % q["id"], login(r), params=dict(collection="Türkiye"), label="question save", tolerate=(409,))
        time.sleep(0.3)
    save_state(st)
    log("   new questions: %d (answers %d)" % (made, COUNT["answers"]))


def phase_verify():
    phase("verify")
    seeded = "email like '%%@%s'" % base.EMAIL_DOMAIN
    log("   seeded accounts: %s" % psql("select count(*) from users where %s" % seeded))
    log("   seeded accounts WITHOUT a profile picture: %s" % psql(
        "select count(*) from users u left join user_profiles p on p.user_id=u.id where u.%s and (p.avatar_url is null or p.avatar_url='')" % seeded))
    log("   seeded accounts with a banner: %s" % psql(
        "select count(*) from users u join user_profiles p on p.user_id=u.id where u.%s and (p.cover_image_url is not null and p.cover_image_url<>'')" % seeded))
    log("   questions: %s total · %s with cover_media_id" % (psql("select count(*) from questions"), psql(
        "select count(*) from questions where cover_media_id is not null")))
    log("   demo public-figure accounts: %s" % psql("select count(*) from users where username like 'demo\\_%'"))
    viewer = login("nibras_news")
    ok = pending = none = 0
    for qid in psql("select id from questions where cover_media_id is not null").splitlines():
        q = get("/api/v1/questions/%s" % qid, viewer, label="verify question") or {}
        cover = q.get("cover")
        if cover and cover.get("url"):
            ok += 1
        else:
            pending += 1
    log("   covers visible to another member: %d · not visible (pending/rejected): %d" % (ok, pending))
    if pending:
        log("   (a cover is hidden from others until the image moderation approves it)")
    me = get("/api/v1/users/me", viewer) or {}
    for username in ("demo_erdogan", "bosphorus_brief"):
        u = uid_of(username)
        feed = get("/api/v1/posts/by-author/%s" % u, viewer, label="by-author") if u else None
        log("   GET /posts/by-author/%s → %s items" % (username, len(feed) if isinstance(feed, list) else "n/a"))
    home = get("/api/v1/posts/feed/home", viewer, params=dict(pageSize=10), label="home feed")
    log("   GET /posts/feed/home → %s" % ("ok" if home is not None else "failed"))
    res = get("/api/v1/search", viewer, params=dict(q="Mevlana"), label="search")
    log("   GET /search?q=Mevlana → %s" % ("ok" if res is not None else "n/a (see search docs)"))


def remove_public_figures(st):
    phase("removing public-figure demo accounts")
    gone = 0
    for spec in figs.FIGURES:
        u = spec["username"]
        if not psql("select 1 from users where username='%s'" % u):
            continue
        if DRY[0]:
            log("   [dry] would delete %s" % u)
            continue
        tok = login(u)
        for key, pid in list(st["posts"].items()):
            if key.startswith("fig:%s" % spec["key"]) and tok:
                post_path = "/api/v1/posts/%s" % pid
                base.call("DELETE", post_path, tok, label="delete post", tolerate=(404,))
                del st["posts"][key]
        if tok and base.call("DELETE", "/api/v1/users/me", tok, label="delete account " + u) is not None:
            gone += 1
        else:
            psql("update users set deleted_at=LOCALTIMESTAMP, is_enabled=false where username='%s'" % u)
            gone += 1
        if u in st["figures"]:
            st["figures"].remove(u)
    save_state(st)
    log("   %d accounts removed" % gone)


def main():
    ap = argparse.ArgumentParser(description="Nibras seed update, December 2026 (additive, idempotent).")
    for f in ("avatars", "people", "news", "covers", "all", "verify", "dry-run", "remove-public-figures", "force-avatars"):
        ap.add_argument("--" + f, action="store_true")
    a = ap.parse_args()
    if not any([a.avatars, a.people, a.news, a.covers, a.all, a.verify, a.remove_public_figures]):
        ap.print_help()
        return
    DRY[0] = a.dry_run
    try:
        urllib.request.urlopen(base.BASE_URL + "/actuator/health/liveness", timeout=10)
    except Exception as e:
        log("The application is not reachable at %s (%s). Start it first." % (base.BASE_URL, e))
        sys.exit(1)
    st = load_state()
    started = time.time()
    if a.remove_public_figures:
        remove_public_figures(st)
    if a.all or a.avatars:
        phase_avatars(st, a.force_avatars)
    if a.all or a.people:
        phase_people(st)
    if a.all or a.news:
        phase_news(st)
    if a.all or a.covers:
        phase_covers(st)
    if a.all or a.verify:
        phase_verify()
    base.report()
    log("created this run: %s" % ", ".join("%s=%d" % kv for kv in COUNT.items()))
    log("done in %d s%s" % (time.time() - started, " (dry run — nothing written)" if DRY[0] else ""))


if __name__ == "__main__":
    main()
