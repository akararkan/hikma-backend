package ak.dev.nibras.app.create;

import ak.dev.nibras.app.common.cache.RateLimiter;
import ak.dev.nibras.app.common.exception.AppException;
import ak.dev.nibras.app.common.exception.UnauthorizedException;
import ak.dev.nibras.app.create.draft.DraftController;
import ak.dev.nibras.app.create.draft.DraftService;
import ak.dev.nibras.app.create.job.PublishJobController;
import ak.dev.nibras.app.create.job.PublishJobDtos.CreateJobRequest;
import ak.dev.nibras.app.create.job.PublishJobDtos.CreateResult;
import ak.dev.nibras.app.create.job.PublishJobDtos.JobView;
import ak.dev.nibras.app.create.job.PublishJobEvents;
import ak.dev.nibras.app.create.job.PublishJobService;
import ak.dev.nibras.app.create.layout.PostLayoutController;
import ak.dev.nibras.app.create.probe.MediaProbeController;
import ak.dev.nibras.app.create.probe.MediaProbeService;
import ak.dev.nibras.app.create.settings.CreatePreferencesController;
import ak.dev.nibras.app.create.settings.CreatePreferencesService;
import ak.dev.nibras.app.security.jwt.JwtTokenProvider;
import ak.dev.nibras.app.user.entity.User;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;

import java.lang.reflect.Method;
import java.time.Duration;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Who may call what: every create-flow endpoint needs a signed-in user, the stream also accepts ?token=, nothing is public by accident. */
class CreateControllersTest {

    final UUID me = UUID.randomUUID();
    PublishJobService jobs = mock(PublishJobService.class);
    PublishJobEvents events = mock(PublishJobEvents.class);
    JwtTokenProvider jwt = mock(JwtTokenProvider.class);
    PublishJobController jobController = new PublishJobController(jobs, events, jwt);

    @AfterEach
    void clear() { SecurityContextHolder.clearContext(); }

    private void signIn(UUID id) {
        User u = User.builder().id(id).username("u").fname("F").lname("L").email("u@test.local").build();
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(u, null, List.of()));
    }

    private JobView anyView() {
        return new JobView(UUID.randomUUID(), "POST", "PREPARING", "job.preparing", "INDETERMINATE", 0, null, null, null, null, false, "POST",
                null, null, List.of("cancel"), null, null, List.of(), null, null, null);
    }

    // ── anonymous callers ────────────────────────────────────────────────────

    @Test
    void anonymousCallersGetA401OnEveryEndpoint() {
        UUID id = UUID.randomUUID();
        List<Runnable> calls = List.of(
                () -> jobController.create("key-12345678", new CreateJobRequest("POST", List.of(), null, null, null, null, null, null, true)),
                () -> jobController.list(null, null, false, null, 20), () -> jobController.get(id), () -> jobController.start(id),
                () -> jobController.attach(id, 0, null), () -> jobController.phase(id, null), () -> jobController.pause(id, null),
                () -> jobController.resume(id), () -> jobController.cancel(id), () -> jobController.retry(id),
                () -> jobController.events(id, null, new MockHttpServletResponse()),
                () -> new DraftController(mock(DraftService.class), new CreateProperties()).get(id),
                () -> new DraftController(mock(DraftService.class), new CreateProperties()).list(null, null, 20),
                () -> new CreatePreferencesController(mock(CreatePreferencesService.class)).get(),
                () -> new PostLayoutController(mock(ak.dev.nibras.app.post.actions.PostActionsService.class)).patch(id, null, null),
                () -> new MediaProbeController(mock(MediaProbeService.class), new CreateProperties(), mock(RateLimiter.class)).probeDeclared(null));
        for (int i = 0; i < calls.size(); i++) {
            int n = i;
            assertThatThrownBy(calls.get(i)::run).as("endpoint #" + n).isInstanceOf(UnauthorizedException.class);
        }
    }

    // ── publish jobs ─────────────────────────────────────────────────────────

    @Test
    void createAnswers201ForANewJobAndAReplayHeaderForAnExistingOne() {
        signIn(me);
        JobView v = anyView();
        CreateJobRequest req = new CreateJobRequest("POST", List.of(), null, null, null, null, null, null, true);
        when(jobs.create(me, "key-12345678", req)).thenReturn(new CreateResult(v, true));
        ResponseEntity<JobView> created = jobController.create("key-12345678", req);
        assertThat(created.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(created.getHeaders().getFirst("Idempotent-Replay")).isNull();

        when(jobs.create(me, "key-12345678", req)).thenReturn(new CreateResult(v, false));
        ResponseEntity<JobView> replay = jobController.create("key-12345678", req);
        assertThat(replay.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(replay.getHeaders().getFirst("Idempotent-Replay")).isEqualTo("true");
    }

    @Test
    void everyActionActsAsTheSignedInUserNeverAsSomeoneTheBodyNames() {
        signIn(me);
        UUID id = UUID.randomUUID();
        jobController.get(id);
        jobController.cancel(id);
        jobController.retry(id);
        jobController.resume(id);
        jobController.start(id);
        jobController.pause(id, new ak.dev.nibras.app.create.job.PublishJobDtos.PauseRequest("USER"));
        verify(jobs).get(me, id);
        verify(jobs).cancel(me, id);
        verify(jobs).retry(me, id);
        verify(jobs).resume(me, id);
        verify(jobs).start(me, id);
        verify(jobs).pause(me, id, "USER");
    }

    @Test
    void pauseWithoutABodyIsAUserPause() {
        signIn(me);
        UUID id = UUID.randomUUID();
        jobController.pause(id, null);
        verify(jobs).pause(me, id, null);
    }

    // ── the event stream ─────────────────────────────────────────────────────

    @Test
    void theStreamChecksOwnershipBeforeSubscribing() {
        signIn(me);
        UUID id = UUID.randomUUID();
        when(jobs.get(me, id)).thenThrow(new AppException("Job not found.", HttpStatus.NOT_FOUND, "JOB_NOT_FOUND"));
        assertThatThrownBy(() -> jobController.events(id, null, new MockHttpServletResponse())).isInstanceOf(AppException.class);
        verify(events, never()).subscribe(any(), any(), any());
    }

    @Test
    void aBrowserEventSourceCanAuthenticateWithATokenInTheQuery() {
        UUID id = UUID.randomUUID();
        when(jwt.validateToken("good-token")).thenReturn(true);
        when(jwt.getTokenType("good-token")).thenReturn("ACCESS");
        when(jwt.getUserIdFromToken("good-token")).thenReturn(me);
        JobView v = anyView();
        when(jobs.get(me, id)).thenReturn(v);
        MockHttpServletResponse resp = new MockHttpServletResponse();
        jobController.events(id, "good-token", resp);
        verify(events).subscribe(eq(id), eq(me), eq(v));
        assertThat(resp.getHeader("X-Accel-Buffering")).isEqualTo("no");
        assertThat(resp.getHeader("Cache-Control")).contains("no-store");
    }

    @Test
    void aRefreshTokenOrABadTokenIsNotAnAccessToken() {
        UUID id = UUID.randomUUID();
        when(jwt.validateToken("refresh")).thenReturn(true);
        when(jwt.getTokenType("refresh")).thenReturn("REFRESH");
        assertThatThrownBy(() -> jobController.events(id, "refresh", new MockHttpServletResponse())).isInstanceOf(UnauthorizedException.class);
        when(jwt.validateToken("junk")).thenThrow(new IllegalStateException("bad"));
        assertThatThrownBy(() -> jobController.events(id, "junk", new MockHttpServletResponse())).isInstanceOf(UnauthorizedException.class);
    }

    // ── drafts, preferences, probe ───────────────────────────────────────────

    @Test
    void draftsActAsTheSignedInUserAndDeleteIsIdempotent() {
        signIn(me);
        DraftService drafts = mock(DraftService.class);
        DraftController c = new DraftController(drafts, new CreateProperties());
        UUID id = UUID.randomUUID();
        assertThat(c.delete(id).getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        verify(drafts).delete(me, id);
        c.get(id);
        verify(drafts).get(me, id);
    }

    @Test
    void deletingEveryDraftNeedsAnExplicitAll() {
        signIn(me);
        DraftService drafts = mock(DraftService.class);
        when(drafts.deleteAll(me)).thenReturn(3);
        DraftController c = new DraftController(drafts, new CreateProperties());
        assertThatThrownBy(() -> c.deleteAll(false)).isInstanceOf(AppException.class);
        assertThat(c.deleteAll(true)).containsEntry("deleted", 3);
    }

    @Test
    void theProbeIsRateLimitedAndOnlyReadsTheFirstBytes() throws Exception {
        signIn(me);
        MediaProbeService probe = mock(MediaProbeService.class);
        RateLimiter limiter = mock(RateLimiter.class);
        CreateProperties props = new CreateProperties();
        props.getProbe().setMaxBytes(16);
        MediaProbeController c = new MediaProbeController(probe, props, limiter);
        byte[] big = new byte[1000];
        c.probeBytes(new MockMultipartFile("file", "x.jpg", "image/jpeg", big), null, "REEL");
        verify(limiter).check(eq("media-probe"), eq(me), anyInt(), any(Duration.class));
        org.mockito.ArgumentCaptor<byte[]> head = org.mockito.ArgumentCaptor.forClass(byte[].class);
        verify(probe).probe(head.capture(), eq(1000L), eq("REEL"));
        assertThat(head.getValue()).hasSize(16);          // the rest of the file is never read
    }

    @Test
    void whenTheCreateFlowIsSwitchedOffEveryEndpointIsA404() {
        signIn(me);
        CreateProperties off = new CreateProperties();
        off.setEnabled(false);
        assertThatThrownBy(() -> new DraftController(mock(DraftService.class), off).get(UUID.randomUUID()))
                .isInstanceOfSatisfying(AppException.class, e -> assertThat(e.getErrorCode()).isEqualTo("CREATE_DISABLED"));
        assertThatThrownBy(() -> new MediaProbeController(mock(MediaProbeService.class), off, mock(RateLimiter.class)).probeDeclared(null))
                .isInstanceOfSatisfying(AppException.class, e -> assertThat(e.getErrorCode()).isEqualTo("CREATE_DISABLED"));
    }

    // ── nothing is public by accident ────────────────────────────────────────

    @Test
    void everyEndpointRequiresAuthenticationExceptTheTokenAwareStream() {
        List<Class<?>> controllers = List.of(PublishJobController.class, DraftController.class, MediaProbeController.class,
                CreatePreferencesController.class, CreateAnalyticsController.class, PostLayoutController.class);
        int handlers = 0;
        for (Class<?> c : controllers) {
            for (Method m : c.getDeclaredMethods()) {
                boolean mapped = m.isAnnotationPresent(GetMapping.class) || m.isAnnotationPresent(PostMapping.class) || m.isAnnotationPresent(PutMapping.class)
                        || m.isAnnotationPresent(DeleteMapping.class) || m.isAnnotationPresent(PatchMapping.class);
                if (!mapped) continue;
                handlers++;
                PreAuthorize pre = m.isAnnotationPresent(PreAuthorize.class) ? m.getAnnotation(PreAuthorize.class) : c.getAnnotation(PreAuthorize.class);
                assertThat(pre).as(c.getSimpleName() + "." + m.getName() + " has a @PreAuthorize").isNotNull();
                if (m.getName().equals("events")) assertThat(pre.value()).isEqualTo("permitAll()");          // the stream authenticates itself (?token=)
                else assertThat(pre.value()).as(c.getSimpleName() + "." + m.getName()).isEqualTo("isAuthenticated()");
            }
        }
        assertThat(handlers).isGreaterThanOrEqualTo(22);
    }

    @Test
    void theOnlyUnauthenticatedHandlerIsTheStreamAndItRefusesAnonymousCallers() {
        // permitAll on the stream is deliberate: EventSource cannot send headers. Proven by the anonymous test above.
        assertThatThrownBy(() -> jobController.events(UUID.randomUUID(), "", new MockHttpServletResponse())).isInstanceOf(UnauthorizedException.class);
        verify(jobs, never()).get(any(), any());
    }
}
