#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
NIBRAS — ISLAMIC WORLD SEED
═══════════════════════════════════════════════════════════════════════════════
Fills an empty Nibras database with demo content: news and explainers about
Türkiye, Palestine, Saudi Arabia, Pakistan, North Africa and the wider Muslim
world; reels; research papers; questions and answers; follows, likes, comments
and a few conversations.

Everything goes through the running application's HTTP API, exactly as a real
user's actions would, so PostgreSQL, Cassandra, Elasticsearch and Redis all end
up consistent. The database is touched directly only for what the API cannot
do: granting roles, marking e-mail addresses verified, and giving the owner
account its short password.

    python3 scripts/seed_fetch_reels.py      # once: download the reel videos
    python3 scripts/seed_fetch_images.py     # once: download the photographs
    python3 scripts/seed_islamic_world.py    # seed (the app must be running)

Content lives in scripts/seed_data/*.py. Standard library only.
"""
import argparse
import io
import json
import os
import random
import subprocess
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
import zlib

HERE = os.path.dirname(os.path.abspath(__file__))
DATA = os.path.join(HERE, "seed_data")
sys.path.insert(0, DATA)

import people            # noqa: E402
import posts_turkey      # noqa: E402
import posts_world       # noqa: E402
import reels as reel_captions   # noqa: E402
import research          # noqa: E402
import qna               # noqa: E402
import topics as topic_data   # noqa: E402

BASE_URL = os.environ.get("NIBRAS_BASE", "http://localhost:8080")
PG_DB = os.environ.get("NIBRAS_PG_DB", "irc")
EMAIL_DOMAIN = "nibras.test"          # .test never resolves: no mail can reach a real inbox
random.seed(2026)

STATS = {"ok": 0, "fail": 0}
FAILS = []


def log(msg):
    print(msg, flush=True)


def phase(title):
    log("\n── " + title + " " + "─" * max(4, 70 - len(title)))


# ═══════════════════════════════════════════════════════════════════════════
#  HTTP
# ═══════════════════════════════════════════════════════════════════════════

def clear_rate_limits():
    """The app allows each account ~30 posts a minute. A seed is not a user, so on
    a developer machine the counters (Redis keys rl:*) are cleared between phases.
    Without docker the script simply waits whenever the app answers 429."""
    try:
        keys = subprocess.run(["docker", "exec", "redis", "redis-cli", "--scan", "--pattern", "rl:*"],
                              capture_output=True, text=True, timeout=20).stdout.split()
        for i in range(0, len(keys), 200):
            subprocess.run(["docker", "exec", "redis", "redis-cli", "del"] + keys[i:i + 200],
                           capture_output=True, timeout=20)
    except Exception:
        pass


_calls_since_clear = [0]


def call(method, path, token=None, body=None, params=None, parts=None, label=None, tolerate=()):
    """parts = [(name, filename or None, content type or None, bytes or str)]"""
    _calls_since_clear[0] += 1
    if _calls_since_clear[0] % 150 == 0:
        clear_rate_limits()
    url = BASE_URL + path
    if params:
        clean = {k: v for k, v in params.items() if v is not None}
        if clean:
            url += "?" + urllib.parse.urlencode(clean)
    headers = {"Accept": "application/json"}
    if token:
        headers["Authorization"] = "Bearer " + token
    data = None
    if parts is not None:
        boundary = "----nibrasseed" + uuid.uuid4().hex
        buf = io.BytesIO()
        for name, filename, ctype, content in parts:
            if isinstance(content, str):
                content = content.encode("utf-8")
            buf.write(("--%s\r\n" % boundary).encode())
            disp = 'Content-Disposition: form-data; name="%s"' % name
            if filename:
                disp += '; filename="%s"' % filename
            buf.write((disp + "\r\n").encode())
            if ctype:
                buf.write(("Content-Type: %s\r\n" % ctype).encode())
            buf.write(b"\r\n")
            buf.write(content)
            buf.write(b"\r\n")
        buf.write(("--%s--\r\n" % boundary).encode())
        data = buf.getvalue()
        headers["Content-Type"] = "multipart/form-data; boundary=" + boundary
    elif body is not None:
        data = json.dumps(body).encode("utf-8")
        headers["Content-Type"] = "application/json"

    status, raw = 0, b""
    for attempt in range(8):
        req = urllib.request.Request(url, data=data, method=method)
        for k, v in headers.items():
            req.add_header(k, v)
        try:
            with urllib.request.urlopen(req, timeout=300) as resp:
                status, raw = resp.status, resp.read()
        except urllib.error.HTTPError as e:
            status, raw = e.code, e.read()
        except Exception as e:
            status, raw = 0, str(e).encode()
        if status == 429:
            clear_rate_limits()
            time.sleep(1.5 + attempt)
            continue
        break

    text = raw.decode("utf-8", "replace") if raw else ""
    doc = None
    if text.strip().startswith(("{", "[")):
        try:
            doc = json.loads(text)
        except Exception:
            doc = None
    if 200 <= status < 300:
        STATS["ok"] += 1
        return doc if doc is not None else (text or True)
    if status in tolerate:
        return None
    STATS["fail"] += 1
    FAILS.append((label or ("%s %s" % (method, path)), status, text[:200].replace("\n", " ")))
    return None


def post(path, token=None, **kw):
    return call("POST", path, token, **kw)


def get(path, token=None, **kw):
    return call("GET", path, token, **kw)


def patch(path, token=None, **kw):
    return call("PATCH", path, token, **kw)


def psql(sql):
    done = subprocess.run(["psql", "-d", PG_DB, "-v", "ON_ERROR_STOP=1", "-tAc", sql],
                          capture_output=True, text=True, timeout=60)
    if done.returncode != 0:
        log("   !! psql: " + done.stderr.strip()[:200])
    return done.stdout.strip()


# ═══════════════════════════════════════════════════════════════════════════
#  STATE
# ═══════════════════════════════════════════════════════════════════════════

USERS = {}          # key -> dict(id, token, username, role, …)
POSTS = []          # dict(id, author, region, reel)
PAPERS = []         # dict(id, author, title)
QUESTIONS = []      # dict(id, asker, answers=[(id, who)])


STATE_FILE = os.path.join(DATA, ".seed_state.json")   # ids created so far, so phases can run separately


def save_state():
    json.dump(dict(posts=POSTS, papers=PAPERS, questions=QUESTIONS), open(STATE_FILE, "w"))


def load_state():
    if not os.path.exists(STATE_FILE):
        return
    state = json.load(open(STATE_FILE))
    POSTS.extend(state.get("posts", []))
    PAPERS.extend(state.get("papers", []))
    QUESTIONS.extend(state.get("questions", []))


def tok(key):
    return USERS[key]["token"]


def uid(key):
    return USERS[key]["id"]


def everyone(but=None):
    return [k for k in USERS if k != but]


def some(keys, low, high):
    keys = list(keys)
    random.shuffle(keys)
    return keys[:random.randint(min(low, len(keys)), min(high, len(keys)))]


# ═══════════════════════════════════════════════════════════════════════════
#  0 — ACCOUNTS
# ═══════════════════════════════════════════════════════════════════════════

def all_people():
    o = people.OWNER
    rows = [(o["key"], o["fname"], o["lname"], o["username"], o["role"], o["title"], o["institution"],
             o["location"], o["bio"], o["madhhab"], o["topics"], o["lang"])]
    return rows + list(people.PEOPLE)


def phase_accounts():
    phase("0 · accounts")
    try:
        urllib.request.urlopen(BASE_URL + "/actuator/health/liveness", timeout=10)
    except urllib.error.HTTPError:
        pass
    except Exception as e:
        log("The application is not reachable at %s (%s). Start it first." % (BASE_URL, e))
        sys.exit(1)

    created = 0
    for (key, fname, lname, username, role, title, inst, loc, bio, madhhab, topics, lang) in all_people():
        email = "%s@%s" % (username, EMAIL_DOMAIN)
        res = post("/api/v1/auth/register",
                   body=dict(fname=fname, lname=lname, username=username, email=email,
                             password=people.DEMO_PASSWORD),
                   label="register " + username, tolerate=(409,))
        created += 1 if res else 0
        USERS[key] = dict(key=key, username=username, email=email, role=role, fname=fname, lname=lname,
                          title=title, institution=inst, location=loc, bio=bio, madhhab=madhhab,
                          topics=topics, lang=lang)
    log("   %d accounts registered (%d already existed)" % (created, len(USERS) - created))

    # Roles are read when a token is issued, so they are set before logging in.
    names = ", ".join("'%s'" % u["username"] for u in USERS.values())
    for role in ("ADMIN",):         # roles are USER (default) and ADMIN only — migration 028
        members = ", ".join("'%s'" % u["username"] for u in USERS.values() if u["role"] == role)
        if members:
            psql("UPDATE users SET role = '%s' WHERE username IN (%s)" % (role, members))
    psql("UPDATE users SET email_verified_at = COALESCE(email_verified_at, LOCALTIMESTAMP) WHERE username IN (%s)" % names)
    clear_rate_limits()

    for key, u in USERS.items():
        res = post("/api/v1/auth/login", body=dict(username=u["username"], password=people.DEMO_PASSWORD),
                   label="login " + u["username"],
                   tolerate=(401,) if key == people.OWNER["key"] else ())
        if not res and key == people.OWNER["key"]:      # a re-run: the owner already has the short password
            res = post("/api/v1/auth/login",
                       body=dict(username=u["username"], password=people.OWNER_PASSWORD),
                       label="login " + u["username"])
        if not res:
            log("Cannot log in as %s — stopping." % u["username"])
            report()
            sys.exit(1)
        u["token"] = res.get("accessToken")
        me = get("/api/v1/users/me", u["token"])
        u["id"] = (me or {}).get("id") or (res.get("user") or {}).get("id")
    log("   %d accounts signed in · roles: %s" % (
        len(USERS), ", ".join("%s×%d" % (r, sum(1 for u in USERS.values() if u["role"] == r))
                              for r in ("ADMIN", "USER"))))


# ═══════════════════════════════════════════════════════════════════════════
#  1 — PROFILES
# ═══════════════════════════════════════════════════════════════════════════

PALETTE = [((15, 76, 92), (67, 160, 150)), ((84, 46, 113), (184, 130, 200)), ((128, 57, 30), (232, 170, 90)),
           ((24, 62, 110), (110, 170, 220)), ((20, 90, 50), (140, 200, 120)), ((110, 30, 50), (230, 130, 140)),
           ((60, 60, 70), (170, 175, 190)), ((120, 90, 20), (240, 210, 120))]


def gradient_png(size, top, bottom):
    """A square PNG fading from one colour to another — a plain but pleasant avatar."""
    def chunk(tag, payload):
        block = tag + payload
        return len(payload).to_bytes(4, "big") + block + (zlib.crc32(block) & 0xFFFFFFFF).to_bytes(4, "big")
    rows = []
    for y in range(size):
        t = y / float(size - 1)
        rgb = bytes(int(top[i] + (bottom[i] - top[i]) * t) for i in range(3))
        rows.append(b"\x00" + rgb * size)
    return (b"\x89PNG\r\n\x1a\n"
            + chunk(b"IHDR", size.to_bytes(4, "big") + size.to_bytes(4, "big") + bytes([8, 2, 0, 0, 0]))
            + chunk(b"IDAT", zlib.compress(b"".join(rows), 9)) + chunk(b"IEND", b""))


def phase_profiles(skip_avatars):
    phase("1 · profiles")
    admin = tok("akar")
    topics = {t.get("nameEn"): t.get("id") for t in (get("/api/v1/topics", admin) or []) if isinstance(t, dict)}
    madhhabs = {m.get("nameEn"): m.get("id") for m in (get("/api/v1/madhhabs", admin) or []) if isinstance(m, dict)}
    if not topics:
        log("   (no topics in the database — specializations are skipped)")
    done = avatars = specs = 0
    for i, (key, u) in enumerate(USERS.items()):
        body = dict(displayName=("%s %s" % (u["fname"], u["lname"])).strip(), profileBio=u["bio"],
                    selfDescriber=u["title"], location=u["location"], academicTitle=u["title"],
                    institutionName=u["institution"] or None, isForHire=False, isProfileLocked=False,
                    contentLanguage=u["lang"])
        if u["madhhab"] and madhhabs.get(u["madhhab"]):
            body["madhhabId"] = madhhabs[u["madhhab"]]
        if patch("/api/v1/users/me/profile", u["token"], body=body, label="profile " + u["username"]):
            done += 1
        items = [dict(topicId=topics[name], displayOrder=n) for n, name in enumerate(u["topics"]) if topics.get(name)]
        if items and patch("/api/v1/users/me/profile/specializations", u["token"],
                           body=dict(specializations=items), label="specializations " + u["username"]):
            specs += 1
        if not skip_avatars:
            top, bottom = PALETTE[i % len(PALETTE)]
            if post("/api/v1/users/me/profile/avatar", u["token"],
                    parts=[("image", u["username"] + ".png", "image/png", gradient_png(384, top, bottom))],
                    label="avatar " + u["username"]):
                avatars += 1
    log("   %d profiles · %d specialization sets · %d avatars" % (done, specs, avatars))


# ═══════════════════════════════════════════════════════════════════════════
#  2 — FOLLOWS
# ═══════════════════════════════════════════════════════════════════════════

def phase_follows():
    phase("2 · follows")
    clear_rate_limits()
    n = 0
    pairs = set()
    for key in USERS:
        targets = set(k for k in people.POPULAR if k != key)
        targets.update(some(everyone(key), 6, 12))
        if key == "akar":
            targets = set(everyone("akar"))          # the owner's feed shows everybody
        for t in targets:
            pairs.add((key, t))
    for key in some(everyone("akar"), 24, 30):        # and the owner has followers of his own
        pairs.add((key, "akar"))
    for a, b in sorted(pairs):
        if post("/api/v1/users/%s/follow" % uid(b), tok(a), label="follow", tolerate=(409,)):
            n += 1
    log("   %d follows" % n)


# ═══════════════════════════════════════════════════════════════════════════
#  3 — POSTS AND REELS
# ═══════════════════════════════════════════════════════════════════════════

def load_manifest(name):
    path = os.path.join(DATA, name)
    return json.load(open(path)) if os.path.exists(path) else []


def credit(item, what):
    author = (item.get("author") or "Unknown author").replace("&amp;", "&")
    return "%s: %s · %s · Wikimedia Commons" % (what, author, item.get("license") or "free licence")


def phase_posts():
    phase("3 · posts")
    images = {i["key"]: i for i in load_manifest("images.json")}
    regions = [("Türkiye", posts_turkey.POSTS), ("Palestine", posts_world.PALESTINE), ("Saudi", posts_world.SAUDI),
               ("Pakistan", posts_world.PAKISTAN), ("NorthAfrica", posts_world.NORTH_AFRICA),
               ("World", posts_world.MUSLIM_WORLD), ("Faith", posts_world.FAITH)]
    queue = []
    for region, rows in regions:
        for row in rows:
            queue.append((region, row[0], row[1], row[2] if len(row) > 2 else None))
    queue.append(("Faith", "akar",
                  "Welcome to Nibras. Research, questions to scholars, and the news of the Muslim world in one place — with sources. "
                  "Follow the people whose work you want to read, and ask good questions.\n\n#Nibras #Welcome", None))
    random.shuffle(queue)                              # a mixed timeline, not one region after another

    with_picture = 0
    for region, author, text, image_key in queue:
        image = images.get(image_key) if image_key else None
        path = os.path.join(DATA, image["file"]) if image else None
        if image and os.path.exists(path):
            res = post("/api/v1/posts", tok(author), label="post (picture) " + author,
                       parts=[("postType", None, None, "EMBEDDED"), ("visibility", None, None, "PUBLIC"),
                              ("textContent", None, None, text + "\n\n" + credit(image, "Photo")),
                              ("files", os.path.basename(path), "image/jpeg", open(path, "rb").read())])
            with_picture += 1 if res else 0
        else:
            res = post("/api/v1/posts", tok(author), label="post " + author,
                       body=dict(postType="TEXT", visibility="PUBLIC", textContent=text))
        if res and res.get("id"):
            POSTS.append(dict(id=res["id"], author=author, region=region, reel=False))
    log("   %d posts (%d with a photograph)" % (len(POSTS), with_picture))


def phase_reels():
    phase("4 · reels")
    clips = load_manifest("reels.json")
    if not clips:
        log("   no videos found — run scripts/seed_fetch_reels.py first")
        return
    n = 0
    for clip in clips:
        entry = reel_captions.REELS.get(clip["key"])
        path = os.path.join(DATA, clip["file"])
        if not entry or not os.path.exists(path):
            continue
        author, caption = entry
        res = post("/api/v1/posts", tok(author), label="reel " + clip["key"],
                   parts=[("postType", None, None, "REEL"), ("visibility", None, None, "PUBLIC"),
                          ("textContent", None, None, caption + "\n\n" + credit(clip, "Video")),
                          ("files", clip["key"] + ".mp4", "video/mp4", open(path, "rb").read())])
        if res and res.get("id"):
            POSTS.append(dict(id=res["id"], author=author, region="Reel", reel=True))
            n += 1
            log("   · %s" % clip["key"])
    log("   %d reels uploaded" % n)


# ═══════════════════════════════════════════════════════════════════════════
#  5 — LIKES, COMMENTS, SAVES
# ═══════════════════════════════════════════════════════════════════════════

COMMENTS = {
    "any": ["Thank you for sharing this.", "Clear and well sourced — appreciated.", "Saving this for later.",
            "JazakAllahu khayran.", "This is the context I was missing.", "Well put.", "May Allah reward you.",
            "I learned something new today.", "Shared with my study circle.", "More of this, please.",
            "A balanced summary. Thank you.", "بارك الله فيك", "جزاكم الله خيرًا", "معلومة قيمة، شكرًا لك",
            "دەست خۆش", "Allah razı olsun.", "Mashallah, beautifully explained.",
            "Could you share where the figures come from?"],
    "Türkiye": ["The timeline format really helps.", "Ankara's balancing act in one post.",
                "A follow-up on the economy would be welcome.",
                "The exchange of roles between the foreign ministry and intelligence still surprises people outside Türkiye.",
                "Mediation only works while both sides answer your calls.", "Neutral and to the point. Thank you.",
                "Eline sağlık."],
    "Palestine": ["May Allah grant the people of Palestine relief.", "The documents matter. Thank you for citing them.",
                  "We must not look away.", "اللهم انصر أهلنا في فلسطين", "My prayers are with Gaza.",
                  "Recognition has to be followed by action."],
    "Saudi": ["May Allah invite us all to His House.", "I performed Umrah last year — the organisation was impressive.",
              "The heat figures are sobering.", "اللهم ارزقنا حج بيتك الحرام"],
    "Pakistan": ["Pakistan Zindabad.", "The riba deadline is closer than people think.",
                 "Prayers for everyone affected by the floods.", "Well explained for those of us abroad."],
    "NorthAfrica": ["Fez is on my list.", "Sudan deserves far more attention than it gets.",
                    "The scholarly heritage of the Maghreb is underrated.", "رحم الله علماء المغرب العربي"],
    "World": ["Two billion people and so many stories.", "Thank you for covering what the headlines miss.",
              "This deserves a longer piece."],
    "Faith": ["Ameen.", "A reminder I needed today.", "SubhanAllah.", "May Allah make it easy for us.", "آمين"],
    "Reel": ["Beautiful.", "MashaAllah.", "This made my day.", "I can almost hear it.", "SubhanAllah, what a view.",
             "Adding this place to my list."],
}
REPLIES = ["Thank you for reading.", "Good question — I will add the source.", "Ameen, and to you.", "Agreed.",
           "That deserves its own post.", "وإياكم"]
PAPER_COMMENTS = ["A careful study. The section on method is especially useful.",
                  "The sources are well chosen. Thank you.", "This answered a question I have had for years.",
                  "I would push back gently on the conclusion, but the evidence is laid out fairly.",
                  "Useful for my thesis — may I cite it?", "Would you consider a comparison with other countries in a later version?",
                  "بحث قيّم، نفع الله بكم", "Excellent bibliography."]


def phase_engagement():
    phase("5 · likes, comments, saves")
    likes = comments = replies = saves = views = 0
    for i, p in enumerate(POSTS):
        if i % 25 == 0:
            clear_rate_limits()
        readers = everyone(p["author"])
        for k in some(readers, 6, 22):
            post("/api/v1/posts/%s/views" % p["id"], tok(k), label="view", tolerate=(400, 404, 409))
            views += 1
        for k in some(readers, 4, 18):
            if post("/api/v1/posts/%s/reactions" % p["id"], tok(k), label="like"):
                likes += 1
        pool = COMMENTS["any"] + COMMENTS.get(p["region"], []) * 3
        for k in some(readers, 0, 4):
            res = post("/api/v1/posts/%s/comments" % p["id"], tok(k), body=dict(text=random.choice(pool)), label="comment")
            if res and res.get("id"):
                comments += 1
                if random.random() < 0.35:
                    if post("/api/v1/posts/comments/%s/replies" % res["id"], tok(p["author"]),
                            body=dict(text=random.choice(REPLIES)), label="reply"):
                        replies += 1
        for k in some(readers, 0, 3):
            if post("/api/v1/posts/%s/saves" % p["id"], tok(k), params=dict(collection=p["region"]),
                    label="save", tolerate=(409,)):
                saves += 1
    log("   %d views · %d likes · %d comments · %d replies · %d saves" % (views, likes, comments, replies, saves))


# ═══════════════════════════════════════════════════════════════════════════
#  6 — RESEARCH
# ═══════════════════════════════════════════════════════════════════════════

def paper_payload(spec):
    author = USERS[spec["author"]]
    return dict(
        title=spec["title"], description=spec["body"], abstractText=spec["abstract"], bodyFormat="MARKDOWN",
        keywords=spec["keywords"],
        citation="%s, %s. (2026). %s. Nibras Working Papers." % (author["lname"], author["fname"], spec["title"]),
        visibility="PUBLIC", commentsEnabled=True, downloadsEnabled=False, tags=spec["tags"],
        sources=[dict(s, displayOrder=n + 1) for n, s in enumerate(spec["sources"])],
        contributors=[dict(userId=uid(c), role="CO_AUTHOR" if n == 0 else "REVIEWER", displayOrder=n + 1,
                           contributionNote="Reviewed the argument and the sources.")
                      for n, c in enumerate(spec["co"]) if c in USERS],
    )


def phase_research():
    phase("6 · research")
    clear_rate_limits()
    for spec in research.PAPERS + research.DRAFTS:
        res = post("/api/v1/researches", tok(spec["author"]), label="research: " + spec["title"][:40],
                   parts=[("data", None, "application/json", json.dumps(paper_payload(spec)))])
        if not (res and res.get("id")):
            continue
        entry = dict(id=res["id"], author=spec["author"], title=spec["title"], published=False)
        if spec in research.PAPERS:
            if post("/api/v1/researches/%s/publish" % res["id"], tok(spec["author"]), label="publish") is not None:
                entry["published"] = True
        PAPERS.append(entry)
    published = [p for p in PAPERS if p["published"]]
    log("   %d papers · %d published · %d left as drafts" % (len(PAPERS), len(published), len(PAPERS) - len(published)))

    v = r = c = s = 0
    for p in published:
        readers = everyone(p["author"])
        for k in some(readers, 8, 24):
            if post("/api/v1/researches/%s/view" % p["id"], tok(k), label="research view", tolerate=(400, 409)) is not None:
                v += 1
        for k in some(readers, 4, 16):
            if post("/api/v1/researches/%s/reactions" % p["id"], tok(k), body=dict(reactionType="LIKE"),
                    label="research like") is not None:
                r += 1
        for k in some(readers, 1, 4):
            if post("/api/v1/researches/%s/comments" % p["id"], tok(k),
                    body=dict(content=random.choice(PAPER_COMMENTS)), label="research comment"):
                c += 1
        for k in some(readers, 1, 6):
            if post("/api/v1/researches/%s/save" % p["id"], tok(k), params=dict(collection="Reading list"),
                    label="research save", tolerate=(409,)):
                s += 1
        clear_rate_limits()
    log("   %d views · %d likes · %d comments · %d saves" % (v, r, c, s))


# ═══════════════════════════════════════════════════════════════════════════
#  7 — QUESTIONS AND ANSWERS
# ═══════════════════════════════════════════════════════════════════════════

def phase_qna():
    phase("7 · questions and answers")
    clear_rate_limits()
    answers = accepted = likes = saves = 0
    for t in qna.THREADS:
        res = post("/api/v1/questions", tok(t["asker"]), label="question: " + t["title"][:40],
                   body=dict(title=t["title"], body=t["body"], tags=t["tags"], keywords=", ".join(t["tags"])))
        if not (res and res.get("id")):
            continue
        qid = res["id"]
        ids = []
        for who, text, source in t["answers"]:
            payload = dict(body=text)
            if source:
                payload["sources"] = [source]
            a = post("/api/v1/questions/%s/answers" % qid, tok(who), body=payload, label="answer")
            ids.append(a.get("id") if a else None)
            if a and a.get("id"):
                answers += 1
                for k in some(everyone(who), 2, 12):
                    if post("/api/v1/questions/%s/answers/%s/react" % (qid, a["id"]), tok(k),
                            body=dict(reactionType="LIKE"), label="answer like"):
                        likes += 1
        # accepted answers were removed in Q&A v2 (docs/qna/QNA_V2.md): nothing to accept
        for k in some(everyone(t["asker"]), 1, 6):
            if post("/api/v1/questions/%s/save" % qid, tok(k), params=dict(collection="Fiqh"),
                    label="question save", tolerate=(409,)):
                saves += 1
        QUESTIONS.append(dict(id=qid, asker=t["asker"]))
        clear_rate_limits()
    log("   %d questions · %d answers · %d accepted · %d likes · %d saves"
        % (len(QUESTIONS), answers, accepted, likes, saves))


# ═══════════════════════════════════════════════════════════════════════════
#  8 — CONVERSATIONS
# ═══════════════════════════════════════════════════════════════════════════

DIRECT = [
    ("dr_elif", ["Selam Akar — the mediation paper is up. Tell me if the timeline at the top is too long.",
                 "It reads well. Keep the timeline; readers like dates.",
                 "Good. I will add the 2025 Istanbul rounds in more detail next week."]),
    ("sh_khalil", ["السلام عليكم ورحمة الله. بارك الله في جهودكم على هذه المنصة.",
                   "وعليكم السلام ورحمة الله وبركاته. شكرًا لكم يا شيخ، وجودكم معنا شرف لنا.",
                   "سأنشر سلسلة قصيرة عن فضائل بيت المقدس إن شاء الله."]),
    ("mufti_bilal", ["Assalamu alaykum. Could the question form allow more than one source per answer?",
                     "Wa alaykum assalam. It already does — add them one after another below the answer.",
                     "Found it. JazakAllah khayr."]),
    ("mamosta_hemin", ["سڵاو کاک ئاکار، دەست خۆش بۆ ئەم کارە جوانە.",
                       "سڵاو مامۆستا، زۆر سوپاس. خۆشحاڵین بە بوونی بەڕێزتان.",
                       "ئینشائەڵڵا وانەکانی عەقیدە لێرە بڵاو دەکەمەوە."]),
]
GROUP = ("Nibras Editorial", ["nibras_news", "bosphorus", "alquds", "ummah", "dr_elif", "dr_layla", "selin"], [
    ("akar", "Welcome, everyone. This group is for coordinating the explainers."),
    ("bosphorus", "Next week: a timeline of the peace process in Türkiye, and a profile of the new intelligence academy."),
    ("alquds", "We are preparing a piece on the recognition votes and what they change in practice."),
    ("dr_layla", "I can review the legal sections before it goes out."),
    ("ummah", "Round-up on Sudan and the Sahel is nearly ready. It needs a map."),
    ("selin", "I am in Ankara all week if anyone needs a quote checked."),
    ("akar", "Excellent. Sources in every post, please — that is the house rule."),
    ("nibras_news", "Understood. Rajab explainer goes out today."),
])


def say(conversation_id, who, text):
    return post("/api/v1/conversations/%s/messages" % conversation_id, tok(who), label="message",
                body=dict(clientNonce=str(uuid.uuid4()), type="TEXT", body=text))


def phase_chat():
    phase("8 · conversations")
    clear_rate_limits()
    sent = made = 0
    for other, lines in DIRECT:
        c = post("/api/v1/conversations", tok(other), body=dict(type="DIRECT", recipientId=uid("akar")), label="direct")
        if not (c and c.get("id")):
            continue
        made += 1
        for n, text in enumerate(lines):
            if say(c["id"], other if n % 2 == 0 else "akar", text):
                sent += 1
    title, members, lines = GROUP
    g = post("/api/v1/conversations", tok("akar"), label="group",
             body=dict(type="GROUP", title=title, description="Editors and contributors of the Nibras news desk.",
                       memberIds=[uid(m) for m in members]))
    if g and g.get("id"):
        made += 1
        for who, text in lines:
            if say(g["id"], who, text):
                sent += 1
    log("   %d conversations · %d messages" % (made, sent))


# ═══════════════════════════════════════════════════════════════════════════
#  9 — THE OWNER'S PASSWORD
# ═══════════════════════════════════════════════════════════════════════════

def phase_owner_password():
    phase("9 · owner account")
    owner = people.OWNER["username"]
    try:
        out = subprocess.run(["htpasswd", "-bnBC", "10", "", people.OWNER_PASSWORD],
                             capture_output=True, text=True, timeout=30).stdout.strip()
        hashed = out.split(":", 1)[1].strip().replace("$2y$", "$2a$", 1)
    except Exception as e:
        log("   !! could not hash the password with htpasswd (%s) — the owner keeps the demo password" % e)
        return
    psql("UPDATE users SET password = '%s' WHERE username = '%s'" % (hashed, owner))
    res = post("/api/v1/auth/login", body=dict(username=owner, password=people.OWNER_PASSWORD), label="owner login")
    log("   sign-in as %s / %s: %s" % (owner, people.OWNER_PASSWORD, "works" if res else "FAILED"))


# ═══════════════════════════════════════════════════════════════════════════
#  10 — TOPICS: hierarchy, proposals, follows, filing papers and questions
# ═══════════════════════════════════════════════════════════════════════════

def phase_topics():
    phase("10 · topics")
    admin = tok("akar")

    def step_up():
        post("/api/v1/security/step-up", admin, body=dict(password=people.OWNER_PASSWORD), label="step-up")

    def admin_topics():
        return {t["nameEn"]: t for t in (get("/api/v1/admin/knowledge/topics", admin) or []) if isinstance(t, dict)}

    def place(topic_id, **body):
        patch("/api/v1/admin/knowledge/topics/%s/placement" % topic_id, admin, body=body,
              label="place topic %s" % topic_id)

    step_up()
    known = admin_topics()

    def ensure(name, ar, ckb):
        if name in known:
            return known[name]["id"]
        res = post("/api/v1/admin/knowledge/topics", admin, body=dict(nameEn=name, nameAr=ar, nameCkb=ckb),
                   label="topic " + name)
        if res and res.get("id") is not None:
            known[name] = dict(id=res["id"], nameEn=name, status="APPROVED")
            return res["id"]
        return None

    groups = 0
    for order, (name, ar, ckb, desc, children) in enumerate(topic_data.GROUPS):
        group_id = ensure(name, ar, ckb)
        if group_id is None:
            continue
        groups += 1
        place(group_id, toRoot=True, sortOrder=order, descriptionEn=desc)
        for child_order, child in enumerate(children):
            if child in known:
                place(known[child]["id"], parentId=group_id, sortOrder=child_order)
    world = known.get("Muslim World Affairs", {}).get("id")
    for i, (name, ar, ckb, desc) in enumerate(topic_data.WORLD_TOPICS):
        topic_id = ensure(name, ar, ckb)
        if topic_id is not None and world is not None:
            place(topic_id, parentId=world, sortOrder=i, descriptionEn=desc)
    log("   %d groups, %d Muslim-world topics, the 24 subjects placed under their groups"
        % (groups, len(topic_data.WORLD_TOPICS)))

    approved = pending = 0
    for proposer, name, ar, ckb, desc, decision in topic_data.PROPOSALS:
        if name in known:
            continue
        res = post("/api/v1/topics/proposals", tok(proposer), label="propose " + name, tolerate=(409,),
                   body=dict(nameEn=name, nameAr=ar, nameCkb=ckb, parentId=world, descriptionEn=desc))
        if not (res and res.get("id")):
            continue
        if decision == "approve":
            step_up()
            if post("/api/v1/admin/knowledge/topics/%s/approve" % res["id"], admin, label="approve " + name,
                    body=dict(note="A good addition — thank you.")):
                approved += 1
        else:
            pending += 1
    log("   proposals: %d approved through review, %d left waiting for the admin" % (approved, pending))

    ids = {n: t["id"] for n, t in admin_topics().items() if t.get("status") in (None, "APPROVED")}

    # follows: own specializations, role-based interests, and a few popular topics for members
    follows = 0
    for key, u in USERS.items():
        names = list(u.get("topics") or []) + topic_data.FOLLOWS.get(key, [])
        if u["role"] == "USER" and key not in topic_data.FOLLOWS:
            names += random.sample(topic_data.POPULAR_TOPICS, random.randint(2, 4))
        for name in dict.fromkeys(names):
            if name in ids and post("/api/v1/topics/%s/follow" % ids[name], u["token"], label="follow topic"):
                follows += 1
    log("   %d topic follows" % follows)

    # file every paper and question under the topics of its tags
    owner_key = {u["username"]: k for k, u in USERS.items()}

    def topics_for(tags):
        out = []
        for tag in tags:
            name = topic_data.TAG_TOPICS.get(tag)
            if name in ids and ids[name] not in out:
                out.append(ids[name])
        return out[:3]

    filed_papers = filed_questions = 0
    rows = psql("SELECT r.id, u.username, coalesce(string_agg(t.tag_name, ',' ORDER BY t.tag_name), '') "
                "FROM researches r JOIN users u ON u.id = r.researcher_id "
                "LEFT JOIN research_tags t ON t.research_id = r.id "
                "WHERE r.deleted_at IS NULL GROUP BY r.id, u.username")
    for line in filter(None, rows.split("\n")):
        rid, username, tags = line.split("|")
        topic_ids = topics_for(tags.split(",")) if tags else []
        key = owner_key.get(username)
        if key and topic_ids and patch("/api/v1/researches/%s" % rid, tok(key), body=dict(topicIds=topic_ids),
                                       label="file research"):
            filed_papers += 1
    rows = psql("SELECT q.id, u.username, coalesce(string_agg(t.tag_name, ',' ORDER BY t.tag_name), '') "
                "FROM questions q JOIN users u ON u.id = q.author_id "
                "LEFT JOIN question_tags t ON t.question_id = q.id "
                "WHERE q.deleted_at IS NULL GROUP BY q.id, u.username")
    for line in filter(None, rows.split("\n")):
        qid, username, tags = line.split("|")
        topic_ids = topics_for(tags.split(",")) if tags else []
        key = owner_key.get(username)
        if key and topic_ids and patch("/api/v1/questions/%s" % qid, tok(key), body=dict(topicIds=topic_ids),
                                       label="file question"):
            filed_questions += 1
    log("   filed %d papers and %d questions under topics" % (filed_papers, filed_questions))


# ═══════════════════════════════════════════════════════════════════════════
#  11 — POSTS UNDER TOPICS
# ═══════════════════════════════════════════════════════════════════════════

REGION_TOPIC = {"Türkiye": "Türkiye", "Palestine": "Palestine & Jerusalem", "Saudi": "Saudi Arabia & Hajj",
                "Pakistan": "Pakistan", "NorthAfrica": "North Africa", "World": "Muslim World Affairs"}


def phase_post_topics():
    phase("11 · posts under topics")
    topics = {t["nameEn"]: t["id"] for t in (get("/api/v1/topics") or []) if isinstance(t, dict)}
    filed = 0
    for p in POSTS:
        name = REGION_TOPIC.get(p.get("region"))
        if name not in topics or p["author"] not in USERS:
            continue
        if patch("/api/v1/posts/%s" % p["id"], tok(p["author"]), body=dict(topicId=topics[name]),
                 label="file post", tolerate=(404,)):
            filed += 1
    log("   filed %d news posts under their topics" % filed)


# ═══════════════════════════════════════════════════════════════════════════

def report():
    log("\n" + "═" * 74)
    log("requests: %d succeeded, %d failed" % (STATS["ok"], STATS["fail"]))
    if FAILS:
        seen = {}
        for label, status, msg in FAILS:
            key = (label.split(":")[0].split(" ")[0], status)
            seen.setdefault(key, [0, msg, label])
            seen[key][0] += 1
        for (kind, status), (count, msg, label) in sorted(seen.items(), key=lambda kv: -kv[1][0])[:15]:
            log("  %4d × %-10s HTTP %s   e.g. %s → %s" % (count, kind, status, label[:40], msg[:110]))


def main():
    ap = argparse.ArgumentParser(description="Seed Nibras with Islamic-world demo content.")
    ap.add_argument("--only", help="comma-separated phases to run, e.g. 0,3,4 or 10 for topics (0 always runs)")
    ap.add_argument("--no-avatars", action="store_true", help="skip avatar uploads")
    args = ap.parse_args()
    only = set(args.only.split(",")) if args.only else None

    def wanted(n):
        return only is None or str(n) in only

    started = time.time()
    phase_accounts()
    if only is None and os.path.exists(STATE_FILE):
        os.remove(STATE_FILE)                 # a full run starts from nothing
    load_state()
    if wanted(1):
        phase_profiles(args.no_avatars)
    if wanted(2):
        phase_follows()
    if wanted(3):
        phase_posts()
        save_state()
    if wanted(4):
        phase_reels()
        save_state()
    if wanted(5):
        phase_engagement()
    if wanted(6):
        phase_research()
        save_state()
    if wanted(7):
        phase_qna()
        save_state()
    if wanted(8):
        phase_chat()
    if wanted(9):
        phase_owner_password()
    if wanted(10):
        phase_topics()
    if wanted(11):
        phase_post_topics()
    report()
    log("done in %d s" % (time.time() - started))


if __name__ == "__main__":
    main()
