#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
Downloads the photographs used by seed_islamic_world.py.

Every picture comes from Wikimedia Commons and is public domain or under a
free Creative Commons licence. Author and licence are written to
seed_data/images.json and shown under the post that uses the picture.

    python3 scripts/seed_fetch_images.py

Files land in scripts/seed_data/media/ (not committed).
"""
import json
import os
import re
import sys
import time
import urllib.parse
import urllib.request

HERE = os.path.dirname(os.path.abspath(__file__))
MEDIA = os.path.join(HERE, "seed_data", "media")
MANIFEST = os.path.join(HERE, "seed_data", "images.json")
UA = "NibrasSeedFetch/1.0 (one-off local development script)"

# picture key -> Commons categories to look in, first match wins
WANTED = {
    "fidan": ["Hakan Fidan in 2025", "Hakan Fidan in 2024"],
    "erdogan": ["Recep Tayyip Erdoğan in 2025", "Recep Tayyip Erdoğan in 2024", "Recep Tayyip Erdoğan"],
    "bosphorus_img": ["Views of the Bosphorus", "Bosphorus"],
    "umayyad": ["Courtyard of the Umayyad Mosque", "Umayyad Mosque"],
    "bayraktar": ["Bayraktar TB2"],
    "hagia_sophia_img": ["Exterior of Hagia Sophia", "Hagia Sophia"],
    "ankara": ["Anıtkabir", "Ankara"],
    "dome_of_rock": ["Dome of the Rock by User:Godot13", "Dome of the Rock from the Ramparts Walk", "Dome of the Rock"],
    "olive": ["Olive harvest in Palestine", "Olive harvest", "Olive groves"],
    "kaaba": ["Kaaba in 2007", "Kaaba"],
    "nabawi": ["Umbrellas of Al-Masjid an-Nabawi", "Al-Masjid an-Nabawi"],
    "indus_img": ["Indus River in Pakistan", "Indus River"],
    "faisal_mosque": ["Faisal Mosque"],
    "badshahi": ["Badshahi Mosque"],
    "hunza_img": ["Hunza Valley"],
    "al_azhar": ["Al-Azhar Mosque"],
    "kairouan": ["Great Mosque of Kairouan"],
    "timbuktu": ["Timbuktu Manuscripts", "Manuscripts of Timbuktu", "Timbuktu"],
    "samarkand": ["Registan"],
    "djenne": ["Great Mosque of Djenné"],
}
# The file title must match (and must not match) these, so a category's odd
# members — details, old engravings, neighbouring buildings — are passed over.
MUST = {
    "fidan": r"fidan", "erdogan": r"erdo[gğ]an", "kaaba": r"ka.?ba",
    "badshahi": r"badshahi",
    "kairouan": r"cour|court|minaret|vue|view|façade|facade|panoram|mosqu",
}
SKIP = {
    "kaaba": r"khalili|collection|door|kiswa|textile|icon",
    "kairouan": r"detail|chapiteau|capital",
    "dome_of_rock": r"detail|tile|interior|panel|v5-369",
    "badshahi": r"alamgiri|fort|samadhi",
}
FREE = re.compile(r"^(cc0|public domain|pd\b|cc by(-sa)? \d|cc by-sa|attribution)", re.I)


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


def candidates(category, key=None):
    doc = api({"action": "query", "format": "json", "generator": "categorymembers",
               "gcmtitle": "Category:" + category, "gcmtype": "file", "gcmlimit": 60,
               "prop": "imageinfo", "iiprop": "url|size|mime|extmetadata", "iiurlwidth": 1280,
               "iiextmetadatafilter": "LicenseShortName|Artist"})
    found = []
    for page in (doc.get("query") or {}).get("pages", {}).values():
        info = (page.get("imageinfo") or [{}])[0]
        if info.get("mime") != "image/jpeg":
            continue
        name = page["title"]
        if key in MUST and not re.search(MUST[key], name, re.I):
            continue
        if key in SKIP and re.search(SKIP[key], name, re.I):
            continue
        w, h = info.get("width") or 0, info.get("height") or 0
        if w < 1200 or h < 700 or w < h * 1.15 or w > h * 2.2:        # landscape photographs only
            continue
        em = info.get("extmetadata", {})
        lic = clean(em.get("LicenseShortName", {}).get("value"))
        if not FREE.match(lic) or "NC" in lic.upper() or "ND" in lic.upper():
            continue
        found.append(dict(title=page["title"], license=lic, author=clean(em.get("Artist", {}).get("value"))[:90],
                          page=info.get("descriptionurl"), download=info.get("thumburl") or info.get("url"),
                          pixels=w * h))
    found.sort(key=lambda c: -c["pixels"])
    return found


def download(url, dest):
    for attempt in range(5):
        try:
            req = urllib.request.Request(url, headers={"User-Agent": UA})
            with urllib.request.urlopen(req, timeout=120) as r:
                data = r.read()
            if len(data) > 20_000:
                open(dest, "wb").write(data)
                return True
        except Exception as e:
            print("   retry %d: %s" % (attempt + 1, str(e)[:80]))
            time.sleep(8 * (attempt + 1))
    return False


def main():
    os.makedirs(MEDIA, exist_ok=True)
    done = {}
    if os.path.exists(MANIFEST):
        done = {i["key"]: i for i in json.load(open(MANIFEST))}
    pick = int(os.environ.get("SEED_IMAGE_PICK", "0"))       # 0 = largest, 1 = second largest, …
    only = set(sys.argv[1:])
    for key, categories in WANTED.items():
        if only and key not in only:
            continue
        if not only and key in done and os.path.exists(os.path.join(HERE, "seed_data", done[key]["file"])):
            continue
        for category in categories:
            found = candidates(category, key)
            time.sleep(1.5)
            if len(found) > pick:
                item = found[pick]
                dest = os.path.join(MEDIA, "img_%s.jpg" % key)
                if download(item["download"], dest):
                    item.update(key=key, file="media/img_%s.jpg" % key, category=category)
                    item.pop("pixels", None)
                    done[key] = item
                    print("· %-18s %-14s %s" % (key, item["license"][:14], item["title"][:60]))
                    break
        else:
            print("  ?? nothing suitable for", key)
        time.sleep(2)
    json.dump(list(done.values()), open(MANIFEST, "w"), ensure_ascii=False, indent=2)
    print("%d of %d pictures ready → %s" % (len(done), len(WANTED), MANIFEST))


if __name__ == "__main__":
    sys.exit(main())
