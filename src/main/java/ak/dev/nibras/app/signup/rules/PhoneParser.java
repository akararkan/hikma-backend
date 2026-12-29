package ak.dev.nibras.app.signup.rules;

import ak.dev.nibras.app.signup.rules.ContactRules.NumberParser;
import ak.dev.nibras.app.signup.rules.ContactRules.ParsedNumber;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * The built-in phone-number parser (no phone-number library is approved yet). It satisfies
 * {@code src/test/resources/signup/phone-vectors.json}, which the TypeScript and web ports share.
 *
 * <p>What it does: maps Arabic-Indic and Persian digits to ASCII; ignores spaces, dots, dashes and parentheses; a leading
 * '+' or '00' means international; an inner "(0)" after the country code is dropped; national input loses one leading 0
 * (trunk prefix) and gets the region's calling code; international input is matched against the calling-code table
 * (longest prefix of 1 to 3 digits, unknown code gives null); the result must be '+' and 8 to 15 digits.
 *
 * <p>Mobile or landline is exact only for Iraq (+964): a number starting with 7 must have exactly 10 digits and is mobile
 * when the second digit is 3 to 9; any other Iraqi number of 8 or 9 digits is accepted as a landline. Every other country
 * is accepted as mobile when it is a plausible E.164 number. Swap this class for libphonenumber behind
 * {@link NumberParser} when that dependency is approved. Nothing here logs: phone numbers never reach a log.
 */
public final class PhoneParser implements NumberParser {

    public static final PhoneParser INSTANCE = new PhoneParser();

    /** ISO2 and calling code ("+" left out), from nibras-web/src/lib/dialCodes.js COUNTRIES. A code longer than 3 digits is a NANP territory. */
    private static final String DIAL_TABLE =
            "AD:376 AE:971 AF:93 AG:1268 AI:1264 AL:355 AM:374 AO:244 AR:54 AS:1684 " +
            "AT:43 AU:61 AW:297 AZ:994 BA:387 BB:1246 BD:880 BE:32 BF:226 BG:359 " +
            "BH:973 BI:257 BJ:229 BM:1441 BN:673 BO:591 BR:55 BS:1242 BT:975 BW:267 " +
            "BY:375 BZ:501 CA:1 CD:243 CF:236 CG:242 CH:41 CI:225 CK:682 CL:56 " +
            "CM:237 CN:86 CO:57 CR:506 CU:53 CV:238 CW:599 CY:357 CZ:420 DE:49 " +
            "DJ:253 DK:45 DM:1767 DO:1809 DZ:213 EC:593 EE:372 EG:20 ER:291 ES:34 " +
            "ET:251 FI:358 FJ:679 FK:500 FM:691 FO:298 FR:33 GA:241 GB:44 GD:1473 " +
            "GE:995 GF:594 GH:233 GI:350 GL:299 GM:220 GN:224 GP:590 GQ:240 GR:30 " +
            "GT:502 GU:1671 GW:245 GY:592 HK:852 HN:504 HR:385 HT:509 HU:36 ID:62 " +
            "IE:353 IL:972 IN:91 IQ:964 IR:98 IS:354 IT:39 JM:1876 JO:962 JP:81 " +
            "KE:254 KG:996 KH:855 KI:686 KM:269 KN:1869 KP:850 KR:82 KW:965 KY:1345 " +
            "KZ:7 LA:856 LB:961 LC:1758 LI:423 LK:94 LR:231 LS:266 LT:370 LU:352 " +
            "LV:371 LY:218 MA:212 MC:377 MD:373 ME:382 MG:261 MH:692 MK:389 ML:223 " +
            "MM:95 MN:976 MO:853 MP:1670 MQ:596 MR:222 MS:1664 MT:356 MU:230 MV:960 " +
            "MW:265 MX:52 MY:60 MZ:258 NA:264 NC:687 NE:227 NG:234 NI:505 NL:31 " +
            "NO:47 NP:977 NR:674 NU:683 NZ:64 OM:968 PA:507 PE:51 PF:689 PG:675 " +
            "PH:63 PK:92 PL:48 PR:1787 PS:970 PT:351 PW:680 PY:595 QA:974 RE:262 " +
            "RO:40 RS:381 RU:7 RW:250 SA:966 SB:677 SC:248 SD:249 SE:46 SG:65 " +
            "SI:386 SK:421 SL:232 SM:378 SN:221 SO:252 SR:597 SS:211 ST:239 SV:503 " +
            "SX:1721 SY:963 SZ:268 TC:1649 TD:235 TG:228 TH:66 TJ:992 TL:670 TM:993 " +
            "TN:216 TO:676 TR:90 TT:1868 TV:688 TW:886 TZ:255 UA:380 UG:256 US:1 " +
            "UY:598 UZ:998 VC:1784 VE:58 VG:1284 VI:1340 VN:84 VU:678 WS:685 YE:967 " +
            "ZA:27 ZM:260 ZW:263";

    /** ISO2 to the calling code used to build a national number (a NANP territory such as JM 1876 uses "1"). */
    private static final Map<String, String> CALLING_CODE_OF_REGION = new HashMap<>();
    /** Calling code (1 to 3 digits) to the ISO2 used by {@link #regionOf}. */
    private static final Map<String, String> REGION_OF_CALLING_CODE = new HashMap<>();

    static {
        for (String pair : DIAL_TABLE.trim().split("\\s+")) {
            String iso = pair.substring(0, 2);
            String dial = pair.substring(3);
            String code = dial.length() > 3 ? "1" : dial;
            CALLING_CODE_OF_REGION.put(iso, code);
            if (dial.length() <= 3) REGION_OF_CALLING_CODE.putIfAbsent(dial, iso);
        }
        REGION_OF_CALLING_CODE.put("1", "US");     // NANP is shared by many countries: the allow-list uses one id for all
        REGION_OF_CALLING_CODE.put("7", "RU");     // shared by RU and KZ
    }

    private static final int MIN_DIGITS = 8;
    private static final int MAX_DIGITS = 15;

    private PhoneParser() {
    }

    /** Maps Arabic-Indic (U+0660..0669) and Persian (U+06F0..06F9) digits to ASCII; everything else is kept. */
    static String asciiDigits(String s) {
        StringBuilder b = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= '\u0660' && c <= '\u0669') b.append((char) ('0' + (c - '\u0660')));
            else if (c >= '\u06F0' && c <= '\u06F9') b.append((char) ('0' + (c - '\u06F0')));
            else b.append(c);
        }
        return b.toString();
    }

    /** Space, tab, no-break space, dot and dash are dropped everywhere; parentheses are handled separately. Anything else that is not a digit makes the number invalid. */
    private static boolean isSeparator(char c) {
        return c == ' ' || c == '\t' || c == '\u00A0' || c == '.' || c == '-';
    }

    private static String withoutSeparators(String s) {
        StringBuilder b = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) if (!isSeparator(s.charAt(i))) b.append(s.charAt(i));
        return b.toString();
    }

    /** @param raw a number as typed or stored; @param region ISO2 of the person's country (any case), used for national numbers. Returns null when it is not a usable number. */
    @Override
    public ParsedNumber parse(String raw, String region) {
        if (raw == null) return null;
        String s = withoutSeparators(asciiDigits(raw));
        boolean international = false;
        if (s.startsWith("+")) {
            international = true;
            s = s.substring(1);
        } else if (s.startsWith("00")) {
            international = true;
            s = s.substring(2);
        }
        String code;
        if (international) {
            code = callingCodeAtStart(s);
            if (code == null) return null;
            s = s.substring(code.length());
            if (s.startsWith("(0)")) s = s.substring(3);            // "+964 (0) 750 ...": only directly after the country code
        } else {
            code = region == null ? null : CALLING_CODE_OF_REGION.get(region.toUpperCase(Locale.ROOT));
            if (code == null) return null;
        }
        s = s.replace("(", "").replace(")", "");
        for (int i = 0; i < s.length(); i++) if (s.charAt(i) < '0' || s.charAt(i) > '9') return null;   // letters, '#', '*', extension marks and so on
        String national = !international && s.startsWith("0") ? s.substring(1) : s;
        String e164Digits = code + national;
        if (national.isEmpty() || e164Digits.length() < MIN_DIGITS || e164Digits.length() > MAX_DIGITS) return null;
        String e164 = "+" + e164Digits;
        if (code.equals("964")) return iraq(e164, national);
        return new ParsedNumber(e164, true);
    }

    /** Iraq: 7xxxxxxxxx (10 digits) is a mobile number when the second digit is 3 to 9; 8 or 9 digits are landlines. */
    private static ParsedNumber iraq(String e164, String national) {
        if (national.startsWith("7")) {
            if (national.length() != 10) return null;
            char second = national.charAt(1);
            return new ParsedNumber(e164, second >= '3' && second <= '9');
        }
        if (national.length() == 8 || national.length() == 9) return new ParsedNumber(e164, false);
        return null;
    }

    private static String callingCodeAtStart(String digits) {
        for (int len = Math.min(3, digits.length()); len >= 1; len--) {
            String c = digits.substring(0, len);
            if (REGION_OF_CALLING_CODE.containsKey(c)) return c;
        }
        return null;
    }

    /** The ISO2 of an E.164 number by its calling code (NANP "+1" gives "US", "+7" gives "RU"), or null when the code is unknown. */
    public static String regionOf(String e164) {
        if (e164 == null) return null;
        StringBuilder d = new StringBuilder();
        for (int i = 0; i < e164.length(); i++) {
            char c = e164.charAt(i);
            if (c >= '0' && c <= '9') d.append(c);
            else if (!(c == '+' && i == 0)) return null;
        }
        String code = callingCodeAtStart(d.toString());
        return code == null ? null : REGION_OF_CALLING_CODE.get(code);
    }

    /** The calling code (digits, no '+') of a region such as "IQ" gives "964"; null when the region is unknown. */
    public static String callingCodeOf(String regionIso2) {
        return regionIso2 == null ? null : CALLING_CODE_OF_REGION.get(regionIso2.toUpperCase(Locale.ROOT));
    }

    /** Splits an E.164 number into {calling code, national number}, or null when the calling code is unknown. */
    public static String[] splitCountry(String e164) {
        if (e164 == null) return null;
        String d = e164.startsWith("+") ? e164.substring(1) : e164;
        for (int i = 0; i < d.length(); i++) if (d.charAt(i) < '0' || d.charAt(i) > '9') return null;
        String code = callingCodeAtStart(d);
        return code == null ? null : new String[]{code, d.substring(code.length())};
    }
}
