package ak.dev.nibras.app.create.job;

import ak.dev.nibras.app.create.CreateProperties;
import ak.dev.nibras.app.create.job.PublishJobDtos.ItemView;
import ak.dev.nibras.app.create.job.PublishJobDtos.JobView;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The job event stream: what is sent, to whom, and when it ends (docs/create/CREATE_FLOW.md section 2.7). */
class PublishJobEventsTest {

    /** An emitter that records what it was asked to send. */
    static final class Recording extends SseEmitter {
        final List<String> names = new ArrayList<>();
        final List<Object> data = new ArrayList<>();
        boolean completed;
        Recording() { super(0L); }
        @Override public void send(SseEventBuilder builder) throws IOException {
            String name = null;
            for (var d : builder.build()) {
                Object o = d.getData();
                if (o instanceof String s) {
                    int i = s.indexOf("event:");
                    if (i >= 0) name = s.substring(i + 6, s.indexOf('\n', i) < 0 ? s.length() : s.indexOf('\n', i)).trim();
                } else data.add(o);
            }
            names.add(name);
        }
        @Override public void complete() { completed = true; }
    }

    PublishJobService service = mock(PublishJobService.class);
    final List<Recording> made = new ArrayList<>();
    PublishJobEvents events;
    final UUID owner = UUID.randomUUID(), stranger = UUID.randomUUID(), job = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        CreateProperties props = new CreateProperties();
        props.getSweeper().setProgressEventMinIntervalMs(60_000);
        events = new PublishJobEvents(props, service) {
            @Override SseEmitter newEmitter() { Recording r = new Recording(); made.add(r); return r; }
        };
    }

    private JobView view(String state, int pct, long bytes, UUID target) {
        return new JobView(job, "POST", state, "job." + state.toLowerCase(), "DETERMINATE", pct, null, null, null, null, false, "POST", target,
                null, List.of(), null, null, List.of(new ItemView(0, "IMAGE", "UPLOADING", 1000L, bytes, null, null, null, null, null, null,
                null, "FIT", null, null, null)), Instant.now(), Instant.now(), null);
    }

    @Test
    void theFirstJobIsSentAtOnce() {
        events.subscribe(job, owner, view("UPLOADING", 10, 100, null));
        assertThat(made.get(0).names).containsExactly("job");
        assertThat(((JobView) made.get(0).data.get(0)).state()).isEqualTo("UPLOADING");
    }

    @Test
    void aChangeOfStateIsSentImmediatelyToTheOwnersSubscribersOnly() {
        events.subscribe(job, owner, view("UPLOADING", 10, 100, null));
        events.subscribe(job, stranger, view("UPLOADING", 10, 100, null));          // (the controller would have refused this; the hub still never leaks)
        events.publish(owner, view("PROCESSING", 85, 1000, null));
        assertThat(made.get(0).names).containsExactly("job", "job");
        assertThat(made.get(1).names).containsExactly("job");          // the stranger's subscription got only its first view
    }

    @Test
    void progressOnlyChangesAreThrottled() {
        events.subscribe(job, owner, view("UPLOADING", 10, 100, null));
        events.publish(owner, view("UPLOADING", 11, 110, null));
        events.publish(owner, view("UPLOADING", 12, 120, null));
        assertThat(made.get(0).names).hasSize(1);          // within the minimum interval: dropped
        events.publish(owner, view("PROCESSING", 85, 1000, null));          // a state change always goes through
        assertThat(made.get(0).names).hasSize(2);
    }

    @Test
    void anIdenticalViewIsNotSentTwice() {
        events.subscribe(job, owner, view("UPLOADING", 10, 100, null));
        events.publish(owner, view("UPLOADING", 10, 100, null));
        assertThat(made.get(0).names).hasSize(1);
    }

    @Test
    void aTerminalJobSendsEndAndClosesTheStream() {
        events.subscribe(job, owner, view("UPLOADING", 10, 100, null));
        events.publish(owner, view("PUBLISHED", 100, 1000, UUID.randomUUID()));
        assertThat(made.get(0).names).containsExactly("job", "job", "end");
        assertThat(made.get(0).completed).isTrue();
    }

    @Test
    void thePeriodicTickCatchesChangesMadeByAnotherInstance() {
        events.subscribe(job, owner, view("UPLOADING", 10, 100, null));
        when(service.viewForStream(owner, job)).thenReturn(view("PROCESSING", 85, 1000, null));
        events.tick();
        assertThat(made.get(0).names).containsExactly("job", "job");
    }

    @Test
    void ifTheJobIsGoneOrNoLongerTheirsTheStreamEnds() {
        events.subscribe(job, owner, view("UPLOADING", 10, 100, null));
        when(service.viewForStream(owner, job)).thenReturn(null);
        events.tick();
        assertThat(made.get(0).completed).isTrue();
    }

    @Test
    void aFailingEmitterIsDroppedWithoutBreakingTheOthers() {
        events.subscribe(job, owner, view("UPLOADING", 10, 100, null));
        assertThat(events.subscriberCount()).isEqualTo(1);
        made.get(0).completed = true;
        // an emitter that throws on send is removed
        events = new PublishJobEvents(new CreateProperties(), service) {
            @Override SseEmitter newEmitter() {
                return new SseEmitter(0L) {
                    @Override public void send(SseEventBuilder b) throws IOException { throw new IOException("client gone"); }
                };
            }
        };
        events.subscribe(job, owner, view("UPLOADING", 10, 100, null));
        events.publish(owner, view("PROCESSING", 85, 1000, null));
        assertThat(events.subscriberCount()).isZero();
    }

    @Test
    void fingerprintsSeparateStateFromProgress() {
        String a = PublishJobEvents.fingerprint(view("UPLOADING", 10, 100, null));
        String b = PublishJobEvents.fingerprint(view("UPLOADING", 11, 110, null));
        String c = PublishJobEvents.fingerprint(view("PROCESSING", 11, 110, null));
        assertThat(a.substring(0, a.indexOf('#'))).isEqualTo(b.substring(0, b.indexOf('#')));
        assertThat(b.substring(0, b.indexOf('#'))).isNotEqualTo(c.substring(0, c.indexOf('#')));
    }
}
