package ak.dev.nibras.app.search.rank;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** tsquery construction is the injection boundary of the PG engine (spec §13): only normalized letters and digits may reach it. */
class PgQueryBuildingTest {

    private static String q(List<String> tokens, List<String> phrases, List<String> excludes, boolean or) throws Exception {
        Method m = Class.forName("ak.dev.nibras.app.search.index.PgSearchEngine").getDeclaredMethod("tsquery", List.class, List.class, List.class, boolean.class, boolean.class);
        m.setAccessible(true);
        return (String) m.invoke(null, tokens, phrases, excludes, or, false);
    }

    @Test void andOrPhraseAndExclude() throws Exception {
        assertEquals("'bake' & 'bread'", q(List.of("bake", "bread"), List.of(), List.of(), false));
        assertEquals("'bake' | 'bread'", q(List.of("bake", "bread"), List.of(), List.of(), true));
        assertEquals("('iftar' <-> 'time') & 'ramadan'", q(List.of("ramadan"), List.of("iftar time"), List.of(), false));
        assertEquals("'bread' & !'ads'", q(List.of("bread"), List.of(), List.of("ads"), false));
        assertEquals("('iftar' <-> 'time') & ('ramadan' | 'dates')", q(List.of("ramadan", "dates"), List.of("iftar time"), List.of(), true));
    }

    @Test void emptyAndNegationOnlyProduceNothing() throws Exception {
        assertEquals("", q(List.of(), List.of(), List.of("x"), false));
        assertEquals("", q(List.of("!!!", "'"), List.of(), List.of(), false));
    }

    @Test void operatorCharactersCanNotEscape() throws Exception {
        String s = q(List.of("a'b", "x:*", "c&d", "e|f", "(g)", "h<->i"), List.of(), List.of(), false);
        assertEquals("'ab' & 'x' & 'cd' & 'ef' & 'g' & 'hi'", s);
        assertFalse(s.contains(";"));
    }

    @Test void arabicAndKurdishTokensSurvive() throws Exception {
        assertEquals("'ڕێکەوت' & 'çiya'", q(List.of("ڕێکەوت", "çiya"), List.of(), List.of(), false));
    }
}
