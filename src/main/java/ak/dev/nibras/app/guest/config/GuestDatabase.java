package ak.dev.nibras.app.guest.config;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

/**
 * The guest API's OWN connection pool and its {@link NamedParameterJdbcTemplate}. Everything the public API reads from
 * PostgreSQL goes through {@link #jdbc()}, as the database role {@code guest_reader}, which can SELECT the seven {@code guest_*}
 * views and nothing else (docs/guest/ROLE.md).
 *
 * <p>It is deliberately NOT a {@code DataSource} bean: a second DataSource bean would make Spring Boot's auto-configured main
 * pool (and Liquibase, JPA, the other JdbcTemplates) back off. The holder is closed with the context.</p>
 */
public final class GuestDatabase implements AutoCloseable {

    private final HikariDataSource ds;
    private final NamedParameterJdbcTemplate jdbc;
    private final boolean dedicatedLogin;

    GuestDatabase(HikariDataSource ds, boolean dedicatedLogin) {
        this.ds = ds;
        this.jdbc = new NamedParameterJdbcTemplate(ds);
        this.dedicatedLogin = dedicatedLogin;
    }

    public NamedParameterJdbcTemplate jdbc() { return jdbc; }

    /** True when GUEST_DB_USER logs in as a member of guest_reader; false in development, where the main login runs {@code SET ROLE guest_reader}. */
    public boolean dedicatedLogin() { return dedicatedLogin; }

    static GuestDatabase create(GuestProperties p, String mainUrl, String mainUser, String mainPassword) {
        boolean dedicated = !p.dbUser().isBlank();
        HikariConfig c = new HikariConfig();
        c.setPoolName("guest-pool");
        c.setJdbcUrl(p.dbUrl().isBlank() ? mainUrl : p.dbUrl());
        c.setUsername(dedicated ? p.dbUser() : mainUser);
        c.setPassword(dedicated ? p.dbPassword() : mainPassword);
        c.setMaximumPoolSize(p.dbMaxPool());
        c.setMinimumIdle(1);
        c.setConnectionTimeout(2_000);
        c.setReadOnly(true);
        c.setInitializationFailTimeout(-1);               // the app starts even when the database is briefly down
        // Production: the login is a member of guest_reader (role-level timeouts are set on it, docs/guest/ROLE.md); the pool only
        // adds a statement timeout. Development (no GUEST_DB_USER): the main login is reused and the pool switches to guest_reader,
        // so it really can read nothing but the guest views. SET ROLE is not a security boundary against SQL injection (there is
        // none: named parameters only); the dedicated login is.
        c.setConnectionInitSql((dedicated ? "" : "SET ROLE guest_reader; ") + "SET statement_timeout = 3000; SET idle_in_transaction_session_timeout = 5000");
        c.addDataSourceProperty("ApplicationName", "nibras-guest-api");
        return new GuestDatabase(new HikariDataSource(c), dedicated);
    }

    @Override
    public void close() {
        ds.close();
    }
}
