package ak.dev.nibras.app.moderation.text.service;

import ak.dev.nibras.app.moderation.service.ModerationSubmission;
import ak.dev.nibras.app.moderation.enums.ModeratedEntityType;
import ak.dev.nibras.app.moderation.text.config.TextModProperties;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.mockito.Mockito;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

/** Wires the whole of text moderation v2 over the fakes: no database, no Spring context, no network. */
final class TextModRig {

    /** A clock the test can move. */
    static final class TestClock extends Clock {
        private Instant now = Instant.parse("2026-12-29T10:00:00Z");

        @Override
        public ZoneOffset getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }

        void advance(java.time.Duration d) {
            now = now.plus(d);
        }
    }

    static final String ENGLISH = "this is an ordinary english sentence that people write every day in the comments";

    final TestClock clock = new TestClock();
    final TextModProperties props = new TextModProperties();
    final TextModFakes.FakeModel model = new TextModFakes.FakeModel();
    final TextModFakes.Decisions decisions = new TextModFakes.Decisions();
    final TextModFakes.Reviews reviews = new TextModFakes.Reviews(decisions);
    final TextModFakes.Appeals appeals = new TextModFakes.Appeals(decisions, reviews);
    final TextModFakes.Strikes strikes = new TextModFakes.Strikes();
    { strikes.decisions = decisions; }
    final TextModFakes.Config configStore = new TextModFakes.Config();
    final TextModFakes.Lexicon lexiconStore = new TextModFakes.Lexicon();
    final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    final TextModMetrics metrics = new TextModMetrics(registry);
    final ObjectMapper mapper = new ObjectMapper();
    final TextConfigService config = new TextConfigService(configStore, props, mapper, clock);
    final StringRedisTemplate redis = Mockito.mock(StringRedisTemplate.class);          // a mock with no operations = "Redis is down"
    final LexiconService lexicon = new LexiconService(lexiconStore, redis, mapper, metrics, clock);
    final TextHasher hasher = TextHasher.withKey("test-key-for-the-hash-0123456789");
    final Set<UUID> staff = new HashSet<>();
    final AtomicLong activeStrikes = new AtomicLong();
    final List<String> rescans = new ArrayList<>();
    final TextStrikeService strikeService = new TextStrikeService(strikes, config, clock);
    final TextModerationService service;

    TextModRig() {
        service = new TextModerationService(config, lexicon, model, decisions, reviews, strikes, u -> activeStrikes.get() + strikes.activeCount(u, clock.instant()), hasher, metrics,
                props, staff::contains, (type, ref, id) -> rescans.add(type + ":" + ref + ":" + id), Runnable::run, clock);
    }

    /** Moves the clock past the 30-second cache so a changed setting is seen. */
    void settle() {
        clock.advance(java.time.Duration.ofSeconds(31));
        config.invalidate();
        lexicon.invalidate();
    }

    ModerationSubmission comment(UUID author, String text) {
        return ModerationSubmission.of(ModeratedEntityType.POST_COMMENT, UUID.randomUUID().toString(), author).parent(UUID.randomUUID().toString()).field("body", text);
    }

    ModerationSubmission chat(UUID author, String text) {
        return ModerationSubmission.of(ModeratedEntityType.CHAT_MESSAGE, UUID.randomUUID().toString(), author).field("body", text);
    }
}
