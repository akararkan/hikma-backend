package ak.dev.nibras.app.common.jdbc;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.support.PageableExecutionUtils;

import java.util.List;
import java.util.function.LongSupplier;

/**
 * Pagination for hand-written SQL. Spring Data JDBC does not page
 * {@code @Query} methods, so a paged repository method is a default method
 * over two queries — the rows ({@code LIMIT :limit OFFSET :offset}) and the
 * count:
 *
 * <pre>{@code
 * default Page<Report> findOpen(Pageable p) {
 *     return Paging.of(p, openRows(Paging.limit(p), Paging.offset(p)), this::countOpen);
 * }
 * }</pre>
 *
 * The count only runs when it is actually needed: a first page that is not
 * full, or a last page, already tells the total.
 */
public final class Paging {

    private Paging() { }

    public static <T> Page<T> of(Pageable pageable, List<T> rows, LongSupplier total) {
        return PageableExecutionUtils.getPage(rows, pageable, total);
    }

    public static int limit(Pageable pageable) {
        return pageable.isPaged() ? pageable.getPageSize() : Integer.MAX_VALUE;
    }

    public static long offset(Pageable pageable) {
        return pageable.isPaged() ? pageable.getOffset() : 0L;
    }
}
