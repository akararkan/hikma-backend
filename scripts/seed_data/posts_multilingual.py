# -*- coding: utf-8 -*-
"""
Posts and reel captions in the languages of the Muslim world, for
seed_multilingual.py.

Each post is (author key, language, text, picture key or None). The picture keys
are listed in images.json / images_more.json (the downloaded Wikimedia Commons
photographs). The texts stick to well-known facts — dates, places, famous lines
of poetry, verses and hadith — and carry no invented quotations or news.

Languages: tr Turkish · ckb Kurdish (Sorani) · ku Kurdish (Kurmanji) · ar Arabic · fa Persian ·
ur Urdu · id Indonesian · fr French · bs Bosnian · sw Swahili · ha Hausa
"""

POSTS = [
    # ═══════════════════════════ Türkçe ═══════════════════════════════════
    ("emre", "tr",
     "SÜLEYMANİYE\n\nMimar Sinan'ın Kanuni Sultan Süleyman adına yaptığı cami, 1550'de başladı ve 1557'de ibadete açıldı. "
     "Sinan üç büyük eserini şöyle anlatırdı: Şehzade Camii çıraklık, Süleymaniye kalfalık, Edirne'deki Selimiye ise ustalık eserim.\n\n#Süleymaniye #MimarSinan #İstanbul", "suleymaniye"),
    ("emre", "tr",
     "SELİMİYE'DE BİR SABAH\n\nEdirne'deki Selimiye Camii 1568-1575 yılları arasında, II. Selim döneminde inşa edildi. "
     "Sinan'ın \"ustalık eseri\" dediği yapı, 2011'de UNESCO Dünya Mirası Listesi'ne girdi. İçeri girince insan önce kubbeye değil, ışığa bakıyor.\n\n#Selimiye #Edirne #MimarSinan", "selimiye"),
    ("ali", "tr",
     "17 ARALIK\n\nMevlânâ Celâleddîn-i Rûmî 17 Aralık 1273'te Konya'da vefat etti. Her yıl Aralık ayında Konya'da anılan bu güne \"Şeb-i Arûs\", yani düğün gecesi deniyor; "
     "çünkü Mevlânâ ölümü, sevgiliye kavuşma olarak görmüştü. Konya'da bu günlerde sema törenleri düzenleniyor.\n\n#Mevlânâ #ŞebiArus #Konya", "mevlana"),
    ("zehra", "tr",
     "HATTIN ALTI KALEMİ\n\nKlasik hat sanatında yazı altı ana stille öğrenilir: sülüs, nesih, muhakkak, reyhânî, tevkî ve rik'a. Buna \"Aklâm-ı Sitte\" denir. "
     "Amasyalı Şeyh Hamdullah (1429-1520), bu yazıların Osmanlı'daki en büyük ustası sayılır ve \"Kıble-i Küttâb\" diye anılır.\n\n#HatSanatı #Sülüs #Osmanlı", "calligraphy"),
    ("zehra", "tr",
     "EBRU\n\nSuyun üstüne damlatılan boyaların kâğıda aktarılması: Ebru, 2014'te UNESCO'nun Somut Olmayan Kültürel Miras listesine girdi. "
     "Hiçbir ebru ötekinin aynısı değildir; su sanatçıya ancak eşlik eder, onu yönetmez.\n\n#Ebru #TürkSanatı", "ebru"),
    ("ahmet_hoca", "tr",
     "ÜÇ KELİMELİK BİR HADİS\n\n\"Ameller niyetlere göredir.\" (Buhârî, Müslim) Âlimler bu hadisi ilmin üçte biri sayarlar; "
     "çünkü bir işin değeri, onu yapanın kalbindeki yönelişle ölçülür. Aynı ders sabah işe giderken de, ders çalışırken de geçerli.\n\n#Hadis #Niyet"),
    ("ahmet_hoca", "tr",
     "\"Sizin en hayırlınız Kur'an'ı öğrenen ve öğretendir.\" (Buhârî)\n\nBu hadis, Kur'an'ı ezbere bilmeyi değil, öğrenmeyi ve öğretmeyi öne çıkarır. "
     "Bir ayeti anlayan kişi onu bir başkasına anlattığında ilim çoğalır.\n\n#Hadis #Kuran"),
    ("meryem", "tr",
     "YUNUS EMRE\n\n\"Yaratılanı hoş gör, Yaradan'dan ötürü.\"\n\nYaklaşık 13. yüzyılın sonu ile 14. yüzyılın başında Anadolu'da yaşamış Yunus Emre, "
     "sade Türkçeyle söylediği ilahilerle yüzyıllardır okunuyor. UNESCO, 1991 yılını \"Yunus Emre Yılı\" ilan etmişti.\n\n#YunusEmre #Şiir"),
    ("ali", "tr",
     "ÇAY\n\nTürkiye, kişi başına en çok çay içen ülkelerin başında gelir. Çay sadece bir içecek değil: misafire ilk sorulan soru, esnafın kapıdaki selamı, "
     "sohbetin başlangıcı. İnce belli bardak ve tavşan kanı rengi hâlâ ölçüt.\n\n#Çay #Türkiye", "turkish_tea_img"),
    ("sara", "tr",
     "SULTANAHMET (MAVİ CAMİ)\n\n1609'da başlanan, 1616'da tamamlanan cami, Sedefkâr Mehmed Ağa'nın eseridir. Altı minareli olması dönemin büyük bir tartışma konusuydu. "
     "Adını duvarları kaplayan mavi İznik çinilerinden alır.\n\n#SultanahmetCamii #İstanbul", "blue_mosque"),
    ("selin", "tr",
     "AYASOFYA\n\n537'de Bizans İmparatoru Iustinianus döneminde tamamlandı. 1453'ten sonra camiye çevrildi, 1934'te müze oldu, 2020'de yeniden cami olarak ibadete açıldı. "
     "Yüzyıllar boyunca bu kubbenin altında çok farklı dualar duyuldu.\n\n#Ayasofya #İstanbul", "hagia_sophia_img"),
    ("dr_mehmet", "tr",
     "BOĞAZ'IN İKİ HİSARI\n\nAnadolu Hisarı 1393-94'te Yıldırım Bayezid tarafından, Rumeli Hisarı ise 1451-52'de Fatih Sultan Mehmed tarafından yaptırıldı. "
     "Aralarındaki mesafe boğazın en dar yeri; İstanbul'un fethinden önce deniz geçişi buradan kontrol edildi.\n\n#Boğaziçi #Osmanlı #İstanbul", "bosphorus_img"),
    ("dr_zeynep", "tr",
     "YAZMA ESERLER\n\nİstanbul'daki Süleymaniye Yazma Eser Kütüphanesi'nde yüz binin üzerinde yazma eser bulunuyor. Her birinin bir istinsah kaydı, çoğunun bir mühür ve vakıf notu var. "
     "Bir yazmaya bakarken yalnızca metni değil, onu okuyan, kopyalayan, ödünç alan insanları da görürsünüz.\n\n#Yazma #Süleymaniye #Kütüphane"),
    ("emre", "tr",
     "HASANKEYF\n\nDicle kıyısındaki Hasankeyf, binlerce yıllık bir yerleşim yeri olarak anılıyor. Ilısu Barajı gölü yükselirken yapıların bir bölümü yeni bir alana taşındı, "
     "eski yerleşimin büyük kısmı ise suyun altında kaldı. Bazı yerlerin hatırası fotoğraflarda yaşıyor.\n\n#Hasankeyf #Dicle", "hasankeyf"),

    # ═══════════════════════════ کوردی سۆرانی ════════════════════════════
    ("aram", "ckb",
     "قەڵای هەولێر\n\nقەڵای هەولێر یەکێکە لە کۆنترین شوێنە نیشتەجێبووەکانی جیهان و لە ساڵی ٢٠١٤دا خرایە لیستی میراتی جیهانیی یونسکۆ. "
     "لە بەرزایی تەلێکەوە ئەو شارە دەبینین کە سەدان ساڵە بەردەوامە.\n\n#هەولێر #قەڵا #میراتی_جیهانی", "erbil_citadel"),
    ("shirin", "ckb",
     "سلێمانی\n\nشاری سلێمانی لە ساڵی ١٧٨٤دا لەلایەن ئیبراهیم پاشای بابانەوە دامەزرا و بە ناوی سلێمان پاشا ناونرا. "
     "لەو سەردەمەوە ببووە ناوەندی ئەدەب و شیعر و زانست لە کوردستان.\n\n#سلێمانی #بابان #مێژوو", "sulaymaniyah"),
    ("aram", "ckb",
     "ئامێدی\n\nئامێدی شارۆچکەیەکی دێرینی سەر بە پارێزگای دهۆکە، لەسەر بەرزاییەک دروست بووە و کێو و دۆڵ لە هەموو لایەکەوە دەوری داوە. "
     "هەر کەسێک بیبینێت، بەبێ وێنە گرتن ناگەڕێتەوە.\n\n#ئامێدی #دهۆک #کوردستان"),
    ("dyar", "ckb",
     "خەتاتی\n\nخەتاتی هونەرێکە کە وشە دەکاتە وێنە. لە کوردستان و جیهانی ئیسلامیدا چەند شێوازێکی سەرەکی هەیە: نەسخ، سولس، دیوانی، نەستەعلیق و کوفی. "
     "هەر شێوازێک ڕیتمی خۆی هەیە و دەستێکی ئارام دەوێت.\n\n#خەتاتی #هونەر #خەتی_عەرەبی", "calligraphy"),
    ("dyar", "ckb",
     "نەورۆز\n\nنەورۆز لە ٢١ی ئازاردا دەست پێدەکات و لە کوردستان بە ئاگر و هەڵپەڕکێ و جلی ڕەنگاوڕەنگ بەڕێوە دەچێت. "
     "یونسکۆ نەورۆزی لە لیستی میراتی ناماددیی مرۆڤایەتیدا تۆمار کردووە. نەورۆزتان پیرۆز بێت!\n\n#نەورۆز #کوردستان", "kurdish_dress"),
    ("mamosta_hemin", "ckb",
     "حوجرە\n\nحوجرە سەدان ساڵە لە کوردستان ناوەندی خوێندنی زانستە ئایینییەکانە: فیقه، نەحو، مەنتیق، تەفسیر و عەقیدە. "
     "فێرخواز لە مزگەوتێک دەخوێنێت و مامۆستا و فێرخواز وەک یەک خێزان دەژین.\n\n#حوجرە #خوێندن #مامۆستا"),
    ("mamosta_hemin", "ckb",
     "﴿وَقُل رَّبِّ زِدْنِي عِلْمًا﴾ [طه: ١١٤]\n\nپەروەردگارا، زانیارییم بۆ زیاد بکە. "
     "ئەم ئایەتە جەخت لەسەر بایەخی زانست دەکات: مرۆڤ هەرگیز نابێت لە فێربوون بوەستێت.\n\n#قورئان #زانست"),
    ("rawand", "ckb",
     "نالی و مەولەوی\n\nلە سەدەی نۆزدەهەمدا دوو ناوی گەورەی شیعری کوردی، نالی و مەولەوی، شیعریان نووسی. "
     "نالی بە سۆرانی و بە غەزەل و شیعری عیشق ناسراوە؛ مەولەوی بە گۆرانی و بە ڕووناکیی سۆفیگەری.\n\n#نالی #مەولەوی #شیعر"),
    ("rawand", "ckb",
     "زمانی کوردی چەند شێوەزارێکی هەیە: سۆرانی، کرمانجی، زازاکی و گۆرانی. "
     "سۆرانی بە ڕەگەزی عەرەبی دەنووسرێت، کرمانجی بە ئەلفوبێی لاتینی. هەموویان کوردین و هەموویان شیعری جوانیان هەیە.\n\n#زمانی_کوردی #کوردی"),
    ("shirin", "ckb",
     "یەکەم پرسیار کاتێک میوان دێتە ماڵەوە: «چا دروست بکەم؟» "
     "لە کوردستان، چا تەنها خواردنەوە نییە؛ ناسینی یەکتری و دانیشتن و گفتوگۆیە.\n\n#چا #کەلتوور"),
    ("mamosta_hemin", "ckb",
     "«إنما الأعمال بالنيات» (بوخاری و موسلیم)\n\nکارەکان بە نیەتەکان دەبەسترێنەوە. "
     "ئەمە بنەمایەکی گەورەیە: چی بکەیت گرنگە، بەڵام بۆچی دەیکەیت گرنگترە.\n\n#فەرموودە #نیەت"),
    ("aram", "ckb",
     "گەڕانی ئەمڕۆ لە بازاڕی قەیسەری هەولێر: ئەو مۆمدانە مسییانەی کە هێشتا دەنگی چەکوش لە دەستی ئوستادەکانەوە دێت. "
     "هەندێک شت ناگۆڕێن، چونکە نابێت بگۆڕێن.\n\n#هەولێر #بازاڕ"),

    # ═══════════════════════════ Kurmancî ═════════════════════════════════
    ("rodi", "ku",
     "MEM Û ZÎN\n\nEhmedê Xanî (1650–1707) destana Mem û Zînê di sala 1692an de nivîsî. Di wê de, ne tenê evîn, her wiha xewna miletekî jî heye. "
     "Xanî bi zimanê kurdî nivîsî da ku kurd jî xwedî edebiyatek bin.\n\n#MemûZîn #EhmedêXanî #Kurdî"),
    ("rodi", "ku",
     "Mela Mehmûdê Bayezîdî di sala 1858an de çand û kevneşopiya kurdan berhev kir û ew nivîsî. Berhema wî, \"Adat û Rusûmatnameyê Ekradiye\", "
     "ji bo lêkolînerên îro jî çavkaniyek giring e.\n\n#MelaMehmûd #Kurdî #Dîrok"),
    ("jiyan", "ku",
     "HESKÎF\n\nHeskîf (Hasankeyf), li ser çemê Dîcleyê, bi hezaran salan e wekî bajarekî ye. Gava avê bendava Ilısuyê bilind bû, beşek ji avahiyan koçî cihekî nû kirin, "
     "beşa mezin jî di bin avê de ma. Çîroka wê di wêneyan de dimîne.\n\n#Heskîf #Dîcle", "hasankeyf"),
    ("jiyan", "ku",
     "Bi hezaran Kurd îro jî Newrozê li hev dicivînin: agir, govend û cil û bergên rengîn. Newroz ne tenê cejnek e, nîşana hêviyê ye ji bo salek nû. Newroza we pîroz be!\n\n#Newroz #Kurdistan", "kurdish_dress"),
    ("rodi", "ku",
     "ALFABEYA HAWARÊ\n\nCeladet Bedirxan di sala 1932an de, di kovara Hawarê de, alfabeya latînî ya kurdî ya ku îro jî tê bikaranîn pêşkêş kir. "
     "Bi 31 tîpan zimanê kurmancî xwe dinivîse û dixwîne.\n\n#Hawar #Kurmancî"),
    ("jiyan", "ku",
     "Bajarê Amedê bi dîwarên xwe yên reş ên bazaltê tê nasîn. Roja ku li ser wan geriyam, dengê bazara kevn ji jêr dihat. "
     "Hin bajar di dîwarên xwe de dijîn.\n\n#Amed #Diyarbakır #Dîrok"),

    # ═══════════════════════════ العربية ══════════════════════════════════
    ("sh_abdullah", "ar",
     "قال النبي ﷺ: «خيركم من تعلّم القرآن وعلّمه» (رواه البخاري).\n\nلم يقل «من حفظه» وحده، بل جمع بين التعلّم والتعليم. "
     "وكل من فهم آية ثم شرحها لغيره دخل في هذه الخيرية بإذن الله.\n\n#حديث #القرآن #المدينة_المنورة", "nabawi"),
    ("nour", "ar",
     "الخط العربي\n\nفي عام ٢٠٢١ أدرجت اليونسكو «الخط العربي: المعارف والمهارات والممارسات» في قائمة التراث الثقافي غير المادي. "
     "ومن أشهر أنواعه: الثلث والنسخ والديواني والرقعة والكوفي والفارسي، ولكل خط ميزانه وإيقاعه.\n\n#الخط_العربي #فن #اليونسكو", "calligraphy"),
    ("sh_samir", "ar",
     "﴿أَلَا بِذِكْرِ اللَّهِ تَطْمَئِنُّ الْقُلُوبُ﴾ [الرعد: ٢٨]\n\nالطمأنينة هنا ليست غياب التعب، بل حضور المعنى. "
     "القلب الذي يعرف إلى أين يتجه يهدأ مهما اشتدّ الطريق.\n\n#تفسير #القرآن"),
    ("rana", "ar",
     "شارع المتنبي في بغداد\n\nكل جمعة يمتلئ الشارع بالكتب والقرّاء وبائعي الكتب القديمة، وفيه مقاهٍ تقدّم الشاي إلى جانب النقاش. "
     "سُمّي على اسم أبي الطيب المتنبي، وما زال سوق الورّاقين الذي عرفته بغداد منذ العصر العباسي حاضرًا فيه بشكل ما.\n\n#بغداد #كتب #المتنبي"),
    ("hamad", "ar",
     "من أحكام التجويد\n\nحروف الحلق ستة: الهمزة والهاء والعين والحاء والغين والخاء. "
     "إذا جاء بعد النون الساكنة أو التنوين واحد منها فالحكم الإظهار الحلقي. تدرّب عليها ببطء، فالسرعة تأتي لاحقًا.\n\n#تجويد #القرآن", "quran_ms"),
    ("dr_fatima", "ar",
     "جامعة القرويين\n\nأسّستها فاطمة الفهرية في مدينة فاس سنة ٢٤٥هـ (٨٥٩م). تُعدّ من أقدم المؤسسات التعليمية التي ما زالت قائمة، "
     "وقد درس فيها وعلّم فيها علماء كبار في الفقه والنحو والفلك.\n\n#فاس #القرويين #فاطمة_الفهرية", "qarawiyyin"),
    ("dr_hassan", "ar",
     "التمر في السنّة\n\nقال النبي ﷺ: «من تصبّح كل يوم بسبع تمرات عجوة لم يضرّه في ذلك اليوم سمّ ولا سحر» (متفق عليه). "
     "وتمر العجوة من أشهر ما تنتجه المدينة المنورة، وهو غذاء متكامل في الصيام والسفر.\n\n#تمر #المدينة #رمضان", "dates"),
    ("karim", "ar",
     "الأزهر الشريف\n\nأُسّس الجامع الأزهر في القاهرة سنة ٣٥٩هـ (٩٧٠م) في العهد الفاطمي وأتمّ بناءه سنة ٣٦١هـ (٩٧٢م). "
     "ومنذ قرون صار جامعة وجامعًا، ويقصده الطلاب من مصر وآسيا وأفريقيا.\n\n#الأزهر #القاهرة", "al_azhar"),
    ("sh_yusuf", "ar",
     "القواعد الفقهية الكبرى الخمس\n\n١) الأمور بمقاصدها\n٢) اليقين لا يزول بالشك\n٣) المشقة تجلب التيسير\n٤) الضرر يُزال\n٥) العادة محكَّمة\n\n"
     "كل مسألة فقهية معاصرة تقريبًا تمرّ عبر واحدة من هذه القواعد.\n\n#فقه #القواعد_الفقهية"),
    ("zainab", "ar",
     "جامع عقبة بن نافع بالقيروان\n\nأسّسه عقبة بن نافع سنة ٥٠هـ (٦٧٠م)، وهو من أقدم المساجد في المغرب الإسلامي. "
     "تقف مئذنته المربعة كأنها شاهد على ألف وثلاثمائة سنة من الصلوات.\n\n#القيروان #تونس", "kairouan"),
    ("hamza", "ar",
     "موسم الزيتون\n\nمع أواخر الخريف تبدأ العائلات في قطف الزيتون: الأطفال يجمعون ما سقط والكبار على السلالم. "
     "وبعدها المعصرة ورائحة الزيت الجديد. شجرة الزيتون في بلادنا ليست مجرد شجرة.\n\n#زيتون #فلسطين", "olive"),
    ("karim", "ar",
     "١٨ ديسمبر من كل عام: اليوم العالمي للغة العربية، الذي أقرّته الأمم المتحدة. "
     "العربية إحدى اللغات الرسمية الست في الأمم المتحدة، ويتحدثها مئات الملايين، وهي لغة القرآن. كل عام وأنتم بخير.\n\n#اللغة_العربية #اليوم_العالمي_للغة_العربية"),
    ("huda", "ar",
     "جدة التاريخية (البلد)\n\nبيوت المرجان والرواشين الخشبية في «جدة التاريخية» أُدرجت في قائمة التراث العالمي لليونسكو سنة ٢٠١٤. "
     "كل راوشن صُمِّم ليسمح بمرور الهواء ويحفظ الخصوصية، وهي حلول بيئية سبقت زمانها.\n\n#جدة #عمارة #تراث"),
    ("nour", "ar",
     "﴿وَرَتِّلِ الْقُرْآنَ تَرْتِيلًا﴾ [المزمل: ٤]\n\nالترتيل ليس بطء القراءة فقط، بل وضوح الحروف وحضور المعنى. "
     "وهذا ما يحاول الخطّاط أيضًا: أن يكتب الحرف كما يُنطق.\n\n#قرآن #خط"),

    # ═══════════════════════════ فارسی ════════════════════════════════════
    ("dr_reza", "fa",
     "میدان نقش جهان اصفهان\n\nمیدان نقش جهان در دورهٔ صفوی و در زمان شاه عباس اول ساخته شد و در سال ۱۹۷۹ در فهرست میراث جهانی یونسکو ثبت شد. "
     "مسجد شاه، مسجد شیخ لطف‌الله، عالی‌قاپو و بازار قیصریه چهار ضلع آن هستند.\n\n#اصفهان #نقش_جهان #میراث_جهانی", "naqsh_jahan"),
    ("maryam_fa", "fa",
     "مسجد شیخ لطف‌الله\n\nدر دورهٔ شاه عباس اول، بین سال‌های ۱۶۰۳ تا ۱۶۱۹ میلادی ساخته شد. کاشی‌کاری فیروزه‌ای و کرمی گنبد آن بی‌نظیر است و "
     "نور صبح، وقتی از پنجره‌های ریز عبور می‌کند، روی کاشی‌ها رنگ عوض می‌کند.\n\n#اصفهان #مسجد #عکاسی", "lotfollah"),
    ("dr_reza", "fa",
     "بنی‌آدم اعضای یک پیکرند\nکه در آفرینش ز یک گوهرند\nچو عضوی به درد آورَد روزگار\nدگر عضوها را نماند قرار\n\n— سعدی شیرازی، گلستان\n\n"
     "فرشی با این بیت‌ها در سازمان ملل در نیویورک نصب شده است.\n\n#سعدی #شعر_فارسی"),
    ("dr_reza", "fa",
     "بشنو از نی چون حکایت می‌کند\nوز جدایی‌ها شکایت می‌کند\n\n— مولانا جلال‌الدین رومی، مثنوی معنوی\n\n"
     "مولانا در قرن هفتم هجری در قونیه زندگی کرد و مثنوی را در شش دفتر سرود. امروز در سراسر دنیا خوانده می‌شود.\n\n#مولانا #مثنوی"),
    ("maryam_fa", "fa",
     "مسجد نصیرالملک شیراز، که به «مسجد صورتی» هم معروف است، در دورهٔ قاجار ساخته شد. شیشه‌های رنگی ورودی آن صبح‌ها نور را به قالیچه‌ها می‌ریزند. "
     "همین چند دقیقه برای ایستادن کافی است.\n\n#شیراز #مسجد_نصیرالملک", "nasir_almulk"),

    # ═══════════════════════════ اردو ═════════════════════════════════════
    ("dr_tariq", "ur",
     "﴿فَإِنَّ مَعَ الْعُسْرِ يُسْرًا ۝ إِنَّ مَعَ الْعُسْرِ يُسْرًا﴾ [الشرح: ٥-٦]\n\n\"بے شک ہر مشکل کے ساتھ آسانی ہے۔\" "
     "یہ بات دو بار دہرائی گئی ہے۔ مشکل کے ساتھ ہی آسانی ہے، اس کے بعد نہیں۔\n\n#قرآن #تفسیر"),
    ("ayesha", "ur",
     "علامہ اقبال (۱۸۷۷–۱۹۳۸)\n\nخودی کو کر بلند اتنا کہ ہر تقدیر سے پہلے\nخدا بندے سے خود پوچھے بتا تیری رضا کیا ہے\n\n"
     "اقبال کی شاعری میں خودی کا مطلب غرور نہیں، اپنی صلاحیت اور ذمہ داری کی پہچان ہے۔\n\n#اقبال #اردو_شاعری"),
    ("ayesha", "ur",
     "وزیر خان مسجد، لاہور\n\nسترہویں صدی (۱۶۳۵ء کے لگ بھگ) میں مغل دور میں بننے والی یہ مسجد اپنی کاشی کاری اور رنگین نقش و نگار کی وجہ سے مشہور ہے۔ "
     "اندرون لاہور کی تنگ گلیوں سے گزر کر آتے ہیں تو ایک دم روشنی کھلتی ہے۔\n\n#لاہور #وزیرخان", "wazir_khan"),
    ("dr_tariq", "ur",
     "بادشاہی مسجد، لاہور\n\nمغل بادشاہ اورنگ زیب عالمگیر نے ۱۶۷۱ء سے ۱۶۷۳ء کے درمیان بنوائی۔ "
     "صدیوں تک یہ برصغیر کی سب سے بڑی مساجد میں شمار ہوتی رہی اور آج بھی ہزاروں نمازی اس کے صحن میں سما جاتے ہیں۔\n\n#لاہور #بادشاہی_مسجد", "badshahi"),
    ("noor", "ur",
     "دریائے سندھ تین ہزار کلومیٹر سے زیادہ لمبا ہے۔ تبت سے نکل کر پاکستان کے پورے ملک کو سیراب کرتا ہوا بحیرۂ عرب میں گرتا ہے۔ "
     "ایک دریا، ایک ملک کی زندگی۔\n\n#سندھ #پاکستان", "indus_img"),
    ("maryam", "ur",
     "طب کی طالبہ کے طور پر ایک بات سیکھی: علاج کرنے والا ہاتھ بھی ایک امانت ہے۔ "
     "اللہ ہر مریض کو شفا دے اور ہمیں خدمت کی توفیق دے۔ آمین۔\n\n#طب #خدمت"),
    ("ayesha", "ur",
     "غالب کا یہ مصرع ہر طالب علم کو یاد رہتا ہے:\n\nہزاروں خواہشیں ایسی کہ ہر خواہش پہ دم نکلے\nبہت نکلے مرے ارمان لیکن پھر بھی کم نکلے\n\n"
     "مرزا اسد اللہ خان غالب ۱۸۶۹ء میں دہلی میں فوت ہوئے۔\n\n#غالب #شاعری"),

    # ═══════════════════════════ Bahasa Indonesia ═════════════════════════
    ("fauzan", "id",
     "MASJID ISTIQLAL\n\nMasjid Istiqlal di Jakarta diresmikan pada 1978 dan merupakan salah satu masjid terbesar di Asia Tenggara. "
     "Arsiteknya, Friedrich Silaban, adalah seorang Kristen Protestan; masjid ini sering disebut sebagai simbol kerukunan di Indonesia.\n\n#Istiqlal #Jakarta #Indonesia", "istiqlal"),
    ("siti", "id",
     "KATA SERAPAN ARAB\n\nBanyak kata sehari-hari dalam bahasa Indonesia berasal dari bahasa Arab: ilmu, kitab, waktu, adil, selamat, sabar, hikmah, dan masih banyak lagi. "
     "Tanpa sadar, kita berbicara dengan sedikit bahasa Arab setiap hari.\n\n#BahasaIndonesia #BahasaArab"),
    ("fauzan", "id",
     "Rasulullah ﷺ bersabda: \"Sebaik-baik kalian adalah yang belajar Al-Qur'an dan mengajarkannya.\" (HR. Bukhari)\n\n"
     "Di pesantren-pesantren Nusantara, hadis ini hidup setiap hari: santri belajar, lalu mengajar adik kelasnya.\n\n#Hadis #Pesantren"),
    ("fauzan", "id",
     "Islam di Nusantara tumbuh lewat pelabuhan, pasar, dan pesantren. Dalam tradisi Jawa, para wali yang dikenal sebagai Walisongo "
     "berdakwah dengan seni, budaya, dan perdagangan. Pendekatan itu masih terasa dalam banyak tradisi lokal.\n\n#Walisongo #SejarahIslam"),
    ("siti", "id",
     "Mengajar bahasa Arab di pesantren putri mengajarkan saya satu hal: yang paling sulit bukan nahwu atau sharaf, melainkan sabar. "
     "Tapi ketika seorang santri akhirnya membaca satu paragraf tanpa harakat, rasanya semua lelah hilang.\n\n#BahasaArab #Santri"),

    # ═══════════════════════════ Français ═════════════════════════════════
    ("yasmine", "fr",
     "LA MOSQUÉE HASSAN II\n\nAchevée en 1993 à Casablanca, elle est en partie construite sur l'Atlantique. Son minaret d'environ 210 mètres compte parmi les plus hauts du monde. "
     "Les artisans marocains y ont travaillé le zellige, le bois de cèdre et le plâtre sculpté.\n\n#Casablanca #HassanII #Maroc", "hassan2"),
    ("yasmine", "fr",
     "LA KOUTOUBIA\n\nLe minaret de la Koutoubia, à Marrakech, date du XIIe siècle, époque almohade. Son nom vient de « kutubiyyin », les libraires : "
     "le marché de manuscrits se tenait autrefois à ses pieds.\n\n#Marrakech #Koutoubia", "koutoubia"),
    ("amadou", "fr",
     "LA GRANDE MOSQUÉE DE DJENNÉ\n\nConstruite en terre crue, elle est chaque année recrépie par les habitants lors d'une grande fête. "
     "La vieille ville de Djenné est inscrite au patrimoine mondial de l'UNESCO depuis 1988.\n\n#Djenné #Mali #Patrimoine", "djenne"),
    ("amadou", "fr",
     "TOMBOUCTOU\n\nDes centaines de milliers de manuscrits ont été conservés à Tombouctou, par des familles qui les ont gardés pendant des siècles. "
     "Médecine, astronomie, droit, poésie : le Sahel écrivait.\n\n#Tombouctou #Manuscrits", "timbuktu"),
    ("yasmine", "fr",
     "Un carnet de croquis, des minarets : à chaque ville, une silhouette différente. "
     "Carré au Maghreb, octogonal à l'est, élancé en Turquie. Et on reconnaît un pays rien qu'à sa façon d'appeler à la prière.\n\n#Minarets #Architecture"),

    # ═══════════════════════════ Bosanski ═════════════════════════════════
    ("emina", "bs",
     "GAZI HUSREV-BEGOVA DŽAMIJA\n\nZavršena 1531. u Sarajevu, ova džamija je najvažnija u Bosni i Hercegovini i jedna od najljepših osmanskih građevina na Balkanu. "
     "Gazi Husrev-beg je za grad uradio i medresu, hamam i biblioteku.\n\n#Sarajevo #Baščaršija", "gazi_husrev"),
    ("emina", "bs",
     "STARI MOST\n\nMostarski most gradio se od 1557. do 1566. po projektu Mimara Hajrudina. Srušen je 9. novembra 1993, a obnovljen i ponovo otvoren 2004. "
     "UNESCO ga je upisao na listu svjetske baštine 2005. godine.\n\n#Mostar #StariMost", "stari_most"),
    ("emina", "bs",
     "Bosanska kafa se ne pije na brzinu: džezva, fildžan, rahat-lokum i razgovor. Kad nekome kažeš \"dođi na kafu\", ne misliš na kofein, nego na vrijeme.\n\n#BosanskaKafa #Sarajevo", "turkish_coffee"),
    ("emina", "bs",
     "Biblioteka je jedino mjesto na kojem tišina nije praznina, nego razgovor sa svim ljudima koji su ikad pisali. "
     "Neka vam nedjelja bude mirna.\n\n#Knjige #Sarajevo"),

    # ═══════════════════════════ Kiswahili ════════════════════════════════
    ("juma", "sw",
     "KISWAHILI NA KIARABU\n\nKiswahili kina maneno mengi yaliyotokana na Kiarabu: kitabu, safari, salamu, hekima, sala, dua, heshima. "
     "Lugha yetu ni mfano wa jinsi bahari inavyounganisha watu na tamaduni.\n\n#Kiswahili #Zanzibar"),
    ("juma", "sw",
     "Pwani ya Afrika Mashariki imekuwa na biashara ya bahari kwa karne nyingi. Miji kama Kilwa, Lamu na Unguja ilikuwa vituo vya elimu, biashara na ujenzi wa misikiti ya matumbawe. "
     "Msikiti wa zamani ukiwa ukingoni mwa bahari una hadithi nyingi.\n\n#Zanzibar #Pwani #Historia"),
    ("juma", "sw",
     "Mwezi wa Ramadhani unapokaribia, masoko ya Unguja hujaa tende, maziwa ya nazi na mchele. Familia zinaanza kupanga futari. "
     "Ramadhani Kareem kwa kila msomaji.\n\n#Ramadhani #Zanzibar", "dates"),

    # ═══════════════════════════ Hausa ════════════════════════════════════
    ("idris", "ha",
     "Kunu abin sha ne na gargajiya a arewacin Najeriya, musamman a lokacin Ramadan. Ana yin sa da gero ko dawa, kuma yana da dadi bayan azumi. "
     "(Kunu is a traditional millet drink of northern Nigeria, popular at iftar.)\n\n#Kunu #Kano #Ramadan"),
]

# Reels: clip key -> (author key, language, caption). The seeder adds the
# photographer's credit and licence under each caption.
REELS = {
    "kurdish_dhikr": ("mamosta_hemin", "ckb",
                      "زیکر لە خانەقاکانی کوردستان. دەنگ و ڕیتم و هەناسە، هەموو بە یەکەوە. "
                      "ئەم ڤیدیۆیە زیکری سۆفییانی کورد نیشان دەدات.\n\n#زیکر #سۆفیگەری #کوردستان"),
    "kurdish_folk": ("dyar", "ckb",
                     "هەڵپەڕکێی کوردی: دەستی یەکتر دەگرن، یەک ڕیتم، یەک هەنگاو. "
                     "ئەمە یەکێکە لە جوانترین شێوەکانی کۆبوونەوە.\n\n#هەڵپەڕکێ #کوردستان #کەلتوور"),
    "whirling_dervishes": ("emre", "tr",
                           "SEMA\n\nMevlevî sema töreni: bir el göğe, bir el yere. Dönen derviş merkezde sabit durur; "
                           "Mevlânâ'nın öğrettiği şey tam olarak budur.\n\n#Sema #Mevlevi #İstanbul"),
    "isfahan_adhan": ("maryam_fa", "fa",
                      "اذان در مسجد شاه اصفهان. زیر گنبد، صدا چند ثانیه می‌ماند و بعد آرام آرام در کاشی‌ها حل می‌شود.\n\n#اصفهان #اذان #مسجد_شاه"),
    "isfahan_bread": ("maryam_fa", "fa",
                      "نانوایی صبح اصفهان. بوی نان تازه خیابان را بیدار می‌کند، قبل از اینکه مغازه‌ها باز شوند.\n\n#اصفهان #نان #صبح"),
    "camlica": ("meryem", "tr",
                "BÜYÜK ÇAMLICA CAMİİ\n\n2019'da ibadete açılan cami, İstanbul'un en büyük camisidir; altı minaresi ve geniş avlusuyla şehrin iki yakasından görülür.\n\n#Çamlıca #İstanbul"),
    "bursa_ulucami": ("ali", "tr",
                      "BURSA ULU CAMİİ\n\nYıldırım Bayezid döneminde, 1396-1399 yıllarında yapılan cami yirmi kubbesiyle tanınır. "
                      "İçerideki hat levhaları Osmanlı hat sanatının en güzel örneklerindendir.\n\n#Bursa #UluCami"),
    "al_faruq": ("siti", "id",
                 "Masjid Agung Al Faruq di Sangatta, Kalimantan Timur. Dari kubah dan menaranya terlihat bahwa masjid ini dibangun dengan cinta.\n\n#Masjid #Kalimantan #Indonesia"),
    "algiers_mosque": ("yasmine", "fr",
                       "ALGER — LA GRANDE MOSQUÉE\n\nLes images datent du chantier, en janvier 2018. Avec son minaret de 265 mètres, "
                       "la mosquée d'Alger (Djamaâ el-Djazaïr) est devenue le minaret le plus haut du monde.\n\n#Alger #Algérie #Mosquée"),
    "stari_most_reel": ("emina", "bs",
                        "STARI MOST — Mostar. Kad voda ispod mosta zasvijetli, shvatiš zašto su ga graditelji nazvali jednim lukom.\n\n#Mostar #StariMost"),
    "mostar_coffee": ("emina", "bs",
                      "Bosanska kafa i rahat-lokum u Kujundžiluku, s pogledom na Stari most. Bolji početak dana ne postoji.\n\n#BosanskaKafa #Mostar"),
    "kolkata_iftar": ("ayesha", "ur",
                      "افطار کی رونق۔ زکریا اسٹریٹ، کولکاتا، رمضان کی شام کو کھانوں کی خوشبو اور لوگوں کی چہل پہل سے بھر جاتی ہے۔\n\n#افطار #رمضان #کولکاتا"),
}
