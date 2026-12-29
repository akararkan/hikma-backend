# -*- coding: utf-8 -*-
"""
Extra accounts for seed_multilingual.py — people who write in Turkish, Kurdish
(Sorani and Kurmanji), Arabic, Persian, Urdu, Indonesian, French, Bosnian,
Swahili and Hausa. Everyone is invented for demo purposes.

Registration takes Latin names (the sign-up form), the profile then carries the
name and the bio in the person's own language and script.

The profile language switch of the backend knows only AR, CKB and EN, so people
who write in any other language are stored as EN there.

row: key, fname, lname, username, role, display name, title, institution, location, bio, madhhab, topics, profile language
"""

PEOPLE = [
    # ── Türkçe ───────────────────────────────────────────────────────────
    ("ahmet_hoca", "Ahmet", "Kaplan", "ahmet_kaplan", "SCHOLAR",
     "Doç. Dr. Ahmet Kaplan", "Hadis Öğretim Üyesi", "Ankara Üniversitesi İlahiyat Fakültesi", "Ankara, Türkiye",
     "Hadis usulü ve rical ilmi üzerine çalışıyorum. Derste de, burada da kaynağıyla konuşmaya çalışırım: sahih olanı zayıf olandan ayırmak bir emanettir.",
     "Hanafi", ["Hadith", "Ilm al-Rijal", "Islamic Education"], "en"),
    ("zehra", "Zehra", "Aksoy", "zehra_aksoy", "USER",
     "Zehra Aksoy", "Hattat ve Ebru Sanatçısı", "", "İstanbul, Türkiye",
     "Kamış kalemle sülüs ve nesih yazıyorum, suyun üstüne ebru çalışıyorum. Her harfin bir nefesi vardır; önce nefes, sonra kalem.",
     "Hanafi", [], "en"),
    ("emre", "Emre", "Çelik", "emre_celik", "USER",
     "Emre Çelik", "Gezi Yazarı ve Fotoğrafçı", "", "Edirne, Türkiye",
     "Anadolu ve Balkanlar'daki camileri, hanları, köprüleri ve çeşmeleri geziyorum. Mimar Sinan'ın izinde bir defter, bir fotoğraf makinesi.",
     "Hanafi", [], "en"),
    ("meryem", "Meryem", "Koç", "meryem_koc", "USER",
     "Meryem Koç", "Edebiyat Öğretmeni", "", "Kayseri, Türkiye",
     "Yunus'tan Yahya Kemal'e Türk şiirini öğrencilerime sevdirmeye çalışıyorum. Bir beyit, bir fincan çay.",
     "Hanafi", [], "en"),

    # ── کوردی سۆرانی ─────────────────────────────────────────────────────
    ("shirin", "Shirin", "Ahmad", "shirin_ahmad", "RESEARCHER",
     "شیرین ئەحمەد", "توێژەر لە ئەدەب و مێژووی کوردی", "زانکۆی سلێمانی", "سلێمانی، هەرێمی کوردستان",
     "لەسەر دەستنووسە کوردییەکان و ئەدەبی کلاسیکی کوردی کار دەکەم. هەر دەستنووسێک چیرۆکێکی هەیە کە چاوەڕێی خوێندنەوەیە.",
     "Shafi'i", ["Manuscript Studies", "Islamic History"], "ckb"),
    ("aram", "Aram", "Jabbar", "aram_jabbar", "USER",
     "ئارام جەبار", "ڕۆژنامەنووس", "", "هەولێر، هەرێمی کوردستان",
     "ڕۆژنامەنووسی ڕۆژانەی هەولێرم؛ دەنووسم لەسەر شار، کەلتوور و خەڵکی ئاسایی. قەڵا هەمیشە لە پشت هەموو وێنەیەکمەوەیە.",
     "Shafi'i", [], "ckb"),
    ("dyar", "Dyar", "Saeed", "dyar_saeed", "USER",
     "دیار سەعید", "خەتات و وێنەکێش", "", "دهۆک، هەرێمی کوردستان",
     "خەتاتی عەرەبی و کوردی دەکەم. هەر ڕێزێکی نووسین دەرگایەکە بۆ وشەیەکی جوان.",
     "Shafi'i", [], "ckb"),

    # ── Kurmancî ─────────────────────────────────────────────────────────
    ("rodi", "Rodî", "Botan", "rodi_botan", "SCHOLAR",
     "Mamoste Rodî Botan", "Mamosteyê Zimanê Kurdî û Edebiyata Klasîk", "Zanîngeha Dihokê", "Dihok, Herêma Kurdistanê",
     "Ez edebiyata klasîk a kurdî dixwînim û hîn dikim: Ehmedê Xanî, Melayê Cizîrî, Feqiyê Teyran. Zimanê me xaniyek e, em hemû tê de dijîn.",
     "Shafi'i", ["Arabic Language", "Islamic Education"], "en"),
    ("jiyan", "Jiyan", "Demir", "jiyan_demir", "USER",
     "Jiyan Demir", "Xwendekara Dîrokê", "", "Amed (Diyarbakır)",
     "Li Amedê dîrokê dixwînim. Dîwarên bajêr, mizgeftên kevn û çîrokên bapîrên me.",
     "Shafi'i", [], "en"),

    # ── العربية ──────────────────────────────────────────────────────────
    ("sh_samir", "Samir", "al-Khatib", "sh_samir_alkhatib", "SCHOLAR",
     "د. سمير الخطيب", "أستاذ التفسير وعلوم القرآن", "الجامعة الأردنية", "عمّان، الأردن",
     "أدرّس التفسير وعلوم القرآن. أحبّ أن أقرّب كلام الله إلى القلوب بلغة بسيطة ودليل واضح.",
     "Shafi'i", ["Tafsir", "Quranic Sciences", "Arabic Language"], "ar"),
    ("nour", "Nour", "Idris", "nour_idris", "USER",
     "نور الهدى إدريس", "خطّاطة ومصمّمة", "", "بيروت، لبنان",
     "أكتب الثلث والديواني والكوفي، وأصمّم بالخط العربي. الحرف العربي كائن حيّ.",
     "Shafi'i", [], "ar"),
    ("hamad", "Hamad", "al-Kuwari", "hamad_alkuwari", "USER",
     "حمد الكواري", "مدرّب تجويد", "", "الدوحة، قطر",
     "أعلّم أحكام التجويد للمبتدئين، وأتلقّى القراءة عن أهلها. «وَرَتِّلِ الْقُرْآنَ تَرْتِيلًا».",
     "Hanbali", [], "ar"),
    ("rana", "Rana", "al-Baghdadi", "rana_baghdadi", "USER",
     "رنا البغدادي", "أمينة مكتبة", "", "بغداد، العراق",
     "أمينة مكتبة وعاشقة لشارع المتنبي. الجمعة عندي يوم الكتب.",
     "Shafi'i", [], "ar"),

    # ── فارسی ────────────────────────────────────────────────────────────
    ("dr_reza", "Reza", "Hosseini", "dr_reza_hosseini", "RESEARCHER",
     "دکتر رضا حسینی", "پژوهشگر ادبیات عرفانی", "دانشگاه شیراز", "شیراز، ایران",
     "در مثنوی، گلستان و دیوان حافظ پژوهش می‌کنم. شعر فارسی خانه‌ای است که هنوز در آن زندگی می‌کنیم.",
     "Shafi'i", ["Islamic History", "Comparative Religion"], "en"),
    ("maryam_fa", "Maryam", "Rostami", "maryam_rostami", "USER",
     "مریم رستمی", "عکاس معماری", "", "اصفهان، ایران",
     "از مسجدها و بازارهای اصفهان عکس می‌گیرم. نور صبح روی کاشی‌ها بهترین استاد من است.",
     "Shafi'i", [], "en"),

    # ── اردو ─────────────────────────────────────────────────────────────
    ("dr_tariq", "Tariq", "Mehmood", "dr_tariq_mehmood", "SCHOLAR",
     "ڈاکٹر طارق محمود", "استاذِ تفسیر و حدیث", "جامعہ پنجاب", "لاہور، پاکستان",
     "تفسیر اور علومِ حدیث پڑھاتا ہوں۔ کوشش ہوتی ہے کہ بات آسان اردو میں اور حوالے کے ساتھ ہو۔",
     "Hanafi", ["Tafsir", "Hadith", "Islamic Education"], "en"),
    ("ayesha", "Ayesha", "Siddiqui", "ayesha_siddiqui", "USER",
     "عائشہ صدیقی", "شاعرہ اور معلمہ", "", "کراچی، پاکستان",
     "اردو ادب پڑھاتی ہوں اور کبھی کبھی شعر کہتی ہوں۔ اقبال اور غالب میرے دو دریچے ہیں۔",
     "Hanafi", [], "en"),

    # ── Bahasa Indonesia ─────────────────────────────────────────────────
    ("fauzan", "Fauzan", "Hakim", "ust_fauzan_hakim", "SCHOLAR",
     "Ustaz Dr. Fauzan Hakim", "Dosen Tafsir dan Ilmu Al-Qur'an", "UIN Syarif Hidayatullah", "Jakarta, Indonesia",
     "Mengajar tafsir dan ilmu Al-Qur'an. Islam di Nusantara tumbuh lewat pesantren, pasar, dan pelabuhan; saya senang menceritakannya.",
     "Shafi'i", ["Tafsir", "Quranic Sciences", "Islamic History"], "en"),
    ("siti", "Siti", "Rahmah", "siti_rahmah", "USER",
     "Siti Rahmah", "Guru Bahasa Arab", "", "Yogyakarta, Indonesia",
     "Guru bahasa Arab di sebuah pesantren putri. Banyak kata sehari-hari kita ternyata datang dari Arab.",
     "Shafi'i", [], "en"),

    # ── Français ─────────────────────────────────────────────────────────
    ("amadou", "Amadou", "Diop", "amadou_diop", "USER",
     "Amadou Diop", "Enseignant d'histoire", "", "Dakar, Sénégal",
     "Professeur d'histoire à Dakar. Du Sahel à l'Atlantique, l'islam a laissé des bibliothèques entières.",
     "Maliki", [], "en"),
    ("yasmine", "Yasmine", "Benzakour", "yasmine_benzakour", "USER",
     "Yasmine Benzakour", "Doctorante en histoire de l'art islamique", "", "Casablanca, Maroc",
     "Je prépare une thèse sur les minarets du Maghreb. Entre Casablanca et Paris, un carnet de croquis toujours dans le sac.",
     "Maliki", [], "en"),

    # ── Bosanski ─────────────────────────────────────────────────────────
    ("emina", "Emina", "Hadžić", "emina_hadzic", "USER",
     "Emina Hadžić", "Bibliotekarka", "", "Sarajevo, Bosna i Hercegovina",
     "Radim u biblioteci, a vikendom šetam Baščaršijom. Bosanska kafa, rahat-lokum i dobra knjiga.",
     "Hanafi", [], "en"),

    # ── Kiswahili and Hausa ──────────────────────────────────────────────
    ("juma", "Juma", "Said", "mwalimu_juma", "USER",
     "Mwalimu Juma Said", "Mwalimu wa Kiswahili", "", "Unguja, Zanzibar",
     "Ninafundisha Kiswahili na historia ya Pwani ya Afrika Mashariki. Lugha yetu ni daraja kati ya bahari na bara.",
     "Shafi'i", [], "en"),
]

# People who already exist (see people.py) and now also write in their own language.
# username -> what they speak, for the engagement phase.
LANGUAGE_OF = {
    # Türkçe
    "ahmet_hoca": "tr", "zehra": "tr", "emre": "tr", "meryem": "tr", "ali": "tr", "sara": "tr", "selin": "tr",
    "dr_zeynep": "tr", "dr_mehmet": "tr", "bosphorus": "tr", "dr_elif": "tr",
    # Sorani
    "shirin": "ckb", "aram": "ckb", "dyar": "ckb", "rawand": "ckb", "mamosta_hemin": "ckb",
    # Kurmancî
    "rodi": "ku", "jiyan": "ku",
    # Arabic
    "sh_samir": "ar", "nour": "ar", "hamad": "ar", "rana": "ar", "sh_abdullah": "ar", "sh_khalil": "ar",
    "sh_yusuf": "ar", "dr_fatima": "ar", "karim": "ar", "huda": "ar", "zainab": "ar", "hamza": "ar",
    "dr_hassan": "ar", "dr_youssef": "ar", "sh_tahar": "ar",
    # Persian, Urdu
    "dr_reza": "fa", "maryam_fa": "fa", "dr_tariq": "ur", "ayesha": "ur", "noor": "ur", "maryam": "ur",
    # others
    "fauzan": "id", "siti": "id", "amadou": "fr", "yasmine": "fr", "emina": "bs", "juma": "sw", "idris": "ha",
}
