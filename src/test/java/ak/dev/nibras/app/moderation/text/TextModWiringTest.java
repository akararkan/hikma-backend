package ak.dev.nibras.app.moderation.text;

import ak.dev.nibras.app.admin.ops.JobPauseRegistry;
import ak.dev.nibras.app.admin.ops.JobRunRecorder;
import ak.dev.nibras.app.admin.support.AdminAuditor;
import ak.dev.nibras.app.common.cache.RateLimiter;
import ak.dev.nibras.app.moderation.service.ContentModerationService;
import ak.dev.nibras.app.moderation.service.ModerationNotifier;
import ak.dev.nibras.app.moderation.text.api.AdminTextModerationController;
import ak.dev.nibras.app.moderation.text.api.TextCheckController;
import ak.dev.nibras.app.moderation.text.job.TextModJobs;
import ak.dev.nibras.app.moderation.text.job.TextRescanService;
import ak.dev.nibras.app.moderation.text.job.TextRescanWorker;
import ak.dev.nibras.app.moderation.text.service.TextModel;
import ak.dev.nibras.app.moderation.text.service.TextModerationService;
import ak.dev.nibras.app.settings.safety.service.StrikeService;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.FilterType;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The bean graph of the whole {@code moderation.text} package resolves (no cycle, nothing missing) with only the neighbours mocked: a small Spring
 * context, no database, no network, no listeners started. The one thing a unit test of plain objects cannot show.
 */
class TextModWiringTest {

    @Configuration
    @ComponentScan(basePackages = "ak.dev.nibras.app.moderation.text",
            excludeFilters = @org.springframework.context.annotation.ComponentScan.Filter(type = FilterType.REGEX, pattern = ".*Test.*"))
    static class Neighbours {
        @Bean ObjectMapper objectMapper() { return new ObjectMapper(); }
        @Bean MeterRegistry meterRegistry() { return new SimpleMeterRegistry(); }
        @Bean JdbcTemplate jdbcTemplate() { return Mockito.mock(JdbcTemplate.class); }
        @Bean StringRedisTemplate redis() { return Mockito.mock(StringRedisTemplate.class); }
        @Bean RabbitTemplate rabbit() { return Mockito.mock(RabbitTemplate.class); }
        @Bean PlatformTransactionManager tx() { return Mockito.mock(PlatformTransactionManager.class); }
        @Bean AdminAuditor auditor() { return Mockito.mock(AdminAuditor.class); }
        @Bean JobPauseRegistry pause() { return Mockito.mock(JobPauseRegistry.class); }
        @Bean JobRunRecorder recorder() { return Mockito.mock(JobRunRecorder.class); }
        @Bean RateLimiter limiter() { return Mockito.mock(RateLimiter.class); }
        @Bean ContentModerationService content() { return Mockito.mock(ContentModerationService.class); }
        @Bean ModerationNotifier notifier() { return Mockito.mock(ModerationNotifier.class); }
        @Bean org.springframework.amqp.core.TopicExchange ircExchange() { return new org.springframework.amqp.core.TopicExchange("irc.topic.exchange"); }
        @Bean StrikeService strikes() { return Mockito.mock(StrikeService.class); }
        // wave B: the item effects read and write the content stores of the other packages (mocked here, never touched)
        @Bean ak.dev.nibras.app.chat.cassandra.repository.MessageByIdRepository chatById() { return Mockito.mock(ak.dev.nibras.app.chat.cassandra.repository.MessageByIdRepository.class); }
        @Bean ak.dev.nibras.app.post.cassandra.repository.PostByIdRepository postById() { return Mockito.mock(ak.dev.nibras.app.post.cassandra.repository.PostByIdRepository.class); }
        @Bean ak.dev.nibras.app.post.cassandra.repository.CommentLookupRepository commentLookup() { return Mockito.mock(ak.dev.nibras.app.post.cassandra.repository.CommentLookupRepository.class); }
        @Bean ak.dev.nibras.app.post.cassandra.repository.CommentByPostRepository commentByPost() { return Mockito.mock(ak.dev.nibras.app.post.cassandra.repository.CommentByPostRepository.class); }
        @Bean ak.dev.nibras.app.post.cassandra.repository.ReplyByCommentRepository replyByComment() { return Mockito.mock(ak.dev.nibras.app.post.cassandra.repository.ReplyByCommentRepository.class); }
        @Bean ak.dev.nibras.app.post.search.service.PostSearchService postSearch() { return Mockito.mock(ak.dev.nibras.app.post.search.service.PostSearchService.class); }
        @Bean ak.dev.nibras.app.user.repository.UserProfileRepository profiles() { return Mockito.mock(ak.dev.nibras.app.user.repository.UserProfileRepository.class); }
    }

    @Test
    void theWholePackageWiresUp() {
        try (AnnotationConfigApplicationContext ctx = new AnnotationConfigApplicationContext()) {
            ctx.register(Neighbours.class);
            ctx.refresh();
            assertThat(ctx.getBean(TextModerationService.class)).isNotNull();
            assertThat(ctx.getBean(TextModel.class)).isNotNull();
            assertThat(ctx.getBean(TextCheckController.class)).isNotNull();
            assertThat(ctx.getBean(AdminTextModerationController.class)).isNotNull();
            assertThat(ctx.getBean(TextModJobs.class)).isNotNull();
            assertThat(ctx.getBean(TextRescanService.class)).isNotNull();
            assertThat(ctx.getBeansOfType(TextRescanWorker.class)).hasSize(1);
            // wave B: one source and one effect per kind of item, the overturn dispatcher, the report hook, the two gates
            assertThat(ctx.getBeansOfType(ak.dev.nibras.app.moderation.text.job.RescanSource.class)).hasSize(4);
            assertThat(ctx.getBeansOfType(ak.dev.nibras.app.moderation.text.job.RescanEffect.class)).hasSize(4);
            assertThat(ctx.getBean(ak.dev.nibras.app.moderation.text.job.TextItemRelease.class)).isNotNull();
            assertThat(ctx.getBean(ak.dev.nibras.app.moderation.text.effect.ReportedTextRescanner.class)).isNotNull();
            assertThat(ctx.getBean(ak.dev.nibras.app.moderation.text.service.ProfileTextGate.class)).isNotNull();
            assertThat(ctx.getBean(ak.dev.nibras.app.moderation.text.service.TextSearchGate.class)).isNotNull();
        }
    }
}
