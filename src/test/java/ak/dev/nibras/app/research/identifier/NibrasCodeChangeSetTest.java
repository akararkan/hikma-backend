package ak.dev.nibras.app.research.identifier;

import liquibase.change.Change;
import liquibase.change.core.RawSQLChange;
import liquibase.change.custom.CustomChangeWrapper;
import liquibase.changelog.ChangeLogParameters;
import liquibase.changelog.ChangeSet;
import liquibase.changelog.DatabaseChangeLog;
import liquibase.parser.ChangeLogParserFactory;
import liquibase.resource.ClassLoaderResourceAccessor;
import liquibase.resource.ResourceAccessor;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Change set 036 parses, names a class that loads, and carries its rollback. Runs without a database. */
class NibrasCodeChangeSetTest {

    private static final String FILE = "db/changelog/changes/036-research-nibras-code.yaml";

    @Test
    void change_set_036_parses_with_its_backfill_and_rollback() throws Exception {
        ResourceAccessor ra = new ClassLoaderResourceAccessor();
        DatabaseChangeLog log = ChangeLogParserFactory.getInstance().getParser(FILE, ra).parse(FILE, new ChangeLogParameters(), ra);

        assertThat(log.getChangeSets()).hasSize(1);
        ChangeSet cs = log.getChangeSets().get(0);
        assertThat(cs.getId()).isEqualTo("036-research-nibras-code");

        List<Change> changes = cs.getChanges();
        assertThat(changes).hasSize(2);
        assertThat(((RawSQLChange) changes.get(0)).getSql()).contains("ADD COLUMN IF NOT EXISTS legacy_irc_id");
        assertThat(changes.get(1)).isInstanceOf(CustomChangeWrapper.class);
        assertThat(((CustomChangeWrapper) changes.get(1)).getClassName()).isEqualTo(NibrasCodeBackfill.class.getName());

        List<Change> rollback = cs.getRollback().getChanges();
        assertThat(rollback).hasSize(1);
        String undo = ((RawSQLChange) rollback.get(0)).getSql();
        assertThat(undo).contains("SET irc_id = legacy_irc_id").contains("DROP COLUMN IF EXISTS legacy_irc_id");
    }

    @Test
    void the_master_changelog_includes_036() throws Exception {
        try (var in = getClass().getClassLoader().getResourceAsStream("db/changelog/db.changelog-master.yaml")) {
            String master = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8).trim();
            assertThat(master).contains("file: " + FILE);
        }
    }
}
