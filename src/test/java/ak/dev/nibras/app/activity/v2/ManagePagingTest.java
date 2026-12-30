package ak.dev.nibras.app.activity.v2;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.*;
import java.util.function.BiConsumer;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * AC3 on the paging engine of the manage tabs: 30 per page, no duplicate and no gap, also when rows are added and deleted between
 * pages, when many rows share a millisecond, and across the two sources of a merged list (posts + stories, post likes + comment
 * likes), newest first and oldest first. In-memory sources that obey the contract of a clustering order, 5,000 and 100,000 rows.
 */
class ManagePagingTest {

    static final Comparator<UUID> ID = Comparator.naturalOrder();

    /** An in-memory table in the shape of a Cassandra partition: clustering (time DESC, id ASC). */
    static final class Table {
        final int src;
        final TreeSet<ManageQueryService.Row> rows = new TreeSet<>(
                Comparator.comparing(ManageQueryService.Row::at, Comparator.reverseOrder()).thenComparing(ManageQueryService.Row::id, ID));
        int reads;
        Table(int src) { this.src = src; }
        void add(Instant at, UUID id) { rows.add(new ManageQueryService.Row(src, at, id, null)); }
        void remove(Instant at, UUID id) { rows.remove(new ManageQueryService.Row(src, at, id, null)); }

        ManageQueryService.Part part() {
            return new ManageQueryService.Part() {
                public List<ManageQueryService.Row> page(Instant from, Instant to, boolean asc, int n) {
                    reads++;
                    return pick(asc, r -> !r.at().isBefore(from) && r.at().isBefore(to), n);
                }
                public List<ManageQueryService.Row> ties(Instant at, UUID tie, boolean asc, int n) {
                    reads++;
                    return pick(asc, r -> r.at().equals(at) && (asc ? ID.compare(r.id(), tie) < 0 : ID.compare(r.id(), tie) > 0), n);
                }
            };
        }

        private List<ManageQueryService.Row> pick(boolean asc, java.util.function.Predicate<ManageQueryService.Row> keep, int n) {
            List<ManageQueryService.Row> out = new ArrayList<>(rows.stream().filter(keep).toList());
            if (asc) Collections.reverse(out);                                 // the exact mirror of the clustering order
            return out.size() > n ? new ArrayList<>(out.subList(0, n)) : out;
        }
    }

    static final Instant T0 = Instant.parse("2026-12-01T00:00:00Z");

    static ManageDtos.Item item(ManageQueryService.Row r) {
        return new ManageDtos.Item(r.src() + ":" + r.id(), Map.of("id", r.id().toString(), "src", r.src()));
    }

    static List<ManageDtos.Item> map(List<ManageQueryService.Row> rows) { return rows.stream().map(ManagePagingTest::item).toList(); }

    /** All pages, 30 at a time; {@code between} runs after every page (page index, tables) to change the data under the reader. */
    static List<String> readAll(ManageQueryService.Merged m, boolean asc, Instant from, Instant to, BiConsumer<Integer, Void> between,
                                int[] pages, int limit) {
        List<String> seen = new ArrayList<>();
        ActivityCursor.Position pos = null;
        int guard = 0;
        do {
            ManageQueryService.Paged p = ManageQueryService.scan(from, to, pos, asc, limit, m, ManagePagingTest::map);
            assertTrue(p.items().size() <= limit, "never more than the page size");
            if (p.next() != null) assertEquals(limit, p.items().size(), "a full page when more follow");
            for (ManageDtos.Item it : p.items()) seen.add(it.key());
            pos = p.next();
            pages[0]++;
            if (between != null) between.accept(pages[0], null);
            assertTrue(++guard < 10_000);
        } while (pos != null);
        return seen;
    }

    private static List<String> expected(boolean asc, Instant from, Instant to, Table... tables) {
        List<ManageQueryService.Row> all = new ArrayList<>();
        for (Table t : tables) for (ManageQueryService.Row r : t.rows) if (!r.at().isBefore(from) && r.at().isBefore(to)) all.add(r);
        // total order: time desc, source asc, then the part's own id order (ascending ids; mirrored for ascending)
        all.sort(Comparator.comparing(ManageQueryService.Row::at, Comparator.reverseOrder())
                .thenComparing(ManageQueryService.Row::src).thenComparing(ManageQueryService.Row::id, ID));
        if (asc) Collections.reverse(all);
        return all.stream().map(r -> r.src() + ":" + r.id()).collect(Collectors.toList());
    }

    private static Table fill(int src, int n, Random rnd, int distinctMillis) {
        Table t = new Table(src);
        for (int i = 0; i < n; i++) t.add(T0.plusMillis(rnd.nextInt(distinctMillis)), new UUID(rnd.nextLong(), rnd.nextLong()));
        return t;
    }

    @Test void fiveThousandRowsTwoSourcesManyTiesEveryRowOnceInOrderNewestAndOldestFirst() {
        Random rnd = new Random(7);
        Table a = fill(0, 3_000, rnd, 800), b = fill(1, 2_000, rnd, 800);           // ~6 rows per millisecond: ties everywhere
        for (boolean asc : new boolean[]{false, true}) {
            ManageQueryService.Merged m = new ManageQueryService.Merged().add(0, a.part()).add(1, b.part());
            int[] pages = {0};
            List<String> seen = readAll(m, asc, ActivityQueryService.MIN_TIME, ActivityQueryService.MAX_TIME, null, pages, 30);
            assertEquals(5_000, seen.size());
            assertEquals(5_000, new HashSet<>(seen).size(), "no duplicate");
            assertEquals(expected(asc, ActivityQueryService.MIN_TIME, ActivityQueryService.MAX_TIME, a, b), seen, "exact order, no gap");
            assertEquals(167, pages[0], "5,000 rows at 30 a page");
        }
    }

    @Test void aSingleSourceBehavesTheSame() {
        Random rnd = new Random(11);
        Table a = fill(0, 1_234, rnd, 50);
        for (boolean asc : new boolean[]{false, true}) {
            int[] pages = {0};
            List<String> seen = readAll(new ManageQueryService.Merged().add(0, a.part()), asc, ActivityQueryService.MIN_TIME,
                    ActivityQueryService.MAX_TIME, null, pages, 30);
            assertEquals(expected(asc, ActivityQueryService.MIN_TIME, ActivityQueryService.MAX_TIME, a), seen);
        }
    }

    @Test void rowsAddedAndDeletedBetweenPagesNeverDuplicateOrSkipARowThatStayed() {
        Random rnd = new Random(21);
        Table a = fill(0, 1_500, rnd, 400), b = fill(1, 1_500, rnd, 400);
        Set<String> before = new HashSet<>();
        for (Table t : List.of(a, b)) for (ManageQueryService.Row r : t.rows) before.add(r.src() + ":" + r.id());
        Set<String> deleted = new HashSet<>(), added = new HashSet<>();
        ManageQueryService.Merged m = new ManageQueryService.Merged().add(0, a.part()).add(1, b.part());
        int[] pages = {0};
        Random chaos = new Random(5);
        List<String> seen = readAll(m, false, ActivityQueryService.MIN_TIME, ActivityQueryService.MAX_TIME, (page, v) -> {
            for (int k = 0; k < 3; k++) {                                         // 3 new rows (newest, and some in the past) ...
                Table t = chaos.nextBoolean() ? a : b;
                Instant at = chaos.nextBoolean() ? T0.plusSeconds(1_000 + page) : T0.plusMillis(chaos.nextInt(400));
                UUID id = new UUID(chaos.nextLong(), chaos.nextLong());
                t.add(at, id);
                added.add(t.src + ":" + id);
            }
            for (int k = 0; k < 4 && !a.rows.isEmpty() && !b.rows.isEmpty(); k++) {   // ... and 4 deleted ones, anywhere
                Table t = chaos.nextBoolean() ? a : b;
                List<ManageQueryService.Row> rs = new ArrayList<>(t.rows);
                ManageQueryService.Row r = rs.get(chaos.nextInt(rs.size()));
                t.remove(r.at(), r.id());
                deleted.add(r.src() + ":" + r.id());
            }
        }, pages, 30);
        assertEquals(seen.size(), new HashSet<>(seen).size(), "no duplicate");
        Set<String> mustBeSeen = new HashSet<>(before);
        mustBeSeen.removeAll(deleted);
        // a row that existed the whole time must be returned exactly once; a deleted row may or may not have been; an added one may or may not
        assertTrue(seen.containsAll(mustBeSeen), "no gap: " + mustBeSeen.stream().filter(x -> !seen.contains(x)).count() + " rows missing");
        for (String s : seen) assertTrue(before.contains(s) || added.contains(s));
    }

    @Test void theDateWindowIsFromInclusiveToExclusiveAcrossBothSources() {
        Table a = new Table(0), b = new Table(1);
        Instant lo = T0.plusSeconds(10), hi = T0.plusSeconds(20);
        UUID in1 = UUID.randomUUID(), in2 = UUID.randomUUID(), atHi = UUID.randomUUID(), before = UUID.randomUUID();
        a.add(lo, in1);                                                            // from is inclusive
        b.add(hi.minusMillis(1), in2);
        a.add(hi, atHi);                                                           // to is exclusive
        b.add(lo.minusMillis(1), before);
        int[] pages = {0};
        List<String> seen = readAll(new ManageQueryService.Merged().add(0, a.part()).add(1, b.part()), false, lo, hi, null, pages, 30);
        assertEquals(List.of("1:" + in2, "0:" + in1), seen);
    }

    @Test void aCursorMintedForTheFirstSourceResumesCorrectlyIntoTheSecondAtTheSameMillisecond() {
        Table a = new Table(0), b = new Table(1);
        UUID a1 = new UUID(0, 1), a2 = new UUID(0, 2), b1 = new UUID(0, 1), b2 = new UUID(0, 2);
        for (UUID id : List.of(a1, a2)) a.add(T0, id);
        for (UUID id : List.of(b1, b2)) b.add(T0, id);
        ManageQueryService.Merged m = new ManageQueryService.Merged().add(0, a.part()).add(1, b.part());
        List<String> desc = new ArrayList<>();
        ActivityCursor.Position pos = null;
        do {
            ManageQueryService.Paged p = ManageQueryService.scan(ActivityQueryService.MIN_TIME, ActivityQueryService.MAX_TIME, pos, false, 1, m, ManagePagingTest::map);
            p.items().forEach(i -> desc.add(i.key()));
            pos = p.next();
        } while (pos != null);
        assertEquals(List.of("0:" + a1, "0:" + a2, "1:" + b1, "1:" + b2), desc);
        List<String> asc = new ArrayList<>();
        pos = null;
        do {
            ManageQueryService.Paged p = ManageQueryService.scan(ActivityQueryService.MIN_TIME, ActivityQueryService.MAX_TIME, pos, true, 1, m, ManagePagingTest::map);
            p.items().forEach(i -> asc.add(i.key()));
            pos = p.next();
        } while (pos != null);
        assertEquals(List.of("1:" + b2, "1:" + b1, "0:" + a2, "0:" + a1), asc, "ascending is the exact mirror");
    }

    @Test void aHundredThousandRowsStillCostTheSameNumberOfReadsPerPage() {
        Random rnd = new Random(3);
        Table a = fill(0, 70_000, rnd, 5_000_000), b = fill(1, 30_000, rnd, 5_000_000);
        ManageQueryService.Merged m = new ManageQueryService.Merged().add(0, a.part()).add(1, b.part());
        ActivityCursor.Position pos = null;
        for (int page = 0; page < 5; page++) {
            int before = a.reads + b.reads;
            ManageQueryService.Paged p = ManageQueryService.scan(ActivityQueryService.MIN_TIME, ActivityQueryService.MAX_TIME, pos, false, 30, m, ManagePagingTest::map);
            assertEquals(30, p.items().size());
            assertTrue(a.reads + b.reads - before <= 6, "a page reads a handful of key ranges, never the table: " + (a.reads + b.reads - before));
            pos = p.next();
        }
    }

    @Test void theScanBudgetBoundsOneRequestWhenEveryRowIsDroppedOnRead() {
        Random rnd = new Random(9);
        Table a = fill(0, 5_000, rnd, 100_000);
        ManageQueryService.Merged m = new ManageQueryService.Merged().add(0, a.part());
        ManageQueryService.Paged p = ManageQueryService.scan(ActivityQueryService.MIN_TIME, ActivityQueryService.MAX_TIME, null, false, 30, m,
                rows -> rows.stream().map(r -> (ManageDtos.Item) null).toList());
        assertTrue(p.items().isEmpty());
        assertNotNull(p.next(), "the request ends early with a cursor, the client asks again");
        assertTrue(p.scanned() >= ManageQueryService.SCAN_BUDGET && p.scanned() < ManageQueryService.SCAN_BUDGET + 2 * ManageQueryService.MAX_CHUNK);
    }
}
