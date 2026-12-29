package ak.dev.nibras.app.user.enums;

/**
 * Badge kinds. The role-derived badges (VERIFIED_SCHOLAR / VERIFIED_RESEARCHER) were retired together with
 * the Scholar and Researcher account types (migration 028-rbac-admin-user). The only badge left is
 * {@link #VERIFIED}: it comes from an approved verification (not from a role), and it is the same fact the
 * top-level {@code verified} flag reports.
 */
public enum BadgeType {
    VERIFIED
}
