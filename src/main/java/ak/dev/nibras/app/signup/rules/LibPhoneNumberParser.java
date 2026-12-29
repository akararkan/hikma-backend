package ak.dev.nibras.app.signup.rules;

import ak.dev.nibras.app.signup.rules.ContactRules.NumberParser;
import ak.dev.nibras.app.signup.rules.ContactRules.ParsedNumber;
import com.google.i18n.phonenumbers.NumberParseException;
import com.google.i18n.phonenumbers.PhoneNumberUtil;
import com.google.i18n.phonenumbers.PhoneNumberUtil.PhoneNumberFormat;
import com.google.i18n.phonenumbers.PhoneNumberUtil.PhoneNumberType;
import com.google.i18n.phonenumbers.Phonenumber.PhoneNumber;

import java.util.Locale;

/**
 * Phone numbers through Google's libphonenumber (Apache-2.0, approved by the owner 2026-12-29). Same contract as the
 * built-in {@link PhoneParser}: an E.164 string and whether the number can receive an SMS, or null for junk.
 *
 * <p>Intentional differences from the built-in parser (see {@code PhoneParserComparisonTest}): a number must be VALID for its
 * country's real numbering plan (the built-in only checks 8 to 15 digits), and "mobile" is exact for every country (mobile,
 * or fixed-line-or-mobile such as the US/Canada), not only for Iraq. Nothing here logs: phone numbers never reach a log.
 */
public final class LibPhoneNumberParser implements NumberParser {

    private final PhoneNumberUtil util = PhoneNumberUtil.getInstance();

    @Override
    public ParsedNumber parse(String raw, String region) {
        if (raw == null) return null;
        String trimmed = raw.trim();
        if (trimmed.isEmpty() || trimmed.length() > 64) return null;
        try {
            // "00" is the international prefix on every phone the owner's users have; libphonenumber only knows it per region.
            String s = trimmed.startsWith("00") ? "+" + trimmed.substring(2) : trimmed;
            String r = region == null ? null : region.toUpperCase(Locale.ROOT);
            PhoneNumber n = util.parse(s, r);
            if (n.hasExtension()) return null;
            if (!util.isValidNumber(n)) return null;
            PhoneNumberType t = util.getNumberType(n);
            boolean mobile = t == PhoneNumberType.MOBILE || t == PhoneNumberType.FIXED_LINE_OR_MOBILE;
            return new ParsedNumber(util.format(n, PhoneNumberFormat.E164), mobile);
        } catch (NumberParseException e) {
            return null;
        }
    }
}
