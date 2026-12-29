package ak.dev.nibras.app.post.actions;

import ak.dev.nibras.app.settings.data.erasure.AccountErasure;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.UUID;

/**
 * Account erasure (docs/privacy/ACCOUNT_ERASURE.md): the author's soft-deleted posts ("Recently deleted", or kept for moderators) are
 * not listed under their profile any more, so the other erasure steps that walk the profile feed never see them. This step purges
 * each one now (comments, reactions, saves, tags, search and files) instead of leaving it for the 30-day timer. Idempotent. A post
 * that is already being purged is finished by the same call.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class PostActionsErasureStep implements AccountErasure.Step {

    private final PostPurgeQueue queue;
    private final PostPurgeService purger;
    private final org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate jdbc;

    @Override public String name() { return "post.purge-deleted"; }

    @Override public AccountErasure.Phase phase() { return AccountErasure.Phase.ERASE; }

    @Override
    public void run(UUID userId) {
        int n = 0;
        java.util.List<UUID> ids = queue.pendingPostsOf(userId);
        // what search keeps about these posts (the search step finds the posts through the profile feed, which no longer lists them)
        for (String table : new String[]{"search_feedback", "search_judgments", "search_enrichment"}) {
            for (int i = 0; i < ids.size(); i += 500) {
                try {
                    jdbc.update("DELETE FROM " + table + " WHERE content_id IN (:ids)",
                            new org.springframework.jdbc.core.namedparam.MapSqlParameterSource("ids", ids.subList(i, Math.min(ids.size(), i + 500))));
                } catch (org.springframework.jdbc.BadSqlGrammarException missingTable) { break; }
            }
        }
        for (UUID id : ids) {
            PostPurgeService.Result r = purger.purge(id, false);
            if (r == PostPurgeService.Result.FILES_PENDING) throw new IllegalStateException("files of a deleted post are still being removed");   // retried by the orchestrator
            n++;
        }
        log.info("[ERASURE] post.purge-deleted: {} soft-deleted post(s) of user {} handled", n, userId);
    }
}
