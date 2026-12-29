package ak.dev.nibras.app.create.layout;

import ak.dev.nibras.app.post.cassandra.entity.PostByIdEntity;
import ak.dev.nibras.app.post.cassandra.repository.PostByIdRepository;
import ak.dev.nibras.app.post.cassandra.service.PostHydrator;
import ak.dev.nibras.app.post.dto.FeedItemResponse;
import ak.dev.nibras.app.post.dto.PostLayoutDto;
import ak.dev.nibras.app.post.dto.PostResponse;
import ak.dev.nibras.app.post.cassandra.entity.PostByAuthorEntity;
import ak.dev.nibras.app.post.cassandra.repository.PostByAuthorRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * LIVE verification against the LOCAL Cassandra (docs/create/CREATE_FLOW.md 10.6): writes a post that carries a layout, reads it
 * back through the real hydrator (single post and list) and checks the layout and per-item fields survive the round trip, then
 * deletes everything it created. Runs only with {@code -Dlive.cassandra=true} (and the app's {@code .env} sourced, like
 * NibrasApplicationTests); skipped in a normal run so CI never needs a Cassandra.
 *
 * <pre>set -a; source .env; set +a; SERVER_PORT=0 mvn -o -q test -Dtest=LiveCassandraLayoutIT -Dlive.cassandra=true</pre>
 */
@EnabledIfSystemProperty(named = "live.cassandra", matches = "true")
@SpringBootTest
class LiveCassandraLayoutIT {

    @Autowired PostByIdRepository postRepo;
    @Autowired PostByAuthorRepository byAuthorRepo;
    @Autowired PostHydrator hydrator;

    @Test
    void aLayoutPostSurvivesACassandraRoundTripThroughTheHydrator() {
        UUID id = UUID.randomUUID(), author = UUID.randomUUID();
        Instant now = Instant.now();
        PostLayoutDto layout = new PostLayoutDto("CAROUSEL", "FIRST", 0.8, 1);
        String json = PostLayout.toJson(layout, List.of(new PostLayout.ItemLayout("FILL", 0.4, 0.6, "Live round trip")));

        PostByIdEntity p = new PostByIdEntity();
        p.setId(id); p.setAuthorId(author); p.setPostType("EMBEDDED"); p.setStatus("PUBLISHED"); p.setVisibility("PUBLIC");
        p.setTextContent("live cassandra layout check (deleted by the test)");
        p.setMediaUrls(List.of("https://example.test/live-check.webp")); p.setMediaTypes(List.of("IMAGE"));
        p.setCreatedAt(now); p.setUpdatedAt(now); p.setLayoutJson(json);
        try {
            postRepo.save(p);

            PostByIdEntity stored = postRepo.findById(id).orElseThrow();
            assertThat(stored.getLayoutJson()).isEqualTo(json);                       // the column round-trips byte for byte

            PostResponse single = hydrator.hydrate(stored);
            assertThat(single.layout()).isEqualTo(layout);
            assertThat(single.media()).hasSize(1);
            assertThat(single.media().get(0).fitMode()).isEqualTo("FILL");
            assertThat(single.media().get(0).focal().x()).isEqualTo(0.4);
            assertThat(single.media().get(0).altText()).isEqualTo("Live round trip");
            assertThat(single.commentsOff()).isNotNull();

            byAuthorRepo.save(PostByAuthorEntity.builder().authorId(author).createdAt(now).postId(id).postType("EMBEDDED")
                    .visibility("PUBLIC").textPreview("live").mediaUrl("https://example.test/live-check.webp").build());
            List<FeedItemResponse> list = hydrator.hydrateProfileFeed(byAuthorRepo.firstPage(author, 5));
            assertThat(list).hasSize(1);
            assertThat(list.get(0).layout()).isEqualTo(layout);                        // the list path carries it too
            assertThat(list.get(0).media().get(0).fitMode()).isEqualTo("FILL");
        } finally {
            postRepo.deleteById(id);
            byAuthorRepo.firstPage(author, 5).forEach(byAuthorRepo::delete);          // a throwaway author: only our row is in this partition
            assertThat(postRepo.findById(id)).as("the test cleaned up after itself").isEmpty();
        }
    }
}
