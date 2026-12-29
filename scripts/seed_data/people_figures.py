# -*- coding: utf-8 -*-
"""
Public-figure and historical-figure DEMO accounts for scripts/seed_update_2026_12.py.

READ THIS FIRST
  * Every account here is an UNOFFICIAL DEMO account. It is never operated by the person it is named after.
    The bio starts with the disclaimer (DISCLAIMER below, in the account's language too), the username starts
    with `demo_`, the role is USER (no badge, no verification) and nobody follows these accounts by default.
  * Posts contain only documented facts — official roles, dated public events, institutions — written in neutral
    third person, each with a source line. There are no quotations, no private statements, no opinions and no
    first-person speech. Nothing is invented.
  * Offices were checked on 2026-12-22 (see OFFICE_CHECKS and docs/SEED_DATA.md). Anyone who could not be
    verified was left out (see DROPPED).
  * `python3 scripts/seed_update_2026_12.py --remove-public-figures` removes every account in this file.

Post format: (key, text, source_name, source_url). The script appends the source line and the #DemoAccount tag.
"""

DISCLAIMER = {
    "en": "Unofficial demo account — not operated by the person it is named after.",
    "tr": "Resmî olmayan demo hesap — adını taşıdığı kişi tarafından yönetilmemektedir.",
    "ar": "حساب تجريبي غير رسمي — لا يديره الشخص الذي يحمل الحساب اسمه.",
    "ckb": "هەژمارێکی تاقیکردنەوەی نافەرمییە — لەلایەن ئەو کەسەوە بەڕێوە نابرێت کە ناوی لەسەرە.",
    "kmr": "Hesabekî demo yê nerîsmî — ji aliyê kesê navê wî li ser e ve nayê rêvebirin.",
    "id": "Akun demo tidak resmi — tidak dikelola oleh orang yang namanya tercantum.",
    "ms": "Akaun demo tidak rasmi — tidak diuruskan oleh individu yang dinamakan.",
    "ur": "غیر سرکاری ڈیمو اکاؤنٹ — اس شخص کی طرف سے نہیں چلایا جاتا جس کے نام پر ہے۔",
    "az": "Qeyri-rəsmi demo hesab — adı çəkilən şəxs tərəfindən idarə olunmur.",
}

# When each office was checked (WebSearch, 2026-12-22) and what the check rests on.
OFFICE_CHECKS = {
    "demo_erdogan": "President of Türkiye — Hürriyet Daily News / Türkiye Today / Daily Sabah, Dec 2026",
    "demo_fidan": "Minister of Foreign Affairs of Türkiye — Daily Sabah 2026 (Gaza Board of Peace coverage)",
    "demo_prabowo": "President of Indonesia — setkab.go.id, G20 Miami, 13–15 Dec 2026",
    "demo_anwar": "Prime Minister of Malaysia — Malay Mail, cabinet reshuffle of 16 Dec 2025; heads-of-government list Dec 2026",
    "demo_zardari": "President of Pakistan (second term since March 2024) — heads-of-state list Dec 2026",
    "demo_shehbaz": "Prime Minister of Pakistan (since March 2024) — heads-of-government list Dec 2026",
    "demo_sisi": "President of Egypt — heads-of-state list Dec 2026; Dar al-Ifta / Al-Azhar coverage 2026",
    "demo_aliyev": "President of Azerbaijan — president.az / AZERTAC OTS coverage 2026",
    "demo_abbas": "President of the State of Palestine — heads-of-state list Dec 2026",
    "demo_salman": "King of Saudi Arabia, Custodian of the Two Holy Mosques — Saudi Gazette, June 2026",
}
DROPPED = {
    "Iran (leader / president)": "Leadership details in the search results were contradictory and tied to an active conflict; not safe to summarise.",
    "Qatar (Emir)": "Only a single undated list entry — not verified against a 2026 source.",
    "Mohammed bin Salman": "No dated December 2026 source found; King Salman's account covers Saudi Arabia.",
    "Ibn Battuta, Salahuddin": "No free-licence image and no extra value over the six historical pages kept.",
}

SOURCE_WIKI = "Wikipedia (reference article)"

# key, username, fname, lname, kind, lang, title, location, intro, topics, banner_key
FIGURES = [
    dict(key="erdogan", username="demo_erdogan", fname="Recep Tayyip", lname="Erdoğan", kind="living", lang="tr",
         title="President of the Republic of Türkiye", institution="Presidency of the Republic of Türkiye", location="Ankara, Türkiye",
         intro="Demo profile of the President of Türkiye. Facts and sourced news only.",
         topics=["Muslim World Affairs", "Islamic History"], banner="ankara",
         photo=dict(file="media/img_erdogan.jpg", crop=(300, 300, 150, 650), credit_key="erdogan"),
         posts=[
             ("erdogan-role",
              "PROFILE · Recep Tayyip Erdoğan has been President of Türkiye since 28 August 2014 and was re-elected in the second round on 28 May 2023. "
              "He was Prime Minister from March 2003 to August 2014 and Mayor of Istanbul from 1994 to 1998.",
              SOURCE_WIKI, "https://en.wikipedia.org/wiki/Recep_Tayyip_Erdo%C4%9Fan"),
             ("erdogan-constitution",
              "IN THE NEWS · Türkiye Today reports that Erdoğan renewed his call for a new civilian constitution, arguing that the two most recent constitutions "
              "(1961 and 1982) followed military interventions.",
              "Türkiye Today", "https://turkiyetoday.com/nation/turkiye-needs-new-constitution-to-break-free-from-military-rule-legacy-erdogan-3235002"),
             ("erdogan-prabowo",
              "IN THE NEWS · On the sidelines of the G20 summit in Miami (14–15 December 2026), Erdoğan held a bilateral meeting with Indonesian President "
              "Prabowo Subianto, according to Indonesian government coverage of the summit.",
              "setkab.go.id (Indonesian Cabinet Secretariat)",
              "https://setkab.go.id/en/president-prabowo-subianto-shares-warm-moment-with-world-leaders-on-sidelines-of-miami-g20-summit/"),
         ]),
    dict(key="fidan", username="demo_fidan", fname="Hakan", lname="Fidan", kind="living", lang="tr",
         title="Minister of Foreign Affairs of Türkiye", institution="Ministry of Foreign Affairs, Türkiye", location="Ankara, Türkiye",
         intro="Demo profile of Türkiye's foreign minister. Facts and sourced news only.",
         topics=["Muslim World Affairs"], banner="bosphorus_img",
         photo=None,   # the only free photo found is a wide group shot where the face is too small for an avatar → monogram
         posts=[
             ("fidan-role",
              "PROFILE · Hakan Fidan has been Türkiye's Minister of Foreign Affairs since June 2023. Before that he headed the National Intelligence "
              "Organisation (MİT) from 2010.",
              SOURCE_WIKI, "https://en.wikipedia.org/wiki/Hakan_Fidan"),
             ("fidan-boardofpeace",
              "IN THE NEWS · Daily Sabah reported Foreign Minister Fidan describing the Gaza Board of Peace as a historic opportunity for lasting peace. "
              "Türkiye is one of the guarantors of the Gaza ceasefire.",
              "Daily Sabah", "https://www.dailysabah.com/politics/diplomacy/turkish-fm-gaza-peace-board-historic-chance-for-lasting-peace"),
         ]),
    dict(key="prabowo", username="demo_prabowo", fname="Prabowo", lname="Subianto", kind="living", lang="id",
         title="President of Indonesia", institution="Presidency of the Republic of Indonesia", location="Jakarta, Indonesia",
         intro="Demo profile of Indonesia's president. Facts and sourced news only.",
         topics=["Muslim World Affairs"], banner="istiqlal",
         photo=dict(commons="File:Prabowo Subianto 2024 official portrait.jpg", crop="top"),
         posts=[
             ("prabowo-role",
              "PROFILE · Prabowo Subianto became the eighth President of Indonesia on 20 October 2024. He served as Minister of Defence from 2019 to 2024. "
              "Indonesia is the world's most populous Muslim-majority country.",
              SOURCE_WIKI, "https://en.wikipedia.org/wiki/Prabowo_Subianto"),
             ("prabowo-g20",
              "IN THE NEWS · At the G20 summit in Miami (14–15 December 2026) Prabowo attended the signing of seven Indonesia–US memoranda of understanding "
              "worth about US$3.4 billion, and said he hoped for a breakthrough in Gaza and a route towards a two-state solution, Indonesian outlets reported.",
              "Indonesia Business Post", "https://indonesiabusinesspost.com/8063/business-and-investment/indonesia-and-us-sign-us-3-4-billion-in-mous-during-prabowo-s-miami-visit"),
         ]),
    dict(key="anwar", username="demo_anwar", fname="Anwar", lname="Ibrahim", kind="living", lang="ms",
         title="Prime Minister of Malaysia", institution="Prime Minister's Office, Malaysia", location="Putrajaya, Malaysia",
         intro="Demo profile of Malaysia's prime minister. Facts and sourced news only.",
         topics=["Muslim World Affairs", "Islamic Finance"], banner="sheikh_zayed",
         photo=dict(commons="File:Anwar Ibrahim (2024-05-23).jpg", crop="top"),
         posts=[
             ("anwar-role",
              "PROFILE · Anwar Ibrahim has been Prime Minister of Malaysia, the country's tenth, since 24 November 2022. He was Deputy Prime Minister from 1993 to 1998. "
              "Malaysia is a member of the D-8 group of Muslim-majority economies.",
              SOURCE_WIKI, "https://en.wikipedia.org/wiki/Anwar_Ibrahim"),
             ("anwar-reshuffle",
              "IN THE NEWS · On 16 December 2025 Anwar announced a cabinet reshuffle that, among other changes, saw Johari Abdul Ghani take over the "
              "Ministry of Investment, Trade and Industry (MITI), Malay Mail reported.",
              "Malay Mail", "https://www.malaymail.com/news/malaysia/2025/12/16/anwar-announces-cabinet-reshuffle-jo-ghani-takes-over-at-miti/202136"),
         ]),
    dict(key="zardari", username="demo_zardari", fname="Asif Ali", lname="Zardari", kind="living", lang="ur",
         title="President of Pakistan", institution="Aiwan-e-Sadr, Pakistan", location="Islamabad, Pakistan",
         intro="Demo profile of Pakistan's president. Facts only.",
         topics=["Muslim World Affairs"], banner="faisal_mosque",
         photo=dict(commons="File:Asif Ali Zardari - 2024 (cropped 2).jpg", crop="top"),
         posts=[
             ("zardari-role",
              "PROFILE · Asif Ali Zardari is President of Pakistan. He first held the office from 2008 to 2013 and was elected again by the electoral college "
              "on 9 March 2024, taking office on 10 March 2024.",
              SOURCE_WIKI, "https://en.wikipedia.org/wiki/Asif_Ali_Zardari"),
         ]),
    dict(key="shehbaz", username="demo_shehbaz", fname="Shehbaz", lname="Sharif", kind="living", lang="ur",
         title="Prime Minister of Pakistan", institution="Prime Minister's Office, Pakistan", location="Islamabad, Pakistan",
         intro="Demo profile of Pakistan's prime minister. Facts only.",
         topics=["Muslim World Affairs"], banner="badshahi",
         photo=None,   # no free-licence portrait could be confirmed → monogram avatar
         posts=[
             ("shehbaz-role",
              "PROFILE · Shehbaz Sharif is Prime Minister of Pakistan. He first served from April 2022 to August 2023 and was elected again by the "
              "National Assembly in March 2024. He was Chief Minister of Punjab three times.",
              SOURCE_WIKI, "https://en.wikipedia.org/wiki/Shehbaz_Sharif"),
         ]),
    dict(key="sisi", username="demo_sisi", fname="Abdel Fattah", lname="el-Sisi", kind="living", lang="ar",
         title="President of Egypt", institution="Presidency of the Arab Republic of Egypt", location="Cairo, Egypt",
         intro="Demo profile of Egypt's president. Facts only.",
         topics=["Muslim World Affairs"], banner="al_azhar",
         photo=dict(commons="File:Abdel Fattah el-Sisi September 2017.jpg", crop="top"),
         posts=[
             ("sisi-role",
              "PROFILE · Abdel Fattah el-Sisi has been President of Egypt since 8 June 2014 and was re-elected in 2018 and 2023. "
              "Before that he was Minister of Defence. Cairo is home to Al-Azhar, one of the oldest Islamic universities.",
              SOURCE_WIKI, "https://en.wikipedia.org/wiki/Abdel_Fattah_el-Sisi"),
         ]),
    dict(key="aliyev", username="demo_aliyev", fname="Ilham", lname="Aliyev", kind="living", lang="az",
         title="President of Azerbaijan", institution="Presidency of the Republic of Azerbaijan", location="Baku, Azerbaijan",
         intro="Demo profile of Azerbaijan's president. Facts and sourced news only.",
         topics=["Muslim World Affairs"], banner="samarkand",
         photo=dict(commons="File:Ilham Aliyev 2024 (İlham Əliyevin) (cropped).jpg", crop="top"),
         posts=[
             ("aliyev-role",
              "PROFILE · Ilham Aliyev has been President of Azerbaijan since October 2003. Azerbaijan is a member of the Organization of Turkic States "
              "and of the Organisation of Islamic Cooperation.",
              SOURCE_WIKI, "https://en.wikipedia.org/wiki/Ilham_Aliyev"),
             ("aliyev-ots",
              "IN THE NEWS · At the 13th summit of the Organization of Turkic States in Ankara (30 October 2026) Azerbaijan handed the chairmanship to Türkiye, "
              "the Azerbaijani state news agency reported.",
              "AZERTAC", "https://azertag.az/en/xeber/13th_ots_summit_azerbaijan_hands_over_chairmanship_to_turkiye-4489293"),
         ]),
    dict(key="abbas", username="demo_abbas", fname="Mahmoud", lname="Abbas", kind="living", lang="ar",
         title="President of the State of Palestine", institution="Palestinian Presidency", location="Ramallah, Palestine",
         intro="Demo profile of the Palestinian president. Facts only.",
         topics=["Muslim World Affairs"], banner="dome_of_rock",
         photo=dict(commons="File:Palestinian President Mahmoud Abbas at the Muqata in Ramallah, West Bank on November 5, 2023 (1) (cropped).jpg", crop="top"),
         posts=[
             ("abbas-role",
              "PROFILE · Mahmoud Abbas has been President of the Palestinian Authority since January 2005 and Chairman of the PLO since November 2004. "
              "Palestine has had non-member observer state status at the United Nations since 29 November 2012.",
              SOURCE_WIKI, "https://en.wikipedia.org/wiki/Mahmoud_Abbas"),
         ]),
    dict(key="salman", username="demo_salman", fname="Salman bin Abdulaziz", lname="Al Saud", kind="living", lang="ar",
         title="King of Saudi Arabia, Custodian of the Two Holy Mosques", institution="Royal Court, Saudi Arabia", location="Riyadh, Saudi Arabia",
         intro="Demo profile of the Saudi monarch. Facts and sourced news only.",
         topics=["Hajj and Umrah", "Muslim World Affairs"], banner="nabawi",
         photo=dict(commons="File:King Salman bin Abdulaziz Al Saud in 2013.jpg", crop="top"),
         posts=[
             ("salman-role",
              "PROFILE · Salman bin Abdulaziz Al Saud has been King of Saudi Arabia and Custodian of the Two Holy Mosques (Makkah and Madinah) since 23 January 2015.",
              SOURCE_WIKI, "https://en.wikipedia.org/wiki/Salman_of_Saudi_Arabia"),
             ("salman-umrah",
              "IN THE NEWS · Saudi Gazette reported in June 2026 that King Salman approved hosting 1,000 Umrah pilgrims at his own expense as part of "
              "the King Salman guests programme.",
              "Saudi Gazette", "https://saudigazette.com.sa/article/662435"),
         ]),
    # ── historical figures: biography pages, no modern claims ───────────────────────────────────────────────
    dict(key="ghazali", username="demo_alghazali", fname="Abu Hamid", lname="al-Ghazali", kind="historical", lang="ar",
         title="Jurist, theologian and mystic (c. 1058–1111)", institution="Nizamiyya of Baghdad", location="Tus, Khorasan",
         intro="Historical-figure page. Biography only.",
         topics=["Usul al-Fiqh", "Islamic History"], banner="quran_ms", photo=dict(file="media/img_quran_ms.jpg", crop="center", credit_key="quran_ms"),
         posts=[
             ("ghazali-bio",
              "BIOGRAPHY · Abu Hamid Muhammad al-Ghazali (c. 1058–1111) was born in Tus in Khorasan. He taught at the Nizamiyya madrasa in Baghdad "
              "from 1091 and later left teaching for a period of study and retreat. His best-known works are Ihya' 'Ulum al-Din, Tahafut al-Falasifa "
              "and al-Munqidh min al-Dalal.",
              SOURCE_WIKI, "https://en.wikipedia.org/wiki/Al-Ghazali"),
         ]),
    dict(key="ibnkhaldun", username="demo_ibnkhaldun", fname="Ibn", lname="Khaldun", kind="historical", lang="ar",
         title="Historian and scholar (1332–1406)", institution="Al-Azhar and Al-Qarawiyyin circles", location="Tunis, Ifriqiya",
         intro="Historical-figure page. Biography only.",
         topics=["Islamic History"], banner="kairouan", photo=dict(file="media/img_kairouan.jpg", crop="center", credit_key="kairouan"),
         posts=[
             ("ibnkhaldun-bio",
              "BIOGRAPHY · Abd al-Rahman ibn Khaldun (1332–1406) was born in Tunis and died in Cairo. He wrote the Muqaddimah in 1377 as the "
              "introduction to his universal history, Kitab al-'Ibar, and is often cited as an early thinker on the study of society and history.",
              SOURCE_WIKI, "https://en.wikipedia.org/wiki/Ibn_Khaldun"),
         ]),
    dict(key="sinan", username="demo_mimarsinan", fname="Mimar", lname="Sinan", kind="historical", lang="tr",
         title="Chief imperial architect (c. 1489–1588)", institution="Ottoman court architects", location="Istanbul, Ottoman Empire",
         intro="Historical-figure page. Biography only.",
         topics=["Ottoman Studies", "Islamic History"], banner="suleymaniye", photo=dict(file="media/img_selimiye.jpg", crop="center", credit_key="selimiye"),
         posts=[
             ("sinan-bio",
              "BIOGRAPHY · Mimar Sinan (c. 1489–1588) served as chief imperial architect under Suleiman I, Selim II and Murad III. "
              "His Süleymaniye Mosque in Istanbul was built between 1550 and 1557 and the Selimiye Mosque in Edirne between 1568 and 1575; "
              "the Selimiye was inscribed on the UNESCO World Heritage List in 2011.",
              SOURCE_WIKI, "https://en.wikipedia.org/wiki/Mimar_Sinan"),
         ]),
    dict(key="rumi", username="demo_mevlana", fname="Mevlana Jalaluddin", lname="Rumi", kind="historical", lang="tr",
         title="Poet and scholar (1207–1273)", institution="Konya", location="Konya, Anatolia",
         intro="Historical-figure page. Biography only.",
         topics=["Islamic History"], banner="mevlana", photo=dict(file="media/img_mevlana.jpg", crop="center", credit_key="mevlana"),
         posts=[
             ("rumi-bio",
              "BIOGRAPHY · Jalal al-Din Rumi (1207–1273) lived in Konya and wrote the Masnavi and the Divan-i Shams. He died on 17 December 1273; "
              "the anniversary is marked each December in Konya as Şeb-i Arus. The Mevlevi Sema ceremony was proclaimed by UNESCO in 2008.",
              SOURCE_WIKI, "https://en.wikipedia.org/wiki/Rumi"),
         ]),
    dict(key="fihri", username="demo_fatimaalfihri", fname="Fatima", lname="al-Fihri", kind="historical", lang="ar",
         title="Founder of Al-Qarawiyyin (9th century)", institution="Al-Qarawiyyin, Fez", location="Fez, Morocco",
         intro="Historical-figure page. Biography only.",
         topics=["Islamic Education", "Islamic History"], banner="qarawiyyin", photo=dict(file="media/img_qarawiyyin.jpg", crop="center", credit_key="qarawiyyin"),
         posts=[
             ("fihri-bio",
              "BIOGRAPHY · Fatima al-Fihri founded the Al-Qarawiyyin mosque in Fez, Morocco, in 859. Its madrasa grew into a centre of learning "
              "that is often described as the oldest continuously operating degree-granting institution in the world.",
              SOURCE_WIKI, "https://en.wikipedia.org/wiki/Fatima_al-Fihri"),
         ]),
    dict(key="ibnsina", username="demo_ibnsina", fname="Ibn", lname="Sina", kind="historical", lang="ar",
         title="Physician and philosopher (980–1037)", institution="Courts of Bukhara and Isfahan", location="Bukhara, Central Asia",
         intro="Historical-figure page. Biography only.",
         topics=["Islamic History"], banner="samarkand", photo=dict(file="media/img_samarkand.jpg", crop="center", credit_key="samarkand"),
         posts=[
             ("ibnsina-bio",
              "BIOGRAPHY · Ibn Sina (Avicenna, 980–1037) was born near Bukhara. His Canon of Medicine (al-Qanun fi al-Tibb) was used as a medical "
              "textbook for centuries, and his philosophical encyclopedia is known as Kitab al-Shifa' (The Book of Healing).",
              SOURCE_WIKI, "https://en.wikipedia.org/wiki/Avicenna"),
         ]),
]

# Nobody follows these by default: the seed never creates follows to or from them.
