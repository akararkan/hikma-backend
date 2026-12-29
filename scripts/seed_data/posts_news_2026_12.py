# -*- coding: utf-8 -*-
"""
News and Islamic-activity posts for scripts/seed_update_2026_12.py (December 2026 refresh).

Every NEWS item is a short, neutral summary in the seed author's own words (no copied article text), attributed to the
outlet it comes from, with the outlet's URL and the date of the report in the source line. Items were gathered with web
searches on 2026-12-22. Search tools mis-date some pages, so each item carries a `confidence`:
  high   — outlet, date and facts agree across results
  medium — the facts are consistent but the exact date comes from one result; the wording says "reported"/"according to"
Nothing here is an invented event, quotation or statistic. Contested political topics are attributed ("X reported").

Item: id, author username, image key (images.json / images_more.json) or None, source (name, url), date label, confidence,
      topic hint, en text, and optional language variants {lang: (author username, text)} — drafts, see docs/SEED_DATA.md.

The Türkiye share is ~60 %.
"""

HASHTAGS = {"tr": "#Türkiye", "world": "#MuslimWorld"}

NEWS = [
    # ═════════════════════════════ TÜRKİYE ══════════════════════════════════════════════════════════════
    dict(id="t01", author="bosphorus_brief", image=None, region="Türkiye", confidence="high", date="15 Dec 2026",
         source=("Hürriyet Daily News", "https://www.hurriyetdailynews.com/lawmakers-ok-budgets-of-two-ministries-230661"),
         en="2027 BUDGET · On 15 December 2026 Türkiye's parliament approved the 2027 budgets of the Justice Ministry and the Youth and Sports Ministry, "
            "together with several judicial bodies, as the ministry-by-ministry debates continued. The Plan and Budget Committee had already accepted the "
            "2027 central government budget bill. This report does not cover the final general vote.",
         tr=("ahmet_kaplan", "2027 BÜTÇESİ · TBMM Genel Kurulu 15 Aralık 2026'da Adalet Bakanlığı ile Gençlik ve Spor Bakanlığı'nın 2027 bütçelerini ve bazı "
             "yargı kurumlarının bütçelerini kabul etti. Plan ve Bütçe Komisyonu 2027 merkezi yönetim bütçe teklifini daha önce kabul etmişti. "
             "Haber, nihai genel oylamayı kapsamıyor.")),
    dict(id="t02", author="bosphorus_brief", image=None, region="Türkiye", confidence="medium", date="late Dec 2026",
         source=("APA", "https://en.apa.az/asia/erdogan-turkiye-will-choose-a-new-path-if-europe-insists-on-its-mistake-543567"),
         en="EU TRADE · Turkish President Recep Tayyip Erdoğan described the European Union's proposed \"Made in EU\" initiative as a political rather than an "
            "economic decision and said Türkiye would be compelled to take countermeasures if it were enacted in its current form, according to reports "
            "published in the last days of December 2026."),
    dict(id="t03", author="selin_demir", image=None, region="Türkiye", confidence="high", date="Dec 2026",
         source=("Türkiye Today", "https://turkiyetoday.com/nation/turkiye-needs-new-constitution-to-break-free-from-military-rule-legacy-erdogan-3235002"),
         en="CONSTITUTION · President Erdoğan renewed his call for a new civilian constitution, arguing that Türkiye's last two constitutions (1961 and 1982) "
            "emerged after military interventions, Türkiye Today reported. Opposition parties and constitutional lawyers have their own proposals; "
            "this item covers the President's position only."),
    dict(id="t04", author="bosphorus_brief", image=None, region="Türkiye", confidence="high", date="Dec 2026",
         source=("Hürriyet Daily News", "https://www.hurriyetdailynews.com/erdogan-vows-accountability-over-investment-fund-crisis-230181"),
         en="MARKETS · Erdoğan promised that those responsible for the recent investment fund crisis would be held to account and called for faster work on "
            "amendments to the Capital Markets Law, Hürriyet Daily News reported, citing Milliyet."),
    dict(id="t05", author="nibras_news", image=None, region="Türkiye", confidence="high", date="16 Dec 2026",
         source=("Türkiye Today", "https://www.turkiyetoday.com/region/gaza-board-of-peace-reaffirms-trumps-plan-pushes-for-hamas-disarmament-3234625"),
         en="GAZA · The Board of Peace reaffirmed its commitment to implementing the US-backed peace plan in full, including Hamas's disarmament, Türkiye Today "
            "reported on 16 December 2026. The ceasefire it refers to took effect in October 2025; Türkiye is one of its guarantors. "
            "The report says implementation remains disputed between the parties.",
         tr=("sara_yilmaz", "GAZZE · Barış Kurulu, ABD destekli barış planının Hamas'ın silahsızlandırılması dahil tamamen uygulanması yönündeki taahhüdünü "
             "yineledi; Türkiye Today 16 Aralık 2026'da bildirdi. Söz konusu ateşkes Ekim 2025'te yürürlüğe girmişti ve Türkiye ateşkesin garantörlerinden biri. "
             "Habere göre uygulama taraflar arasında tartışmalı olmaya devam ediyor."),
         ar=("karim_nasser", "غزة · أكد «مجلس السلام» التزامه بتنفيذ خطة السلام المدعومة أمريكيًا بالكامل، بما في ذلك نزع سلاح حماس، وفق ما نقلته «تركيا اليوم» "
             "في 16 ديسمبر 2026. دخل وقف إطلاق النار المشار إليه حيّز التنفيذ في أكتوبر 2025، وتركيا من الدول الضامنة له. وتشير التقارير إلى أن التنفيذ ما زال موضع خلاف بين الطرفين.")),
    dict(id="t06", author="ummah_wire", image=None, region="Türkiye", confidence="medium", date="14–15 Dec 2026",
         source=("setkab.go.id", "https://setkab.go.id/en/president-prabowo-subianto-shares-warm-moment-with-world-leaders-on-sidelines-of-miami-g20-summit/"),
         en="DIPLOMACY · Indonesian President Prabowo Subianto held a bilateral meeting with President Erdoğan on the sidelines of the G20 summit in Miami "
            "(14–15 December 2026), according to Indonesian government coverage. Indonesia and Türkiye are both members of the D-8 group."),
    dict(id="t07", author="selin_demir", image="hagia_sophia_img", region="Türkiye", confidence="medium", date="Sep 2026",
         source=("Daily Sabah", "https://www.dailysabah.com/life/hagia-sophia-restoration-turns-to-its-most-vulnerable-area/news"),
         en="HAGIA SOPHIA · Daily Sabah reported that restoration work on the mosque has reached its eastern half-dome, where a steel platform is to be installed "
            "for structural reinforcement and conservation. The building remains open to worshippers and visitors during the project, which "
            "also marks six years since its reopening for worship on 24 July 2020.",
         tr=("sara_yilmaz", "AYASOFYA · Daily Sabah'a göre Ayasofya Camii'ndeki restorasyon doğu yarım kubbeye ulaştı; burada yapısal güçlendirme ve konservasyon için "
             "çelik bir platform kurulacak. Çalışma sürerken yapı ibadete ve ziyaretçilere açık kalıyor.")),
    dict(id="t08", author="bosphorus_brief", image="suleymaniye", region="Türkiye", confidence="high", date="Oct 2026",
         source=("Türkiye Today", "https://www.turkiyetoday.com/culture/restoration-of-istanbuls-suleymaniye-mosque-reveals-hidden-acoustic-jars-in-dome-3230387"),
         en="SÜLEYMANİYE · The restoration of Istanbul's Süleymaniye Mosque, built by Mimar Sinan between 1550 and 1557, has revealed acoustic jars hidden "
            "in the dome, Türkiye Today reported in October 2026. Sinan's use of resonators in domes is a long-studied feature of Ottoman mosque design.",
         tr=("ahmet_kaplan", "SÜLEYMANİYE · Mimar Sinan'ın 1550-1557 arasında inşa ettiği Süleymaniye Camii'ndeki restorasyon, kubbede gizlenmiş akustik küpleri "
             "ortaya çıkardı; Türkiye Today Ekim 2026'da bildirdi.")),
    dict(id="t09", author="selin_demir", image="selimiye", region="Türkiye", confidence="medium", date="2026",
         source=("Daily Sabah", "https://www.dailysabah.com/turkiye/turkiye-reopens-sinans-selimiye-mosque-after-major-restoration/news"),
         en="SELIMIYE · Sinan's Selimiye Mosque in Edirne, a UNESCO World Heritage Site since 2011, has reopened after a four-year restoration, "
            "Daily Sabah reported. Sinan called it his masterpiece; it was built between 1568 and 1575."),
    dict(id="t10", author="emre_celik", image="mevlana", region="Türkiye", confidence="high", date="7–17 Dec 2026",
         source=("Yeni Ankara", "https://www.yeniankara.com.tr/guncel/seb-i-arus-2026-ne-zaman-konyada-753-vuslat-yildonumu-torenleri-7-aralikta-basliyor-191914"),
         en="KONYA · The 753rd anniversary of Rumi's passing, Şeb-i Arus, was marked in Konya from 7 to 17 December 2026 with Sema ceremonies and "
            "commemorations at the Mevlana Cultural Centre. Rumi died on 17 December 1273; the name means \"wedding night\", for his union with the Beloved.",
         tr=("emre_celik", "KONYA · Mevlânâ'nın 753. vuslat yıl dönümü, Şeb-i Arûs, 7-17 Aralık 2026'da Konya'da sema ayinleri ve anma programlarıyla yaşatıldı. "
             "Mevlânâ 17 Aralık 1273'te vefat etti; \"düğün gecesi\" anlamına gelen ad, sevgiliye kavuşmayı anlatır."),
         ar=("nour_idris", "قونية · أُحييت الذكرى 753 لرحيل جلال الدين الرومي، «شب عروس»، في قونية من 7 إلى 17 ديسمبر 2026 بعروض السماع وبرامج التكريم. "
             "توفي الرومي في 17 ديسمبر 1273، ويعني الاسم «ليلة العرس» في إشارة إلى لقائه بالمحبوب."),
         ckb=("shirin_ahmad", "قۆنیە · ٧٥٣ەمین ساڵیادی کۆچی دوایی مەولانا، «شەبی عەروس»، لە ٧ بۆ ١٧ی کانوونی یەکەمی ٢٠٢٦ لە قۆنیە بە ڕێوڕەسمی سەما و بیرهێنانەوە "
              "ئەنجام درا. مەولانا لە ١٧ی کانوونی یەکەمی ١٢٧٣ کۆچی دوایی کرد."),
         kmr=("rodi_botan", "KONYA · Salvegera 753an a koça Mewlana, Şeb-i Arûs, ji 7 heta 17ê Kanûna 2026an li Konyayê bi merasîmên semayê û bîranînan hate pîrozkirin. "
              "Mewlana di 17ê Kanûna 1273an de çû ser dilovaniyê.")),
    dict(id="t11", author="ahmet_kaplan", image=None, region="Türkiye", confidence="high", date="Dec 2026",
         source=("NTV (Diyanet calendar)", "https://www.ntv.com.tr/turkiye/galeri-regaib-kandili-ne-zaman-uc-aylar-ne-zaman-baslayacak-2025-2026-diyanet-dini-gunler-takvimi,yRvoVyY9iUGDCz6nVIykRw"),
         en="CALENDAR · Following the Diyanet religious-days calendar, Regaib Kandili was observed on the evening of Thursday 10 December 2026, the first of "
            "the three holy nights of the Three Months. The next, Miraç Kandili, falls on Monday 4 January 2027 (26–27 Rajab 1448).",
         tr=("ahmet_kaplan", "TAKVİM · Diyanet'in dinî günler takvimine göre Regaib Kandili 10 Aralık 2026 Perşembe akşamı idrak edildi. Bir sonraki kandil olan "
             "Miraç Kandili 4 Ocak 2027 Pazartesi gününe denk geliyor (26-27 Recep 1448)."),
         kmr=("jiyan_demir", "TAKVÎM · Li gorî salnameya Diyanetê, Regaib Kandîlî êvara Pêncşemê 10ê Kanûna 2026an hate bîranîn. Kandîla piştî wê, Miraç Kandîlî, "
              "roja Duşemê 4ê Çileya 2027an e.")),
    dict(id="t12", author="sara_yilmaz", image=None, region="Türkiye", confidence="high", date="2026",
         source=("Milli Gazete (Diyanet calendar)", "https://www.milligazete.com.tr/2027-ramazan-ayi-ne-zaman-ilk-oruc-hangi-gun-diyanet-takvimiyle-sahur-kadir-gecesi-ve-bayram-tarihleri"),
         en="RAMADAN 2027 · Diyanet's 2027 calendar puts the first day of Ramadan on Monday 8 February 2027 (first tarawih on the evening of 7 February), "
            "Laylat al-Qadr on 5 March and Ramazan Bayramı from 9 March 2027. These are calendar projections; the exact start can move by a day with moon sighting.",
         tr=("sara_yilmaz", "RAMAZAN 2027 · Diyanet'in 2027 takvimine göre Ramazan 8 Şubat 2027 Pazartesi başlıyor (ilk teravih 7 Şubat akşamı), Kadir Gecesi 5 Mart, "
             "Ramazan Bayramı ise 9 Mart 2027'de. Tarihler takvim hesabıdır; hilal gözlemine göre bir gün kayabilir."),
         ckb=("dyar_saeed", "ڕەمەزانی ٢٠٢٧ · بەپێی ساڵنامەی دیانەت، ڕەمەزان لە ٨ی شوباتی ٢٠٢٧ دەست پێدەکات، شەوی قەدر ٥ی ئازار و جەژنی ڕەمەزان ٩ی ئازاری ٢٠٢٧. "
              "ئەمانە خەمڵاندنی ساڵنامەن؛ بە بینینی مانگ ڕەنگە ڕۆژێک بگۆڕێت."),
         kmr=("rodi_botan", "REMEZANA 2027 · Li gorî salnameya Diyanetê, Remezan di 8ê Sibata 2027an de dest pê dike, Şeva Qedrê 5ê Adarê û Cejna Remezanê ji 9ê Adara 2027an. "
              "Ev hesabên salnameyê ne; bi dîtina heyvê dibe ku rojek biguhere.")),
    dict(id="t13", author="nibras_news", image=None, region="Türkiye", confidence="high", date="1–7 Nov 2026",
         source=("Yeni Şafak", "https://en.yenisafak.com/economy/d-8-joins-oic-economic-ministerial-session-and-business-summit-3725305"),
         en="ISTANBUL · The 42nd ministerial session of the OIC's Standing Committee for Economic and Commercial Cooperation (COMCEC) and the B57+ Business Leaders' "
            "Summit were held in Istanbul from 1 to 3 November 2026; the 10th TRT World Forum followed on 6–7 November. The D-8 Secretary-General took part in both."),
    dict(id="t14", author="ummah_wire", image=None, region="Türkiye", confidence="medium", date="30 Oct 2026",
         source=("AZERTAC", "https://azertag.az/en/xeber/13th_ots_summit_azerbaijan_hands_over_chairmanship_to_turkiye-4489293"),
         en="TURKIC STATES · The 13th summit of the Organization of Turkic States was held in Ankara on 30 October 2026, where Azerbaijan handed the "
            "chairmanship to Türkiye, the Azerbaijani state news agency reported. The OTS brings together Azerbaijan, Kazakhstan, Kyrgyzstan, Türkiye and Uzbekistan."),
    dict(id="t15", author="bosphorus_brief", image=None, region="Türkiye", confidence="medium", date="2026",
         source=("Hürriyet Daily News", "https://www.hurriyetdailynews.com/turkiye-delivers-humanitarian-aid-to-85-countries-224945"),
         en="AID · Hürriyet Daily News reported that Türkiye delivered humanitarian aid to 85 countries across five continents, through AFAD, the Turkish Red "
            "Crescent (Kızılay) and other organisations. The report is a summary of the year's operations, not a figure for a single emergency."),
    dict(id="t16", author="selin_demir", image=None, region="Türkiye", confidence="medium", date="31 Oct 2026",
         source=("Shafaq News", "https://shafaq.com/en/Middle-East/Historic-Damascus-mosque-reopens-after-15-year-closure"),
         en="DAMASCUS · The Sulaymaniyya Takiyya Mosque in Damascus, an Ottoman complex designed by Sinan, reopened to worshippers on 31 October 2026 after about "
            "15 years of closure, Shafaq News reported. Syria's antiquities directorate agreed with Türkiye's TİKA in December 2025 to complete its restoration."),
    dict(id="t17", author="ahmet_kaplan", image=None, region="Türkiye", confidence="high", date="1 Apr 2026",
         source=("A News", "https://www.anews.com.tr/islamic-world/2026/04/01/tika-to-restore-historic-hunkar-mosque-in-romania/amp"),
         en="BALKANS · Türkiye's TİKA announced the restoration of the historic Hünkar Mosque in Constanța, Romania, built in 1869 under Sultan Abdulaziz, "
            "in cooperation with the Muftiate of Muslims in Romania. The work is expected to take about two years."),
    # ═════════════════════════════ MUSLIM WORLD ════════════════════════════════════════════════════════
    dict(id="w01", author="hijaz_today", image="kaaba", region="Saudi", confidence="high", date="1 Dec 2026",
         source=("Gulf News", "https://gulfnews.com/world/gulf/saudi/saudi-arabia-opens-registration-for-2027-hajj-season-through-nusuk-platform-1.500768655"),
         en="HAJJ 2027 · Saudi Arabia's Ministry of Hajj and Umrah opened registration for the 2027 Hajj through the Nusuk platform on 1 December 2026 for pilgrims "
            "from countries in the Direct Hajj Program. Package comparison and digital wallets open from 24 December, bookings from 9 January 2027. "
            "The ministry says Nusuk is the only official channel and warns against third-party sites and unofficial adverts.",
         ar=("karim_nasser", "حج 1448 · فتحت وزارة الحج والعمرة السعودية باب التسجيل لموسم حج 2027 عبر منصة «نسك» في 1 ديسمبر 2026 لحجاج الدول المشمولة ببرنامج الحج المباشر. "
             "تبدأ مقارنة الباقات وتفعيل المحافظ الرقمية من 24 ديسمبر، والحجز من 9 يناير 2027. وتؤكد الوزارة أن «نسك» هي القناة الرسمية الوحيدة."),
         ckb=("dyar_saeed", "حەجی ٢٠٢٧ · وەزارەتی حەج و عومرەی سعودیە لە ١ی کانوونی یەکەمی ٢٠٢٦ تۆماربوونی حەجی ٢٠٢٧ی لە ڕێگەی پلاتفۆڕمی «نوسک»ەوە کردەوە. "
              "بەراوردکردنی پاکێجەکان لە ٢٤ی کانوونی یەکەم، و حەجزکردن لە ٩ی کانوونی دووەمی ٢٠٢٧ دەست پێدەکات. نوسک تاکە ڕێگای فەرمییە.")),
    dict(id="w02", author="hijaz_today", image=None, region="Saudi", confidence="medium", date="Dec 2026",
         source=("Arab News", "https://www.arabnews.pk/saudi-arabia/kingdom-introduces-all-inclusive-hajj-package-for-2027-3002692"),
         en="HAJJ SERVICES · For the 2027 season, agencies abroad can buy accommodation, transport, meals and holy-site services through a single all-in-one package "
            "contract, Arab News reported. Gulf News adds that Hajj-season accommodation will be classified into two categories, economy and first class."),
    dict(id="w03", author="ummah_wire", image="al_azhar", region="World", confidence="medium", date="9 Dec 2026",
         source=("Dar al-Ifta al-Misriyyah", "https://www.dar-alifta.org/ar/Articles/Details/12625"),
         en="EGYPT · Egypt's Grand Mufti attended the closing ceremony of the 33rd International Quran Competition, according to a Dar al-Ifta page dated "
            "9 December 2026. Only the headline of the page was available; details of the winners were not checked.",
         ar=("nour_idris", "مصر · شهد مفتي الجمهورية حفل ختام المسابقة العالمية الثالثة والثلاثين للقرآن الكريم، وفق صفحة لدار الإفتاء المصرية بتاريخ 9 ديسمبر 2026. "
             "(الخبر مبنيّ على عنوان الصفحة فقط.)")),
    dict(id="w04", author="alquds_dispatch", image="dome_of_rock", region="Palestine", confidence="medium", date="29 Oct 2026",
         source=("Al Jazeera", "https://www.aljazeera.com/news/2026/10/29/palestinians-face-growing-bans-from-al-aqsa-as-israel-tightens-control"),
         en="AL-AQSA · Al Jazeera reported on 29 October 2026 that Palestinians face growing bans from Al-Aqsa, and that Islamic Waqf officials say their authority "
            "in the compound is shrinking. The report says Sheikh Ekrima Sabri has been barred for more than two years. This is Al Jazeera's account; "
            "Israeli authorities' statements are not included here. Jordan administers the Waqf.",
         ar=("hamza_nablusi", "الأقصى · ذكرت «الجزيرة» في 29 أكتوبر 2026 أن الفلسطينيين يواجهون قيودًا متزايدة على دخول المسجد الأقصى، وأن مسؤولي الأوقاف الإسلامية يقولون "
             "إن صلاحياتهم تتقلص. وهذا عرض لما أوردته «الجزيرة»؛ ولا يتضمن الخبر تصريحات السلطات الإسرائيلية. تُدير الأردن الأوقاف الإسلامية.")),
    dict(id="w05", author="ummah_wire", image=None, region="World", confidence="medium", date="14–15 Dec 2026",
         source=("Indonesia Business Post", "https://indonesiabusinesspost.com/8063/business-and-investment/indonesia-and-us-sign-us-3-4-billion-in-mous-during-prabowo-s-miami-visit"),
         en="INDONESIA · At the G20 summit in Miami, Indonesia and the United States signed seven memoranda of understanding worth about US$3.4 billion, "
            "Indonesia Business Post reported. President Prabowo also said he hoped for a breakthrough in Gaza and a route towards a two-state solution."),
    dict(id="w06", author="ummah_wire", image=None, region="World", confidence="medium", date="2026",
         source=("Trend", "https://www.trend.az/azerbaijan/4250544.html"),
         en="OIC · Trend reports that Baku is expected to host the 16th Islamic Summit Conference of the Organisation of Islamic Cooperation in 2027, bringing together "
            "leaders of the member states. The D-8 group's next summit is planned in Indonesia in 2027, report.az says."),
    dict(id="w07", author="indus_report", image="faisal_mosque", region="Pakistan", confidence="high", date="Dec 2026",
         source=("Wikipedia (reference)", "https://en.wikipedia.org/wiki/Faisal_Mosque"),
         en="ISLAMABAD · A reminder for visitors in the winter season: Faisal Mosque, completed in 1986 and designed by the Turkish architect Vedat Dalokay, is "
            "one of the largest mosques in South Asia and an example of modern mosque design without a traditional dome. (Explainer; no news event.)"),
    # ═════════════════════════════ ISLAMIC ACTIVITIES (demo / explainers) ═════════════════════════════
    dict(id="a01", author="selin_demir", image=None, region="Faith", confidence="high", date="2008",
         source=("UNESCO", "https://ich.unesco.org/en/RL/mevlevi-sema-ceremony-00100"),
         en="SEMA · The Mevlevi Sema ceremony was proclaimed a Masterpiece of the Oral and Intangible Heritage of Humanity by UNESCO in 2008 and inscribed on "
            "the Representative List in 2009. It is a prayer in motion: the dervish turns to the music of the ney and the kudüm. (Explainer.)"),
    dict(id="a02", author="maryam_khan", image=None, region="Faith", confidence="high", date="Demo",
         source=("Nibras demo content", "https://en.wikipedia.org/wiki/Zakat"),
         en="CHARITY · Demo post: with Ramadan 2027 expected from 8 February, many communities start zakat and food-parcel drives in January. A simple habit that "
            "works: decide the amount early, give through an organisation you can verify, and keep the receipt."),
    dict(id="a03", author="zehra_aksoy", image="calligraphy", region="Faith", confidence="high", date="Demo",
         source=("Wikipedia (reference)", "https://en.wikipedia.org/wiki/Islamic_calligraphy"),
         en="ART · Demo post: classical Islamic calligraphy is learned through six scripts — thuluth, naskh, muhaqqaq, rayhani, tawqi' and riqa' — "
            "and a teacher's icaze (licence) certifies a student. Many Quran-copying workshops and calligraphy courses restart in January."),
    dict(id="a04", author="dr_elif_kaya", image=None, region="Faith", confidence="high", date="Demo",
         source=("Diyanet (calendar)", "https://www.diyanet.gov.tr"),
         en="LECTURE · Demo post: a short reading list for the three holy months (Rajab, Sha'ban, Ramadan) that begin in December 2026: "
            "a translation with commentary, one book on the Prophet's biography, and one on the etiquette of fasting."),
]
