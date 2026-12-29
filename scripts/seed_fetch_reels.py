#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
Downloads the reel videos used by seed_islamic_world.py and converts them to
phone-friendly MP4 (720x1280, H.264/AAC, at most 40 seconds).

Every clip comes from Wikimedia Commons and is public domain or under a free
Creative Commons licence (CC0, CC BY, CC BY-SA). The author and licence of each
clip are written to seed_data/reels.json and are shown in the reel's caption,
which is what those licences ask for.

    python3 scripts/seed_fetch_reels.py

Needs ffmpeg. Files land in scripts/seed_data/media/ (not committed).
"""
import json
import os
import re
import subprocess
import sys
import time
import urllib.parse
import urllib.request

HERE = os.path.dirname(os.path.abspath(__file__))
MEDIA = os.path.join(HERE, "seed_data", "media")
MANIFEST = os.path.join(HERE, "seed_data", "reels.json")
UA = "NibrasSeedFetch/1.0 (one-off local development script)"

# (key, Commons file title, start second)
CLIPS = [
    ("adhan_istanbul",      "File:Adhan in Istanbul.webm", 0),
    ("hagia_sophia",        "File:Aya Sofya, May 2016.webm", 0),
    ("bosphorus",           "File:Bosphorus Timelapse.webm", 5),
    ("ortakoy_mosque",      "File:İstanbul - Ortaköy & Büyük Mecidiye Camii - Şubat 2013.ogv", 0),
    ("yeni_cami",           "File:İstanbul - Valide-i Cedid (Yeni) Camii video - Şub 2013.webm", 0),
    ("baglama",             "File:Turkish street Music with baglama.webm", 0),
    ("turkish_tea",         "File:Turkish tea 2015.webm", 0),
    ("historic_peninsula",  "File:View of the Historic Peninsula from Karaköy Pier 20250527.webm", 0),
    ("kl_summit",           "File:Kuala Lumpur Summit 2019 HD.webm", 0),
    ("g20_welcome",         "File:2026 G20 Summit Welcome Ceremony.webm", 0),
    ("erdogan_white_house", "File:President Trump Participates in a 2 2 Meeting with the President of Turkey.webm", 20),
    ("madrid_two_state",    "File:Madrid meeting focusing on the implementation of the Two State solution.webm", 0),
    ("tebboune_tunisia",    "File:الرئيس تبون يستقبل رئيسة الحكومة التونسية.webm", 0),
    ("riyadh_arrival",      "File:President Trump arrives in Riyadh, Saudi Arabia, and is greeted by Crown Prince Mohammed bin Salman.webm", 0),
    ("islamabad_meeting",   "File:Historic Islamabad Meeting, New Policies for Minority Representation.webm", 0),
    ("kaaba_night",         "File:Kaaba at Night (video) - Sep 28, 2016.webm", 0),
    ("makkah_ramadan",      "File:Makkah Al-Mukarramah -Kaaba- Ramadan 2016.webm", 8),
    ("makkah_adhan",        "File:Time of Adhan, Great Mosque of Mecca - Jan 6, 2018 .webm", 10),
    ("hajj",                "File:Hajj.ogv", 0),
    ("azhar_kitten",        "File:Muslim playing with kitten and praying beads in Al Azhar mosque in Cairo.webm", 0),
    ("ramadan_egypt",       "File:رمضان أهلاً.webm", 0),
    ("fattah_aleem",        "File:مسجد الفتاح العليم.webm", 10),
    ("cairo_wakes",         "File:Cairo Wakes Up.webm", 6),
    ("damascus_gate",       "File:Damascus Gate VIDEO.ogv", 14),
    ("mount_of_olives",     "File:Mount of Olives in Jerusalem 5.webm", 0),
    ("masafer_yatta",       "File:10 02 2025 Khallet Athaba 2.webm", 0),
    ("wagah",               "File:Wagah Border Ceremony from Pakistani Side.webm", 60),
    ("indus",               "File:River Indus at Kotri Barrage Jamshoro.webm", 5),
    ("fantasia_algeria",    "File:Fantazia Algerie (10).webm", 0),
    ("sousse",              "File:El Kobba Museum (exterior), Sousse 2025.webm", 0),
]
MAX_SECONDS = 40


def api(params):
    url = "https://commons.wikimedia.org/w/api.php?" + urllib.parse.urlencode(params)
    for attempt in range(6):
        try:
            req = urllib.request.Request(url, headers={"User-Agent": UA})
            with urllib.request.urlopen(req, timeout=40) as r:
                doc = json.load(r)
                if "error" in doc:
                    raise RuntimeError(doc["error"].get("code"))
                return doc
        except Exception:
            time.sleep(5 * (attempt + 1))
    return {}


def clean(html):
    return re.sub(r"\s+", " ", re.sub(r"<[^>]+>", "", html or "")).strip()


def resolve(prefix_titles):
    """title or title-prefix -> file info (url, small transcode, licence, author)"""
    found = {}
    for key, title, start in CLIPS:
        doc = api({"action": "query", "format": "json", "generator": "allpages", "gapnamespace": 6,
                   "gapprefix": title[len("File:"):][:60], "gaplimit": 5,
                   "prop": "videoinfo", "viprop": "url|size|mime|extmetadata|derivatives",
                   "viextmetadatafilter": "LicenseShortName|Artist"})
        pages = list((doc.get("query") or {}).get("pages", {}).values())
        if not pages:
            print("  ?? not found:", title)
            continue
        page = sorted(pages, key=lambda p: len(p["title"]))[0]
        v = (page.get("videoinfo") or [{}])[0]
        em = v.get("extmetadata", {})
        ders = [d for d in v.get("derivatives", [])
                if (d.get("type") or "").startswith("video/webm") and d.get("height") and d["height"] <= 720]
        ders.sort(key=lambda d: -d["height"])
        found[key] = dict(key=key, title=page["title"], start=start,
                          license=clean(em.get("LicenseShortName", {}).get("value")),
                          author=clean(em.get("Artist", {}).get("value"))[:90],
                          page=v.get("descriptionurl"), original=v.get("url"),
                          download=(ders[0]["src"] if ders else v.get("url")),
                          duration=v.get("duration"), width=v.get("width"), height=v.get("height"))
        time.sleep(1.5)
    return found


def download(url, dest):
    if os.path.exists(dest) and os.path.getsize(dest) > 50_000:
        return True
    for attempt in range(5):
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
            print("   retry %d: %s" % (attempt + 1, str(e)[:80]))
            time.sleep(8 * (attempt + 1))
    return False


def to_reel(src, dest, start):
    """9:16 frame: the picture in the middle, a blurred copy of it filling the rest."""
    vf = ("split[a][b];"
          "[a]scale=720:1280:force_original_aspect_ratio=increase,crop=720:1280,boxblur=24:6[bg];"
          "[b]scale=720:1280:force_original_aspect_ratio=decrease[fg];"
          "[bg][fg]overlay=(W-w)/2:(H-h)/2,fps=30,format=yuv420p")
    cmd = ["ffmpeg", "-y", "-loglevel", "error", "-ss", str(start), "-i", src, "-t", str(MAX_SECONDS),
           "-filter_complex", vf, "-c:v", "libx264", "-preset", "veryfast", "-crf", "27",
           "-c:a", "aac", "-b:a", "96k", "-ac", "2", "-movflags", "+faststart", dest]
    done = subprocess.run(cmd, capture_output=True, text=True)
    if done.returncode != 0:
        print("   ffmpeg:", done.stderr.strip()[-200:])
    return done.returncode == 0 and os.path.exists(dest) and os.path.getsize(dest) > 20_000


def main():
    os.makedirs(MEDIA, exist_ok=True)
    info = resolve(CLIPS)
    ready = []
    for key, title, start in CLIPS:
        item = info.get(key)
        if not item:
            continue
        raw = os.path.join(MEDIA, key + ".src")
        mp4 = os.path.join(MEDIA, key + ".mp4")
        if not (os.path.exists(mp4) and os.path.getsize(mp4) > 20_000):
            print("· %s  (%s, %s)" % (key, item["license"], item["author"][:40]))
            if not download(item["download"], raw):
                print("   !! download failed")
                continue
            if not to_reel(raw, mp4, start) and not to_reel(raw, mp4, 0):
                print("   !! conversion failed")
                continue
            time.sleep(2)
        item["file"] = "media/%s.mp4" % key
        item["bytes"] = os.path.getsize(mp4)
        ready.append(item)
    json.dump(ready, open(MANIFEST, "w"), ensure_ascii=False, indent=2)
    print("%d of %d clips ready → %s" % (len(ready), len(CLIPS), MANIFEST))


if __name__ == "__main__":
    sys.exit(main())
