#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
NIBRAS — MULTILINGUAL SEED
═══════════════════════════════════════════════════════════════════════════════
Adds to a database that seed_islamic_world.py has already filled:

  * profile pictures for every demo account (monograms in the person's own script, and
    photographs of the place for the news desks) — replaces the old plain gradients
  * 23 new accounts that write in Turkish, Kurdish (Sorani and Kurmanji), Arabic, Persian,
    Urdu, Indonesian, French, Bosnian, Swahili and Hausa, with bios in their own language
  * ~75 posts in those languages, about half with a photograph, and 12 more reels
  * follows, views, likes, comments (in the post's language) and saves for the new posts

Like the first seeder it only talks to the running application's HTTP API. It can be run
twice: posts already created are remembered in seed_data/.seed_multilingual_state.json and
skipped. The old content is left alone.

    python3 scripts/seed_fetch_more.py          # once: download the extra photographs and reels
    python3 scripts/seed_multilingual.py        # seed (the app must be running)
    python3 scripts/seed_multilingual.py --check            # offline: validate content and media only
    python3 scripts/seed_multilingual.py --only avatars     # one phase: accounts is always run
                                                            # phases: profiles avatars follows posts reels engagement

Needs Pillow for the avatars (pip3 install pillow); without it that phase is skipped.
Content lives in scripts/seed_data/{people,posts}_multilingual.py.
"""
import argparse
import hashlib
import json
import os
import random
import sys
import time

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)

import seed_islamic_world as base                # noqa: E402
import people                                    # noqa: E402  (seed_data is on the path via base)
import people_multilingual as ml_people           # noqa: E402
import posts_multilingual as ml_posts             # noqa: E402
import avatars                                   # noqa: E402

DATA = base.DATA
STATE_FILE = os.path.join(DATA, ".seed_multilingual_state.json")
random.seed(2027)
log, phase, post, patch, get = base.log, base.phase, base.post, base.patch, base.get
tok, uid, USERS = base.tok, base.uid, base.USERS

NEW_ROWS = ml_people.PEOPLE
NEW_KEYS = [r[0] for r in NEW_ROWS]
DISPLAY = {r[0]: r[5] for r in NEW_ROWS}
LANG = dict(ml_people.LANGUAGE_OF)


# ═══════════════════════════════════════════════════════════════════════════
#  STATE
# ═══════════════════════════════════════════════════════════════════════════

def load_state():
    if os.path.exists(STATE_FILE):
        return json.load(open(STATE_FILE))
    return {"posted": {}}


def save_state(state):
    json.dump(state, open(STATE_FILE, "w"), ensure_ascii=False, indent=1)


def fingerprint(author, text):
    return hashlib.md5((author + "\n" + text).encode("utf-8")).hexdigest()


def manifest(*names):
    items = {}
    for name in names:
        path = os.path.join(DATA, name)
        if os.path.exists(path):
            for item in json.load(open(path)):
                items[item["key"]] = item
    return items


def image_for(key, library):
    item = library.get(key) if key else None
    if item and os.path.exists(os.path.join(DATA, item["file"])):
        return item
    return None


# ═══════════════════════════════════════════════════════════════════════════
#  0 — ACCOUNTS (the first seeder's phase, with the new people added)
# ═══════════════════════════════════════════════════════════════════════════

def phase_accounts():
    plain = [r[:5] + r[6:] for r in NEW_ROWS]                 # drop the display-name column: base wants 12 fields
    original = base.all_people
    base.all_people = lambda: original() + plain
    base.phase_accounts()
    for key in NEW_KEYS:
        if key in USERS:
            USERS[key]["display"] = DISPLAY[key]


# ═══════════════════════════════════════════════════════════════════════════
#  1 — PROFILES OF THE NEW PEOPLE
# ═══════════════════════════════════════════════════════════════════════════

def phase_profiles():
    phase("1 · profiles of the new accounts")
    admin = tok("akar")
    topics = {t.get("nameEn"): t.get("id") for t in (get("/api/v1/topics", admin) or []) if isinstance(t, dict)}
    madhhabs = {m.get("nameEn"): m.get("id") for m in (get("/api/v1/madhhabs", admin) or []) if isinstance(m, dict)}
    done = specs = 0
    for row in NEW_ROWS:
        key = row[0]
        u = USERS[key]
        body = dict(displayName=row[5], profileBio=row[9], selfDescriber=row[6], location=row[8], academicTitle=row[6],
                    institutionName=row[7] or None, isForHire=False, isProfileLocked=False, contentLanguage=row[12])
        if row[10] and madhhabs.get(row[10]):
            body["madhhabId"] = madhhabs[row[10]]
        if patch("/api/v1/users/me/profile", u["token"], body=body, label="profile " + u["username"]):
            done += 1
        items = [dict(topicId=topics[n], displayOrder=i) for i, n in enumerate(row[11]) if topics.get(n)]
        if items and patch("/api/v1/users/me/profile/specializations", u["token"],
                           body=dict(specializations=items), label="specializations " + u["username"]):
            specs += 1
    log("   %d profiles · %d specialization sets" % (done, specs))


# ═══════════════════════════════════════════════════════════════════════════
#  2 — PROFILE PICTURES
# ═══════════════════════════════════════════════════════════════════════════

DESK_PHOTO = {                     # account key -> (picture in images.json, how far right to slide the crop)
    "bosphorus": ("bosphorus_img", 0.5), "alquds": ("dome_of_rock", 0.5), "indus": ("indus_img", 0.5),
    "hijaz": ("kaaba", 0.5), "ummah": ("samarkand", 0.5), "maghreb": ("kairouan", 0.5),
}


def avatar_for(key, u, library):
    if key == "nibras_news":
        return avatars.nibras_mark()
    if key in DESK_PHOTO:
        item = image_for(DESK_PHOTO[key][0], library)
        if item:
            return avatars.photo(os.path.join(DATA, item["file"]), DESK_PHOTO[key][1])
    display = u.get("display") or ("%s %s" % (u["fname"], u["lname"])).strip()
    return avatars.person(u["username"], display, "%s %s" % (u["fname"], u["lname"]))


def phase_avatars():
    phase("2 · profile pictures")
    if not avatars.AVAILABLE:
        log("   Pillow is not installed — run: pip3 install pillow   (skipping)")
        return
    library = manifest("images.json", "images_more.json")
    n = 0
    for key, u in USERS.items():
        if key == "akar":                                   # the owner's own account keeps its own picture
            continue
        png = avatar_for(key, u, library)
        if post("/api/v1/users/me/profile/avatar", u["token"],
                parts=[("image", u["username"] + ".png", "image/png", png)], label="avatar " + u["username"]):
            n += 1
    log("   %d profile pictures uploaded" % n)


# ═══════════════════════════════════════════════════════════════════════════
#  3 — FOLLOWS
# ═══════════════════════════════════════════════════════════════════════════

def phase_follows():
    phase("3 · follows")
    base.clear_rate_limits()
    pairs = set()
    by_language = {}
    for key, lang in LANG.items():
        by_language.setdefault(lang, []).append(key)
    for key in NEW_KEYS:
        targets = set(k for k in people.POPULAR if k != key)
        targets.update(k for k in by_language.get(LANG.get(key), []) if k != key and k in USERS)   # same-language circle
        targets.update(base.some(base.everyone(key), 4, 8))
        for t in targets:
            pairs.add((key, t))
        for follower in base.some(base.everyone(key), 12, 24):                                      # and they have readers
            pairs.add((follower, key))
        pairs.add(("akar", key))                                                                    # the owner's feed shows everybody
    n = 0
    for a, b in sorted(pairs):
        if a in USERS and b in USERS and post("/api/v1/users/%s/follow" % uid(b), tok(a), label="follow", tolerate=(409,)):
            n += 1
    log("   %d follows" % n)


# ═══════════════════════════════════════════════════════════════════════════
#  4 / 5 — POSTS AND REELS
# ═══════════════════════════════════════════════════════════════════════════

CREATED = []          # (post id, author key, language) created in this run — they get the engagement


def phase_posts(state):
    phase("4 · posts")
    library = manifest("images.json", "images_more.json")
    queue = list(ml_posts.POSTS)
    random.shuffle(queue)
    made = with_picture = skipped = missing = 0
    for row in queue:
        author, lang, text = row[0], row[1], row[2]
        key = fingerprint(author, text)
        if key in state["posted"]:
            skipped += 1
            continue
        image = image_for(row[3] if len(row) > 3 else None, library)
        if len(row) > 3 and row[3] and not image:
            missing += 1
        if image:
            path = os.path.join(DATA, image["file"])
            res = post("/api/v1/posts", tok(author), label="post (picture) " + author,
                       parts=[("postType", None, None, "EMBEDDED"), ("visibility", None, None, "PUBLIC"),
                              ("textContent", None, None, text + "\n\n" + base.credit(image, "Photo")),
                              ("files", os.path.basename(path), "image/jpeg", open(path, "rb").read())])
        else:
            res = post("/api/v1/posts", tok(author), label="post " + author,
                       body=dict(postType="TEXT", visibility="PUBLIC", textContent=text))
        if res and res.get("id"):
            state["posted"][key] = res["id"]
            CREATED.append((res["id"], author, lang))
            made += 1
            with_picture += 1 if image else 0
            if made % 10 == 0:
                save_state(state)
    save_state(state)
    log("   %d posts created (%d with a photograph) · %d already there · %d pictures not downloaded"
        % (made, with_picture, skipped, missing))


def phase_reels(state):
    phase("5 · reels")
    clips = manifest("reels_more.json")
    if not clips:
        log("   no reels_more.json — run scripts/seed_fetch_more.py reels first")
        return
    made = skipped = 0
    for key, (author, lang, caption) in ml_posts.REELS.items():
        clip = clips.get(key)
        if not clip or not os.path.exists(os.path.join(DATA, clip["file"])):
            log("   · %s: video not downloaded, skipped" % key)
            continue
        fp = fingerprint(author, caption)
        if fp in state["posted"]:
            skipped += 1
            continue
        res = post("/api/v1/posts", tok(author), label="reel " + key,
                   parts=[("postType", None, None, "REEL"), ("visibility", None, None, "PUBLIC"),
                          ("textContent", None, None, caption + "\n\n" + base.credit(clip, "Video")),
                          ("files", key + ".mp4", "video/mp4", open(os.path.join(DATA, clip["file"]), "rb").read())])
        if res and res.get("id"):
            state["posted"][fp] = res["id"]
            CREATED.append((res["id"], author, lang))
            made += 1
            log("   · %s" % key)
    save_state(state)
    log("   %d reels uploaded · %d already there" % (made, skipped))


# ═══════════════════════════════════════════════════════════════════════════
#  6 — VIEWS, LIKES, COMMENTS, SAVES
# ═══════════════════════════════════════════════════════════════════════════

COMMENTS = {
    "tr": ["Allah razı olsun hocam.", "Çok güzel bir paylaşım, teşekkürler.", "Maşallah, emeğinize sağlık.", "Eline sağlık.",
           "Çok bilgilendirici olmuş.", "Allah kabul etsin.", "Kaynağını da paylaşırsanız çok iyi olur.", "Fotoğraf ne kadar güzel!"],
    "ckb": ["دەستخۆش", "خودا ڕەزامەندی لێت بێت", "زۆر جوان بوو، سوپاس", "ماشائەڵڵا", "بەرەکەت", "خۆش بووم کە خوێندمەوە",
            "خودا بتپارێزێت", "زۆر سوپاس بۆ ئەم زانیارییە"],
    "ku": ["Spas ji bo vê parvekirinê.", "Pir xweş bû, dest xweş.", "Xwedê ji te razî be.", "Mashallah, çi xweş e.", "Ez fêr bûm, spas."],
    "ar": ["جزاكم الله خيرًا", "بارك الله فيكم", "معلومة قيّمة", "ما شاء الله، شرح جميل", "نفع الله بكم", "آمين", "أحسنتم"],
    "fa": ["ممنون از این مطلب", "خیلی زیبا بود، دست‌تان درد نکند", "ماشاءالله", "خدا خیرتان بدهد", "عالی بود", "چه عکس قشنگی!"],
    "ur": ["جزاک اللہ خیراً", "بہت خوب، ماشاءاللہ", "بہت عمدہ معلومات", "اللہ آپ کو جزائے خیر دے", "شکریہ", "بہت خوبصورت"],
    "id": ["Jazakumullahu khairan.", "Terima kasih infonya, bermanfaat sekali.", "Masya Allah, indah sekali.", "Barakallahu fiikum.",
           "Semoga bermanfaat."],
    "fr": ["Merci pour ce partage.", "Très intéressant, barakAllahu fik.", "Magnifique, machaAllah.", "Merci pour ces précisions."],
    "bs": ["Hvala na dijeljenju.", "Mašallah, prelijepo.", "Allah razi bio.", "Vrlo informativno.", "Sjajna fotografija!"],
    "sw": ["Asante kwa kushiriki.", "Mashallah, nzuri sana.", "Jazakallah kheir.", "Barakallahu feekum."],
    "ha": ["Mun gode.", "Masha Allah.", "Allah ya saka da alheri."],
}
REPLIES = {
    "tr": ["Rica ederim, teşekkürler.", "Amin, size de."], "ckb": ["سوپاس بۆ خوێندنەوەکەت.", "ئامین، بۆ تۆش."],
    "ku": ["Spas ji bo xwendinê.", "Amîn, ji te re jî."], "ar": ["وإياكم", "آمين، ولكم بمثله"],
    "fa": ["ممنون از لطف شما.", "آمین، شما هم."], "ur": ["شکریہ، آپ کی محبت ہے۔", "آمین، آپ کے لیے بھی۔"],
    "id": ["Terima kasih sudah membaca.", "Aamiin, untuk Anda juga."], "fr": ["Merci à vous.", "Amine, à vous aussi."],
    "bs": ["Hvala na čitanju.", "Amin, i tebi."], "sw": ["Asante kwa kusoma.", "Amina, na wewe pia."], "ha": ["Mun gode da karatu."],
}


def phase_engagement():
    phase("6 · views, likes, comments, saves")
    if not CREATED:
        log("   nothing new to engage with")
        return
    likes = comments = replies = saves = views = 0
    by_language = {}
    for key, lang in LANG.items():
        if key in USERS:
            by_language.setdefault(lang, []).append(key)
    for i, (pid, author, lang) in enumerate(CREATED):
        if i % 20 == 0:
            base.clear_rate_limits()
        readers = base.everyone(author)
        circle = [k for k in by_language.get(lang, []) if k != author]
        for k in base.some(readers, 6, 20):
            post("/api/v1/posts/%s/views" % pid, tok(k), label="view", tolerate=(400, 404, 409))
            views += 1
        for k in set(base.some(readers, 3, 12)) | set(base.some(circle, 2, 6)):
            if post("/api/v1/posts/%s/reactions" % pid, tok(k), label="like"):
                likes += 1
        for k in base.some(circle, 1, 3) + base.some(readers, 0, 2):
            own = LANG.get(k) == lang and lang in COMMENTS
            text = random.choice(COMMENTS[lang] if own else base.COMMENTS["any"])
            res = post("/api/v1/posts/%s/comments" % pid, tok(k), body=dict(text=text), label="comment")
            if res and res.get("id"):
                comments += 1
                if lang in REPLIES and random.random() < 0.4:
                    if post("/api/v1/posts/comments/%s/replies" % res["id"], tok(author),
                            body=dict(text=random.choice(REPLIES[lang])), label="reply"):
                        replies += 1
        for k in base.some(readers, 0, 3):
            if post("/api/v1/posts/%s/saves" % pid, tok(k), params=dict(collection="Languages"), label="save", tolerate=(409,)):
                saves += 1
    log("   %d views · %d likes · %d comments · %d replies · %d saves" % (views, likes, comments, replies, saves))


# ═══════════════════════════════════════════════════════════════════════════
#  --check
# ═══════════════════════════════════════════════════════════════════════════

def check():
    """Offline: are all the pieces in place?"""
    library = manifest("images.json", "images_more.json")
    clips = manifest("reels_more.json")
    ok = True
    keys = {r[0] for r in NEW_ROWS} | {p[0] for p in people.PEOPLE} | {"akar"}
    posts_with_picture = missing = 0
    for row in ml_posts.POSTS:
        if row[0] not in keys:
            print("unknown author", row[0]); ok = False
        if len(row) > 3 and row[3]:
            if image_for(row[3], library):
                posts_with_picture += 1
            else:
                missing += 1
                print("  picture not available:", row[3])
    reels_ready = sum(1 for k in ml_posts.REELS if k in clips and os.path.exists(os.path.join(DATA, clips[k]["file"])))
    for k, (author, _lang, _caption) in ml_posts.REELS.items():
        if author not in keys:
            print("unknown reel author", author); ok = False
        if k not in clips:
            print("  reel not downloaded:", k)
    languages = sorted({row[1] for row in ml_posts.POSTS} | {v[1] for v in ml_posts.REELS.values()})
    print("accounts: %d new · posts: %d (%d with a photograph, %d pictures missing) · reels: %d of %d ready · languages: %s"
          % (len(NEW_ROWS), len(ml_posts.POSTS), posts_with_picture, missing, reels_ready, len(ml_posts.REELS), ", ".join(languages)))
    print("avatars: Pillow %s" % ("available" if avatars.AVAILABLE else "MISSING (pip3 install pillow)"))
    return ok and missing == 0


# ═══════════════════════════════════════════════════════════════════════════

def main():
    ap = argparse.ArgumentParser(description="Seed Nibras with multilingual demo content.")
    ap.add_argument("--only", help="comma-separated phases: profiles,avatars,follows,posts,reels,engagement")
    ap.add_argument("--no-avatars", action="store_true", help="skip the profile pictures")
    ap.add_argument("--check", action="store_true", help="validate content and downloaded media, then stop (no network)")
    args = ap.parse_args()
    if args.check:
        sys.exit(0 if check() else 1)
    only = set(args.only.split(",")) if args.only else None

    def wanted(name):
        return only is None or name in only

    started = time.time()
    state = load_state()
    phase_accounts()
    if wanted("profiles"):
        phase_profiles()
    if wanted("avatars") and not args.no_avatars:
        phase_avatars()
    if wanted("follows"):
        phase_follows()
    if wanted("posts"):
        phase_posts(state)
    if wanted("reels"):
        phase_reels(state)
    if wanted("engagement"):
        phase_engagement()
    base.report()
    log("done in %d s" % (time.time() - started))


if __name__ == "__main__":
    main()
