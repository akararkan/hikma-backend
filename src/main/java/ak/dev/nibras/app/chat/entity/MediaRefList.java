package ak.dev.nibras.app.chat.entity;

import ak.dev.nibras.app.chat.dto.request.MediaRefDto;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

import java.util.ArrayList;
import java.util.List;

/**
 * The jsonb array stored in a {@code media} column (drafts, scheduled messages).
 *
 * <p>A value type instead of a bare {@code List<MediaRefDto>}: Spring Data JDBC
 * maps a list property to child rows or an SQL array, never to one jsonb
 * column, whereas a value type with a registered jsonb converter is read and
 * written as a document. Serialises as the plain JSON array, so the stored
 * shape is unchanged.</p>
 */
public final class MediaRefList {

    private final List<MediaRefDto> items;

    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public MediaRefList(List<MediaRefDto> items) {
        this.items = items == null ? new ArrayList<>() : new ArrayList<>(items);
    }

    /** {@code null} stays {@code null} — "no attachments" is a NULL column, not an empty array. */
    public static MediaRefList of(List<MediaRefDto> items) {
        return items == null ? null : new MediaRefList(items);
    }

    @JsonValue
    public List<MediaRefDto> items() {
        return items;
    }
}
