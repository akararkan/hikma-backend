package ak.dev.nibras.app.search.index;

import ak.dev.nibras.app.search.SearchProperties;
import ak.dev.nibras.app.search.api.PeopleSearch;
import ak.dev.nibras.app.search.api.QueryLogService;
import ak.dev.nibras.app.search.api.SuggestionService;
import ak.dev.nibras.app.search.api.TrendingService;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.Map;

/** Scheduled upkeep (spec §5.3, §8, §13): people index, suggestion terms, trending, tag review rule, retention, nightly reconciliation. Each task is isolated: one failing never stops the others. */
@Slf4j
@Component
public class SearchMaintenanceJob {

    private final SearchProperties props;
    private final PeopleSearch people;
    private final SuggestionService suggestions;
    private final TrendingService trending;
    private final QueryLogService logs;
    private final SearchReindexService reindex;
    private final NamedParameterJdbcTemplate jdbc;
    private final MeterRegistry meters;

    public SearchMaintenanceJob(SearchProperties props, PeopleSearch people, SuggestionService suggestions, TrendingService trending,
                                QueryLogService logs, SearchReindexService reindex, NamedParameterJdbcTemplate jdbc, MeterRegistry meters) {
        this.props = props; this.people = people; this.suggestions = suggestions; this.trending = trending; this.logs = logs;
        this.reindex = reindex; this.jdbc = jdbc; this.meters = meters;
    }

    @Scheduled(fixedDelayString = "${nibras.search.maintenance.people-ms:600000}", initialDelayString = "${nibras.search.maintenance.initial-ms:90000}")
    public void refreshPeople() { guarded("people", () -> people.refresh(1000)); }

    @Scheduled(fixedDelayString = "${nibras.search.maintenance.suggest-ms:600000}", initialDelayString = "${nibras.search.maintenance.initial-ms:90000}")
    public void refreshSuggestions() { guarded("suggestions", suggestions::refresh); }

    @Scheduled(fixedDelayString = "${nibras.search.maintenance.trending-ms:600000}", initialDelayString = "${nibras.search.maintenance.initial-ms:90000}")
    public void refreshTrending() { guarded("trending", trending::refresh); }

    /** A new tag growing unusually fast is not suggested or trending until an admin has looked at it (spec §4.5). */
    @Scheduled(cron = "${nibras.search.maintenance.review-cron:0 5 * * * *}")
    public void reviewFastTags() {
        guarded("tag-review", () -> jdbc.update("UPDATE tags SET status = 'PENDING_REVIEW', updated_at = now() WHERE status = 'ACTIVE' AND kind = 'USER' AND created_at > now() - interval '1 day' "
                + "AND id IN (SELECT ct.tag_id FROM content_tags ct WHERE ct.created_at > now() - interval '1 hour' GROUP BY ct.tag_id HAVING count(*) >= :n)",
                Map.of("n", props.getTags().getPendingReviewPostsPerHour())));
    }

    @Scheduled(cron = "${nibras.search.maintenance.purge-cron:0 30 3 * * *}")
    public void purge() { guarded("retention", logs::purge); }

    @Scheduled(cron = "${nibras.search.maintenance.reconcile-cron:0 45 3 * * *}")
    public void reconcile() {
        guarded("reconcile", () -> {
            SearchReindexService.Drift d = reindex.reconcile(props.getIndex().getReconcileMaxRepairs());
            meters.gauge("search.drift.last", d.shouldNotExist() + d.stale() + d.missing());
            if (d.overThreshold()) log.error("[SEARCH] reconciliation found drift above the threshold: {}", d);
            else log.info("[SEARCH] reconciliation: {}", d);
            return d;
        });
    }

    private void guarded(String name, java.util.function.Supplier<Object> task) {
        if (!props.isEnabled()) return;
        try { Object r = task.get(); log.debug("[SEARCH] {} → {}", name, r); }
        catch (Exception e) { log.warn("[SEARCH] maintenance task {} failed: {}", name, e.getMessage()); meters.counter("search.maintenance.failed", "task", name).increment(); }
    }
}
