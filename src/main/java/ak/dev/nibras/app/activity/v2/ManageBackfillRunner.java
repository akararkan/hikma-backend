package ak.dev.nibras.app.activity.v2;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * The owner's switch for {@link ManageBackfillJob}: it exists only when {@code app.activity-manage.backfill.run=true} is set (command
 * line {@code --app.activity-manage.backfill.run=true}, or the environment variable {@code APP_ACTIVITYMANAGE_BACKFILL_RUN=true}).
 * With the property absent, which is the normal case, this bean is not even created and nothing runs.
 * {@code app.activity-manage.backfill.exit=true} makes the process exit when the backfill is done (a one-shot run).
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "app.activity-manage.backfill.run", havingValue = "true")
public class ManageBackfillRunner implements ApplicationRunner {

    private final ManageBackfillJob job;
    private final org.springframework.context.ConfigurableApplicationContext context;

    @org.springframework.beans.factory.annotation.Value("${app.activity-manage.backfill.exit:false}")
    private boolean exitWhenDone = false;

    @Override
    public void run(ApplicationArguments args) {
        ManageBackfillJob.Result r = job.run();
        log.info("[ACTIVITY-MANAGE-BACKFILL] runner finished: comments={} commentLikes={} skipped={} stopped={} dryRun={}",
                r.comments(), r.commentLikes(), r.skipped(), r.stopped(), r.dryRun());
        if (exitWhenDone) {
            int code = org.springframework.boot.SpringApplication.exit(context, () -> r.stopped() ? 2 : 0);
            System.exit(code);
        }
    }
}
