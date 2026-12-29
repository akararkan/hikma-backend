package ak.dev.nibras.app.signup;

import ak.dev.nibras.app.signup.rules.ContactRules.NumberParser;
import ak.dev.nibras.app.signup.rules.FallbackNumberParser;
import ak.dev.nibras.app.signup.rules.LibPhoneNumberParser;
import ak.dev.nibras.app.signup.rules.PhoneParser;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * The one {@link NumberParser} the sign-up and contact services use. Default: libphonenumber with the built-in parser as the
 * fallback. {@code app.signup.phone-parser=builtin} switches back to the built-in parser alone (an escape hatch, not a normal setting).
 */
@Configuration
public class NumberParserConfig {

    @Bean
    public NumberParser numberParser(@Value("${app.signup.phone-parser:libphonenumber}") String which) {
        if ("builtin".equalsIgnoreCase(which)) return PhoneParser.INSTANCE;
        try {
            return new FallbackNumberParser(new LibPhoneNumberParser(), PhoneParser.INSTANCE);
        } catch (LinkageError e) {
            // the library jar is not on the class path (a running dev server that has not been restarted since pom.xml changed):
            // keep working with the built-in parser instead of failing to start
            return PhoneParser.INSTANCE;
        }
    }
}
