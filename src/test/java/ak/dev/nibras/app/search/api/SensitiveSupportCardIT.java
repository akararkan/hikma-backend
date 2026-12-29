package ak.dev.nibras.app.search.api;

import ak.dev.nibras.app.common.exception.AppException;
import ak.dev.nibras.app.search.SearchProperties;
import ak.dev.nibras.app.search.text.QueryAnalyzer;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.DefaultTransactionDefinition;

import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Sensitive terms list + owner wording of support cards, on the LOCAL database in a rolled-back transaction (tables created
 * inside the transaction when migrations 019 / 021 are not applied). Neutral placeholder words only.
 */
class SensitiveSupportCardIT {

    DataSourceTransactionManager tm;
    TransactionStatus tx;
    NamedParameterJdbcTemplate jdbc;
    SensitiveGuard guard;

    @BeforeEach
    void open() {
        try {
            DriverManagerDataSource ds = new DriverManagerDataSource(
                    System.getenv().getOrDefault("TEST_DB_URL", "jdbc:postgresql://localhost:5432/irc"),
                    System.getenv().getOrDefault("DB_USERNAME", "khi"), System.getenv().getOrDefault("DB_PASSWORD", ""));
            ds.getConnection().close();
            tm = new DataSourceTransactionManager(ds);
            jdbc = new NamedParameterJdbcTemplate(ds);
            tx = tm.getTransaction(new DefaultTransactionDefinition());
            jdbc.getJdbcTemplate().execute("CREATE TABLE IF NOT EXISTS search_sensitive_terms (term_key text PRIMARY KEY, support_key text NOT NULL, created_at timestamptz DEFAULT now())");
            jdbc.getJdbcTemplate().execute("""
                    CREATE TABLE IF NOT EXISTS search_support_cards (support_key text NOT NULL, language varchar(8) NOT NULL, title text, body text,
                      link_url text, link_label text, updated_at timestamptz NOT NULL DEFAULT now(), PRIMARY KEY (support_key, language))""");
            jdbc.getJdbcTemplate().update("DELETE FROM search_sensitive_terms");
            jdbc.getJdbcTemplate().update("DELETE FROM search_support_cards");
            SearchProperties props = new SearchProperties();
            props.getSensitive().setTerms(new ArrayList<>(List.of("placeholderconfigterm")));
            guard = new SensitiveGuard(props, jdbc);
        } catch (java.sql.SQLException | org.springframework.jdbc.CannotGetJdbcConnectionException e) {
            Assumptions.abort("no local database: " + e.getMessage());
        }
    }

    @AfterEach
    void rollback() { if (tx != null) tm.rollback(tx); }

    @Test void listShowsConfigAndAdminTerms() {
        jdbc.getJdbcTemplate().update("INSERT INTO search_sensitive_terms (term_key, support_key) VALUES ('placeholder phrase', 'support.custom')");
        List<SensitiveGuard.Term> terms = guard.list();
        assertThat(terms).extracting(SensitiveGuard.Term::source).containsExactly("CONFIG", "ADMIN");
        assertThat(terms.get(1).term()).isEqualTo("placeholder phrase");
        assertThat(terms.get(1).supportKey()).isEqualTo("support.custom");
        assertThat(terms.get(1).createdAt()).isNotNull();
    }

    @Test void wordingPerLanguageWithFallbackAndRemoval() {
        assertThat(guard.wordingFor("support.default", "ckb")).isEmpty();   // empty by default: the client shows its generic line
        Map<String, SensitiveGuard.Wording> body = new HashMap<>();
        body.put("en", new SensitiveGuard.Wording("Help is available", "Placeholder text.", "https://example.org/help", "Get help"));
        body.put("ckb", new SensitiveGuard.Wording("یارمەتی", "دەقی نموونە.", "tel:000", null));
        guard.saveWording("support.default", body);

        assertThat(guard.wordingFor("support.default", "ckb")).get().extracting(Map.Entry::getKey).isEqualTo("ckb");
        assertThat(guard.wordingFor("support.default", "ar")).get().extracting(Map.Entry::getKey).isEqualTo("en");   // falls back to English
        assertThat(guard.wordings().get("support.default")).containsOnlyKeys("en", "ckb");

        Map<String, SensitiveGuard.Wording> clear = new HashMap<>();
        clear.put("ckb", null);
        guard.saveWording("support.default", clear);
        assertThat(guard.wordings().get("support.default")).containsOnlyKeys("en");
    }

    @Test void wordingIsValidated() {
        assertThrows(AppException.class, () -> guard.saveWording("Bad Key!", Map.of()));
        assertThrows(AppException.class, () -> guard.saveWording("support.default", Map.of("fr", new SensitiveGuard.Wording("t", "b", null, null))));
        assertThrows(AppException.class, () -> guard.saveWording("support.default", Map.of("en", new SensitiveGuard.Wording("t", "b", "javascript:alert(1)", null))));
        assertThrows(AppException.class, () -> guard.saveWording("support.default", Map.of("en", new SensitiveGuard.Wording("t".repeat(121), "b", null, null))));
    }

    @Test void theSearchSupportCardCarriesTheOwnersWording() {
        guard.saveWording("support.default", Map.of("en", new SensitiveGuard.Wording("Help is available", "Placeholder text.", null, null)));
        QueryAnalyzer.Analysis a = QueryAnalyzer.analyze("placeholderconfigterm");
        assertThat(guard.supportKeyFor(a)).contains("support.default");
        var w = guard.wordingFor("support.default", a.language()).orElseThrow();
        SearchDtos.SupportCard card = new SearchDtos.SupportCard("support.default", "search.support.support.default", w.getKey(),
                w.getValue().title(), w.getValue().body(), w.getValue().linkUrl(), w.getValue().linkLabel());
        assertThat(card.title()).isEqualTo("Help is available");
        assertThat(new SearchDtos.SupportCard("k", "m").title()).isNull();   // the old two-field shape still works
    }
}
