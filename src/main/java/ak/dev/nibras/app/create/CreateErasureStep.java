package ak.dev.nibras.app.create;

import ak.dev.nibras.app.create.draft.DraftStore;
import ak.dev.nibras.app.create.job.PublishJobStore;
import ak.dev.nibras.app.create.settings.CreatePreferencesService;
import ak.dev.nibras.app.media.service.MediaAssetService;
import ak.dev.nibras.app.settings.data.erasure.AccountErasure;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.util.UUID;

/**
 * Account erasure (docs/privacy/ACCOUNT_ERASURE.md): the user's publish jobs, drafts and create preferences. Uploads that never
 * became anything (jobs with no target) are deleted first. Idempotent; a retried step is harmless. The analytics rows are
 * anonymous (no user id) and age out by retention.
 */
@Slf4j
@Component
public class CreateErasureStep implements AccountErasure.Step {

    private final PublishJobStore jobs;
    private final DraftStore drafts;
    private final CreatePreferencesService prefs;
    private final ObjectProvider<MediaAssetService> assets;
    /** The creator's per-post settings (comments off, hide like count, allow download); absent in unit tests. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ak.dev.nibras.app.create.postsettings.PostSettingsService postSettings;

    public CreateErasureStep(PublishJobStore jobs, DraftStore drafts, CreatePreferencesService prefs, ObjectProvider<MediaAssetService> assets) {
        this.jobs = jobs; this.drafts = drafts; this.prefs = prefs; this.assets = assets;
    }

    @Override public String name() { return "create.jobs-drafts"; }

    @Override public AccountErasure.Phase phase() { return AccountErasure.Phase.ERASE; }

    @Override
    public void run(UUID userId) {
        MediaAssetService svc = assets.getIfAvailable();
        if (svc != null) {
            for (UUID a : jobs.assetIdsOfUser(userId)) {
                try { svc.delete(userId, a); } catch (RuntimeException e) { log.debug("[CREATE] erasure: upload {} already gone: {}", a, e.getMessage()); }
            }
        }
        jobs.deleteJobsOf(userId);
        drafts.deleteAll(userId);
        prefs.erase(userId);
        if (postSettings != null) postSettings.deleteByAuthor(userId);
    }
}
