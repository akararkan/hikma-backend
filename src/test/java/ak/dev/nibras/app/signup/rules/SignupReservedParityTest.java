package ak.dev.nibras.app.signup.rules;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/** One reserved list in three places (TypeScript, Java, SQL): the words in Liquibase change set 038 must give the golden skeletons. */
class SignupReservedParityTest {

    private static final String CHANGESET = "/db/changelog/changes/038-signup-interests-contacts.yaml";

    private static List<String> sqlWords() throws Exception {
        String yaml;
        try (InputStream in = SignupReservedParityTest.class.getResourceAsStream(CHANGESET)) {
            assertThat(in).as(CHANGESET).isNotNull();
            yaml = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        Matcher block = Pattern.compile("unnest\\(ARRAY\\[(.*?)\\]\\)", Pattern.DOTALL).matcher(yaml);
        assertThat(block.find()).as("unnest(ARRAY[...]) in 038").isTrue();
        List<String> words = new ArrayList<>();
        Matcher w = Pattern.compile("'([^']+)'").matcher(block.group(1));
        while (w.find()) words.add(w.group(1));
        return words;
    }

    @Test
    void sqlWordsGiveTheGoldenSkeletons() throws Exception {
        JsonNode golden = GoldenSupport.golden().get("reservedSkeletons");
        List<String> words = sqlWords();
        assertThat(words).isNotEmpty();
        TreeSet<String> skeletons = new TreeSet<>();
        for (String word : words) skeletons.add(SignupRules.usernameSkeleton(word));
        assertThat(new ArrayList<>(skeletons)).isEqualTo(GoldenSupport.strings(golden));
    }

    @Test
    void sqlWordsEqualJavaWords() throws Exception {
        // as sets: the SQL list repeats 'admin' once (harmless: the table is filled with DISTINCT skeletons)
        assertThat(new java.util.TreeSet<>(sqlWords())).isEqualTo(new java.util.TreeSet<>(SignupRules.RESERVED_USERNAMES));
    }
}
