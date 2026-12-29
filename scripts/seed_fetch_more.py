#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
More photographs and reels for the multilingual seed (seed_multilingual.py).

Same rules as seed_fetch_images.py / seed_fetch_reels.py — every file comes from
Wikimedia Commons under a free licence (public domain, CC0, CC BY, CC BY-SA), and
author and licence are written to a manifest and shown under the post:

    python3 scripts/seed_fetch_more.py images     # -> seed_data/images_more.json
    python3 scripts/seed_fetch_more.py reels      # -> seed_data/reels_more.json  (needs ffmpeg)
    python3 scripts/seed_fetch_more.py fixes      # re-pick the pictures listed in DIRECT / SEARCH only
    python3 scripts/seed_fetch_more.py            # both

Files land in scripts/seed_data/media/ (not committed). Safe to re-run: what is
already downloaded is skipped.
"""
import os
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)

import seed_fetch_images as images      # noqa: E402
import seed_fetch_reels as reels        # noqa: E402

DATA = os.path.join(HERE, "seed_data")

# picture key -> Commons categories to look in, first match wins
IMAGES = {
    "suleymaniye": ["Süleymaniye Mosque", "Süleymaniye Mosque exterior"],
    "blue_mosque": ["Sultan Ahmed Mosque", "Blue Mosque, Istanbul"],
    "selimiye": ["Selimiye Mosque, Edirne", "Selimiye Mosque"],
    "mevlana": ["Mevlana Museum", "Mevlana Museum in Konya"],
    "erbil_citadel": ["Erbil Citadel", "Citadel of Erbil"],
    "amedi": ["Amedi", "Amadiya", "Duhok Governorate"],
    "sulaymaniyah": ["Sulaymaniyah", "Sulaymaniyah Governorate"],
    "hasankeyf": ["Hasankeyf"],
    "lotfollah": ["Sheikh Lotfollah Mosque"],
    "nasir_almulk": ["Nasir al-Mulk Mosque"],
    "naqsh_jahan": ["Naqsh-e Jahan Square", "Shah Mosque (Isfahan)"],
    "istiqlal": ["Istiqlal Mosque, Jakarta"],
    "hassan2": ["Hassan II Mosque", "Hassan II Mosque, Casablanca"],
    "koutoubia": ["Koutoubia Mosque", "Koutoubia"],
    "chefchaouen": ["Chefchaouen"],
    "gazi_husrev": ["Gazi Husrev-beg's Mosque", "Gazi Husrev-beg Mosque"],
    "stari_most": ["Stari Most", "Old Bridge, Mostar"],
    "wazir_khan": ["Wazir Khan Mosque"],
    "sheikh_zayed": ["Sheikh Zayed Grand Mosque", "Sheikh Zayed Mosque"],
    "xian": ["Great Mosque of Xi'an"],
    "calligraphy": ["Arabic calligraphy in mosques", "Islamic calligraphy", "Arabic calligraphy"],
    "quran_ms": ["Quran manuscripts", "Blue Qur'an", "Quranic manuscripts"],
    "ebru": ["Ebru", "Ebru (Turkish marbling)"],
    "turkish_tea_img": ["Tea in Turkey", "Turkish tea"],
    "turkish_coffee": ["Turkish coffee"],
    "baklava": ["Baklava"],
    "dates": ["Dates (fruit)", "Date palm fruit", "Medjool dates"],
    "newroz": ["Newroz in Kurdistan", "Newroz", "Nowruz in Kurdistan"],
    "kurdish_dress": ["Kurdish clothing", "Kurdish culture"],
    "iftar": ["Iftar", "Iftar meals"],
    "ramadan_lanterns": ["Ramadan lanterns", "Fanous"],
    "alhambra": ["Alhambra", "Court of the Lions"],
    "taj": ["Taj Mahal"],
    "djenne_market": ["Great Mosque of Djenné"],
}
images.MUST.update({"xian": r"xi.?an|xian", "stari_most": r"most|bridge", "hassan2": r"hassan"})
images.SKIP.update({
    "suleymaniye": r"detail|interior|plan|map",
    "blue_mosque": r"detail|interior|plan|map|tile",
    "selimiye": r"detail|interior|plan|map",
    "mevlana": r"detail|interior|plan|map",
    "calligraphy": r"detail|logo|stamp",
})


# Pictures the category search did not find, or found badly. DIRECT names a Commons file;
# SEARCH runs a plain Commons search. Either one replaces the category pick for that key.
DIRECT = {
    "erbil_citadel": "File:Old houses around the Citadel of Erbil.jpg",
    "amedi": "File:Views around Sirsing (near Amedi, in Duhok Governorate) 01.jpg",
}
SEARCH = {
    "blue_mosque": ["Sultan Ahmed Mosque Istanbul", "Blue Mosque Istanbul"],
    "nasir_almulk": ["Nasir ol Molk Mosque Shiraz", "Nasir al-Mulk Mosque Shiraz"],
    "istiqlal": ["Istiqlal Mosque Jakarta", "Masjid Istiqlal Jakarta"],
    "turkish_tea_img": ["Turkish tea glass", "Turkish tea in tulip glass"],
    "qarawiyyin": ["University of al-Qarawiyyin Fez", "Al Quaraouiyine Fes"],
    "hassan2": ["Hassan II Mosque Casablanca minaret", "Hassan II Mosque Casablanca"],
    "dates": ["Medjool dates bowl", "Dates fruit"],
}

# (key, Commons file title, start second)
CLIPS = [
    ("kurdish_dhikr",     "File:Kurdish Dervishes practice sufism (Dhikr).ogv", 0),
    ("kurdish_folk",      "File:World Culture Festival 2011 - Kurdish Folk Dance from Iraq.webm", 0),
    ("whirling_dervishes", "File:Istanbul Whirling Dervishes.webm", 55),   # the clip opens with a title card and a bazaar
    ("isfahan_adhan",     "File:Tour guide recite Adhan in the Shah mosque in Isfahan, Iran.webm", 0),
    ("isfahan_bread",     "File:BREAD • Baked Fresh Daily • Isfahan • IRAN.webm", 0),
    ("camlica",           "File:Grand Mosque Camlica - Büyük Çamlıca Camii", 0),
    ("bursa_ulucami",     "File:Bursa Ulucamii (Grand Mosque) Timelapse.webm", 0),
    ("al_faruq",          "File:Masjid Agung Al Faruq Sangatta.webm", 0),
    ("algiers_mosque",    "File:Grande mosquée d'Alger - avancement des travaux - 18 janvier 2018.webm", 0),
    ("stari_most_reel",   "File:Stari Most, Mostar 103652.webm", 0),
    ("mostar_coffee",     "File:Bosnian coffee with rahat lokum, Kujundziluk and Old Bridge in Mostar", 0),
    ("kolkata_iftar",     "File:A video clips of Iftar special ambience at Zakaria street Kolkata.webm", 0),
]


def _info(title=None, query=None):
    """Commons file info for one title, or for the results of a search."""
    params = {"action": "query", "format": "json", "prop": "imageinfo", "iiprop": "url|size|mime|extmetadata",
              "iiurlwidth": 1280, "iiextmetadatafilter": "LicenseShortName|Artist"}
    if title:
        params["titles"] = title
    else:
        params.update({"generator": "search", "gsrnamespace": 6, "gsrlimit": 20, "gsrsearch": query})
    doc = images.api(params)
    found = []
    for page in (doc.get("query") or {}).get("pages", {}).values():
        info = (page.get("imageinfo") or [{}])[0]
        if info.get("mime") != "image/jpeg":
            continue
        w, h = info.get("width") or 0, info.get("height") or 0
        if w < 1200 or h < 700 or w < h * 1.1 or w > h * 2.2:
            continue
        em = info.get("extmetadata", {})
        lic = images.clean(em.get("LicenseShortName", {}).get("value"))
        if not images.FREE.match(lic) or "NC" in lic.upper() or "ND" in lic.upper():
            continue
        found.append(dict(title=page["title"], license=lic, author=images.clean(em.get("Artist", {}).get("value"))[:90],
                          page=info.get("descriptionurl"), download=info.get("thumburl") or info.get("url"),
                          pixels=w * h))
    found.sort(key=lambda c: -c["pixels"])
    return found


def run_fixes():
    import json
    import time
    manifest = os.path.join(DATA, "images_more.json")
    done = {i["key"]: i for i in json.load(open(manifest))} if os.path.exists(manifest) else {}
    for key in list(DIRECT) + list(SEARCH):
        dest = os.path.join(images.MEDIA, "img_%s.jpg" % key)
        if key in done and done[key].get("fixed") and os.path.exists(dest):
            continue
        candidates = _info(title=DIRECT[key]) if key in DIRECT else []
        for q in SEARCH.get(key, []):
            if candidates:
                break
            candidates = _info(query=q)
            time.sleep(1.5)
        if not candidates:
            print("  ?? still nothing for", key)
            continue
        item = candidates[0]
        if images.download(item["download"], dest):
            item.pop("pixels", None)
            item.update(key=key, file="media/img_%s.jpg" % key, fixed=True)
            done[key] = item
            print("· %-16s %-12s %s" % (key, item["license"][:12], item["title"][:60]), flush=True)
        time.sleep(2)
    json.dump(list(done.values()), open(manifest, "w"), ensure_ascii=False, indent=2)


def run_images():
    images.WANTED = IMAGES
    images.MANIFEST = os.path.join(DATA, "images_more.json")
    images.main()
    run_fixes()


def run_reels():
    reels.CLIPS = CLIPS
    reels.MANIFEST = os.path.join(DATA, "reels_more.json")
    reels.main()


if __name__ == "__main__":
    what = sys.argv[1] if len(sys.argv) > 1 else "all"
    sys.argv = sys.argv[:1]            # the wrapped mains read argv as a key filter
    if what == "fixes":
        images.MANIFEST = os.path.join(DATA, "images_more.json")
        run_fixes()
    if what in ("images", "all"):
        run_images()
    if what in ("reels", "all"):
        run_reels()
