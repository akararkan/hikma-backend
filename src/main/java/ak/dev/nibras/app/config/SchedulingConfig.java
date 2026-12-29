package ak.dev.nibras.app.config;

import org.springframework.boot.task.ThreadPoolTaskSchedulerBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

/**
 * The scheduler every {@code @Scheduled} job runs on.
 *
 * <p>Declared explicitly because {@code @EnableWebSocketMessageBroker} registers
 * its own {@code TaskScheduler} bean ({@code messageBrokerTaskScheduler}), which
 * makes Spring Boot's auto-configured scheduler back off — the jobs would then
 * silently run on the WebSocket broker's threads and ignore
 * {@code spring.task.scheduling.*}. Building it from Boot's builder keeps that
 * configuration (pool size, thread-name prefix) in force. It is role-aware ({@link AppRole}): a job the current
 * {@code nibras.role} does not own is skipped, which is what lets the video pipeline run as its own deployment.</p>
 */
@Configuration
public class SchedulingConfig {

    @Bean(name = "taskScheduler")
    @Primary
    public ThreadPoolTaskScheduler taskScheduler(ThreadPoolTaskSchedulerBuilder builder,
                                                 @org.springframework.beans.factory.annotation.Value("${nibras.role:all}") String role) {
        // role-aware so two deployments of this jar (API + video worker) never both run the same @Scheduled job
        return builder.configure(new RoleAwareTaskScheduler(AppRole.of(role)));
    }
}
