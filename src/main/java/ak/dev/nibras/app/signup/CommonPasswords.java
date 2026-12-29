package ak.dev.nibras.app.signup;

import java.util.Set;

/** A short list of the most guessed passwords (lower case). The length rule does the rest; no forced symbols. */
final class CommonPasswords {
    private CommonPasswords() {}

    static final Set<String> SET = Set.of(
            "password", "password1", "password12", "password123", "passw0rd", "12345678", "123456789", "1234567890", "123123123", "11111111",
            "00000000", "12341234", "87654321", "qwertyui", "qwerty123", "qwertyuiop", "asdfghjk", "asdfghjkl", "iloveyou", "welcome1",
            "letmein1", "abc12345", "abcd1234", "admin123", "admin1234", "football", "baseball", "monkey123", "dragon123", "sunshine",
            "princess", "superman", "whatever", "trustno1", "changeme", "p@ssw0rd", "p@ssword", "zaq12wsx", "1q2w3e4r", "1qaz2wsx",
            "nibras123", "nibras1234", "iraq1234", "kurdistan", "kurdistan1", "baghdad1", "baghdad123", "erbil1234", "mohammed1", "mohammad1");
}
