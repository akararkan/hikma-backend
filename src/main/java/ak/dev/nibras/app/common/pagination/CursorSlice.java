package ak.dev.nibras.app.common.pagination;

import java.util.List;
import java.util.function.Function;

/**
 * One page of a keyset-paginated list. {@code nextCursor} is {@code null} on the
 * last page; otherwise the client sends it back as {@code ?cursor=}.
 */
public record CursorSlice<T>(List<T> items, String nextCursor, boolean hasMore) {

    /**
     * Builds a page from rows fetched with {@code limit + 1}: the extra row only
     * tells whether another page exists and is not returned.
     */
    public static <R, T> CursorSlice<T> of(List<R> rowsPlusOne, int limit,
                                           Function<R, Keyset> position,
                                           Function<List<R>, List<T>> mapper) {
        boolean more = rowsPlusOne.size() > limit;
        List<R> rows = more ? rowsPlusOne.subList(0, limit) : rowsPlusOne;
        String next = more && !rows.isEmpty() ? position.apply(rows.get(rows.size() - 1)).encode() : null;
        return new CursorSlice<>(mapper.apply(rows), next, more);
    }

    public static <T> CursorSlice<T> empty() {
        return new CursorSlice<>(List.of(), null, false);
    }
}
