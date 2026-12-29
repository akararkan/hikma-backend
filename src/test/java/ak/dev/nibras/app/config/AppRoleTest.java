package ak.dev.nibras.app.config;

import ak.dev.nibras.app.media.video.RoleProbeVideoJob;
import ak.dev.nibras.app.media.video.VideoSweeper;
import ak.dev.nibras.app.media.video.VideoPromotionJob;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.MapPropertySource;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The deployment topology (video worker as its own process): roles, the startup consistency rules, and — with a real Spring
 * context and the real {@code @Scheduled} machinery — that a job runs in exactly the role that owns it.
 */
class AppRoleTest {

    @Test @DisplayName("role parsing: default is ALL, aliases work, nonsense fails loudly")
    void parsing() {
        assertThat(AppRole.of(null)).isEqualTo(AppRole.ALL);
        assertThat(AppRole.of("")).isEqualTo(AppRole.ALL);
        assertThat(AppRole.of("api")).isEqualTo(AppRole.API);
        assertThat(AppRole.of("Video_Worker")).isEqualTo(AppRole.VIDEO_WORKER);
        assertThat(AppRole.of("video-worker")).isEqualTo(AppRole.VIDEO_WORKER);
        assertThatThrownBy(() -> AppRole.of("banana")).hasMessageContaining("all | api | video-worker");
    }

    @Test @DisplayName("who runs which scheduled job: the video pipeline's jobs belong to the worker, everything else to the API")
    void ownership() {
        Class<?> video = VideoSweeper.class, promo = VideoPromotionJob.class, other = AppRoleTest.class;
        assertThat(AppRole.ALL.runsScheduled(video)).isTrue();
        assertThat(AppRole.ALL.runsScheduled(other)).isTrue();
        assertThat(AppRole.API.runsScheduled(video)).isFalse();
        assertThat(AppRole.API.runsScheduled(promo)).isFalse();
        assertThat(AppRole.API.runsScheduled(other)).isTrue();
        assertThat(AppRole.VIDEO_WORKER.runsScheduled(video)).isTrue();
        assertThat(AppRole.VIDEO_WORKER.runsScheduled(promo)).isTrue();
        assertThat(AppRole.VIDEO_WORKER.runsScheduled(other)).isFalse();
        for (Class<?> c : new Class<?>[]{video, promo, other})                       // exactly one of {api, worker} runs each job
            assertThat(AppRole.API.runsScheduled(c) ^ AppRole.VIDEO_WORKER.runsScheduled(c)).isTrue();
    }

    @Test @DisplayName("startup consistency: the API never runs ffmpeg; the worker role needs its consumers")
    void validation() {
        AppRole.ALL.validate(false);
        AppRole.ALL.validate(true);
        AppRole.API.validate(false);
        AppRole.VIDEO_WORKER.validate(true);
        assertThatThrownBy(() -> AppRole.API.validate(true)).hasMessageContaining("API never runs FFmpeg");
        assertThatThrownBy(() -> AppRole.VIDEO_WORKER.validate(false)).hasMessageContaining("nothing would consume");
    }

    // ── the real @Scheduled machinery ────────────────────────────────────────

    static class OtherJob {
        final AtomicInteger runs = new AtomicInteger();
        @Scheduled(fixedDelay = 40) public void tick() { runs.incrementAndGet(); }
        @Scheduled(cron = "* * * * * *") public void cron() { /* registered through schedule(Runnable, Trigger) */ }
    }

    @Configuration
    @EnableScheduling
    static class Cfg {
        @Bean(name = "taskScheduler")
        RoleAwareTaskScheduler taskScheduler(org.springframework.core.env.Environment env) {
            RoleAwareTaskScheduler s = new RoleAwareTaskScheduler(AppRole.of(env.getProperty("nibras.role")));
            s.setPoolSize(2);
            return s;
        }
        @Bean OtherJob otherJob() { return new OtherJob(); }
        @Bean RoleProbeVideoJob videoJob() { return new RoleProbeVideoJob(); }
    }

    private int[] runFor(String role) throws Exception {
        try (AnnotationConfigApplicationContext ctx = new AnnotationConfigApplicationContext()) {
            if (role != null) ctx.getEnvironment().getPropertySources().addFirst(new MapPropertySource("t", Map.of("nibras.role", role)));
            ctx.register(Cfg.class);
            ctx.refresh();
            Thread.sleep(500);
            return new int[]{ctx.getBean(OtherJob.class).runs.get(), ctx.getBean(RoleProbeVideoJob.class).runs.get()};
        }
    }

    @Test @DisplayName("role=all (default): both jobs run — today's single-instance behaviour is unchanged")
    void allRunsEverything() throws Exception {
        int[] r = runFor(null);
        assertThat(r[0]).isGreaterThan(2);
        assertThat(r[1]).isGreaterThan(2);
    }

    @Test @DisplayName("role=api: the video pipeline's job is skipped, the rest runs")
    void apiSkipsVideoJobs() throws Exception {
        int[] r = runFor("api");
        assertThat(r[0]).isGreaterThan(2);
        assertThat(r[1]).isZero();
    }

    @Test @DisplayName("role=video-worker: only the video pipeline's job runs (cron and fixed-delay registrations both filtered)")
    void workerRunsOnlyVideoJobs() throws Exception {
        int[] r = runFor("video-worker");
        assertThat(r[0]).isZero();
        assertThat(r[1]).isGreaterThan(2);
    }
}
