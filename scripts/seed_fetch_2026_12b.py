#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
Media for scripts/seed_update_2026_12b.py: cover photographs (research papers, questions) and extra reel clips.

Every file comes from Wikimedia Commons and is public domain or under a free Creative Commons licence
(CC0, CC BY, CC BY-SA). Author, licence and page of each file are written to seed_data/images_2026_12b.json and
seed_data/reels_2026_12b.json; MEDIA_SOURCES.md lists them.

    python3 scripts/seed_fetch_2026_12b.py --local         # NO download: cut new reels from other parts of source videos already on disk
    python3 scripts/seed_fetch_2026_12b.py --plan          # look up candidates only (titles, licences, sizes); downloads nothing
                                                           # (--plan-photos / --plan-videos for one half; it is slow on purpose)
    python3 scripts/seed_fetch_2026_12b.py --list          # print the plan: the file chosen for each key, with its size
    python3 scripts/seed_fetch_2026_12b.py --photos        # download the planned photographs (1600 px renditions)
    python3 scripts/seed_fetch_2026_12b.py --videos        # download the planned clips and convert them to 720x1280 MP4 (needs ffmpeg)
    python3 scripts/seed_fetch_2026_12b.py --sheet         # contact sheets of what is on disk, for a human look before seeding
    python3 scripts/seed_fetch_2026_12b.py --credits       # markdown tables (author, licence, page) for MEDIA_SOURCES.md

The plan lives in seed_data/media_plan_2026_12b.json. Candidates are the pictures of the matching Wikipedia article and
of Commons categories (no full-text search: it is often refused to scripts). `pick` chooses which candidate of a key is
used (0 = first, -1 = leave the key out); pass --pick key=2 after looking at the contact sheet, then run --photos /
--videos again. Standard library plus macOS `sips` and ffmpeg. Files land in scripts/seed_data/media/2026_12b/ (not committed).
"""
import argparse
import json
import os
import re
import subprocess
import sys
import time
import urllib.error
import urllib.parse
import urllib.request

HERE = os.path.dirname(os.path.abspath(__file__))
DATA = os.path.join(HERE, "seed_data")
MEDIA = os.path.join(DATA, "media")
SUB = "media/2026_12b"                                   # downloaded files only; nothing else lives here
DEST = os.path.join(DATA, SUB)
PLAN = os.path.join(DATA, "media_plan_2026_12b.json")
IMAGES = os.path.join(DATA, "images_2026_12b.json")
REELS = os.path.join(DATA, "reels_2026_12b.json")
UA = "SeedMediaFetch/1.0 (one-off local development script)"
COMMONS = "https://commons.wikimedia.org/w/api.php"
WIKIPEDIA = "https://en.wikipedia.org/w/api.php"
FREE = re.compile(r"^(Public domain|PD|CC0|CC BY(-SA)? \d|CC-BY(-SA)?-\d|Attribution)", re.I)
BAD_TITLE = re.compile(r"(\bmap\b|\bplan\b|diagram|logo|stamp|coat of arms|\bflag\b|locator|chart|\bicon\b|portrait|protest|demonstrat|"
                       r"police|military|soldier|army|\bwar\b|attack|bomb|funeral|election|rally|president|minister|damage|destroy|ruins of war)", re.I)
MAX_SECONDS = 40
PAUSE = 4.0                                              # seconds between requests: Wikimedia answers 429 to faster scripts
STRIKES = [0]

# key, where to look ("wp:" = pictures of that English Wikipedia article, "cat:" = files of that Commons category),
# words a good file name contains (optional), what it is for
PHOTOS = [
    # covers for the research papers that are already in the database
    ("kl_skyline", ["wp:Petronas Towers", "wp:Kuala Lumpur"], "skyline|petronas|klcc", "research: sukuk markets"),
    ("gold_dinar", ["wp:Gold dinar", "cat:Umayyad dinars"], "dinar", "research: zakat on modern wealth"),
    ("grand_bazaar", ["wp:Grand Bazaar, Istanbul", "cat:Interior of the Grand Bazaar, Istanbul"], "bazaar|kapal", "research: tawarruq"),
    ("edirne_darussifa", ["wp:Complex of Sultan Bayezid II", "cat:Complex of Sultan Bayezid II"], "bayezid|beyaz|edirne|darüşşifa|kulliye|külliye", "research: brain death and organ donation"),
    ("divrigi", ["wp:Divriği Great Mosque and Hospital", "cat:Divriği Great Mosque"], "divri", "research: care at the end of life"),
    ("hadith_ms", ["wp:Sahih al-Bukhari", "cat:Sahih al-Bukhari"], "bukhari|sahih|manuscript", "research: isnad analysis"),
    ("caravanserai", ["wp:Sultan Han", "cat:Sultan Han (Aksaray)"], "sultan ?han", "research: combining prayers on a journey"),
    ("jerusalem_old_city", ["wp:Old City of Jerusalem", "wp:Mount of Olives"], "old city|jerusalem|panoram", "research: fada'il al-quds"),
    ("kocatepe", ["wp:Kocatepe Mosque", "cat:Exterior of Kocatepe Mosque"], "kocatepe", "research: a century of the Diyanet"),
    ("crescent_moon", ["wp:New moon", "wp:Lunar phase", "cat:Crescent Moon"], "crescent|moon|hilal", "research: hijri calendar"),
    ("riyadh", ["wp:Riyadh", "wp:King Abdullah Financial District"], "riyadh|kafd|skyline", "research: waqf in Saudi Arabia"),
    ("tripoli_libya", ["wp:Tripoli, Libya", "wp:Martyrs' Square, Tripoli"], "tripoli", "research: Libya's transition"),
    ("khartoum", ["wp:Khartoum", "cat:Khartoum"], "khartoum|nile", "research: Sudan"),
    ("gaza_city", ["wp:Great Mosque of Gaza", "wp:Gaza City"], "gaza|omari|mosque", "research: reconstruction of Gaza"),
    ("data_center", ["wp:Data center", "wp:Supercomputer"], "data ?cent|server|rack|supercomputer", "research: fatwas and algorithms"),
    # covers for new research papers
    ("abbasid_baghdad", ["wp:Abbasid Palace", "cat:Abbasid Palace (Baghdad)"], "abbasid|palace|baghdad", "research: House of Wisdom"),
    ("alhazen_optics", ["wp:Ibn al-Haytham", "wp:Camera obscura", "wp:Refraction", "wp:Prism (optics)"], "haytham|alhazen|obscura|refract|prism|light", "research: Ibn al-Haytham"),
    ("qalawun", ["wp:Qalawun complex", "cat:Qalawun complex"], "qalawun|qalaw|kalavun", "research: bimaristans"),
    ("ishak_pasha", ["wp:Ishak Pasha Palace", "cat:Ishak Pasha Palace"], "ishak|ishaq|İshak", "research: Ahmad Khani"),
    ("samarkand_paper", ["wp:Samarkand paper", "cat:Konigil paper mill", "wp:History of paper"], "paper|konigil|samarkand", "research: paper before print"),
    ("ulugh_beg_obs", ["wp:Ulugh Beg Observatory", "cat:Ulugh Beg Observatory"], "ulug|observator", "research: observatories"),
    ("demak_mosque", ["wp:Demak Great Mosque", "cat:Masjid Agung Demak"], "demak", "research: Islam in the Malay world"),
    ("kilwa_mosque", ["wp:Great Mosque of Kilwa", "wp:Kilwa Kisiwani"], "kilwa", "research: Swahili coast"),
    ("generalife", ["wp:Generalife", "cat:Patio de la Acequia"], "generalife|acequia", "research: Andalusian agriculture"),
    # covers for new questions
    ("mustansiriya", ["wp:Mustansiriya Madrasa", "cat:Mustansiriya Madrasah"], "mustansiri", "question: House of Wisdom"),
    ("astrolabe", ["wp:Astrolabe", "cat:Islamic astrolabes"], "astrolab", "question: prayer times before clocks"),
    ("kufic_folio", ["wp:Kufic", "wp:Blue Quran"], "kufic|folio|quran|qur", "question: calligraphy scripts"),
    ("sultanahmet_interior", ["wp:Blue Mosque, Istanbul", "cat:Interior of the Sultan Ahmed Mosque"], "interior|inside|dome|innen|iç", "question: visiting a mosque in Türkiye"),
    ("tangier", ["wp:Tangier", "cat:Medina of Tangier"], "tang", "question: Ibn Battuta"),
    ("chinguetti_library", ["wp:Chinguetti", "cat:Libraries in Chinguetti"], "chinguetti|library|manuscri", "question: learning classical Arabic"),
    ("cordoba_mihrab", ["wp:Mosque–Cathedral of Córdoba", "cat:Mihrab of the Mosque of Córdoba"], "mihrab", "question: qibla of old mosques"),
    ("sanaa", ["wp:Old City of Sanaa", "wp:Sanaa"], "sana", "question: the journey of coffee"),
    ("newroz_akre", ["wp:Akre, Iraq", "wp:Newroz as celebrated by Kurds", "cat:Newroz in Akre"], "newroz|nowruz|akre|aqrah", "question: Newroz"),
    ("bukhara_kalan", ["wp:Po-i-Kalyan", "wp:Kalyan Minaret"], "kalyan|kalan|kalon|bukhara|mir-i", "question: Bukhara"),
    ("menara_kudus", ["wp:Menara Kudus Mosque", "cat:Menara Kudus Mosque"], "kudus", "question: Islam in Indonesia"),
    # better pictures for covers that are on a weak photograph for now (the lists in content_2026_12b.py)
    ("un_assembly", ["wp:United Nations General Assembly Building", "wp:United Nations General Assembly"], "assembly|hall|united nations|\\bUN\\b", "research: recognising Palestine"),
    ("qubahan_madrasa", ["wp:Amedi", "cat:Qubahan Madrasa", "cat:Amedi"], "qubahan|qubehan|madrasa|amedi|amadiya", "research: hujra schools of Kurdistan"),
    ("sulaymaniyah_mosque", ["wp:Great Mosque of Sulaymaniyah", "wp:Sulaymaniyah", "cat:Great Mosque of Sulaymaniyah"], "mosque|sulaymani|slemani|silêmanî", "research: Mawlana Khalid"),
    ("coffee_cezve", ["wp:Turkish coffee", "cat:Turkish coffee"], "coffee|kahve|cezve", "research: coffee and coffeehouses"),
    ("taj_mahal", ["wp:Taj Mahal", "cat:Taj Mahal"], "taj", "question: Taj Mahal"),
    ("xian_mosque", ["wp:Great Mosque of Xi'an", "cat:Great Mosque of Xi'an"], "xi'?an|mosque", "question: Great Mosque of Xi'an"),
    ("chefchaouen_blue", ["wp:Chefchaouen", "cat:Streets in Chefchaouen"], "chefchaouen|chaouen", "question: Chefchaouen"),
    ("qarawiyyin_court", ["wp:University of al-Qarawiyyin", "cat:Al-Qarawiyyin Mosque"], "qarawiyyin|karaouine|quaraouiyine|karaouiyine", "research: al-Qarawiyyin and Zaytuna"),
    # covers for the six older questions that had none
    ("sadirvan", ["wp:Shadirvan", "cat:Şadırvans in Turkey"], "adırvan|shadirvan|sadirvan|fountain", "question: wiping over socks"),
    ("prayer_hall", ["wp:Mihrab", "wp:Prayer rug"], "mihrab|prayer|carpet|hall", "question: missed prayers"),
    ("gold_souk", ["wp:Dubai Gold Souk", "cat:Dubai Gold Souk"], "gold", "question: zakat on gold jewellery"),
    ("bitcoin", ["wp:Bitcoin", "cat:Physical bitcoins"], "bitcoin|casascius|btc", "question: cryptocurrency"),
    ("capsules", ["wp:Capsule (pharmacy)", "cat:Capsules (pharmacy)"], "capsul|gel", "question: porcine gelatin"),
    ("arabic_books", ["cat:Old books", "cat:Antiquarian books", "wp:Süleymaniye Library"], "book|librar|shelf|shelv|kütüphane", "question: Seerah reading list"),
]

# key, Commons categories to look in, words a good file name contains (optional).
# Commons files videos by place under "Videos from <place>" and "Videos of <year> from <country>"; the names below were
# read from the category list on 2026-12-29 (video_category_index() prints what exists). Two keys may share a category:
# a file chosen for one key is not offered to the next.
VIDEOS = [
    ("istanbul", ["Videos from Istanbul"], "mosque|cami|bosphorus|galata|ferry|bazaar|sultanahmet|s[uü]leymaniye|hagia"),
    ("istanbul_2", ["Videos from Istanbul"], "bosphorus|galata|ferry|bazaar|tram|street|view"),
    ("turkey", ["Videos from Turkey"], "mosque|cami|cappadocia|pamukkale|konya|bursa|edirne|mardin|trabzon|antalya"),
    ("turkey_2", ["Videos from Turkey"], "cappadocia|pamukkale|balloon|sea|lake|mountain|village"),
    ("ankara", ["Videos from Ankara"], "kocatepe|castle|kale|mosque|cami"),
    ("mostar", ["Videos from Mostar"], "bridge|most|old|mosque"),
    ("sarajevo", ["Videos from Sarajevo", "Videos from Bosnia and Herzegovina"], "ba[sš][cč]ar|sebilj|mosque|old"),
    ("bosnia", ["Videos of 2015 from Bosnia and Herzegovina", "Videos of 2024 from Bosnia and Herzegovina"], "mosque|sarajevo|mostar|bridge|travnik|po[cč]itelj|blagaj"),
    ("egypt", ["Videos from Egypt", "Videos from Cairo"], "nile|cairo|mosque|azhar|luxor|aswan|alexandria"),
    ("egypt_2", ["Videos from Egypt"], "nile|felucca|market|souk|desert|oasis|siwa"),
    ("morocco", ["Videos from Morocco", "Videos of 2026 from Morocco", "Videos of 2025 from Morocco"], "marrak|fe[sz]|chefchaouen|medina|mosque|rabat|casablanca|sahara|atlas"),
    ("morocco_2", ["Videos of 2024 from Morocco", "Videos of 2023 from Morocco"], "marrak|fe[sz]|chefchaouen|medina|mosque|rabat|sahara|atlas|souk"),
    ("saudi", ["Videos from Saudi Arabia"], "mecca|makkah|medina|madinah|kaaba|haram|riyadh|jeddah|ula"),
    ("isfahan", ["Videos from Isfahan", "Videos from Isfahan Province"], "naqsh|mosque|bridge|khaju|si-o-se|square"),
    ("shiraz", ["Videos from Shiraz"], "nasir|mosque|hafez|eram|garden"),
    ("iran", ["Videos from Iran", "Videos from Tehran"], "mosque|bazaar|garden|yazd|kashan|tabriz|mountain|damavand"),
    ("jordan", ["Videos from Jordan", "Videos from Amman", "Videos of 2025 from Jordan"], "petra|wadi rum|amman|jerash|dead sea"),
    ("indonesia", ["Videos from Indonesia"], "mosque|masjid|istiqlal|aceh|java|rice|market|batik"),
    ("indonesia_2", ["Videos of 2026 from Indonesia", "Videos from Indonesia"], "mosque|masjid|ramadan|lebaran|market|village|rice"),
    ("malaysia", ["Videos from Malaysia", "Videos of 2018 from Malaysia"], "mosque|masjid|putrajaya|kuala lumpur|melaka|penang"),
    ("pakistan", ["Videos from Pakistan", "Videos from the Hunza Valley"], "hunza|lahore|badshahi|mosque|karakoram|valley|fort|indus"),
    ("pakistan_2", ["Videos from Pakistan"], "valley|river|mountain|bazaar|truck|lake"),
    ("tunisia_algeria", ["Videos from Tunisia", "Videos from Algeria"], "kairouan|tunis|medina|mosque|sahara|algiers|casbah|constantine"),
    ("syria", ["Videos from Syria", "Videos from Aleppo"], "umayyad|mosque|citadel|souq|old"),
    ("qatar_gulf", ["Videos from Qatar", "Videos from Dubai"], "souq|waqif|museum|corniche|mosque|doha"),
    ("andalusia", ["Videos from Andalusia"], "alhambra|mezquita|c[oó]rdoba|granada|sevill|alc[aá]zar"),
    ("tanzania", ["Videos from Tanzania"], "zanzibar|stone town|dhow|kilwa|mosque"),
    ("tanzania_2", ["Videos from Tanzania"], "zanzibar|coast|ocean|market|village|kilimanjaro"),
    ("west_africa", ["Videos from Senegal", "Videos from Mali"], "mosque|touba|dakar|djenn|timbuktu|niger"),
    ("azerbaijan", ["Videos from Baku", "Videos from Azerbaijan"], "old city|icheri|maiden|mosque|baku"),
    ("uzbekistan", ["Videos of 2025 from Uzbekistan"], ""),
    ("calligraphy", ["Videos of calligraphy"], "arab|islam|khat|persian|ottoman|naskh"),
    ("mosques", ["Videos of mosques"], ""),
    ("kurdistan", ["Videos from Kurdistan Province"], ""),
    # further good files found by the lookups above, one file per key (the plan file holds the file each of them uses)
    ("istanbul_3", ["Videos from Istanbul"], "dolmabah[cç]e"),
    ("istanbul_4", ["Videos from Istanbul"], "sinan pa[sş]a"),
    ("istanbul_5", ["Videos from Istanbul"], "haydarpa[sş]a"),
    ("sarajevo_2", ["Videos from Sarajevo"], "sarajevo"),
    ("mostar_2", ["Videos from Mostar"], "carinski"),
    ("egypt_3", ["Videos from Egypt"], "homeland"),
    ("iran_2", ["Videos from Iran", "Videos from Tehran"], "tajrish"),
    ("morocco_3", ["Videos of 2024 from Morocco", "Videos of 2023 from Morocco"], "lixus"),
]

# New reels cut from ANOTHER part of a source video that is already on disk (media/<source>.src, see reels_more.json).
# key, source key, start second, seconds — parts that the first reel of that source did not use.
LOCAL_CUTS = [
    ("camlica_courtyard", "camlica", 92, 32),
    ("camlica_interior", "camlica", 358, 38),
    ("bursa_ulucami_inside", "bursa_ulucami", 47, 39),
]


# ═══════════════════════════════ lookups (metadata only) ═══════════════════════════════

class Busy(Exception):
    pass


def api(base, params):
    """One polite request. After three refusals in a row the run stops, instead of hammering a busy server."""
    url = base + "?" + urllib.parse.urlencode(dict(params, format="json"))
    time.sleep(PAUSE)
    for attempt in range(3):
        try:
            req = urllib.request.Request(url, headers={"User-Agent": UA})
            with urllib.request.urlopen(req, timeout=40) as r:
                doc = json.load(r)
            if "error" in doc:
                raise RuntimeError(doc["error"].get("code"))
            STRIKES[0] = 0
            return doc
        except urllib.error.HTTPError as e:
            wait = min(90, int(e.headers.get("Retry-After") or 20 * (attempt + 1))) if e.code == 429 else 10
            time.sleep(wait)
        except Exception:
            time.sleep(10 * (attempt + 1))
    STRIKES[0] += 1
    if STRIKES[0] >= 3:
        raise Busy()
    return {}


def clean(text):
    return re.sub(r"\s+", " ", re.sub(r"<[^>]+>", "", text or "")).strip()


def head_size(url):
    try:
        time.sleep(0.5)
        req = urllib.request.Request(url, method="HEAD", headers={"User-Agent": UA})
        with urllib.request.urlopen(req, timeout=30) as r:
            return int(r.headers.get("Content-Length") or 0)
    except Exception:
        return 0


def used_titles():
    out = set()
    for name in ("images.json", "images_more.json", "reels.json", "reels_more.json"):
        p = os.path.join(DATA, name)
        if os.path.exists(p):
            out.update(d.get("title", "") for d in json.load(open(p)))
    return out


def article_files(article):
    """File titles used in an English Wikipedia article, the lead picture first."""
    doc = api(WIKIPEDIA, dict(action="query", titles=article, redirects=1, prop="pageimages|images", piprop="name", imlimit=200))
    out = []
    for page in (doc.get("query") or {}).get("pages", {}).values():
        lead = page.get("pageimage")
        if lead:
            out.append("File:" + lead.replace("_", " "))
        out += [i["title"] for i in page.get("images", []) if i["title"] not in out]
    return out


def category_files(category, limit=60):
    doc = api(COMMONS, dict(action="query", list="categorymembers", cmtitle="Category:" + category, cmtype="file", cmlimit=limit))
    return [m["title"] for m in (doc.get("query") or {}).get("categorymembers", [])]


def video_category_index(prefix="Videos from "):
    """All Commons categories whose name starts with `prefix` and that hold files, with their file counts (cached for the day).
    Commons files videos by place under "Videos from <place>" (and "Videos of <year> from <country>")."""
    cache = os.path.join(MEDIA, "_work", "commons_%s.json" % prefix.strip().lower().replace(" ", "_"))
    if os.path.exists(cache) and time.time() - os.path.getmtime(cache) < 86400:
        return json.load(open(cache))
    out, params = {}, dict(action="query", list="allcategories", acprefix=prefix, aclimit=500, acprop="size", acmin=1)
    for _ in range(60):
        doc = api(COMMONS, params)
        for c in (doc.get("query") or {}).get("allcategories", []):
            if c.get("files"):
                out[c["*"]] = c["files"]
        cont = doc.get("continue")
        if not cont:
            break
        params = dict(params, **cont)
    os.makedirs(os.path.dirname(cache), exist_ok=True)
    json.dump(out, open(cache, "w"), ensure_ascii=False)
    return out


def ordered(titles, want):
    """Names that fit come first (the article's lead picture stays first among them); then the rest."""
    rx = re.compile(want, re.I) if want else None
    fit = [t for t in titles if rx and rx.search(t)]
    return fit + [t for t in titles if t not in fit]


def photo_candidates(sources, want, taken):
    titles = []
    for src in sources:
        kind, name = src.split(":", 1)
        found = article_files(name) if kind == "wp" else category_files(name)
        titles += [t for t in found if t not in titles]
    titles = [t for t in titles if t not in taken and re.search(r"\.jpe?g$", t, re.I) and not BAD_TITLE.search(t)]
    titles = ordered(titles, want)[:30]
    if not titles:
        return []
    doc = api(COMMONS, dict(action="query", titles="|".join(titles), prop="imageinfo", iiprop="url|size|mime|extmetadata", iiurlwidth=1600,
                            iiextmetadatafilter="LicenseShortName|Artist"))
    pages = {p["title"]: p for p in (doc.get("query") or {}).get("pages", {}).values()}
    names = {n["from"]: n["to"] for n in (doc.get("query") or {}).get("normalized", [])}
    out = []
    for t in titles:                                     # keep our order
        ii = ((pages.get(names.get(t, t)) or {}).get("imageinfo") or [{}])[0]
        em = ii.get("extmetadata", {})
        lic = clean(em.get("LicenseShortName", {}).get("value"))
        w, h = ii.get("width") or 0, ii.get("height") or 0
        if not FREE.match(lic) or ii.get("mime") != "image/jpeg" or w < 1400 or not h or not (1.1 <= w / h <= 2.6):
            continue
        out.append(dict(title=names.get(t, t), license=lic, author=clean(em.get("Artist", {}).get("value"))[:90], page=ii.get("descriptionurl"),
                        download=ii.get("thumburl") or ii.get("url"), width=w, height=h))
    return out[:6]


def video_candidates(categories, want, taken):
    titles = []
    for cat in categories:
        titles += [t for t in category_files(cat, 100) if t not in titles]
    titles = [t for t in titles if t not in taken and re.search(r"\.(webm|ogv|mp4|mpg|mov)$", t, re.I) and not BAD_TITLE.search(t)]
    titles = ordered(titles, want)[:30]
    if not titles:
        return []
    doc = api(COMMONS, dict(action="query", titles="|".join(titles), prop="videoinfo", viprop="url|size|mime|extmetadata|derivatives",
                            viextmetadatafilter="LicenseShortName|Artist"))
    pages = {p["title"]: p for p in (doc.get("query") or {}).get("pages", {}).values()}
    names = {n["from"]: n["to"] for n in (doc.get("query") or {}).get("normalized", [])}
    out = []
    for t in titles:
        v = ((pages.get(names.get(t, t)) or {}).get("videoinfo") or [{}])[0]
        em = v.get("extmetadata", {})
        lic = clean(em.get("LicenseShortName", {}).get("value"))
        dur, h = v.get("duration") or 0, v.get("height") or 0
        if not FREE.match(lic) or not (10 <= dur <= 300) or h < 360:
            continue
        # the picture is shown 720 px wide inside the 9:16 frame, so a 480p rendition is enough and keeps the download small
        ders = [d for d in v.get("derivatives", []) if (d.get("type") or "").startswith("video/webm") and d.get("height") and 360 <= d["height"] <= 480]
        ders.sort(key=lambda d: -d["height"])
        out.append(dict(title=names.get(t, t), license=lic, author=clean(em.get("Artist", {}).get("value"))[:90], page=v.get("descriptionurl"),
                        original=v.get("url"), download=(ders[0]["src"] if ders else v.get("url")), duration=dur,
                        width=v.get("width"), height=h, rendition=("%sp webm" % ders[0]["height"]) if ders else "original",
                        bytes=0 if ders else (v.get("size") or 0)))
    return out[:6]


def make_plan(refresh=(), photos=True, videos=True):
    taken = used_titles()
    plan = json.load(open(PLAN)) if os.path.exists(PLAN) else {}
    plan.setdefault("photos", {})
    plan.setdefault("videos", {})

    def claimed():
        return {c["title"] for g in ("photos", "videos") for e in plan[g].values() for c in [chosen(e)] if c}

    try:
        for key, sources, want, use in (PHOTOS if photos else []):
            entry = plan["photos"].get(key)
            if key in refresh or not entry or not entry.get("candidates"):
                entry = dict(pick=0, candidates=photo_candidates(sources, want, taken | claimed()))
            plan["photos"][key] = dict(entry, sources=sources, use=use)
            json.dump(plan, open(PLAN, "w"), ensure_ascii=False, indent=1)
            print("photo %-22s %d candidate(s)" % (key, len(entry["candidates"])), flush=True)
        for key, cats, want in (VIDEOS if videos else []):
            entry = plan["videos"].get(key)
            if key in refresh or not entry or not entry.get("candidates"):
                entry = dict(pick=0, start=0, candidates=video_candidates(cats, want, taken | claimed()))
            plan["videos"][key] = dict(entry, sources=cats)
            json.dump(plan, open(PLAN, "w"), ensure_ascii=False, indent=1)
            print("video %-22s %d candidate(s)" % (key, len(entry["candidates"])), flush=True)
    except Busy:
        print("Wikimedia is refusing requests at the moment. The plan so far is saved; run --plan again later to continue.", flush=True)
    return plan


def chosen(entry):
    c = entry.get("candidates") or []
    i = entry.get("pick", 0)
    return c[i] if isinstance(i, int) and 0 <= i < len(c) else None      # pick = -1 leaves the key out


def sizes(plan):
    """Exact size of each chosen file (a HEAD request: headers only, nothing is downloaded)."""
    for group in ("photos", "videos"):
        for entry in plan[group].values():
            c = chosen(entry)
            if c and not c.get("bytes"):
                c["bytes"] = head_size(c["download"])
                time.sleep(1.5)                               # a burst of requests is refused (429) and leaves the size empty
    json.dump(plan, open(PLAN, "w"), ensure_ascii=False, indent=1)


def show(plan):
    total = 0
    for group in ("photos", "videos"):
        rows = [(k, chosen(e)) for k, e in plan[group].items()]
        rows = [(k, c) for k, c in rows if c]
        size = sum(c.get("bytes") or 0 for _, c in rows)
        total += size
        print("\n%s: %d chosen, %.1f MB   (keys without a candidate: %s)" % (
            group, len(rows), size / 1e6, ", ".join(k for k, e in plan[group].items() if not chosen(e)) or "none"))
        for k, c in rows:
            extra = "  %3ds" % c["duration"] if group == "videos" else ""
            print("  %-22s %6.2f MB%s  %-14s %s" % (k, (c.get("bytes") or 0) / 1e6, extra, c["license"][:14], c["title"][5:90]))
    print("\ntotal: %.1f MB — source: Wikimedia Commons (upload.wikimedia.org)" % (total / 1e6))


# ═══════════════════════════════ downloads ═══════════════════════════════

def download(url, dest):
    if os.path.exists(dest) and os.path.getsize(dest) > 20_000:
        return True
    for attempt in range(4):
        try:
            req = urllib.request.Request(url, headers={"User-Agent": UA})
            with urllib.request.urlopen(req, timeout=180) as r, open(dest + ".part", "wb") as out:
                while True:
                    chunk = r.read(1 << 16)
                    if not chunk:
                        break
                    out.write(chunk)
            os.replace(dest + ".part", dest)
            return True
        except Exception as e:
            print("   retry %d: %s" % (attempt + 1, str(e)[:80]), flush=True)
            time.sleep(8 * (attempt + 1))
    return False


def stamp_ok(dest, title):
    """A file on disk belongs to the candidate that is chosen now; when the pick changed it is fetched again."""
    stamp = dest + ".title"
    if os.path.exists(dest) and (not os.path.exists(stamp) or open(stamp).read() != title):
        os.remove(dest)
    return os.path.exists(dest)


def fetch_photos(plan, only=None):
    os.makedirs(DEST, exist_ok=True)
    ready = []
    for key, entry in plan["photos"].items():
        c = chosen(entry)
        if not c:
            continue
        dest = os.path.join(DEST, "%s.jpg" % key)
        have = stamp_ok(dest, c["title"])
        if only and key not in only and not have:
            continue
        if not have:
            print("· %s  (%s)" % (key, c["license"]), flush=True)
            if not download(c["download"], dest):
                print("   !! download failed", flush=True)
                continue
            open(dest + ".title", "w").write(c["title"])
            time.sleep(PAUSE)
        ready.append(dict(title=c["title"], license=c["license"], author=c["author"], page=c["page"], download=c["download"],
                          key=key, file="%s/%s.jpg" % (SUB, key), category=entry.get("use", "")))
    json.dump(ready, open(IMAGES, "w"), ensure_ascii=False, indent=1)
    print("%d photographs ready → %s" % (len(ready), IMAGES))


def to_reel(src, dest, start, seconds=MAX_SECONDS):
    """9:16 frame: the picture in the middle, a blurred copy of it filling the rest (same recipe as seed_fetch_reels.py)."""
    vf = ("split[a][b];"
          "[a]scale=720:1280:force_original_aspect_ratio=increase,crop=720:1280,boxblur=24:6[bg];"
          "[b]scale=720:1280:force_original_aspect_ratio=decrease[fg];"
          "[bg][fg]overlay=(W-w)/2:(H-h)/2,fps=30,format=yuv420p")
    cmd = ["ffmpeg", "-y", "-loglevel", "error", "-ss", str(start), "-i", src, "-t", str(seconds),
           "-filter_complex", vf, "-c:v", "libx264", "-preset", "veryfast", "-crf", "27",
           "-c:a", "aac", "-b:a", "96k", "-ac", "2", "-movflags", "+faststart", dest]
    done = subprocess.run(cmd, capture_output=True, text=True)
    if done.returncode != 0:
        print("   ffmpeg:", done.stderr.strip()[-200:], flush=True)
    return done.returncode == 0 and os.path.exists(dest) and os.path.getsize(dest) > 20_000


def local_cuts():
    """New reels from parts of source videos that are already on disk. Nothing is downloaded."""
    os.makedirs(DEST, exist_ok=True)
    known = {d["key"]: d for d in json.load(open(os.path.join(DATA, "reels_more.json")))}
    out = []
    for key, source, start, seconds in LOCAL_CUTS:
        src = os.path.join(MEDIA, source + ".src")
        mp4 = os.path.join(DEST, key + ".mp4")
        meta = known.get(source)
        if not meta or not os.path.exists(src):
            continue
        if not os.path.exists(mp4):
            print("· %s  (%s, from %ds)" % (key, source, start), flush=True)
            if not to_reel(src, mp4, start, seconds):
                continue
        out.append(dict(meta, key=key, start=start, file="%s/%s.mp4" % (SUB, key), bytes=os.path.getsize(mp4), cut_of=source))
    return out


def fetch_videos(plan, only=None):
    os.makedirs(DEST, exist_ok=True)
    ready = []
    for key, entry in plan["videos"].items():
        c = chosen(entry)
        if not c:
            continue
        raw = os.path.join(DEST, "%s.src" % key)
        mp4 = os.path.join(DEST, "%s.mp4" % key)
        have = stamp_ok(mp4, c["title"])
        if only and key not in only and not have:
            continue
        if not have:
            print("· %s  (%s, %ds)" % (key, c["license"], c["duration"]), flush=True)
            if not download(c["download"], raw):
                print("   !! download failed", flush=True)
                continue
            start = entry.get("start", 0)
            if not to_reel(raw, mp4, start) and not to_reel(raw, mp4, 0):
                print("   !! conversion failed", flush=True)
                continue
            open(mp4 + ".title", "w").write(c["title"])
            os.remove(raw)                                    # keep only the converted clip
            time.sleep(PAUSE)
        ready.append(dict(key=key, title=c["title"], start=entry.get("start", 0), license=c["license"], author=c["author"], page=c["page"],
                          original=c["original"], download=c["download"], duration=c["duration"], width=c["width"], height=c["height"],
                          file="%s/%s.mp4" % (SUB, key), bytes=os.path.getsize(mp4)))
    return ready


def write_reels(downloaded=None):
    old = json.load(open(REELS)) if os.path.exists(REELS) else []
    local_keys = {k for k, _, _, _ in LOCAL_CUTS}
    if downloaded is None:                                    # --local only: keep what an earlier --videos run listed
        downloaded = [d for d in old if d["key"] not in local_keys and os.path.exists(os.path.join(DATA, d["file"]))]
    rows = local_cuts() + downloaded
    json.dump(rows, open(REELS, "w"), ensure_ascii=False, indent=1)
    print("%d clips ready → %s" % (len(rows), REELS))


# ═══════════════════════════════ contact sheets ═══════════════════════════════

def sheets(out_dir):
    """Contact sheets so a person can look at every file before it is seeded. A legend is printed: row → keys."""
    os.makedirs(out_dir, exist_ok=True)
    work = os.path.join(out_dir, "_cells")
    os.makedirs(work, exist_ok=True)
    cell_vf = "scale=400:300:force_original_aspect_ratio=decrease,pad=400:300:(ow-iw)/2:(oh-ih)/2:color=white"

    def sheet(items, name, seeks=(None,), cols=5):
        cells = []
        for n, d in enumerate(items):
            for s, seek in enumerate(seeks):
                dst = os.path.join(work, "%s_%03d_%d.png" % (name, n, s))
                cmd = ["ffmpeg", "-y", "-loglevel", "error"] + (["-ss", str(seek)] if seek is not None else []) + [
                    "-i", os.path.join(DATA, d["file"]), "-frames:v", "1", "-vf", cell_vf, dst]
                if subprocess.run(cmd, capture_output=True, text=True).returncode == 0 and os.path.exists(dst):
                    cells.append((dst, d["key"]))
        per = cols * 4
        for page in range(0, len(cells), per):
            part = cells[page:page + per]
            inputs = []
            for c, _ in part:
                inputs += ["-i", c]
            rows = (len(part) + cols - 1) // cols
            out = os.path.join(out_dir, "%s_%d.png" % (name, page // per + 1))
            layout = "|".join("%d_%d" % ((i % cols) * 400, (i // cols) * 300) for i in range(len(part)))
            vf = "%sxstack=inputs=%d:layout=%s:fill=white" % ("".join("[%d:v]" % i for i in range(len(part))), len(part), layout)
            if len(part) == 1:
                subprocess.run(["cp", part[0][0], out])
            else:
                subprocess.run(["ffmpeg", "-y", "-loglevel", "error"] + inputs + ["-filter_complex", vf, "-frames:v", "1", out],
                               capture_output=True, text=True)
            print("sheet → %s   (%d rows of %d)" % (out, rows, cols))
            for r in range(rows):
                print("   row %d: %s" % (r + 1, " | ".join(k for _, k in part[r * cols:(r + 1) * cols])))

    photos = json.load(open(IMAGES)) if os.path.exists(IMAGES) else []
    clips = json.load(open(REELS)) if os.path.exists(REELS) else []
    sheet([d for d in photos if os.path.exists(os.path.join(DATA, d["file"]))], "photos")
    sheet([d for d in clips if os.path.exists(os.path.join(DATA, d["file"]))], "clips", seeks=(1, 12, 24, 33), cols=4)


def credits():
    """Markdown tables of everything on disk (author, licence, page) — paste them into seed_data/MEDIA_SOURCES.md."""
    photos = json.load(open(IMAGES)) if os.path.exists(IMAGES) else []
    clips = json.load(open(REELS)) if os.path.exists(REELS) else []
    if photos:
        print("| Key | File on Wikimedia Commons | Author | Licence | Used for |\n|---|---|---|---|---|")
        for d in photos:
            print("| %s | [%s](%s) | %s | %s | %s |" % (d["key"], d["title"][5:].replace("|", "/"), d["page"], (d["author"] or "unknown").replace("|", "/"),
                                                  d["license"], d.get("category", "")))
    if clips:
        print("\n| Reel | File on Wikimedia Commons | Author | Licence | From second |\n|---|---|---|---|---|")
        for d in clips:
            print("| %s | [%s](%s) | %s | %s | %s |" % (d["key"], d["title"][5:].replace("|", "/"), d.get("page", ""), (d.get("author") or "unknown").replace("|", "/"),
                                                  d["license"], d.get("start", 0)))


def main():
    ap = argparse.ArgumentParser(description="Fetch the media for the second December 2026 seed update.")
    for f in ("local", "plan", "plan-photos", "plan-videos", "list", "photos", "videos", "sheet", "credits"):
        ap.add_argument("--" + f, action="store_true")
    ap.add_argument("--only", default="", help="comma-separated keys to (re)fetch")
    ap.add_argument("--refresh", default="", help="comma-separated keys to look up again with --plan")
    ap.add_argument("--pick", action="append", default=[], help="key=N: use candidate N of that key (-1 leaves it out)")
    ap.add_argument("--sheet-dir", default=os.path.join(MEDIA, "_work", "sheets_2026_12b"))
    a = ap.parse_args()
    a.plan = a.plan or a.plan_photos or a.plan_videos
    if not any([a.local, a.plan, a.list, a.photos, a.videos, a.sheet, a.pick, a.credits]):
        ap.print_help()
        return
    if a.local:
        write_reels()
    plan = None
    if a.plan:
        plan = make_plan(set(filter(None, a.refresh.split(","))), photos=not a.plan_videos, videos=not a.plan_photos)
        sizes(plan)
    elif any([a.list, a.photos, a.videos, a.pick]):
        if not os.path.exists(PLAN):
            sys.exit("No plan yet: run --plan first.")
        plan = json.load(open(PLAN))
    for p in a.pick:
        k, n = p.split("=")
        for group in ("photos", "videos"):
            if k in plan[group]:
                plan[group][k]["pick"] = int(n)
    if a.pick:
        sizes(plan)
    only = set(filter(None, a.only.split(",")))
    if a.photos:
        fetch_photos(plan, only)
    if a.videos:
        write_reels(fetch_videos(plan, only))
    if a.list or a.plan or a.pick:
        show(plan)
    if a.sheet:
        sheets(a.sheet_dir)
    if a.credits:
        credits()


if __name__ == "__main__":
    main()
