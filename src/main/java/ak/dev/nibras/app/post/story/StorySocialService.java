package ak.dev.nibras.app.post.story;

import ak.dev.nibras.app.feed.reels.viewer.ReelMetaStore;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/** Mute an author's stories (viewer side) and hide your stories from specific people (author side). */
@Slf4j
@Service
@RequiredArgsConstructor
public class StorySocialService implements StoryAudienceGuard {

    private final StoryMuteRepository mutes;
    private final StoryHiddenFromRepository hidden;
    private final ReelMetaStore people;
    private final StoryTrayCache cache;

    // ── mutes ────────────────────────────────────────────────────────────

    public Set<UUID> mutedAuthors(UUID viewer) {
        if (viewer == null) return Set.of();
        return mutes.forViewer(viewer).stream().map(StoryMute::getAuthorId).collect(Collectors.toSet());
    }

    public void mute(UUID viewer, UUID author) {
        if (viewer.equals(author)) return;
        mutes.save(StoryMute.builder().viewerId(viewer).authorId(author).mutedAt(Instant.now()).build());
        cache.invalidate(viewer);
    }

    public void unmute(UUID viewer, UUID author) {
        mutes.remove(viewer, author);
        cache.invalidate(viewer);
    }

    public List<StoryDtos.Muted> mutedList(UUID viewer) {
        List<StoryMute> rows = mutes.forViewer(viewer);
        Map<UUID, ReelMetaStore.Person> who = people.people(rows.stream().map(StoryMute::getAuthorId).toList());
        return rows.stream().map(m -> {
            ReelMetaStore.Person p = who.get(m.getAuthorId());
            return new StoryDtos.Muted(m.getAuthorId(), p == null ? null : p.handle(), p == null ? null : p.displayName(),
                    p == null ? null : p.avatarUrl(), m.getMutedAt());
        }).toList();
    }

    // ── hide my stories from people ──────────────────────────────────────

    @Override
    public boolean isHiddenFrom(UUID authorId, UUID viewerId) {
        if (authorId == null || viewerId == null || authorId.equals(viewerId)) return false;
        return hidden.find(authorId, viewerId).isPresent();
    }

    /** The subset of {@code viewers} the author hides stories from (one partition read). */
    public Set<UUID> hiddenAmong(UUID authorId, java.util.Collection<UUID> viewers) {
        Set<UUID> out = new HashSet<>();
        for (StoryHiddenFrom h : hidden.forAuthor(authorId)) if (viewers.contains(h.getHiddenUserId())) out.add(h.getHiddenUserId());
        return out;
    }

    public void hideFrom(UUID author, UUID user) {
        if (author.equals(user)) return;
        hidden.save(StoryHiddenFrom.builder().authorId(author).hiddenUserId(user).addedAt(Instant.now()).build());
        cache.invalidate(user);
    }

    public void unhideFrom(UUID author, UUID user) {
        hidden.remove(author, user);
        cache.invalidate(user);
    }

    public List<StoryDtos.Person> hiddenList(UUID author) {
        List<StoryHiddenFrom> rows = hidden.forAuthor(author);
        Map<UUID, ReelMetaStore.Person> who = people.people(rows.stream().map(StoryHiddenFrom::getHiddenUserId).toList());
        return rows.stream().map(h -> {
            ReelMetaStore.Person p = who.get(h.getHiddenUserId());
            return new StoryDtos.Person(h.getHiddenUserId(), p == null ? null : p.handle(), p == null ? null : p.displayName(),
                    p == null ? null : p.avatarUrl());
        }).toList();
    }
}
