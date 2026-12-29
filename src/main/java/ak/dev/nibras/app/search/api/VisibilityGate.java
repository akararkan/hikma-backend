package ak.dev.nibras.app.search.api;

import ak.dev.nibras.app.feed.social.EligibilityService;
import ak.dev.nibras.app.feed.social.EligibilityService.PostFacts;
import ak.dev.nibras.app.feed.social.RelationshipService;
import ak.dev.nibras.app.post.cassandra.entity.PostByIdEntity;
import ak.dev.nibras.app.post.cassandra.repository.PostByIdRepository;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.*;

/**
 * The AUTHORITATIVE check every result batch passes before it leaves the API (spec rule 1/2) — the second half of the
 * double gate. It ignores what the index says and re-reads each post from the source of truth, then applies, through the
 * feed's own {@link EligibilityService}: published status (so held, rejected, removed and deleted content is out),
 * audience (followers-only, only-me), blocks both ways, mutes, inactive authors and the viewer's hidden authors / posts.
 * On top it adds the search-specific opt-out.
 *
 * <p>Fail-closed: if the source of truth cannot be read, nothing is returned — never the unchecked index result.</p>
 */
@Slf4j
@Component
public class VisibilityGate {

    public record Verdict(Map<UUID, PostByIdEntity> allowed, Map<UUID, String> denied) { }

    private final PostByIdRepository posts;
    private final EligibilityService eligibility;
    private final RelationshipService relationships;
    private final NamedParameterJdbcTemplate jdbc;
    private final MeterRegistry meters;

    public VisibilityGate(PostByIdRepository posts, EligibilityService eligibility, RelationshipService relationships,
                          NamedParameterJdbcTemplate jdbc, MeterRegistry meters) {
        this.posts = posts; this.eligibility = eligibility; this.relationships = relationships; this.jdbc = jdbc; this.meters = meters;
    }

    public Verdict check(UUID viewer, Collection<UUID> ids) {
        if (ids == null || ids.isEmpty()) return new Verdict(Map.of(), Map.of());
        Map<UUID, PostByIdEntity> found = new LinkedHashMap<>();
        for (PostByIdEntity p : posts.findAllById(ids)) found.put(p.getId(), p);          // throws → the caller fails closed

        Map<UUID, String> denied = new LinkedHashMap<>();
        for (UUID id : ids) if (!found.containsKey(id)) denied.put(id, "MISSING");

        Set<UUID> hiddenAuthors = optedOut(found.values().stream().map(PostByIdEntity::getAuthorId).filter(Objects::nonNull).distinct().toList());
        List<PostFacts> facts = new ArrayList<>();
        for (PostByIdEntity p : found.values()) {
            if (hiddenAuthors.contains(p.getAuthorId())) { denied.put(p.getId(), "AUTHOR_OPTED_OUT"); continue; }
            facts.add(new PostFacts(p.getId(), p.getAuthorId(), p.getStatus(), p.getVisibility(), p.getTopicId(), "POST"));
        }

        Set<UUID> ok;
        Map<UUID, EligibilityService.Denial> why = new HashMap<>();
        if (viewer == null) {
            ok = new LinkedHashSet<>();                                                        // anonymous: PUBLIC + PUBLISHED only
            for (PostFacts f : facts) {
                boolean published = f.status() == null || "PUBLISHED".equalsIgnoreCase(f.status());
                boolean pub = f.visibility() == null || "PUBLIC".equalsIgnoreCase(f.visibility());
                if (published && pub) ok.add(f.postId()); else denied.put(f.postId(), published ? "AUDIENCE" : "NOT_PUBLISHED");
            }
        } else {
            EligibilityService.ViewerFilter filter = eligibility.filterForRequest(viewer);
            Set<UUID> following = Set.of();
            boolean needFollows = facts.stream().anyMatch(f -> f.visibility() != null && !"PUBLIC".equalsIgnoreCase(f.visibility()));
            if (needFollows) following = relationships.graphOf(viewer).following();
            ok = eligibility.eligiblePosts(filter, facts, following, why);
        }
        why.forEach((id, d) -> denied.put(id, d.name()));

        Map<UUID, PostByIdEntity> allowed = new LinkedHashMap<>();
        for (UUID id : ids) if (ok.contains(id) && found.containsKey(id) && !denied.containsKey(id)) allowed.put(id, found.get(id));   // a denial is final, whatever else says yes
        if (!denied.isEmpty()) meters.counter("search.gate.denied").increment(denied.size());
        return new Verdict(allowed, denied);
    }

    Set<UUID> optedOut(List<UUID> authors) {
        if (authors.isEmpty()) return Set.of();
        return new HashSet<>(jdbc.queryForList("SELECT user_id FROM user_search_settings WHERE hidden_from_search = true AND user_id IN (:a)",
                Map.of("a", authors), UUID.class));
    }
}
