package ak.dev.nibras.app.user.privacy;

/**
 * SQL fragments for aggregate counts that must not include private accounts' content (docs/privacy/PRIVATE_ACCOUNTS.md
 * §2, §12): tag post counts and trending are the same for every viewer, so they count PUBLIC accounts' items only.
 */
public final class PrivateAccountSql {

    private PrivateAccountSql() { }

    /** Predicate on a row aliased {@code sd} (search_documents) with an {@code author_id} column. */
    public static final String SD_AUTHOR_NOT_PRIVATE =
            " NOT EXISTS (SELECT 1 FROM user_account_privacy uap WHERE uap.user_id = sd.author_id AND uap.is_private) ";
}
