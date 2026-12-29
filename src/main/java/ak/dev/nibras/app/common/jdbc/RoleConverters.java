package ak.dev.nibras.app.common.jdbc;

import ak.dev.nibras.app.user.enums.Role;
import org.springframework.core.convert.converter.Converter;
import org.springframework.data.convert.ReadingConverter;

/**
 * Reads {@code users.role} tolerantly. After migration 028 the column only ever holds USER or ADMIN, but an
 * old backup, a replica that has not migrated yet, or a manual edit may still carry a retired tier name
 * (SCHOLAR, RESEARCHER, MODERATOR, SUPPORT, ANALYST). Those read as {@link Role#USER} — least privilege —
 * instead of failing the whole row with an {@code IllegalArgumentException}.
 */
@ReadingConverter
public final class RoleConverters implements Converter<String, Role> {

    @Override
    public Role convert(String source) {
        return Role.fromLegacy(source);
    }
}
