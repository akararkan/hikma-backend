package ak.dev.nibras.app.feed.ranking;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** The fixed share of For You that is the newest public posts. */
class LatestSlotsTest {

    record P(String name, Instant at, UUID author) { }

    static final Instant T = Instant.parse("2026-12-20T10:00:00Z");

    @Test
    void theShareBecomesWholeSlotsRoundedUp() {
        assertThat(LatestSlots.slots(20, 0.25)).isEqualTo(5);
        assertThat(LatestSlots.slots(10, 0.25)).isEqualTo(3);
        assertThat(LatestSlots.slots(20, 0)).isZero();
        assertThat(LatestSlots.slots(20, 3.0)).as("never more than the page").isEqualTo(20);
    }

    @Test
    void thePicksAreTheNewestOneAuthorEach() {
        UUID a = UUID.randomUUID(), b = UUID.randomUUID(), c = UUID.randomUUID();
        List<P> in = List.of(new P("a-old", T, a), new P("a-new", T.plusSeconds(50), a), new P("b", T.plusSeconds(40), b),
                new P("c", T.plusSeconds(10), c), new P("none", T.plusSeconds(30), null));
        List<P> out = LatestSlots.pick(in, 3, P::at, P::author);
        assertThat(out).extracting(P::name).containsExactly("a-new", "b", "none");
        assertThat(LatestSlots.pick(in, 0, P::at, P::author)).isEmpty();
        assertThat(LatestSlots.pick(List.<P>of(), 5, P::at, P::author)).isEmpty();
    }

    @Test
    void weavingKeepsEveryItemAndTheComposedOrderAndSpreadsTheNewOnes() {
        List<String> composed = new ArrayList<>();
        for (int i = 0; i < 15; i++) composed.add("c" + i);
        List<String> latest = List.of("n0", "n1", "n2", "n3", "n4");
        List<String> out = LatestSlots.weave(composed, latest);
        assertThat(out).hasSize(20).containsAll(composed).containsAll(latest);
        assertThat(out.stream().filter(s -> s.startsWith("c")).toList()).isEqualTo(composed);
        assertThat(out.stream().filter(s -> s.startsWith("n")).toList()).isEqualTo(latest);
        assertThat(out.indexOf("n0")).as("the newest is near the top").isLessThan(6);
        assertThat(out.indexOf("n4")).isGreaterThan(out.indexOf("n0") + 4);
        assertThat(out.subList(0, 2)).as("the first slots are not all latest").anyMatch(s -> s.startsWith("c"));
    }

    @Test
    void weavingIntoAnEmptyPageOrWithNoPicksIsHarmless() {
        assertThat(LatestSlots.weave(List.of("c"), List.<String>of())).containsExactly("c");
        assertThat(LatestSlots.weave(List.<String>of(), List.of("n0", "n1"))).containsExactly("n0", "n1");
    }
}
