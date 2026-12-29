package ak.dev.nibras.app.create.job;

import ak.dev.nibras.app.create.CreateAnalytics;
import ak.dev.nibras.app.create.CreateProperties;
import ak.dev.nibras.app.create.draft.DraftStore;
import ak.dev.nibras.app.create.job.PublishJobModel.ItemRow;
import ak.dev.nibras.app.create.job.PublishJobModel.JobRow;
import ak.dev.nibras.app.media.service.MediaAssetService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Keeps jobs moving and the tables tidy (docs/create/CREATE_FLOW.md section 2.1). Every tick re-derives each server-driven job
 * from the REAL media pipelines and the moderation workflow ({@link PublishJobService#advanceById}); each job is advanced under
 * its own row lock with SKIP LOCKED, so two instances never run the same step twice.
 *
 * <p>Cleanup (hourly): the uploads of cancelled and finally-failed jobs are deleted after the orphan TTL. Retention (daily):
 * finished jobs, old drafts and old analytics rows go. Runs in every role except the video worker ({@code RoleAwareTaskScheduler}).</p>
 */
@Slf4j
@Component
public class PublishJobSweeper {

    private final PublishJobStore store;
    private final PublishJobService service;
    private final CreateProperties props;
    private final ObjectProvider<MediaAssetService> mediaAssets;
    private final ObjectProvider<DraftStore> drafts;
    private final ObjectProvider<CreateAnalytics> analytics;

    public PublishJobSweeper(PublishJobStore store, PublishJobService service, CreateProperties props,
                             ObjectProvider<MediaAssetService> mediaAssets, ObjectProvider<DraftStore> drafts,
                             ObjectProvider<CreateAnalytics> analytics) {
        this.store = store; this.service = service; this.props = props; this.mediaAssets = mediaAssets; this.drafts = drafts; this.analytics = analytics;
    }

    @Scheduled(fixedDelayString = "${nibras.create.sweeper.interval-ms:3000}", initialDelayString = "${nibras.create.sweeper.initial-delay-ms:15000}")
    public void tick() {
        if (!props.isEnabled() || !props.getSweeper().isEnabled()) return;
        try {
            Set<UUID> ids = new LinkedHashSet<>();
            ids.addAll(store.readyToStartIds(props.getSweeper().getBatch()));
            ids.addAll(store.serverDrivenIds(props.getSweeper().getBatch()));
            for (UUID id : ids) service.advanceById(id);
        } catch (RuntimeException e) {
            log.warn("[CREATE] sweeper tick failed: {}", e.toString());
        }
    }

    /** Uploads of cancelled or finally-failed jobs are deleted once the orphan TTL has passed. */
    @Scheduled(cron = "${nibras.create.cleanup.orphan-cron:0 25 * * * *}")
    public void cleanupOrphans() {
        if (!props.isEnabled()) return;
        cleanupOrphansNow();
    }

    int cleanupOrphansNow() {
        Instant cutoff = Instant.now().minus(Duration.ofHours(props.getCleanup().getOrphanTtlHours()));
        List<JobRow> jobs = store.orphanCandidates(cutoff, 100);
        MediaAssetService assets = mediaAssets.getIfAvailable();
        int cleaned = 0;
        for (JobRow j : jobs) {
            try {
                if (assets != null) {
                    for (ItemRow i : store.items(j.id())) {
                        UUID a = i.assetId();
                        if (a == null) continue;
                        try { assets.delete(j.userId(), a); }
                        catch (RuntimeException e) { log.debug("[CREATE] orphan {} of job {} not deleted: {}", a, j.id(), e.getMessage()); }
                    }
                }
                store.markOrphansCleaned(j.id());
                cleaned++;
            } catch (RuntimeException e) {
                log.warn("[CREATE] orphan cleanup of job {} failed: {}", j.id(), e.toString());
            }
        }
        if (cleaned > 0) log.info("[CREATE] cleaned the uploads of {} cancelled or failed jobs", cleaned);
        return cleaned;
    }

    @Scheduled(cron = "${nibras.create.cleanup.retention-cron:0 40 3 * * *}")
    public void retention() {
        if (!props.isEnabled()) return;
        retentionNow();
    }

    void retentionNow() {
        CreateProperties.Cleanup c = props.getCleanup();
        int jobs = store.deleteFinishedBefore(Instant.now().minus(Duration.ofDays(c.getFinishedJobRetentionDays())));
        DraftStore d = drafts.getIfAvailable();
        int dr = d == null ? 0 : d.deleteOlderThan(Instant.now().minus(Duration.ofDays(c.getDraftRetentionDays())));
        CreateAnalytics a = analytics.getIfAvailable();
        int an = a == null ? 0 : a.deleteOlderThan(Instant.now().minus(Duration.ofDays(c.getAnalyticsRetentionDays())));
        log.info("[CREATE] retention removed {} finished jobs, {} drafts, {} analytics rows", jobs, dr, an);
    }
}
