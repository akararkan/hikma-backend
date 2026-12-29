# -*- coding: utf-8 -*-
"""
Content for scripts/seed_update_2026_12b.py — "everything has a cover".

  OWNER_BANNER      banner photograph for the one profile that had none (the owner account)
  RESEARCH_COVERS   title prefix → image key, for the research papers already in the database (none had a cover)
  NEW_PAPERS        14 new research papers, each with a cover
  QUESTION_COVERS   title prefix → (image key, ratio) for the six older questions that had no cover
  NEW_QUESTIONS     21 new questions with answers, each with a cover
  NEW_REELS         clip key → (author, caption) for the extra reels (clips come from seed_fetch_2026_12b.py)

Image keys come from images.json / images_more.json (already on disk) and images_2026_12b.json (seed_fetch_2026_12b.py).
An item whose image is not on disk yet is skipped and reported, so the script can run before and after the fetch.
Where a cover is a LIST, the first picture that is on disk is used; when a better one (earlier in the list) arrives
later, the script replaces the cover it set itself. It never replaces a cover that somebody else set.

  BANNER_FIXES / QUESTION_COVER_FIXES   corrections of pictures the first December seed picked badly (see below)

Rules kept from the earlier seeds: people are the invented personas of people.py / people_multilingual.py (usernames
below); research sources are real, well-known works; answers state widely documented positions and send personal
rulings to a local scholar; NO Qur'an or hadith text is typed anywhere; English only.
"""


def S(title, citation, url=None):
    """One source: a web source when it has a URL, a written citation otherwise."""
    d = dict(sourceType="URL" if url else "MANUAL", title=title, citationText=citation)
    if url:
        d["url"] = url
    return d


OWNER_BANNER = "erbil_citadel"

# ─────────────────────────────── corrections of the first December seed ───────────────────────────────
# That seed chose pictures by Commons category without looking at them. Looked at on 2026-12-29, a few are wrong or
# poor: "amedi" is a pennant reading "ASSYRIAN" hanging in a car (it became the banner of three scholar profiles and
# the cover of one question); three others are old prints with a wide paper border that crop badly to a banner.
# BANNER_KEYS_2026_12 is the list that seed drew banners from (banner = list[md5(username) % 28]), kept here so the
# accounts that received a poor picture can be found again. A banner is replaced only when the one on the profile
# still looks like the poor picture (so a banner somebody changed by hand is left alone).
BANNER_KEYS_2026_12 = ["bosphorus_img", "suleymaniye", "selimiye", "blue_mosque", "istiqlal", "sheikh_zayed", "kaaba", "nabawi",
                       "samarkand", "naqsh_jahan", "al_azhar", "kairouan", "qarawiyyin", "badshahi", "faisal_mosque", "dome_of_rock",
                       "hagia_sophia_img", "erbil_citadel", "amedi", "hasankeyf", "stari_most", "timbuktu", "djenne", "alhambra",
                       "taj", "ankara", "mevlana", "umayyad"]
BANNER_FIXES = {"amedi": "koutoubia", "hagia_sophia_img": "lotfollah", "qarawiyyin": "wazir_khan", "umayyad": "nasir_almulk",
                "taj": "gazi_husrev"}
# (title prefix, picture the first seed used, picture to use instead, ratio)
QUESTION_COVER_FIXES = [
    ("How should a Muslim respond to greetings", "amedi", "gazi_husrev", "16:9"),
    # same picture, cut again without the frame of the old print (see CROPS)
    ("What is the oldest continuously operating mosque university", "qarawiyyin", "qarawiyyin", "16:9"),
    ("May a person bequeath more", "qarawiyyin", "qarawiyyin", "1:1"),
    ("Hagia Sophia is a mosque again", "hagia_sophia_img", "hagia_sophia_img", "4:3"),
]

# Explicit crop boxes (height, width, top, left — pixels of the file on disk) where a centre crop is not good enough.
# "umayyad" is a 19th-century print with a black frame around it: the box keeps the photograph only.
# "qarawiyyin" is an old glass negative with a black rounded border.
# "hagia_sophia_img" is an album page: a print glued on a wide sheet of paper.
CROPS = {("umayyad", "16:9"): (630, 1120, 175, 72), ("qarawiyyin", "16:9"): (647, 1150, 230, 70), ("qarawiyyin", "1:1"): (820, 820, 60, 380),
         ("hagia_sophia_img", "4:3"): (615, 820, 160, 232)}

# ─────────────────────────────── covers for the papers already in the database ───────────────────────────────
RESEARCH_COVERS = {
    "Mediation as Statecraft": "bosphorus_img",
    "Intelligence Diplomacy": "ankara",
    "The Status Quo at Al-Aqsa": "dome_of_rock",
    "Recognising Palestine": ["un_assembly", "olive"],
    "Eliminating Riba by 2028": "faisal_mosque",
    "Sukuk Markets after Two Decades": "kl_skyline",
    "Zakat on Modern Wealth": "gold_dinar",
    "Tawarruq in Islamic Banking": "grand_bazaar",
    "Brain Death and Organ Donation": "edirne_darussifa",
    "Caring at the End of Life": "divrigi",
    "The Common Link Reconsidered": "hadith_ms",
    "Combining the Prayers on a Journey": "caravanserai",
    "From al-Shatibi to Public Policy": "alhambra",
    "The Practice of the People of Madinah": "nabawi",
    "Justice in the Qur'an": "calligraphy",
    "Jerusalem in the Early Islamic Sources": "jerusalem_old_city",
    "Reading Ottoman Waqf Deeds": "suleymaniye",
    "Paper, Ink and Binding": "quran_ms",
    "A Century of the Diyanet": "kocatepe",
    "The Hanafi–Maturidi Synthesis": "samarkand",
    "The Hujra Schools of Kurdistan": ["qubahan_madrasa", "erbil_citadel"],
    "One Moon, Many Calendars": "crescent_moon",
    "Heat and the Hajj": "kaaba",
    "Reviving the Waqf": "riyadh",
    "Sufi Networks and Religious Diplomacy": "koutoubia",
    "Libya's Long Transition": "tripoli_libya",
    "Saving the Manuscripts of Timbuktu": "timbuktu",
    "Sudan's War and the Limits": "khartoum",
    "Financing the Reconstruction of Gaza": "gaza_city",
    "Rivers and Rights": "indus_img",
    "Fatwas and Algorithms": "data_center",
    "Al-Qarawiyyin and Zaytuna": ["qarawiyyin_court", "qarawiyyin"],
    "Nibras: Notes towards a Platform": "ramadan_lanterns",
}

# ─────────────────────────────── new research papers ───────────────────────────────
NEW_PAPERS = [
    dict(author="yasmine_benzakour", co=["prof_mehmet_yildirim", "huda_salem"], img="selimiye",
         title="Mimar Sinan's Last Dome: Structure and Light in the Selimiye Mosque",
         abstract="The Selimiye Mosque in Edirne, built between 1568 and 1575 for Sultan Selim II, is the building Mimar Sinan called his masterpiece. This paper describes how its dome, about 31 metres across, rests on eight piers, and how that choice frees the walls for windows and turns the whole interior into a single lit space.",
         body="## The commission\nSinan was in his late seventies when work began at Edirne, the old Ottoman capital. The mosque stands on a rise and is seen from every road into the city; its four slender minarets are among the tallest the Ottomans built.\n\n## Eight supports\nEarlier imperial mosques carried the dome on four piers and half-domes. At the Selimiye the dome sits on an octagon of eight piers pushed back towards the walls. The weight travels down through them, so the walls between carry little and can be opened.\n\n## Light\nRows of windows rise from floor level to the drum of the dome. The result is a hall with no dark corner, in which the worshipper sees the whole space at once.\n\n## Apprentice, journeyman, master\nOttoman biographies of Sinan report his own judgment: the Şehzade Mosque was his apprentice work, the Süleymaniye his journeyman work, the Selimiye his masterpiece.\n\n## Conclusion\nThe Selimiye is less a new idea than the end of a long experiment: one dome, one room, as little structure in the way as stone allows. The complex was inscribed on the UNESCO World Heritage List in 2011.",
         keywords="Mimar Sinan, Selimiye, Edirne, Ottoman architecture, dome",
         tags=["architecture", "ottoman", "mimar-sinan", "edirne", "türkiye"],
         sources=[S("The Age of Sinan: Architectural Culture in the Ottoman Empire", "Necipoğlu, Gülru. London: Reaktion Books, 2005."),
                  S("Selimiye Mosque and its Social Complex", "UNESCO World Heritage Centre, inscription of 2011.", "https://whc.unesco.org/en/list/1366")]),
    dict(author="prof_mehmet_yildirim", co=["emina_hadzic"], img="gazi_husrev",
         title="Five Centuries of an Endowment: The Gazi Husrev-beg Waqf in Sarajevo",
         abstract="Gazi Husrev-beg governed Ottoman Bosnia for most of the years between 1521 and 1541 and endowed a mosque, a madrasa, a library and a market that still shape the centre of Sarajevo. The paper reads the endowment as a legal design: income-producing property tied for ever to named public services.",
         body="## The founder\nHusrev-beg was a grandson of Sultan Bayezid II on his mother's side. As governor he turned a small market town into the chief city of the province.\n\n## What was endowed\nThe mosque was completed in 1530–31. A madrasa followed in 1537, known as the Kuršumlija for its lead-covered domes, and with it a library. Shops, a covered market and inns were built to pay for them.\n\n## How the deed works\nThe endowment deeds name the services, fix the salaries of the imam and teachers, and appoint an administrator. Income comes from rents; the capital may not be sold.\n\n## Survival\nThe institution outlived the Ottoman state, two world wars and the siege of 1992–95, during which the library's manuscripts were moved from place to place to keep them from the shelling. A new library building opened in 2014.\n\n## Conclusion\nThe case shows why the waqf was the main vehicle of public services in Ottoman cities: it joined a founder's intention to a source of income, under a judge's supervision, with no end date.",
         keywords="waqf, Gazi Husrev-beg, Sarajevo, Bosnia, endowment, library",
         tags=["waqf", "bosnia", "sarajevo", "ottoman", "libraries"],
         sources=[S("Bosnia: A Short History", "Malcolm, Noel. London: Macmillan, 1994."),
                  S("Gazi Husrev-beg Library", "History of the library and its collections.", "https://www.ghb.ba")]),
    dict(author="ahmet_kaplan", co=["ustadha_aisha_rahman"], img="al_azhar",
         title="Women Scholars of Hadith: Transmission and Authority, 700–1500",
         abstract="Biographical dictionaries record thousands of women who heard, taught and certified hadith. This paper summarises what recent scholarship has established about them: a strong presence in the first generations, a decline in the second and third Islamic centuries, and a revival from the fourth century onward, above all in Damascus and Cairo.",
         body="## The record\nThe sources are the biographical dictionaries and the certificates of audition written on manuscripts. Both name women as teachers of men and women alike.\n\n## Decline and revival\nAs hadith study turned into a discipline of long journeys and close scrutiny of narrators, women's share fell. It rose again once the great collections were fixed in writing and a short chain to their compilers became prized: a woman who had heard a book as a child from an aged teacher could offer such a chain late in her life.\n\n## Examples\nKarima al-Marwaziyya (d. 1070) taught the Sahih of al-Bukhari in Makkah. In Damascus Zaynab bint al-Kamal (d. 1339) held certificates from a very large number of teachers, and students travelled to read with her.\n\n## Authority\nThese women were valued for exactly what the discipline valued in anyone: accuracy, a sound chain and a known teacher.\n\n## Conclusion\nThe history is neither one of exclusion nor one of unbroken equality. It moved with the methods of the discipline itself.",
         keywords="hadith, women scholars, muhaddithat, isnad, Damascus",
         tags=["hadith", "women-scholars", "islamic-history", "education"],
         sources=[S("Women and the Transmission of Religious Knowledge in Islam", "Sayeed, Asma. Cambridge: Cambridge University Press, 2013."),
                  S("Al-Muhaddithat: The Women Scholars in Islam", "Nadwi, Mohammad Akram. Oxford: Interface Publications, 2007.")]),
    dict(author="mamosta_hemin", co=["shirin_ahmad"], img=["sulaymaniyah_mosque", "umayyad"],
         title="Mawlana Khalid and the Spread of the Naqshbandi-Khalidi Order from Kurdistan",
         abstract="Khalid al-Shahrazuri (1779–1827), known as Mawlana Khalid, was born in the Qaradagh district near Sulaymaniyah, studied in the hujra schools of Kurdistan, and travelled to Delhi before returning to found the branch of the Naqshbandi order that bears his name. The paper follows his route and asks why the order spread so quickly.",
         body="## Formation\nKhalid followed the usual course of a Kurdish student: from teacher to teacher across the region, then a teaching post in Sulaymaniyah.\n\n## Delhi\nAround 1809 he set out for India and was trained in Delhi in the Mujaddidi line of the Naqshbandi order by Shah Ghulam Ali. He came back with authority to teach.\n\n## Sulaymaniyah, Baghdad, Damascus\nRivalries at home pushed him first to Baghdad and then, in the 1820s, to Damascus, where he died in 1827. By then he had sent deputies across Kurdistan, Anatolia, Syria and Iraq.\n\n## Why it spread\nHistorians point to three things: deputies appointed on merit rather than descent, a firm attachment to the law alongside the path, and a network that crossed tribal and provincial lines.\n\n## Conclusion\nThe Khalidi branch became one of the most widespread Sufi networks of the Ottoman nineteenth century, and its shaykhs remained central to Kurdish religious and social life long after him.",
         keywords="Mawlana Khalid, Naqshbandi, Khalidiyya, Kurdistan, Sulaymaniyah, Sufism",
         tags=["kurdistan", "sufism", "naqshbandi", "islamic-history", "sulaymaniyah"],
         sources=[S("The Naqshbandiyya-Mujaddidiyya in the Ottoman Lands in the Early 19th Century", "Abu-Manneh, Butrus. Die Welt des Islams 22 (1982)."),
                  S("Agha, Shaikh and State: The Social and Political Structures of Kurdistan", "Bruinessen, Martin van. London: Zed Books, 1992.")]),
    dict(author="dr_youssef_benali", co=["prof_mehmet_yildirim"], img=["coffee_cezve", "turkish_coffee"],
         title="Coffee, Sufis and the Public Sphere: From Yemen to Istanbul, 1450–1600",
         abstract="Coffee was first drunk as a beverage in Sufi circles in Yemen in the fifteenth century, to stay awake for night devotions. Within a hundred years it had reached Makkah, Cairo and Istanbul, and created a new kind of public place. The paper reviews the legal debate it caused and why the bans failed.",
         body="## Yemen\nThe earliest reliable reports place the drink among Sufis in Yemen in the middle of the fifteenth century.\n\n## Makkah and Cairo\nBy about 1510 it was known in both cities. In 1511 an official in Makkah, Kha'ir Beg, convened jurists and had it banned; the ban was overturned from Cairo soon afterwards.\n\n## Istanbul\nOttoman chroniclers date the first coffeehouses of Istanbul to the middle of the 1550s, opened by two men from Aleppo and Damascus.\n\n## The legal question\nJurists asked whether coffee intoxicates or harms. Most concluded that it does neither. What worried the authorities was the coffeehouse: a place where people of every rank sat, talked and heard news.\n\n## Conclusion\nThe bans were short and badly kept because they aimed at the gathering rather than the drink. Coffee won because it gave towns a public room that was neither mosque nor market nor home.",
         keywords="coffee, coffeehouse, Yemen, Ottoman, legal debate, public sphere",
         tags=["coffee", "ottoman", "yemen", "social-history", "fiqh"],
         sources=[S("Coffee and Coffeehouses: The Origins of a Social Beverage in the Medieval Near East", "Hattox, Ralph S. Seattle: University of Washington Press, 1985.")]),
    dict(author="dr_zeynep_arslan", co=["rana_baghdadi"], img="abbasid_baghdad",
         title="The House of Wisdom Reconsidered: Translation and Patronage in Abbasid Baghdad",
         abstract="Popular accounts describe the House of Wisdom as a great academy where Greek science was translated into Arabic. The sources say much less. This paper sets out what is actually reported about the Bayt al-Hikma and argues, with recent scholarship, that the translation movement was the work of a whole society of patrons over two centuries.",
         body="## What the sources say\nThe name appears in connection with the caliphs Harun al-Rashid and al-Ma'mun (r. 813–833). The reports describe a palace library with a staff; they do not describe a university.\n\n## Who paid\nTranslations were commissioned by caliphs, viziers, physicians, secretaries and wealthy families such as the Banu Musa. Hunayn ibn Ishaq (d. 873) and his circle worked for private patrons as much as for the court.\n\n## What was translated\nMedicine, astronomy, mathematics and philosophy, from Greek, Syriac, Middle Persian and Sanskrit. The work was selective: it followed the needs of physicians, astronomers and theologians.\n\n## Why it lasted\nA movement that ran from the middle of the eighth century to the end of the tenth cannot be explained by one ruler's taste. It rested on paper, on a large reading public and on steady demand.\n\n## Conclusion\nThe legend of a single institution hides something more impressive: a society that paid for knowledge for two hundred years.",
         keywords="House of Wisdom, Bayt al-Hikma, translation movement, Abbasid, Baghdad",
         tags=["abbasid", "baghdad", "translation", "history-of-science", "libraries"],
         sources=[S("Greek Thought, Arabic Culture: The Graeco-Arabic Translation Movement in Baghdad and Early Abbasid Society", "Gutas, Dimitri. London: Routledge, 1998."),
                  S("Kitab al-Fihrist", "Ibn al-Nadim (10th century), the catalogue of books known in Baghdad.")]),
    dict(author="dr_ahmed_mansour", co=["maryam_khan"], img="alhazen_optics",
         title="Ibn al-Haytham's Optics and the Experimental Method",
         abstract="The Book of Optics, written in Cairo in the early eleventh century, argued that sight happens when light from objects enters the eye, and tested each step by arranged observation. This paper outlines the argument and its passage into Latin, where it shaped the study of vision until Kepler.",
         body="## The problem\nGreek writers disagreed about vision. Some held that the eye sends out rays; others that forms travel from the object to the eye.\n\n## The answer\nIbn al-Haytham (c. 965 – c. 1040) combined the mathematics of rays with the idea that light comes from the object. Every point of a lit object sends light in every direction; the eye receives it.\n\n## Method\nHe built arrangements to test claims: a dark chamber with a small opening to show that light travels in straight lines, and tubes and screens to isolate single rays. He states the conditions, repeats the trial and varies them.\n\n## Into Latin\nThe work was translated around 1200 as De aspectibus and was read by Roger Bacon, Witelo and, later, Kepler.\n\n## Conclusion\nThe book matters for its results, and more for its habit: a claim about nature is to be tested by arranged observation and reasoned from mathematically.",
         keywords="Ibn al-Haytham, optics, Kitab al-Manazir, experiment, history of science",
         tags=["history-of-science", "optics", "ibn-al-haytham", "cairo"],
         sources=[S("The Optics of Ibn al-Haytham, Books I–III: On Direct Vision", "Sabra, A. I. (translation and commentary). London: The Warburg Institute, 1989."),
                  S("Theories of Vision from al-Kindi to Kepler", "Lindberg, David C. Chicago: University of Chicago Press, 1976.")]),
    dict(author="dr_ahmed_mansour", co=["ustadha_aisha_rahman"], img="qalawun",
         title="The Hospital as Endowment: The Bimaristans of Damascus and Cairo",
         abstract="The hospital of Nur al-Din in Damascus, founded in 1154, and the Mansuri hospital of Sultan Qalawun in Cairo, completed in 1284, were paid for entirely by endowments and treated patients without charge. The paper describes how they were organised and what their deeds promised.",
         body="## Foundation\nBoth were acts of rulers, built beside or within a larger complex that held a tomb and a school.\n\n## Organisation\nThe sources describe separate halls for different conditions, a pharmacy, salaried physicians and attendants, and teaching at the bedside.\n\n## The deed\nQalawun's endowment deed opens the hospital to all who come, rich and poor, resident and stranger, and provides food, medicine and care from the income of the endowed property.\n\n## Medicine and charity\nRecent scholarship stresses that these were charitable institutions first. Their purpose was to care for the sick poor, and the medicine practised in them was the learned medicine of the time.\n\n## Conclusion\nThe bimaristan joined three things that modern systems still try to join: trained staff, a secure budget and access without payment.",
         keywords="bimaristan, hospital, waqf, Nur al-Din, Qalawun, medicine",
         tags=["medicine", "waqf", "hospitals", "cairo", "damascus"],
         sources=[S("The Medieval Islamic Hospital: Medicine, Religion, and Charity", "Ragab, Ahmed. Cambridge: Cambridge University Press, 2015."),
                  S("Medieval Islamic Medicine", "Pormann, Peter E. and Savage-Smith, Emilie. Edinburgh: Edinburgh University Press, 2007.")]),
    dict(author="rodi_botan", co=["shirin_ahmad"], img="ishak_pasha",
         title="Ahmad Khani and the Madrasa: Reading Mem û Zîn as a Work of Learning",
         abstract="Ahmad Khani (1650–1707) wrote Mem û Zîn, the best-known work of classical Kurdish literature, at the end of the seventeenth century. He was also a teacher who composed a rhymed Arabic–Kurdish vocabulary for children. This paper reads the poem as the work of a madrasa scholar who chose to write in Kurdish.",
         body="## The author\nKhani lived and taught in the region of Bayazid, today's Doğubayazıt, where his tomb is visited.\n\n## A teacher's books\nHis Nûbihara Biçûkan is a short rhymed vocabulary that helps children pass from Kurdish to Arabic, the language of their later studies. Another short work sets out the creed in Kurdish verse.\n\n## The poem\nMem û Zîn retells a love story from oral tradition in the form of the Persian verse romance. Its prologue follows the conventions of the genre: praise of God, of the Prophet, and reflections on the state of the poet's people and language.\n\n## Why Kurdish\nKhani says plainly that he wrote in Kurdish so that it would not be said the Kurds have no books. The choice was deliberate; he knew Arabic and Persian well.\n\n## Conclusion\nThe poem belongs to the learned tradition of the madrasa as much as to folklore, and shows that tradition making room for the mother tongue.",
         keywords="Ahmad Khani, Mem û Zîn, Kurdish literature, madrasa, Kurmanji",
         tags=["kurdish-literature", "kurdistan", "ahmad-khani", "education", "poetry"],
         sources=[S("Agha, Shaikh and State: The Social and Political Structures of Kurdistan", "Bruinessen, Martin van. London: Zed Books, 1992."),
                  S("Kurdish Culture and Identity", "Kreyenbroek, Philip and Allison, Christine (eds.). London: Zed Books, 1996.")]),
    dict(author="dr_zeynep_arslan", co=["emina_hadzic"], img="samarkand_paper",
         title="Paper Before Print: How Papermaking Changed Islamic Scholarship",
         abstract="Paper reached the Islamic lands from Central Asia in the eighth century and was being made in Baghdad before the century ended. Cheaper than parchment and harder to alter than papyrus, it changed how governments kept records and how scholars wrote, copied and sold books.",
         body="## Arrival\nPapermaking was established in Samarkand in the eighth century. A well-known story ties it to prisoners taken at the battle of Talas in 751; historians treat the story with caution, but not the direction of travel.\n\n## Baghdad\nA paper mill is reported in Baghdad in the 790s, and the chancery of the caliphs moved to paper.\n\n## Books\nWith paper came the stationers' market, professional copyists and private libraries of a size unknown before. Works grew longer; commentaries and dictionaries in many volumes became practical.\n\n## Westward\nPaper mills followed in Syria, Egypt, North Africa and al-Andalus, where the town of Xàtiva was known for its paper, and from there the craft entered Europe.\n\n## Conclusion\nThe flowering of writing between the ninth and thirteenth centuries had many causes. Paper was the material one: it made the written word abundant.",
         keywords="paper, papermaking, manuscripts, Samarkand, Baghdad, book history",
         tags=["manuscripts", "book-history", "paper", "abbasid", "history-of-science"],
         sources=[S("Paper Before Print: The History and Impact of Paper in the Islamic World", "Bloom, Jonathan M. New Haven: Yale University Press, 2001."),
                  S("The Written Word in the Medieval Arabic Lands: A Social and Cultural History of Reading Practices", "Hirschler, Konrad. Edinburgh: Edinburgh University Press, 2012.")]),
    dict(author="sh_yusuf_azhari", co=["dr_reza_hosseini"], img="ulugh_beg_obs",
         title="Maragha and Samarkand: The Observatory as a Research Institution",
         abstract="The observatory founded at Maragha in 1259 under Nasir al-Din al-Tusi, and the one built at Samarkand by Ulugh Beg in the 1420s, were institutions with staff, instruments, a library and a programme of observation lasting years. The paper compares the two and their results.",
         body="## Maragha\nBuilt under Mongol patronage in north-western Iran, the observatory gathered astronomers from several lands. Its tables, the Zij-i Ilkhani, were completed after about twelve years of work.\n\n## New models\nThe Maragha astronomers criticised parts of Ptolemy's planetary theory and devised new mathematical devices, among them the one now called the Tusi couple.\n\n## Samarkand\nUlugh Beg, a ruler who was himself a mathematician, built a three-storey observatory whose main instrument was an enormous meridian arc set into the hill. Its star catalogue, finished in 1437, lists about a thousand stars from fresh observation.\n\n## What made them institutions\nBoth had endowment or state income, a director, a team and a long plan. Their work was collective and cumulative.\n\n## Conclusion\nThe great observatory was an invention of this tradition. It answers the claim that science here was the work of isolated individuals.",
         keywords="observatory, Maragha, Samarkand, Ulugh Beg, Nasir al-Din al-Tusi, astronomy",
         tags=["astronomy", "history-of-science", "samarkand", "central-asia"],
         sources=[S("The Observatory in Islam and Its Place in the General History of the Observatory", "Sayılı, Aydın. Ankara: Turkish Historical Society, 1960."),
                  S("Islamic Science and the Making of the European Renaissance", "Saliba, George. Cambridge, MA: MIT Press, 2007.")]),
    dict(author="ust_fauzan_hakim", co=["ustadha_aisha_rahman"], img="demak_mosque",
         title="Trade, Teachers and Courts: The Coming of Islam to the Malay World",
         abstract="Islam reached the Malay–Indonesian archipelago without conquest, over several centuries. This paper reviews the three channels historians most often name: the Indian Ocean trade, travelling teachers and Sufis, and the conversion of port rulers whose courts then set the example.",
         body="## Evidence\nThe earliest firm evidence comes from northern Sumatra at the end of the thirteenth century: the port state of Samudera-Pasai and the gravestones of its rulers.\n\n## Melaka\nIn the fifteenth century the rulers of Melaka accepted Islam, and the port's place in the spice trade carried the faith, the Malay language and the Arabic-derived Jawi script along the sea routes.\n\n## Java\nOn Java the first Muslim state arose at Demak on the north coast at the end of the fifteenth century. Tradition credits the spread of Islam there to nine teachers, the Wali Songo, and remembers them as using local arts and forms.\n\n## Networks of learning\nFrom the seventeenth century, scholars from the archipelago studied in Makkah and Madinah and returned as teachers, linking local practice to the wider tradition.\n\n## Conclusion\nNo single cause explains the change. Trade opened the door, teachers gave it content, and courts gave it standing.",
         keywords="Islam in Southeast Asia, Samudera-Pasai, Melaka, Demak, Wali Songo",
         tags=["southeast-asia", "indonesia", "malaysia", "islamic-history", "trade"],
         sources=[S("A History of Modern Indonesia since c. 1200", "Ricklefs, M. C. Stanford: Stanford University Press, 4th edition, 2008."),
                  S("The Origins of Islamic Reformism in Southeast Asia", "Azra, Azyumardi. Honolulu: University of Hawai'i Press, 2004.")]),
    dict(author="dr_amina_diallo", co=["mwalimu_juma"], img="kilwa_mosque",
         title="Kilwa and the Swahili Coast: Mosques, Trade and the Indian Ocean",
         abstract="From about the eleventh century the island town of Kilwa Kisiwani, off the coast of today's Tanzania, grew rich on the gold and ivory trade and built in coral stone. Its Great Mosque and the palace of Husuni Kubwa are the largest monuments of the medieval Swahili coast. The paper places them in their commercial world.",
         body="## The coast\nSwahili towns were African towns facing the sea: they spoke a Bantu language, traded with Arabia, Persia and India, and had been Muslim for centuries by the time Kilwa reached its height.\n\n## Gold\nKilwa's wealth came from controlling the trade in gold brought up the coast from Sofala. It struck its own coins.\n\n## The buildings\nThe oldest part of the Great Mosque dates from the eleventh or twelfth century; a large domed extension was added in the fourteenth. Husuni Kubwa, a palace on the cliff, belongs to the reign of Sultan al-Hasan ibn Sulayman in the early fourteenth century.\n\n## A visitor\nIbn Battuta came in 1331 and described a handsome town and a generous, pious sultan.\n\n## Conclusion\nKilwa shows a Muslim urban culture that was fully African and fully part of the Indian Ocean. The ruins were inscribed on the UNESCO World Heritage List in 1981.",
         keywords="Kilwa Kisiwani, Swahili coast, Indian Ocean trade, East Africa, mosque architecture",
         tags=["east-africa", "swahili", "islamic-history", "trade", "architecture"],
         sources=[S("The Swahili: The Social Landscape of a Mercantile Society", "Horton, Mark and Middleton, John. Oxford: Blackwell, 2000."),
                  S("Ruins of Kilwa Kisiwani and Ruins of Songo Mnara", "UNESCO World Heritage Centre, inscription of 1981.", "https://whc.unesco.org/en/list/144")]),
    dict(author="dr_fatima_elfassi", co=["yasmine_benzakour"], img="generalife",
         title="The Books of Farming: Andalusian Agronomy and the 'Green Revolution' Debate",
         abstract="Between the eleventh and thirteenth centuries, writers in al-Andalus produced detailed manuals of agriculture. In 1974 the historian Andrew Watson argued that the early Islamic world saw an agricultural revolution built on new crops and irrigation. This paper presents the manuals and the debate his thesis started.",
         body="## The manuals\nIbn Bassal of Toledo, in the eleventh century, wrote from his own trials in a royal garden. Ibn al-'Awwam of Seville, about a century later, compiled a large Book of Agriculture covering soils, manures, grafting, irrigation and more than five hundred plants.\n\n## Watson's thesis\nWatson held that crops such as sugar cane, rice, cotton, citrus and aubergine spread westward under Muslim rule, and with them summer cropping and better use of water, raising output and population.\n\n## The criticism\nLater historians have shown that several of these crops and techniques were already known in the Mediterranean before Islam, and that the change was more gradual and more local than the word revolution suggests.\n\n## What remains\nThe manuals themselves are not in dispute. They show observant, experimental farming and a learned interest in it.\n\n## Conclusion\nThe careful position is that there was real diffusion and real skill, over a long period, on older foundations.",
         keywords="al-Andalus, agriculture, Ibn al-'Awwam, irrigation, Watson thesis",
         tags=["al-andalus", "agriculture", "history-of-science", "environment"],
         sources=[S("Agricultural Innovation in the Early Islamic World: The Diffusion of Crops and Farming Techniques, 700–1100", "Watson, Andrew M. Cambridge: Cambridge University Press, 1983."),
                  S("Plants and Progress: Rethinking the Islamic Agricultural Revolution", "Decker, Michael. Journal of World History 20, no. 2 (2009).")]),
]

# ─────────────────────────────── covers for the six older questions without one ───────────────────────────────
QUESTION_COVERS = {
    "Is wiping over ordinary cotton socks": ("sadirvan", "16:9"),
    "Do missed prayers from years of neglect": ("prayer_hall", "16:9"),
    "Is zakat due on gold jewellery": ("gold_dinar", "16:9"),
    "Is investing in cryptocurrency": ("bitcoin", "16:9"),
    "Are medicines containing porcine gelatin": ("capsules", "16:9"),
    "Which books should a beginner read to understand the Seerah": ("arabic_books", "16:9"),
}

# ─────────────────────────────── new questions ───────────────────────────────
# (asker, title, body, tags, (image key, ratio), [(who answers, text), …])
NEW_QUESTIONS = [
    ("noor_fatima", "Is the Taj Mahal a mosque? What exactly is it?",
     "I keep seeing it listed among famous mosques. Is that right?",
     ["taj-mahal", "architecture", "mughal", "history"], (["taj_mahal", "taj"], "16:9"),
     [("yasmine_benzakour", "It is a tomb. The Mughal emperor Shah Jahan built it at Agra for his wife Mumtaz Mahal, who died in 1631; the main building was finished in the 1640s and the whole complex around 1653. The complex does include a mosque, the red sandstone building on the west side, with a matching guest hall on the east for symmetry."),
      ("dr_tariq_mehmood", "That mosque is still used. This is why the site is closed to general visitors on Fridays and open only to those attending the Friday prayer. So the list is half right: there is a mosque at the Taj Mahal, but the famous white building is a mausoleum.")]),
    ("siti_rahmah", "Why does the Great Mosque of Xi'an look like a Chinese temple?",
     "There is no dome and no tall minaret in the photographs. How is it a mosque?",
     ["china", "architecture", "mosque", "history"], (["xian_mosque", "xian"], "16:9"),
     [("yasmine_benzakour", "Because it was built by Chinese Muslims in the building language they knew. Tradition dates the first mosque on the site to 742; what stands today is mostly from the Ming period and later. It is a sequence of courtyards with timber halls and tiled roofs, and a pavilion serves in place of a minaret."),
      ("maryam_rostami", "What makes it a mosque is the plan and the use. The courtyards run from east to west so that the prayer hall at the end faces Makkah, there is a mihrab and a minbar, and the Arabic inscriptions are written in a Chinese brush style. A mosque needs a clean place facing the qibla; domes and minarets are regional habits.")]),
    ("huda_salem", "Why does the Sheikh Lotfollah Mosque in Isfahan have no minaret and no courtyard?",
     "I am an architect and this puzzled me on the drawings.",
     ["isfahan", "architecture", "safavid", "mosque"], ("lotfollah", "16:9"),
     [("dr_reza_hosseini", "It was a private mosque for the court of Shah Abbas I, built between 1603 and 1619 on the royal square. There was no congregation to call and no crowd to hold, so it needs neither a minaret nor a courtyard."),
      ("maryam_rostami", "Look at the entrance on your drawing. The façade lines up with the square, but the square does not face Makkah, so a bent corridor turns you through the angle before you step under the dome. Inside, the light from the drum windows makes a bright streak on the dome that people compare to a peacock's tail.")]),
    ("sana_malik", "What makes the Wazir Khan Mosque in Lahore special?",
     "I grew up near it and never learned its story.",
     ["lahore", "pakistan", "architecture", "mughal"], ("wazir_khan", "16:9"),
     [("dr_tariq_mehmood", "It was built between 1634 and 1641, in the reign of Shah Jahan, by the governor of Punjab known as Wazir Khan, who had been a court physician. It stands inside the Walled City near the Delhi Gate, with a row of shops built into it whose rent supported the mosque."),
      ("ayesha_siddiqui", "It is the tile work people come for. Almost every surface is covered with glazed tile mosaic and painted plaster in floral and calligraphic designs. The mosque and the square in front of it have been under careful conservation in recent years, so it is a good time to go back and look up.")]),
    ("sara_yilmaz", "Why is Chefchaouen painted blue?",
     "Every guide gives a different reason. Is any of them documented?",
     ["morocco", "chefchaouen", "history", "travel"], (["chefchaouen_blue", "chefchaouen"], "16:9"),
     [("dr_youssef_benali", "The honest answer is that no single reason is documented. The town was founded in 1471 as a mountain fortress and later took in Muslim and Jewish families leaving al-Andalus. The blue wash is often credited to Jewish residents, especially in the 1930s, but the evidence is thin."),
      ("yasmine_benzakour", "The other explanations you hear are practical: lime wash tinted blue is said to keep houses cool and insects away. Today the colour is also kept up because visitors come for it. Treat each story as a tradition, not as a record.")]),
    ("amadou_diop", "Can non-Muslims visit the Hassan II Mosque in Casablanca?",
     "I am taking a school group to Morocco and some pupils are not Muslim.",
     ["morocco", "casablanca", "mosque", "travel"], ("hassan2", "16:9"),
     [("dr_youssef_benali", "Yes. It is one of the few mosques in Morocco that receives non-Muslim visitors, on guided tours at set hours outside the prayer times. Check the hours before you travel; they change in Ramadan and on Fridays."),
      ("dr_fatima_elfassi", "A few facts for your pupils: it was completed in 1993, part of it stands over the Atlantic, and its minaret, about 210 metres, is among the tallest in the world. Ask everyone to dress modestly and to take their shoes off at the door; bags for shoes are handed out.")]),
    ("bilal_jalloh", "What is the Great Mosque of Djenné made of, and how does it survive the rains?",
     "It looks like it would wash away.",
     ["mali", "djenne", "architecture", "west-africa"], ("djenne", "16:9"),
     [("dr_amina_diallo", "Sun-dried mud bricks, mud mortar and a mud plaster. It is the largest building of its kind in the world. The present mosque dates from 1907, on the site of much older ones."),
      ("amadou_diop", "It survives because the town repairs it every year. Before the rains the whole community replasters the walls in a one-day festival; the wooden beams that stick out of the walls are the permanent scaffolding for that work. The old town has been a UNESCO World Heritage Site since 1988.")]),
    ("jiyan_demir", "What happened to Hasankeyf and its monuments?",
     "My grandparents talk about the town on the Tigris. Is anything left to see?",
     ["hasankeyf", "türkiye", "heritage", "kurdistan"], ("hasankeyf", "16:9"),
     [("emre_celik", "The old town is under water. The reservoir of the Ilısu Dam began to fill in 2019 and the lower town was flooded in 2020. Before that, several monuments were moved to a new site on higher ground, beginning with the tomb of Zeynel Bey in 2017; they now stand in a culture park beside the new town."),
      ("rodi_botan", "The upper citadel on the rock still rises above the water, and boats take visitors past it. The move saved some buildings and lost their setting, and the decision was widely criticised. If you go, go with your grandparents' stories; they are part of the record now.")]),
    ("idris_bello", "Why does Jakarta's Istiqlal Mosque stand opposite a cathedral?",
     "I saw the two buildings face to face in a documentary.",
     ["indonesia", "jakarta", "mosque", "coexistence"], ("istiqlal", "16:9"),
     [("ust_fauzan_hakim", "The site was chosen on purpose, as a sign of the harmony the new republic hoped for. Istiqlal means independence. The design competition of 1955 was won by Friedrich Silaban, an architect who was a Christian, and the mosque opened in 1978."),
      ("siti_rahmah", "It is the national mosque and the largest in Southeast Asia. On big feast days each building lends its car park to the other's worshippers, and a pedestrian tunnel now links the two. Pupils in my classes are always surprised to learn who the architect was.")]),
    ("yusuf_ahmed", "Why do people in Türkiye drink more tea than coffee?",
     "Turkish coffee is famous, but everyone I met in Istanbul was drinking tea.",
     ["türkiye", "tea", "culture", "history"], ("turkish_tea_img", "16:9"),
     [("ali_demir", "Coffee is the older drink, but it had to be imported, and it became expensive in the twentieth century. Tea could be grown at home: the state encouraged planting around Rize on the eastern Black Sea coast from the 1920s, and by the middle of the century tea was cheap and everywhere."),
      ("meryem_koc", "So coffee stayed for guests and occasions, and tea became the drink of the whole day, served in the small tulip-shaped glass from a double pot. Per person, Türkiye is among the biggest tea drinkers in the world.")]),
    ("zainab_tounsi", "Was the House of Wisdom in Baghdad a real library?",
     "Some books describe a huge academy; others say almost nothing is known. Which is it?",
     ["baghdad", "abbasid", "libraries", "history-of-science"], ("mustansiriya", "16:9"),
     [("dr_zeynep_arslan", "It was real, but smaller than the legend. The reports connect it with the Abbasid caliphs Harun al-Rashid and al-Ma'mun and describe a palace library with staff. They do not describe a university with lecture halls."),
      ("rana_baghdadi", "The translation of Greek, Persian and Indian science into Arabic was paid for by many patrons over two hundred years, not by one building. The photograph shows a different and later institution, the Mustansiriyya school, founded in the thirteenth century, which you can still visit in Baghdad.")]),
    ("maryam_khan", "How did Muslims know the prayer times before clocks?",
     "My phone tells me to the minute. What did people do for a thousand years?",
     ["prayer-times", "astronomy", "history-of-science"], ("astrolabe", "16:9"),
     [("sh_yusuf_azhari", "By the sun. The daytime prayers are defined by the sun's position and the length of shadows, and the evening and dawn prayers by twilight, so anyone can observe them. Scholars added tables for each city that gave the times through the year."),
      ("dr_reza_hosseini", "From the thirteenth century the large mosques employed a timekeeper, the muwaqqit, a trained astronomer who used sundials, quadrants and astrolabes like the one in the photograph. Ibn al-Shatir, one of the great astronomers of the fourteenth century, held that post at the Umayyad Mosque in Damascus.")]),
    ("rawand_karim", "Why are there so many styles of Arabic calligraphy?",
     "Kufic, naskh, thuluth, nasta'liq: are they different alphabets?",
     ["calligraphy", "arabic", "art", "manuscripts"], ("kufic_folio", "16:9"),
     [("zehra_aksoy", "One alphabet, many hands, each made for a job. Angular Kufic served the earliest manuscripts and inscriptions. The rounded scripts were given fixed proportions in Baghdad from the tenth century, in the tradition of Ibn Muqla and Ibn al-Bawwab. Naskh became the hand for copying books; thuluth, larger and more elastic, the hand for headings and buildings."),
      ("nour_idris", "Later regions added their own: nasta'liq for Persian and Urdu poetry, diwani for Ottoman state documents, ruq'a for everyday handwriting. A calligrapher learns them one by one from a teacher and receives a licence at the end, much like any other discipline.")]),
    ("emina_hadzic", "What should a first-time visitor know before entering a mosque in Türkiye?",
     "Friends are visiting Istanbul and want to behave correctly.",
     ["türkiye", "mosque", "etiquette", "travel"], ("sultanahmet_interior", "16:9"),
     [("ahmet_kaplan", "Shoes come off at the door. Dress modestly: shoulders and knees covered, and women cover their hair; the large mosques lend scarves. Avoid the prayer times, above all Friday at midday, and never walk in front of someone who is praying."),
      ("emre_celik", "Keep voices low, ask before photographing people, and do not use flash. Most mosques charge nothing, and a few historic ones have separate arrangements for visitors, so check before you go. Your friends will be welcome; people are pleased when a guest takes an interest.")]),
    ("karim_nasser", "Who was Ibn Battuta, and how far did he really travel?",
     "Is the figure of 120,000 kilometres reliable?",
     ["ibn-battuta", "travel", "history", "morocco"], ("tangier", "16:9"),
     [("dr_youssef_benali", "He was born in Tangier in 1304 and left at twenty-one for the pilgrimage. He did not come home for about twenty-four years, and then set out again for al-Andalus and Mali. He served as a judge in Delhi and in the Maldives. His account was dictated in Fez in the 1350s to a court secretary, Ibn Juzayy."),
      ("dr_amina_diallo", "Estimates of the distance are around 117,000 kilometres, and the order of magnitude is sound. Scholars doubt some sections, especially the journey to China and the far north, parts of which seem to draw on other writers. For West and East Africa he remains one of the few eyewitnesses we have.")]),
    ("bilal_jalloh", "How should I start learning Arabic to read classical texts?",
     "I can read the script but understand very little. I have about an hour a day.",
     ["arabic", "learning", "education"], ("chinguetti_library", "16:9"),
     [("sh_tahar_bensalah", "Give most of that hour to grammar and to reading, a little to vocabulary. The traditional path begins with a short primer on syntax, such as the Ajurrumiyya, learned with a teacher, and a matching one on word forms. Short and complete is better than long and abandoned."),
      ("siti_rahmah", "From the first week, read real sentences with the vowels marked, and write out the words you meet again and again. A good dictionary arranged by roots will teach you how the language builds its words. One hour every day for two years will take you further than you expect.")]),
    ("ali_demir", "Why do some old mosques not point exactly at Makkah?",
     "The mosque of Córdoba faces well south of the true direction. Was that a mistake?",
     ["qibla", "astronomy", "architecture", "history-of-science"], ("cordoba_mihrab", "16:9"),
     [("sh_yusuf_azhari", "Often it was a different method, not a mistake. Before mathematical geography was widely used, the direction was fixed by the rising and setting points of the sun and stars, by the cardinal directions, or by the practice of the first generation in that land. Exact calculation came later, from the ninth century onward."),
      ("yasmine_benzakour", "Builders also had to fit a mosque into streets and plots that were already there. For those far from Makkah, many jurists held that facing its general direction is what is required. For how this applies to a particular mosque, ask a scholar where you live.")]),
    ("meryem_koc", "How did coffee travel from Yemen to the rest of the world?",
     "I teach a class on everyday things and their histories.",
     ["coffee", "yemen", "history", "trade"], ("sanaa", "16:9"),
     [("prof_mehmet_yildirim", "As a drink it begins among Sufis in Yemen in the fifteenth century, who used it to stay awake at night. It was in Makkah and Cairo by about 1510 and in Istanbul by the 1550s, where the first coffeehouses opened. Jurists argued about it for a generation and most allowed it."),
      ("karim_nasser", "For a long time the beans left through the Yemeni port of Mocha, which is why the name stuck. In the seventeenth century coffeehouses opened in Venice, Oxford and London, and European companies carried the plant to Java and then the Americas. Your class can follow one cup across four continents.")]),
    ("sara_yilmaz", "What is Newroz, and how is it celebrated in Kurdistan?",
     "A Kurdish classmate invited me to a celebration in March.",
     ["newroz", "kurdistan", "culture", "spring"], ("newroz_akre", "16:9"),
     [("shirin_ahmad", "It is the new year at the spring equinox, on or about 21 March, kept across Kurdistan, Iran, Afghanistan, Central Asia and beyond. For Kurds it carries the story of Kawa the blacksmith, who freed his people from a tyrant and lit a fire on the mountain to announce it."),
      ("rodi_botan", "Expect fire, colour and dancing. People wear traditional dress and go out to the hills; in the town of Akre a long line of torches climbs the mountain at dusk. Go, eat, and learn a step or two of the dance."),
      ("mamosta_hemin", "A short note, since people ask: scholars differ about occasions other than the two feasts, and many in Kurdistan treat Newroz as a custom of the people and of the season. For your own practice, ask a scholar you trust.")]),
    ("ayesha_siddiqui", "Why is Bukhara so important in the history of Islamic learning?",
     "The name comes up in every field I read about.",
     ["bukhara", "central-asia", "education", "islamic-history"], ("bukhara_kalan", "16:9"),
     [("ahmet_kaplan", "For students of hadith the first reason is one man: Imam al-Bukhari was born there in 810. The city was already a centre of study, and it stayed one for a thousand years."),
      ("dr_reza_hosseini", "Under the Samanid rulers of the ninth and tenth centuries it was a capital of both Arabic scholarship and the new Persian literature; Ibn Sina was born nearby. Later the Naqshbandi order took shape around it. The Kalan minaret of 1127 still stands, and the Mir-i Arab school across the square, built in the sixteenth century, still teaches.")]),
    ("mwalimu_juma", "How did Islam reach Indonesia, the country with the most Muslims?",
     "There was no conquest. So how?",
     ["indonesia", "islamic-history", "southeast-asia", "trade"], ("menara_kudus", "16:9"),
     [("ust_fauzan_hakim", "By sea, and slowly. Muslim merchants had sailed these waters for centuries. The first Muslim port state we can date is in northern Sumatra at the end of the thirteenth century; Melaka followed in the fifteenth, and the north coast of Java soon after."),
      ("ustadha_aisha_rahman", "Teachers mattered as much as traders. Java remembers nine of them, the Wali Songo, who taught through local arts and forms. The old mosque tower at Kudus in the photograph is built in the brick style of the older temples: a picture of how the faith settled in without erasing what it found.")]),
]

# ─────────────────────────────── captions for the extra reels ───────────────────────────────
# clip key → (author, caption). Only clips that were downloaded AND looked at are listed in reels_2026_12b.json.
NEW_REELS = {
    # cut from other parts of source videos that were already on disk (seed_fetch_2026_12b.py --local)
    "camlica_courtyard": ("ali_demir", "The courtyard of the Çamlıca Mosque, Istanbul, on a clear day. #Istanbul #Çamlıca"),
    "camlica_interior": ("zehra_aksoy", "Inside the Çamlıca Mosque: the mihrab, the coloured glass and the great ring of lights. #Istanbul #Architecture"),
    "bursa_ulucami_inside": ("meryem_koc", "Bursa's Grand Mosque from the inside: the fountain under the dome, then the city at night. #Bursa #UluCami"),
    # clips from Wikimedia Commons, each one looked at before it was captioned (2026-12-29); credits in MEDIA_SOURCES.md
    "istanbul_2": ("zehra_aksoy", "Leaving the pier: the wake of a Bosphorus ferry. #Istanbul #Bosphorus"),
    "istanbul_3": ("meryem_koc", "The Dolmabahçe Mosque seen from the water on a winter day. #Istanbul #Bosphorus"),
    "istanbul_5": ("ali_demir", "A ferry passing Haydarpaşa station, seen from the Kadıköy pier. #Istanbul #Kadıköy"),
    "turkey": ("ahmet_kaplan", "Balloons at first light over the valleys of Cappadocia. #Cappadocia #Türkiye"),
    "sarajevo_2": ("emina_hadzic", "An old stone bridge over the Miljacka in Sarajevo. #Sarajevo #Bosnia"),
    "mostar_2": ("emina_hadzic", "The green Neretva running through Mostar, seen from a bridge. #Mostar #Bosnia"),
    "morocco": ("yasmine_benzakour", "A slow walk through a lane of the old medina of Fes. #Fes #Morocco"),
    "morocco_2": ("yasmine_benzakour", "Imi n'Ifri, the natural bridge near Demnate in the Atlas foothills. #Morocco #Nature"),
    "iran": ("maryam_rostami", "Evening lights on the old Cheshmeh Kileh bridge in Tonekabon. #Iran #Bridges"),
    "indonesia": ("siti_rahmah", "The floating market of Lok Baintan, South Kalimantan, early in the morning. #Indonesia #Market"),
    "indonesia_2": ("siti_rahmah", "Working the terraces in the mist. #Indonesia #Farming"),
    "pakistan_2": ("dr_reza_hosseini", "The eastern Hindu Kush from the air, snow on every ridge. #HinduKush #Mountains"),
    "andalusia": ("huda_salem", "A quiet fountain in the Santa Cruz quarter of Seville, beside the walls of the Alcázar. #Seville #Andalusia"),
    "tanzania": ("bilal_jalloh", "A local boat waiting for passengers on the Tanzanian shore. #Tanzania #EastAfrica"),
}
