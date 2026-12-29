# -*- coding: utf-8 -*-
"""
Questions and answers. In Nibras a question is opened by a scholar (or an
admin) and answered by scholars and researchers.

Each thread: asker, title, body, tags, answers [(who, text, source or None)],
and `accept` — the index of the answer the asker marks as accepted.
The answers summarise well-known positions of the schools; they are demo
content, not personal fatwas.
"""


def src(title, citation):
    return dict(sourceType="MANUAL", title=title, citationText=citation)


THREADS = [
    # ── worship ───────────────────────────────────────────────────────────
    dict(asker="sh_yusuf", title="May a traveller combine prayers on a long-haul flight?",
         body="A student flying from Jakarta to Istanbul will pass through Zuhr and 'Asr in the air. Which of the positions on combining applies, and how does he determine the times?",
         tags=["prayer", "travel", "fiqh"],
         answers=[
             ("dr_mehmet", "In the Hanafi school real combining is limited to 'Arafa and Muzdalifa. He should pray each prayer within its own time, standing if the airline allows and seated if not, estimating the time from the position of the sun or the flight data. If he delays Zuhr to the end of its time and prays 'Asr at the start of its time, he has followed what the Hanafis understand the reports to mean.", src("Radd al-Muhtar", "Ibn 'Abidin, Kitab al-Salah, on the traveller's prayer.")),
             ("sh_khalil", "The Shafi'i and Hanbali schools permit him to combine Zuhr with 'Asr, in the time of either, because he is on a journey that allows shortening. This is the easier position for air travel and it rests on sound reports from Ibn 'Abbas and Mu'adh. He shortens each to two units.", src("al-Majmu'", "al-Nawawi, on combining for the traveller.")),
             ("dr_fatima", "The Malikis also permit it when the journey presses him, which a flight certainly does. I would add: he should not leave the prayer until landing if its time will end in the air. Praying seated towards the qibla as far as he can is valid by need.", None)],
         accept=1),
    dict(asker="sh_abdullah", title="How many units is the Tarawih prayer: eight or twenty?",
         body="Each Ramadan the same disagreement returns in our mosques. What do the schools say, and is either number an innovation?",
         tags=["ramadan", "tarawih", "prayer"],
         answers=[
             ("sh_yusuf", "Twenty units, followed by witr, is the position of the Hanafi, Shafi'i and Hanbali schools and was the practice of the Companions in the time of 'Umar. The Malikis transmit thirty-six from the practice of Madinah. None of these numbers is fixed by the Prophet's command, peace be upon him.", src("al-Mughni", "Ibn Qudama, on the night prayer of Ramadan.")),
             ("sh_tahar", "'A'isha reported that he did not exceed eleven units in Ramadan or outside it. Those who pray eight with a long recitation follow that report; those who pray twenty with a shorter one follow the Companions. The scholars said the matter is wide. What is not wide is quarrelling in the mosque about it.", src("Sahih al-Bukhari", "Book of Tahajjud, hadith of 'A'isha on eleven units.")),
             ("mufti_bilal", "Neither is an innovation. Night prayer has no upper limit: \"The night prayer is two by two.\" Follow your imam to the end so that the reward of standing the whole night is written for you.", None)],
         accept=1),
    dict(asker="mamosta_hemin", title="Is wiping over ordinary cotton socks valid in ablution?",
         body="In winter many people ask whether they may wipe over thin socks instead of washing the feet. What are the conditions?",
         tags=["wudu", "purification", "fiqh"],
         answers=[
             ("sh_yusuf", "The Shafi'i school requires that the footwear be strong enough to walk in for a distance and that it prevent water reaching the foot. Ordinary thin socks do not meet that condition, so the feet are washed.", src("Minhaj al-Talibin", "al-Nawawi, chapter on wiping over footwear.")),
             ("sh_abdullah", "The Hanbali school allows wiping over socks that are thick enough to cover the skin and stay up by themselves, relying on the practice of several Companions. They must be put on after a complete ablution, and the period is a day and a night for the resident and three for the traveller.", src("al-Mughni", "Ibn Qudama, on wiping over socks (jawrabayn).")),
             ("dr_mehmet", "Abu Hanifa is reported to have accepted the view of his two companions near the end of his life: thick socks may be wiped. Very thin, transparent socks are excluded by all four schools.", None)],
         accept=1),
    dict(asker="sh_khalil", title="When 'Id falls on a Friday, is the Friday prayer still obligatory?",
         body="This year the question will come up again. Does attending the 'Id prayer remove the obligation of Jumu'a?",
         tags=["eid", "jumuah", "prayer"],
         answers=[
             ("sh_abdullah", "The Hanbali position is that whoever attended the 'Id prayer is excused from Jumu'a and prays Zuhr, but the imam must still hold Jumu'a for those who wish to attend. This is based on the hadith of Zayd ibn Arqam.", src("Sunan Abi Dawud", "Chapter: when Friday and 'Id coincide.")),
             ("dr_mehmet", "The Hanafi and Maliki schools hold that both remain: one is a confirmed sunna or duty and the other an individual obligation, and one does not replace the other.", None),
             ("sh_yusuf", "The Shafi'is excuse people who came from outlying villages, as 'Uthman did, but not the people of the town. In practice: attend both if you can. It is one day in several years.", None)],
         accept=0),
    dict(asker="dr_fatima", title="Do missed prayers from years of neglect have to be made up?",
         body="A woman who did not pray for ten years has repented. Must she make up every prayer, and how?",
         tags=["prayer", "qada", "repentance"],
         answers=[
             ("sh_tahar", "The four schools agree that prayers left deliberately remain a debt and are made up. She estimates the number until she is reasonably sure, and prays one or more missed prayers with each current prayer. Malik said she does so as her livelihood allows.", src("al-Risala", "Ibn Abi Zayd al-Qayrawani, chapter on making up prayers.")),
             ("sh_abdullah", "Some scholars, among them Ibn Hazm and Ibn Taymiyya, held that a prayer left deliberately cannot be made up and that sincere repentance with many voluntary prayers is what is required. It is a minority view, but it is held.", src("al-Muhalla", "Ibn Hazm, Kitab al-Salah.")),
             ("ust_aisha", "Whichever view she follows, the door she has opened is the important thing. Tell her to begin with today's five prayers and not to let the size of the debt become a reason to despair.", None)],
         accept=0),
    dict(asker="mufti_bilal", title="Does using an insulin pump or injections break the fast?",
         body="Diabetic patients ask every Ramadan. What invalidates the fast among modern treatments?",
         tags=["fasting", "medicine", "ramadan"],
         answers=[
             ("ust_aisha", "The International Islamic Fiqh Academy resolved in 1997 that injections under the skin, into muscle or vein — other than nutritive drips — do not break the fast. Insulin, blood tests and inhalers of oxygen are included. Nutritional infusions do break it.", src("Resolution 93 (1/10)", "International Islamic Fiqh Academy, Jeddah, 1997, on what breaks the fast in medical treatment.")),
             ("dr_ahmed", "From the medical side: the larger question is whether the patient should fast at all. Those with type 1 diabetes, recurrent hypoglycaemia or kidney disease are in a high-risk group. Fasting that endangers life is not piety.", None),
             ("sh_yusuf", "Exactly. \"Whoever is ill or on a journey, then a number of other days.\" A chronically ill person who cannot fast feeds a poor person for each day and has the full reward of intention.", None)],
         accept=0),
    dict(asker="ust_aisha", title="What is the ruling on performing Hajj on behalf of someone else?",
         body="A man's mother is elderly and cannot travel. May he perform Hajj for her, and what are the conditions?",
         tags=["hajj", "proxy", "fiqh"],
         answers=[
             ("sh_abdullah", "It is permitted for one who cannot perform it and has no hope of recovery, or who has died. A woman of Khath'am asked the Prophet, peace be upon him, about her father who could not sit on a mount, and he told her to perform Hajj for him. The proxy must have performed his own obligatory Hajj first.", src("Sahih al-Bukhari and Sahih Muslim", "Hadith of the woman of Khath'am.")),
             ("sh_tahar", "The Malikis are the strictest here: they dislike proxy Hajj for the living and allow it for one who left a bequest. The majority position is as stated above.", None)],
         accept=0),
    dict(asker="sh_yusuf", title="Can zakat al-fitr be paid in cash instead of food?",
         body="Charities collect it online in money. Is that valid?",
         tags=["zakat", "ramadan", "fitr"],
         answers=[
             ("mufti_bilal", "The Hanafi school permits paying its value, and considers it more useful to the poor in cities. This was also the view of 'Umar ibn 'Abd al-'Aziz and al-Hasan al-Basri.", src("Bada'i' al-Sana'i'", "al-Kasani, chapter on sadaqat al-fitr.")),
             ("sh_abdullah", "The Maliki, Shafi'i and Hanbali schools require staple food: a sa' — about two and a half to three kilograms — of what the people of the land eat, as stated in the hadith of Ibn 'Umar. If you pay a charity in cash, appoint it as your agent to buy and distribute food before the 'Id prayer; that satisfies both views.", src("Sahih al-Bukhari", "Hadith of Ibn 'Umar on zakat al-fitr.")),
             ("dr_omar", "As an economist I will only add that for the recipient, cash and food serve different needs. Ask what the poor of your town actually lack this year.", None)],
         accept=1),

    # ── zakat and money ───────────────────────────────────────────────────
    dict(asker="mufti_bilal", title="Is zakat due on gold jewellery that a woman wears?",
         body="A common question before every Ramadan. The schools differ; please set out the positions.",
         tags=["zakat", "gold", "fiqh"],
         answers=[
             ("dr_mehmet", "In the Hanafi school zakat is due on all gold and silver above the nisab, whether worn or stored, because the texts on gold and silver are general. The hadith of the woman with two bracelets supports this.", src("al-Hidaya", "al-Marghinani, Kitab al-Zakat.")),
             ("sh_yusuf", "The Maliki, Shafi'i and Hanbali schools exempt permissible jewellery in regular use, treating it like clothing and tools, as reported from several Companions including 'A'isha and Ibn 'Umar. Jewellery kept as savings is zakatable by agreement.", src("al-Majmu'", "al-Nawawi, on zakat of jewellery.")),
             ("ust_aisha", "Paying it is the more cautious course and takes one out of the disagreement. If a woman follows the majority and does not pay on what she wears, she is not blameworthy.", None)],
         accept=1),
    dict(asker="sh_yusuf", title="Is a mortgage from a conventional bank permitted for Muslims living in the West?",
         body="Young families ask whether necessity makes an interest-bearing mortgage lawful where no Islamic alternative exists.",
         tags=["riba", "mortgage", "minorities"],
         answers=[
             ("mufti_bilal", "The default is clear: a loan with stipulated interest is riba, and need for a house of one's own is not the kind of necessity that makes the prohibited lawful when renting is possible. Where Islamic home finance exists — diminishing musharaka, ijara — it must be used even if it costs somewhat more.", src("Resolutions on riba", "International Islamic Fiqh Academy, Resolution 10 (10/2), 1985.")),
             ("ust_aisha", "The European Council for Fatwa and Research in 1999 allowed it for a family home where no alternative exists, on the ground of need that takes the rule of necessity. Many scholars criticised the reasoning. Whoever relies on it must observe its limits: one home, to live in, and no alternative.", None),
             ("dr_omar", "A practical note: Islamic home finance is now available in the United Kingdom, the United States, Canada and Australia. Check before assuming there is no alternative.", None)],
         accept=0),
    dict(asker="ust_aisha", title="Is investing in cryptocurrency permissible?",
         body="Students ask weekly. Can a general answer be given?",
         tags=["finance", "cryptocurrency", "contemporary-fiqh"],
         answers=[
             ("mufti_bilal", "No single answer covers thousands of different tokens. Scholars divide into three groups: those who prohibit because of excessive uncertainty and speculation; those who treat the major coins as a lawful digital asset; and those who suspend judgment. Whatever one holds, leveraged trading, futures and lending for a fixed return are prohibited.", None),
             ("dr_omar", "Ask three questions of any token. What does it give a right to? Who can change its supply? Would you hold it if the price could not rise? If the only answer is the hope of selling to someone else at a higher price, you are describing gambling, not investment.", None)],
         accept=1),
    dict(asker="mufti_bilal", title="How does one screen shares for Shariah compliance?",
         body="Which companies may a Muslim invest in, and what is done with impermissible income?",
         tags=["finance", "stocks", "investment"],
         answers=[
             ("ust_aisha", "Two screens. Business: the main activity must be lawful — no conventional banking, alcohol, gambling and the like. Financial: interest-bearing debt and interest-earning deposits each below about 30% of the company's value, under the AAOIFI standard. The share of income from impermissible sources is given away to charity without intending reward.", src("Shari'ah Standard No. 21", "AAOIFI, Financial Paper (Shares and Bonds).")),
             ("dr_omar", "The ratios are a concession for a world in which almost every company borrows. They are a floor, not an ideal. An investor who can choose a company with no interest-bearing debt at all should prefer it.", None)],
         accept=0),
    dict(asker="dr_fatima", title="Is conventional insurance prohibited, and is takaful really different?",
         body="Car insurance is required by law in most countries. What should people do?",
         tags=["insurance", "takaful", "finance"],
         answers=[
             ("ust_aisha", "Most councils hold commercial insurance impermissible because it exchanges a certain premium for an uncertain payment. Takaful is built on mutual donation: participants give to a common fund from which losses are paid, and the surplus belongs to them. Where the law requires insurance and no takaful is available, one takes the minimum cover required.", src("Resolution 9 (9/2)", "International Islamic Fiqh Academy, Jeddah, 1985, on insurance and reinsurance.")),
             ("dr_omar", "The difference is real when the operator actually returns surplus and reinsures with retakaful. Ask your provider how much surplus it distributed last year. The answer tells you which kind you have.", None)],
         accept=0),
    dict(asker="sh_tahar", title="How is an estate divided between a wife, two daughters and a brother?",
         body="A worked example for students of inheritance law, please.",
         tags=["inheritance", "faraid", "fiqh"],
         answers=[
             ("dr_fatima", "The wife takes one eighth because there are children. The two daughters share two thirds. The remainder goes to the full brother as the nearest male agnate. Out of twenty-four shares: the wife three, the daughters sixteen (eight each), the brother five.", src("al-Rahbiyya", "al-Rahbi, the well-known poem on the shares of inheritance.")),
             ("sh_yusuf", "Correct. And before any division: funeral costs, then debts, then bequests up to a third. Many family disputes come from skipping these three steps.", None)],
         accept=0),
    dict(asker="sh_abdullah", title="May a person bequeath more than a third of his wealth?",
         body="A man with no children wishes to leave half his estate to a mosque.",
         tags=["wasiyya", "inheritance", "waqf"],
         answers=[
             ("sh_yusuf", "Sa'd ibn Abi Waqqas asked to bequeath two thirds, then half; the Prophet, peace be upon him, said: \"A third, and a third is much.\" A bequest above a third takes effect only if the heirs consent after the death.", src("Sahih al-Bukhari and Sahih Muslim", "Hadith of Sa'd ibn Abi Waqqas on the bequest.")),
             ("dr_zeynep", "If he wants to give more, he can do it while alive and healthy: a waqf made in good health is not limited to a third. Ottoman founders knew this well, which is why so many endowed in their lifetime.", None)],
         accept=0),

    # ── medicine and bioethics ────────────────────────────────────────────
    dict(asker="ust_aisha", title="Is organ donation after death permitted?",
         body="Hospitals now ask families at the bedside. What have the councils decided?",
         tags=["bioethics", "organ-donation", "medicine"],
         answers=[
             ("dr_ahmed", "The International Islamic Fiqh Academy (1988) permitted transplanting an organ from a deceased person to save a life or restore a basic function, on condition of the deceased's permission or the heirs' consent, and without sale. Most national fatwa bodies followed.", src("Resolution 26 (1/4)", "International Islamic Fiqh Academy, Jeddah, 1988, on organ transplantation.")),
             ("mufti_bilal", "Some scholars of the subcontinent held it impermissible because the human body is honoured and not owned. That view has become a minority one, but families who follow it should not be pressured.", None),
             ("sh_yusuf", "\"Whoever saves a life, it is as if he saved all mankind.\" Registering as a donor with the intention of ongoing charity is a good deed.", None)],
         accept=0),
    dict(asker="sh_yusuf", title="What does Islamic law say about IVF?",
         body="A couple married eight years ask whether assisted reproduction is allowed.",
         tags=["bioethics", "ivf", "family"],
         answers=[
             ("ust_aisha", "Permitted when the sperm and egg are from the husband and wife, the embryo is placed in the wife's womb, and the marriage is in force. Donor sperm, donor eggs and surrogacy are prohibited by the councils because they confuse lineage.", src("Resolution 16 (4/3)", "International Islamic Fiqh Academy, Amman, 1986, on test-tube babies.")),
             ("dr_ahmed", "Clinically: ask the clinic how gametes and embryos are labelled and witnessed. Avoiding mix-ups is a religious requirement here, not only a quality standard. Surplus embryos may be frozen for the couple's own later use while the marriage lasts.", None)],
         accept=0),
    dict(asker="mufti_bilal", title="Are medicines containing porcine gelatin permissible?",
         body="Capsules and some vaccines use gelatin of animal origin. Pharmacists and parents ask.",
         tags=["halal", "medicine", "istihala"],
         answers=[
             ("ust_aisha", "Two grounds for permission are cited. Transformation: a seminar of the Islamic Organization for Medical Sciences (Kuwait, 1995) held that gelatin is chemically transformed and no longer the original substance. Need: where no alternative of equal effect exists, treatment is permitted. Where a bovine or plant-based alternative is available, it is preferred.", src("Recommendations of the 8th Fiqh-Medical Seminar", "Islamic Organization for Medical Sciences, Kuwait, 1995.")),
             ("dr_ahmed", "For childhood vaccines the public-health benefit is large and alternatives are often unavailable; the major fatwa bodies have permitted them. Do not delay a child's vaccination over this.", None),
             ("sh_tahar", "The Malikis have long held that a complete change of substance purifies, as wine becomes vinegar. The principle is old; the chemistry is new.", None)],
         accept=0),
    dict(asker="dr_fatima", title="When, if ever, is abortion permitted?",
         body="A summary of the schools for medical students, with the role of ensoulment at 120 days.",
         tags=["bioethics", "family", "fiqh"],
         answers=[
             ("ust_aisha", "After 120 days it is prohibited by consensus unless the mother's life is in danger. Before that the schools differ: many Hanafis allowed it for a valid reason, the Malikis prohibit it from conception, the Shafi'is and Hanbalis have both views. The Makkah council in 1990 allowed it before 120 days for a severe, untreatable fetal anomaly confirmed by a medical committee.", src("Resolution on aborting a malformed fetus", "Islamic Fiqh Council, Muslim World League, 12th session, Makkah, 1990.")),
             ("dr_ahmed", "In practice, anomaly scans are usually done at 18–20 weeks, which is beyond 120 days. Earlier screening should be offered so that families are not left without a lawful option.", None)],
         accept=0),
    dict(asker="ust_aisha", title="Does caring for mental health conflict with trust in Allah?",
         body="Young people are told that depression is weak faith. How should imams answer?",
         tags=["mental-health", "ethics", "counselling"],
         answers=[
             ("sh_khalil", "Ya'qub, peace be upon him, wept until he lost his sight and was a prophet. Sadness is not disbelief. The Prophet, peace be upon him, said: \"Seek treatment, servants of Allah.\" That includes illnesses of the mind.", src("Sunan Abi Dawud and Jami' al-Tirmidhi", "Hadith of Usama ibn Sharik: seek treatment.")),
             ("dr_ahmed", "Abu Zayd al-Balkhi wrote in the ninth century on the sustenance of body and soul and distinguished sadness with a cause from depression arising within the body — and recommended different treatment for each. Our tradition was ahead here. Refer people to professionals and keep making du'a with them.", None)],
         accept=0),

    # ── knowledge, schools and method ─────────────────────────────────────
    dict(asker="sh_yusuf", title="Must an ordinary Muslim follow one school of law?",
         body="Students arrive convinced that following a madhhab is blind imitation. How do we answer?",
         tags=["madhhab", "taqlid", "usul"],
         answers=[
             ("dr_mehmet", "Someone who cannot weigh evidence asks those who can: \"Ask the people of knowledge if you do not know.\" A school is a method tested over a thousand years with an agreed way of resolving its own disagreements. Following one consistently protects a person from choosing by desire.", src("'Iqd al-Jid", "Shah Wali Allah al-Dihlawi, on ijtihad and taqlid.")),
             ("sh_abdullah", "He is not obliged to follow one particular imam in every question; he is obliged to follow knowledge. If a sound hadith reaches him through a scholar he trusts, he acts on it. The imams themselves said: \"If the hadith is sound, it is my school.\"", None),
             ("dr_fatima", "Both answers are sound and less far apart than they seem. What is prohibited is hunting among the schools for the easiest answer to every question.", None)],
         accept=0),
    dict(asker="sh_abdullah", title="May weak hadith be used for virtuous deeds?",
         body="Preachers quote weak reports about the merits of certain actions. What are the conditions?",
         tags=["hadith", "weak-hadith", "methodology"],
         answers=[
             ("sh_yusuf", "Al-Nawawi reported agreement that it may be done, and Ibn Hajar gave three conditions: the weakness is not severe; the report falls under an established general principle; and one does not believe it to be established when acting on it.", src("Tadrib al-Rawi", "al-Suyuti, citing Ibn Hajar's three conditions.")),
             ("dr_zeynep", "A note from the manuscripts: copyists often wrote \"it is reported\" for weak material and \"he said\" for sound. The early scholars marked the difference in their very grammar. Preachers should too.", None),
             ("sh_tahar", "And it must be said plainly that the report is weak. A fabricated report may not be narrated at all except to warn against it.", None)],
         accept=0),
    dict(asker="dr_mehmet", title="How should we behave when scholars disagree?",
         body="Our communities divide over matters on which the Companions themselves differed.",
         tags=["ikhtilaf", "adab", "unity"],
         answers=[
             ("dr_fatima", "Distinguish two kinds. In questions with decisive texts, disagreement is not accepted. In questions of interpretation, each qualified scholar is rewarded and no one is denounced. The well-known maxim: there is no condemnation in matters of ijtihad.", src("al-Muwafaqat", "al-Shatibi, Kitab al-Ijtihad.")),
             ("sh_khalil", "The Companions prayed behind one another despite differing on whether touching a woman breaks ablution. Al-Shafi'i prayed Fajr near Abu Hanifa's grave and left the qunut out of respect. Their manners were part of their knowledge.", None)],
         accept=0),
    dict(asker="mamosta_hemin", title="Is it permissible to read a translation of the Qur'an in prayer?",
         body="New Muslims who cannot yet recite Arabic ask what they should do.",
         tags=["quran", "prayer", "new-muslims"],
         answers=[
             ("sh_yusuf", "The majority hold that recitation in prayer must be in Arabic, because the Qur'an is the Arabic wording. One who cannot yet recite al-Fatiha says words of remembrance — subhan Allah, al-hamdu lillah, la ilaha illa Allah, Allahu akbar — until he learns it.", src("al-Majmu'", "al-Nawawi, on one who cannot recite al-Fatiha.")),
             ("dr_mehmet", "Abu Hanifa is reported to have allowed recitation in Persian for one unable to use Arabic, and his two companions restricted it to inability; the school's relied-upon position is theirs. Outside prayer, reading the meaning in one's own language is encouraged.", None)],
         accept=0),
    dict(asker="sh_khalil", title="May one touch or read the Qur'an on a phone without ablution?",
         body="Most people now read from an application.",
         tags=["quran", "wudu", "technology"],
         answers=[
             ("sh_abdullah", "The four schools require ablution to touch the mushaf. A phone is not a mushaf: the text appears on a screen and disappears, and one touches glass. Contemporary scholars therefore allow reading from it without ablution, though being in a state of purity is better.", None),
             ("sh_tahar", "And reciting from memory without ablution is permitted by agreement, for other than one in major impurity. Do not let the absence of ablution keep you from the Qur'an on the bus.", None)],
         accept=0),

    # ── society and contemporary questions ────────────────────────────────
    dict(asker="dr_fatima", title="Is boycotting products a religious obligation?",
         body="Many ask whether the boycott of companies linked to the occupation is binding or a personal choice.",
         tags=["boycott", "palestine", "ethics"],
         answers=[
             ("sh_khalil", "The basic rule is that buying lawful goods from anyone is permitted. But helping an oppressor is prohibited, and the principle of blocking the means applies. Where a boycott is organised, targeted and likely to have effect, joining it is at least recommended, and many contemporary scholars have called it a duty for those able.", None),
             ("dr_omar", "From economics: boycotts work when they are specific and sustained. Check lists carefully — local franchise owners and workers are often Muslims. Support the alternative as energetically as you avoid the target.", None),
             ("sh_yusuf", "And keep proportion: it does not replace charity, prayer and political advocacy. It is one tool.", None)],
         accept=0),
    dict(asker="dr_mehmet", title="May Muslims vote and hold office in non-Muslim countries?",
         body="A recurring question among European Muslims before each election.",
         tags=["politics", "minorities", "citizenship"],
         answers=[
             ("ust_aisha", "The fatwa councils of Europe and North America consider it permitted and often recommended: it secures the community's rights and serves the common good. The evidence cited includes Yusuf, peace be upon him, holding office under a non-Muslim king, and the Prophet's praise of the pre-Islamic pact of the virtuous.", None),
             ("dr_elif", "Research on Muslim voters in Europe shows turnout rises with mosque attendance, not the reverse. Participation and religiosity are not in competition.", None)],
         accept=0),
    dict(asker="sh_yusuf", title="Can an AI system issue a fatwa?",
         body="Applications now answer religious questions instantly. What is the status of such answers?",
         tags=["technology", "fatwa", "ai"],
         answers=[
             ("ust_aisha", "A fatwa is an informed judgment about a particular person's situation by someone qualified and accountable. A program can retrieve and summarise; it cannot know the questioner, weigh circumstances or bear responsibility. Its output is information, not fatwa.", src("Adab al-Mufti wa al-Mustafti", "Ibn al-Salah, on the conditions of the mufti.")),
             ("dr_ahmed", "We learned this in medicine first: decision-support tools help the doctor, they do not replace the consultation. Use such tools to find the references, then ask a scholar.", None)],
         accept=0),
    dict(asker="sh_tahar", title="Is music permissible?",
         body="Please summarise the positions fairly; the question divides families.",
         tags=["music", "arts", "fiqh"],
         answers=[
             ("sh_abdullah", "The majority of jurists of the four schools prohibited musical instruments, relying on the hadith in al-Bukhari about people who will regard them as lawful, with exceptions such as the hand drum at weddings.", src("Sahih al-Bukhari", "Book of Drinks, hadith of Abu Malik al-Ash'ari.")),
             ("dr_fatima", "Ibn Hazm disputed that report's chain, and al-Ghazali argued in the Ihya' that the ruling follows the content and effect: what incites to the prohibited is prohibited; what does not is permitted. Many contemporary scholars follow this.", src("Ihya' 'Ulum al-Din", "al-Ghazali, Book on the Etiquette of Listening (sama').")),
             ("dr_mehmet", "The Ottoman mosque tradition — the call to prayer in different maqams for each time of day, the Mevlid recitations — grew among scholars who knew the texts well. The matter is one of recognised disagreement.", None)],
         accept=1),
    dict(asker="sh_abdullah", title="May a woman travel without a mahram?",
         body="Students travelling abroad for study and women going to Hajj in groups ask.",
         tags=["travel", "women", "hajj"],
         answers=[
             ("sh_yusuf", "The hadith requires a mahram for a woman's journey. The Shafi'is and Malikis allowed the obligatory Hajj with a trustworthy group of women or safe company, because the purpose is security. Many contemporary scholars extend this to any safe journey for a legitimate need.", src("Fath al-Bari", "Ibn Hajar, commentary on the hadith of travel with a mahram.")),
             ("sh_khalil", "The Prophet, peace be upon him, told 'Adi ibn Hatim that a woman would travel from al-Hira to the Ka'ba fearing none but Allah — as praise of the security Islam would bring. Since 2021 Saudi regulations allow women to register for Hajj in a group without a mahram.", None)],
         accept=0),
    dict(asker="mufti_bilal", title="Is stunning animals before slaughter permitted?",
         body="Halal certifiers differ. What is the fiqh?",
         tags=["halal", "slaughter", "food"],
         answers=[
             ("ust_aisha", "If the animal is alive at the moment of slaughter and the stunning would not have killed it, the meat is lawful, though the practice is disliked by many because it causes harm. The Fiqh Academy accepted reversible electrical stunning under conditions; stunning that kills, such as a penetrating bolt, makes the animal carrion.", src("Resolution 95 (3/10)", "International Islamic Fiqh Academy, Jeddah, 1997, on slaughter.")),
             ("dr_mehmet", "Certifiers differ in practice: some accept reversible stunning with a check that each animal is alive at the cut, others certify only unstunned slaughter. Whichever label you rely on, the conditions agreed by all remain: a sane Muslim or person of the Book slaughters, the name of Allah is mentioned, and the throat, windpipe and vessels are cut with a sharp blade.", None)],
         accept=0),
    dict(asker="sh_khalil", title="What is the reward of prayer in Al-Aqsa, and may we visit it under occupation?",
         body="Pilgrims ask whether visiting Jerusalem today helps its people or normalises their situation.",
         tags=["al-aqsa", "jerusalem", "travel"],
         answers=[
             ("sh_abdullah", "It is one of the three mosques to which one travels. A report in al-Hakim and others gives prayer in it the worth of two hundred and fifty prayers; another mentions five hundred. Its sanctity is not affected by who controls the gates.", None),
             ("dr_layla", "Jerusalem's Palestinian merchants and the Waqf have repeatedly asked Muslims to come, stay in Palestinian hotels and buy from the Old City's shops. Others argue that entering with an Israeli visa concedes sovereignty. Both positions are held sincerely by scholars; whoever goes should make sure the visit benefits the city's people.", None)],
         accept=1),
    dict(asker="dr_mehmet", title="Are photography and drawing of living beings prohibited?",
         body="Children's books, passports, medical imaging: where is the line?",
         tags=["images", "arts", "fiqh"],
         answers=[
             ("sh_abdullah", "The texts warn those who make images of living beings. Many scholars distinguish: statues made to be honoured are prohibited; photographs, which capture a reflection rather than create a likeness, are permitted by a great number of contemporary scholars; what need requires — identity documents, medicine, teaching — is permitted by all.", None),
             ("dr_zeynep", "Historically, Muslim societies produced illustrated manuscripts of medicine, astronomy and history for centuries while keeping mosques free of figures. The tradition drew the line at veneration.", None)],
         accept=0),
    dict(asker="sh_yusuf", title="How should a Muslim respond to greetings on non-Muslim festivals?",
         body="Colleagues and neighbours exchange greetings; what is appropriate?",
         tags=["coexistence", "ethics", "minorities"],
         answers=[
             ("dr_fatima", "\"Allah does not forbid you from being kind and just to those who have not fought you for your religion.\" Returning courtesy with courtesy is part of that kindness. Many contemporary scholars permit a general greeting that does not affirm a belief contrary to Islam; some earlier scholars prohibited it. One avoids taking part in the religious rites themselves.", None),
             ("sh_khalil", "In Jerusalem Muslims have kept the keys of the Church of the Holy Sepulchre for centuries and greet their Christian neighbours at their feasts. Good neighbourliness is our inheritance.", None)],
         accept=0),
    dict(asker="ust_aisha", title="What is kafala, and how does it differ from adoption?",
         body="Couples who wish to raise an orphan ask what is allowed.",
         tags=["family", "orphans", "kafala"],
         answers=[
             ("sh_yusuf", "Raising an orphan is among the best of deeds: \"I and the sponsor of an orphan will be like this in Paradise.\" What is prohibited is changing the child's lineage: \"Call them by their fathers.\" The child keeps his name and does not inherit automatically, but may receive a bequest of up to a third and gifts in the carer's lifetime.", src("Sahih al-Bukhari", "Hadith of Sahl ibn Sa'd on sponsoring the orphan.")),
             ("dr_fatima", "Morocco's kafala law gives the arrangement a court order and the child a secure legal home. If the child is breastfed by the carer before the age of two, the relationship of milk kinship is established.", None)],
         accept=0),
    dict(asker="dr_fatima", title="What makes a charity an ongoing charity (sadaqa jariya)?",
         body="Donors want their gift to last. What counts?",
         tags=["charity", "waqf", "sadaqa"],
         answers=[
             ("dr_zeynep", "The classical answer is the waqf: an asset is kept and its benefit given away — a well, a school, a book. Ottoman founders endowed bridges, fountains, even funds to replace dishes broken by servants. The principle is that the capital remains.", None),
             ("dr_hassan", "\"When a person dies his deeds end except three: ongoing charity, knowledge that benefits, and a righteous child who prays for him.\" Modern forms include shares in an endowment fund, a scholarship fund, or a solar-powered well.", src("Sahih Muslim", "Book of Bequests, hadith of Abu Hurayra.")),
             ("dr_omar", "Before giving, ask who will maintain it. A well without a maintenance fund is charity for three years, not an ongoing one.", None)],
         accept=1),
    dict(asker="sh_tahar", title="What is the meaning of Isra' and Mi'raj, and is 27 Rajab established?",
         body="The night is approaching. What should be taught about it?",
         tags=["seerah", "rajab", "isra-miraj"],
         answers=[
             ("sh_khalil", "The Night Journey from Makkah to Jerusalem is stated in the Qur'an (17:1) and the Ascension in sound hadith. On that night the five prayers were made obligatory, and the Prophet, peace be upon him, led the prophets in prayer at Al-Aqsa. The link between the two mosques is part of our creed.", src("Sahih al-Bukhari and Sahih Muslim", "Hadith of Anas ibn Malik on the Night Journey.")),
             ("sh_abdullah", "The date is not established: scholars differed on the month and the year. No particular worship is prescribed for the 27th of Rajab. Teaching the event and its lessons is good at any time.", None)],
         accept=0),
    dict(asker="akar", title="Which books should a beginner read to understand the Seerah?",
         body="A question from the Nibras team for our scholars: three or four titles for a first reading of the Prophet's life, peace be upon him.",
         tags=["seerah", "reading-list", "education"],
         answers=[
             ("sh_khalil", "Begin with al-Rahiq al-Makhtum by al-Mubarakpuri: clear and reliable. Then Fiqh al-Sira by al-Buti or by al-Ghazali for the lessons. For the sources, Ibn Hisham's recension of Ibn Ishaq.", None),
             ("dr_mehmet", "In English, Martin Lings' Muhammad: His Life Based on the Earliest Sources reads beautifully. For Turkish readers, M. Asım Köksal's İslam Tarihi.", None),
             ("sh_abdullah", "Add al-Shama'il al-Muhammadiyya by al-Tirmidhi. History tells you what he did; the Shama'il tells you what he was like.", None)],
         accept=0),
]
