package ak.dev.nibras.app.signup;

import ak.dev.nibras.app.security.crypto.Hashing;
import ak.dev.nibras.app.signup.data.SignupQueries;
import ak.dev.nibras.app.signup.rules.ContactRules.ParsedNumber;
import ak.dev.nibras.app.signup.rules.PhoneParser;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Lets someone sign in with the phone number they signed up with: an identifier that is written with a leading "+" (or "00") and a country code is
 * turned into the username behind it. The password is still always required, so a number alone never signs anyone in. When nothing matches the
 * identifier is returned unchanged, so the failure looks exactly like a wrong username.
 */
@Component
public class PhoneLoginResolver {

    private static final Pattern INTERNATIONAL = Pattern.compile("^(\\+|00)[0-9\\s().-]{7,24}$");

    private final NamedParameterJdbcTemplate jdbc;
    private final String pepper;
    private final ak.dev.nibras.app.signup.rules.ContactRules.NumberParser numberParser;

    public PhoneLoginResolver(NamedParameterJdbcTemplate jdbc, @Value("${app.security.contact.pepper:${app.otp.pepper:}}") String pepper,
                              ak.dev.nibras.app.signup.rules.ContactRules.NumberParser numberParser) {
        this.numberParser = numberParser;
        this.jdbc = jdbc;
        this.pepper = pepper;
    }

    public String resolve(String identifier) {
        if (identifier == null || !INTERNATIONAL.matcher(identifier.trim()).matches()) return identifier;
        try {
            ParsedNumber p = numberParser.parse(identifier.trim(), "IQ");
            if (p == null) return identifier;
            List<Map<String, Object>> rows = jdbc.queryForList(SignupQueries.S6_USERNAME_BY_PHONE, Map.of("phone_hmac", Hashing.hmacSha256Hex(p.e164(), pepper)));
            return rows.isEmpty() ? identifier : (String) rows.get(0).get("username");
        } catch (RuntimeException e) {
            return identifier;
        }
    }
}
