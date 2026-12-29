# -*- coding: utf-8 -*-
"""
The topic hierarchy of the seed, follows, and which topics each paper and
question is filed under.

Groups are created by the admin. The 24 subject topics that ship with the
database are moved under their group. The Muslim-world topics are new: most
are created by the admin, two arrive through the proposal workflow (proposed
by a scholar, approved by the admin) and one proposal is left waiting so the
admin review screen has something in it.
"""

# group English name, Arabic, Kurdish, description, [existing topics moved under it]
GROUPS = [
    ("Qur'an & Hadith", "القرآن والحديث", "قورئان و فەرموودە",
     "The revealed sources and the sciences that read and transmit them.",
     ["Tafsir", "Quranic Sciences", "Hadith", "Ilm al-Rijal", "Isnad Criticism"]),
    ("Law & Legal Theory", "الفقه وأصوله", "فیقھ و بنەماکانی",
     "Rulings, the methods that derive them, and the purposes behind them.",
     ["Fiqh", "Usul al-Fiqh", "Maqasid al-Shariah", "Legal Maxims"]),
    ("Creed & Thought", "العقيدة والفكر", "بیروباوەڕ و هزر",
     "Belief, theology and the comparative study of religions.",
     ["Aqidah", "Comparative Religion"]),
    ("History & Heritage", "التاريخ والتراث", "مێژوو و میرات",
     "The Prophet's life, Muslim history, and the written heritage that records it.",
     ["Seerah", "Islamic History", "Ottoman Studies", "Manuscript Studies", "Codicology"]),
    ("Economy & Finance", "الاقتصاد والمال", "ئابووری و دارایی",
     "Trade, banking, zakat and the economics of the Muslim world.",
     ["Islamic Finance", "Contemporary Muamalat"]),
    ("Medicine & Ethics", "الطب والأخلاق", "پزیشکی و ئاکار",
     "Where clinical practice meets the Shariah.",
     ["Medical Ethics", "Bioethics"]),
    ("Language, Education & Society", "اللغة والتعليم والمجتمع", "زمان و پەروەردە و کۆمەڵگا",
     "Arabic, teaching, and the study of Muslim societies and their texts.",
     ["Arabic Language", "Islamic Education", "Digital Humanities", "Literary Analysis"]),
    ("Muslim World Affairs", "شؤون العالم الإسلامي", "کاروباری جیهانی ئیسلامی",
     "Politics, diplomacy and society across Muslim-majority countries.",
     []),
]

# new topics under "Muslim World Affairs", created directly by the admin
WORLD_TOPICS = [
    ("Türkiye", "تركيا", "تورکیا", "Turkish politics, diplomacy, the presidency and the foreign ministry."),
    ("Palestine & Jerusalem", "فلسطين والقدس", "فەلەستین و قودس", "Al-Quds, Al-Aqsa, Gaza and the West Bank."),
    ("Pakistan", "باكستان", "پاکستان", "Politics, economy and religious life in Pakistan."),
    ("Saudi Arabia & Hajj", "السعودية والحج", "سعودیە و حەج", "The Two Holy Mosques, the Hajj and the Gulf."),
    ("North Africa", "شمال أفريقيا", "باکووری ئەفریقا", "Egypt, Libya, Tunisia, Algeria, Morocco, Sudan and Mauritania."),
]

# (proposer key, English, Arabic, Kurdish, description, decision) — through the proposal workflow
PROPOSALS = [
    ("dr_elif", "Diplomacy & International Law", "الدبلوماسية والقانون الدولي", "دیپلۆماسی و یاسای نێودەوڵەتی",
     "Mediation, treaties, courts and the law between states.", "approve"),
    ("dr_amina", "Humanitarian Affairs", "الشؤون الإنسانية", "کاروباری مرۆیی",
     "Relief, displacement, famine and reconstruction.", "approve"),
    ("dr_hassan", "Water & Environment", "المياه والبيئة", "ئاو و ژینگە",
     "Water rights, climate and the environment in Islamic law and policy.", "pending"),
]

# tag → topic. A paper or question gets the topics of its tags (at most three).
TAG_TOPICS = {
    "türkiye": "Türkiye", "hakan-fidan": "Türkiye", "ibrahim-kalin": "Türkiye", "intelligence": "Türkiye",
    "diyanet": "Türkiye", "diplomacy": "Diplomacy & International Law", "mediation": "Diplomacy & International Law",
    "foreign-policy": "Diplomacy & International Law", "international-law": "Diplomacy & International Law",
    "recognition": "Diplomacy & International Law", "united-nations": "Diplomacy & International Law",
    "ukraine": "Diplomacy & International Law",
    "al-aqsa": "Palestine & Jerusalem", "jerusalem": "Palestine & Jerusalem", "palestine": "Palestine & Jerusalem",
    "gaza": "Palestine & Jerusalem", "boycott": "Palestine & Jerusalem",
    "pakistan": "Pakistan", "water": "Pakistan",
    "saudi-arabia": "Saudi Arabia & Hajj", "hajj": "Saudi Arabia & Hajj", "madinah": "Saudi Arabia & Hajj",
    "north-africa": "North Africa", "libya": "North Africa", "tunisia": "North Africa", "morocco": "North Africa",
    "sudan": "North Africa", "darfur": "North Africa", "maliki": "Fiqh",
    "humanitarian": "Humanitarian Affairs", "reconstruction": "Humanitarian Affairs", "state-building": "Humanitarian Affairs",
    "islamic-finance": "Islamic Finance", "riba": "Islamic Finance", "sukuk": "Islamic Finance", "banking": "Islamic Finance",
    "tawarruq": "Islamic Finance", "aaoifi": "Islamic Finance", "finance": "Islamic Finance", "stocks": "Islamic Finance",
    "investment": "Islamic Finance", "insurance": "Islamic Finance", "takaful": "Islamic Finance",
    "mortgage": "Islamic Finance", "cryptocurrency": "Contemporary Muamalat", "governance": "Islamic Finance",
    "zakat": "Contemporary Muamalat", "waqf": "Contemporary Muamalat", "non-profit": "Contemporary Muamalat",
    "charity": "Contemporary Muamalat", "sadaqa": "Contemporary Muamalat", "fitr": "Fiqh", "gold": "Contemporary Muamalat",
    "bioethics": "Bioethics", "organ-donation": "Bioethics", "ivf": "Bioethics", "end-of-life": "Medical Ethics",
    "medical-ethics": "Medical Ethics", "medicine": "Medical Ethics", "public-health": "Medical Ethics",
    "mental-health": "Medical Ethics", "counselling": "Medical Ethics",
    "hadith": "Hadith", "isnad-criticism": "Isnad Criticism", "ilm-al-rijal": "Ilm al-Rijal",
    "weak-hadith": "Hadith", "methodology": "Hadith",
    "tafsir": "Tafsir", "thematic-tafsir": "Tafsir", "quran": "Quranic Sciences", "justice": "Tafsir",
    "maqasid": "Maqasid al-Shariah", "al-shatibi": "Maqasid al-Shariah", "public-policy": "Maqasid al-Shariah",
    "legal-maxims": "Legal Maxims", "usul-al-fiqh": "Usul al-Fiqh", "usul": "Usul al-Fiqh",
    "madhhab": "Usul al-Fiqh", "taqlid": "Usul al-Fiqh", "ikhtilaf": "Usul al-Fiqh",
    "fiqh": "Fiqh", "comparative-fiqh": "Fiqh", "contemporary-fiqh": "Fiqh", "prayer": "Fiqh", "travel": "Fiqh",
    "ramadan": "Fiqh", "tarawih": "Fiqh", "wudu": "Fiqh", "purification": "Fiqh", "eid": "Fiqh",
    "jumuah": "Fiqh", "qada": "Fiqh", "fasting": "Fiqh", "proxy": "Fiqh", "inheritance": "Fiqh",
    "faraid": "Fiqh", "wasiyya": "Fiqh", "family": "Fiqh", "halal": "Fiqh", "istihala": "Fiqh",
    "slaughter": "Fiqh", "food": "Fiqh", "women": "Fiqh", "music": "Fiqh", "images": "Fiqh", "arts": "Fiqh",
    "kafala": "Fiqh", "orphans": "Fiqh", "hijri-calendar": "Fiqh", "astronomy": "Fiqh", "hanafi": "Fiqh",
    "shafii": "Fiqh", "fatwa": "Fiqh",
    "aqidah": "Aqidah", "ethics": "Aqidah", "adab": "Aqidah", "repentance": "Aqidah", "unity": "Aqidah",
    "coexistence": "Comparative Religion", "minorities": "Comparative Religion", "citizenship": "Comparative Religion",
    "politics": "Diplomacy & International Law",
    "seerah": "Seerah", "rajab": "Seerah", "isra-miraj": "Seerah",
    "islamic-history": "Islamic History", "religion-and-state": "Islamic History", "heritage": "Islamic History",
    "ottoman-studies": "Ottoman Studies", "manuscripts": "Manuscript Studies", "timbuktu": "Manuscript Studies",
    "archives": "Manuscript Studies", "codicology": "Codicology", "west-africa": "Islamic History",
    "sufism": "Islamic History", "tijaniyya": "Islamic History", "kurdistan": "Islamic Education",
    "islamic-education": "Islamic Education", "madrasa": "Islamic Education", "education": "Islamic Education",
    "reading-list": "Islamic Education", "new-muslims": "Islamic Education",
    "technology": "Digital Humanities", "ai": "Digital Humanities", "climate": "Saudi Arabia & Hajj",
}

# Who follows what, besides their own specializations
FOLLOWS = {
    "akar": ["Türkiye", "Palestine & Jerusalem", "Islamic Finance", "Hadith", "Islamic History", "Muslim World Affairs"],
    "nibras_news": ["Muslim World Affairs"], "bosphorus": ["Türkiye", "Diplomacy & International Law"],
    "alquds": ["Palestine & Jerusalem", "Humanitarian Affairs"], "indus": ["Pakistan"],
    "hijaz": ["Saudi Arabia & Hajj"], "maghreb": ["North Africa"], "ummah": ["Muslim World Affairs"],
    "selin": ["Türkiye", "Diplomacy & International Law"], "karim": ["North Africa", "Palestine & Jerusalem"],
    "sana": ["Pakistan", "Islamic Finance"],
}
# ordinary members pick a few at random from these
POPULAR_TOPICS = ["Fiqh", "Hadith", "Tafsir", "Seerah", "Islamic Finance", "Türkiye", "Palestine & Jerusalem",
                  "Saudi Arabia & Hajj", "Pakistan", "North Africa", "Medical Ethics", "Islamic History"]
