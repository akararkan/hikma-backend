package ak.dev.nibras.app.notify;

import ak.dev.nibras.app.chat.dto.response.ConversationResponse;
import ak.dev.nibras.app.chat.dto.response.MessageResponse;
import ak.dev.nibras.app.chat.enums.SendDecision;
import ak.dev.nibras.app.chat.permission.ChatPermissionEngine;
import ak.dev.nibras.app.chat.service.ConversationService;
import ak.dev.nibras.app.chat.service.MessageService;
import ak.dev.nibras.app.post.cassandra.service.CassandraNotificationService;
import ak.dev.nibras.app.post.cassandra.service.CassandraShareService;
import ak.dev.nibras.app.sharing.ShareContentType;
import ak.dev.nibras.app.sharing.ShareLinkService;
import ak.dev.nibras.app.user.entity.User;
import ak.dev.nibras.app.user.enums.Role;
import ak.dev.nibras.app.user.repository.UserRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.annotation.Transactional;

import javax.imageio.ImageIO;
import java.io.ByteArrayInputStream;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * Notifications v2 + share + links through the REAL MVC stack (security chain, controllers, services, migration 031,
 * local PostgreSQL — everything is rolled back). Cassandra / chat / push side effects are mocked: this test must never
 * write chat messages or notifications into the shared dev Cassandra.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Transactional
class NotificationsShareHttpTest {

    @DynamicPropertySource
    static void isolate(DynamicPropertyRegistry r) {
        r.add("spring.rabbitmq.listener.simple.auto-startup", () -> "false");
        r.add("spring.rabbitmq.listener.direct.auto-startup", () -> "false");
    }

    @MockitoBean(name = "taskScheduler") ThreadPoolTaskScheduler scheduler;
    @MockitoBean ak.dev.nibras.app.audit.service.AuditLogService auditLogService;
    @MockitoBean MessageService messages;
    @MockitoBean ConversationService conversations;
    @MockitoBean ChatPermissionEngine permissions;
    @MockitoBean CassandraNotificationService notifications;
    @MockitoBean CassandraShareService postShares;

    @Autowired MockMvc mvc;
    @Autowired UserRepository users;
    @Autowired NamedParameterJdbcTemplate jdbc;
    @Autowired ShareLinkService links;
    @Autowired ObjectMapper json;

    private User newUser(String tag) { return newUser(tag, "T", tag); }

    private User newUser(String tag, String fname, String lname) {
        String n = tag + UUID.randomUUID().toString().substring(0, 8);
        return users.save(User.builder().username(n).email(n + "@nsc.test").password("x").fname(fname).lname(lname)
                .role(Role.USER).isEnabled(true).build());
    }

    private JsonNode body(MvcResult r) throws Exception { return json.readTree(r.getResponse().getContentAsString()); }

    // ── every authenticated endpoint refuses anonymous callers ─────────────

    @Test void authenticatedEndpointsRefuseAnonymous() throws Exception {
        String[][] routes = {
                {"GET", "/api/v1/notification-settings"}, {"PUT", "/api/v1/notification-settings"}, {"POST", "/api/v1/notification-settings/pause"},
                {"GET", "/api/v1/notification-settings/muted-actors"}, {"POST", "/api/v1/notification-settings/muted-actors"},
                {"POST", "/api/v1/push-devices"}, {"GET", "/api/v1/push-devices"},
                {"GET", "/api/v1/notifications/inbox"}, {"GET", "/api/v1/notifications/unread-count"}, {"POST", "/api/v1/notifications/seen"},
                {"POST", "/api/v1/notifications/read"}, {"POST", "/api/v1/notifications/read-all"},
                {"GET", "/api/v1/share/options?type=POST&id=x"}, {"GET", "/api/v1/share/suggestions?type=POST&id=x"},
                {"POST", "/api/v1/share/send"}, {"POST", "/api/v1/share/link"}, {"POST", "/api/v1/share/events"}};
        for (String[] r : routes) {
            int status = mvc.perform(request(org.springframework.http.HttpMethod.valueOf(r[0]), r[1]).contentType(MediaType.APPLICATION_JSON).content("{}"))
                    .andReturn().getResponse().getStatus();
            assertThat(status).as(r[0] + " " + r[1]).isIn(401, 403);
        }
    }

    // ── badge ──────────────────────────────────────────────────────────────

    @Test void unreadCountReturnsBothBadges() throws Exception {
        User me = newUser("me");
        JsonNode n = body(mvc.perform(get("/api/v1/notifications/unread-count").with(user(me))).andExpect(status().isOk()).andReturn());
        assertThat(n.get("unseen").asLong()).isZero();
        assertThat(n.get("unread").asLong()).isZero();
    }

    @Test void inboxIsPagedAndFilteredAndRejectsBadInput() throws Exception {
        User me = newUser("me");
        JsonNode page = body(mvc.perform(get("/api/v1/notifications/inbox?filter=FOLLOWERS&limit=5").with(user(me))).andExpect(status().isOk()).andReturn());
        assertThat(page.get("items").isArray()).isTrue();
        assertThat(page.path("nextCursor").isMissingNode() || page.path("nextCursor").isNull()).as("null fields are omitted: no cursor = last page").isTrue();
        assertThat(page.has("unseen")).isTrue();
        mvc.perform(get("/api/v1/notifications/inbox?filter=NOPE").with(user(me))).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("NOTIFICATION_BAD_FILTER"));
        mvc.perform(get("/api/v1/notifications/inbox?cursor=%23%23").with(user(me))).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("NOTIFICATION_BAD_CURSOR"));
        mvc.perform(post("/api/v1/notifications/seen").with(user(me)).contentType(MediaType.APPLICATION_JSON).content("{\"ids\":[\"" + UUID.randomUUID() + "\"]}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.updated").value(0));
        mvc.perform(post("/api/v1/notifications/" + UUID.randomUUID() + "/opened").with(user(me))).andExpect(status().isNoContent());
    }

    // ── settings ───────────────────────────────────────────────────────────

    @Test void settingsHaveBriefDefaultsAndSecurityIsLocked() throws Exception {
        User me = newUser("me");
        JsonNode doc = body(mvc.perform(get("/api/v1/notification-settings").with(user(me))).andExpect(status().isOk()).andReturn());
        assertThat(doc.get("categories")).hasSize(10);
        Map<String, JsonNode> by = new java.util.HashMap<>();
        doc.get("categories").forEach(c -> by.put(c.get("category").asText(), c));
        assertThat(by.get("LIKES").get("push").asBoolean()).as("likes are inbox-only by default").isFalse();
        assertThat(by.get("LIKES").get("inbox").asBoolean()).isTrue();
        assertThat(by.get("MESSAGES").get("push").asBoolean()).isTrue();
        assertThat(by.get("SECURITY").get("locked").asBoolean()).isTrue();
        assertThat(by.get("MESSAGES").get("types").toString()).contains("chat.message", "chat.mention");
        assertThat(doc.get("prefs").get("previewMode").asText()).isEqualTo("WHEN_UNLOCKED");
        assertThat(doc.get("prefs").get("appIconBadge").asText()).isEqualTo("MESSAGES");
        assertThat(doc.get("prefs").get("emailEnabled").asBoolean()).isFalse();
    }

    @Test void aChangeIsSavedPerUserAndLockedCategoriesRefuse() throws Exception {
        User me = newUser("me"), other = newUser("other");
        String put = "{\"categories\":[{\"category\":\"LIKES\",\"push\":true,\"inbox\":false}],"
                + "\"prefs\":{\"previewMode\":\"NEVER\",\"appIconBadge\":\"ALL\","
                + "\"quietHours\":{\"enabled\":true,\"start\":\"23:00\",\"end\":\"06:30\",\"timeZone\":\"Asia/Baghdad\"}}}";
        JsonNode doc = body(mvc.perform(put("/api/v1/notification-settings").with(user(me)).contentType(MediaType.APPLICATION_JSON).content(put))
                .andExpect(status().isOk()).andReturn());
        JsonNode likes = null;
        for (JsonNode c : doc.get("categories")) if (c.get("category").asText().equals("LIKES")) likes = c;
        assertThat(likes.get("push").asBoolean()).isTrue();
        assertThat(likes.get("inbox").asBoolean()).isFalse();
        assertThat(doc.get("prefs").get("previewMode").asText()).isEqualTo("NEVER");
        assertThat(doc.get("prefs").get("quietHours").get("start").asText()).isEqualTo("23:00");
        assertThat(doc.get("prefs").get("quietHours").get("timeZone").asText()).isEqualTo("Asia/Baghdad");
        // another user is unaffected
        JsonNode theirs = body(mvc.perform(get("/api/v1/notification-settings").with(user(other))).andReturn());
        assertThat(theirs.get("prefs").get("previewMode").asText()).isEqualTo("WHEN_UNLOCKED");

        mvc.perform(put("/api/v1/notification-settings").with(user(me)).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"categories\":[{\"category\":\"SECURITY\",\"push\":false}]}"))
                .andExpect(status().isUnprocessableEntity()).andExpect(jsonPath("$.code").value("NOTIFICATION_CATEGORY_LOCKED"));
        mvc.perform(put("/api/v1/notification-settings").with(user(me)).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"categories\":[{\"category\":\"NOPE\",\"push\":false}]}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("NOTIFICATION_SETTINGS_INVALID"));
        mvc.perform(put("/api/v1/notification-settings").with(user(me)).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"prefs\":{\"previewMode\":\"SOMETIMES\"}}")).andExpect(status().isBadRequest());
        mvc.perform(put("/api/v1/notification-settings").with(user(me)).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"prefs\":{\"quietHours\":{\"enabled\":true,\"start\":\"25:99\"}}}")).andExpect(status().isBadRequest());
    }

    @Test void pauseAndMutedPeople() throws Exception {
        User me = newUser("me"), noisy = newUser("noisy");
        JsonNode p = body(mvc.perform(post("/api/v1/notification-settings/pause").with(user(me)).contentType(MediaType.APPLICATION_JSON).content("{\"duration\":\"8H\"}"))
                .andExpect(status().isOk()).andReturn());
        assertThat(p.path("pausedUntil").isMissingNode()).isFalse();
        assertThat(body(mvc.perform(get("/api/v1/notification-settings").with(user(me))).andReturn()).get("prefs").path("pausedUntil").isMissingNode()).isFalse();
        JsonNode off = body(mvc.perform(post("/api/v1/notification-settings/pause").with(user(me)).contentType(MediaType.APPLICATION_JSON).content("{\"duration\":\"OFF\"}")).andReturn());
        assertThat(off.path("pausedUntil").isMissingNode() || off.path("pausedUntil").isNull()).isTrue();
        mvc.perform(post("/api/v1/notification-settings/pause").with(user(me)).contentType(MediaType.APPLICATION_JSON).content("{\"duration\":\"FOREVER AND EVER\"}"))
                .andExpect(status().isBadRequest());

        mvc.perform(post("/api/v1/notification-settings/muted-actors").with(user(me)).contentType(MediaType.APPLICATION_JSON).content("{\"userId\":\"" + noisy.getId() + "\"}"))
                .andExpect(status().isNoContent());
        mvc.perform(post("/api/v1/notification-settings/muted-actors").with(user(me)).contentType(MediaType.APPLICATION_JSON).content("{\"userId\":\"" + noisy.getId() + "\"}"))
                .andExpect(status().isNoContent());                                           // idempotent
        JsonNode list = body(mvc.perform(get("/api/v1/notification-settings/muted-actors").with(user(me))).andReturn());
        assertThat(list).hasSize(1);
        assertThat(list.get(0).get("username").asText()).isEqualTo(noisy.getUsername());
        mvc.perform(post("/api/v1/notification-settings/muted-actors").with(user(me)).contentType(MediaType.APPLICATION_JSON).content("{\"userId\":\"" + me.getId() + "\"}"))
                .andExpect(status().isBadRequest());                                          // cannot mute yourself
        mvc.perform(delete("/api/v1/notification-settings/muted-actors/{id}", noisy.getId()).with(user(me))).andExpect(status().isNoContent());
        assertThat(body(mvc.perform(get("/api/v1/notification-settings/muted-actors").with(user(me))).andReturn())).isEmpty();
    }

    // ── push devices ───────────────────────────────────────────────────────

    @Test void deviceRegistrationIsIdempotentByTokenAndStoresTheLocale() throws Exception {
        User me = newUser("me");
        String token = "ExponentPushToken[" + UUID.randomUUID() + "]";
        String reg = "{\"provider\":\"expo\",\"token\":\"" + token + "\",\"platform\":\"android\",\"locale\":\"ckb\",\"appVersion\":\"1.0.0\"}";
        JsonNode a = body(mvc.perform(post("/api/v1/push-devices").with(user(me)).contentType(MediaType.APPLICATION_JSON).content(reg)).andExpect(status().isOk()).andReturn());
        assertThat(a.get("provider").asText()).isEqualTo("EXPO");
        assertThat(a.get("platform").asText()).isEqualTo("ANDROID");
        assertThat(a.get("locale").asText()).isEqualTo("ckb");
        JsonNode b = body(mvc.perform(post("/api/v1/push-devices").with(user(me)).contentType(MediaType.APPLICATION_JSON)
                .content(reg.replace("ckb", "ar-IQ").replace("1.0.0", "1.0.1"))).andReturn());
        assertThat(b.get("id").asText()).as("same token ⇒ same device").isEqualTo(a.get("id").asText());
        assertThat(b.get("locale").asText()).isEqualTo("ar");
        assertThat(b.get("appVersion").asText()).isEqualTo("1.0.1");
        assertThat(body(mvc.perform(get("/api/v1/push-devices").with(user(me))).andReturn())).hasSize(1);
        mvc.perform(delete("/api/v1/push-devices/{id}", a.get("id").asText()).with(user(me))).andExpect(status().isNoContent());
        assertThat(body(mvc.perform(get("/api/v1/push-devices").with(user(me))).andReturn())).isEmpty();
    }

    @Test void deviceRegistrationValidatesAndAnotherUserCannotDeleteMyDevice() throws Exception {
        User me = newUser("me"), other = newUser("other");
        mvc.perform(post("/api/v1/push-devices").with(user(me)).contentType(MediaType.APPLICATION_JSON).content("{\"provider\":\"carrier-pigeon\",\"token\":\"x\"}"))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/api/v1/push-devices").with(user(me)).contentType(MediaType.APPLICATION_JSON).content("{\"provider\":\"fcm\",\"token\":\"\"}"))
                .andExpect(status().isBadRequest());
        JsonNode a = body(mvc.perform(post("/api/v1/push-devices").with(user(me)).contentType(MediaType.APPLICATION_JSON)
                .content("{\"provider\":\"fcm\",\"token\":\"tok-" + UUID.randomUUID() + "\",\"platform\":\"ios\"}")).andReturn());
        mvc.perform(delete("/api/v1/push-devices/{id}", a.get("id").asText()).with(user(other))).andExpect(status().isNoContent());
        assertThat(body(mvc.perform(get("/api/v1/push-devices").with(user(me))).andReturn())).as("not deleted by a stranger").hasSize(1);
    }

    // ── share: options, link, resolve ──────────────────────────────────────

    @Test void profileAndTagOptionsAndLinks() throws Exception {
        User me = newUser("me"), friend = newUser("friend");
        JsonNode o = body(mvc.perform(get("/api/v1/share/options").param("type", "PROFILE").param("id", friend.getUsername()).with(user(me)))
                .andExpect(status().isOk()).andReturn());
        assertThat(o.get("shareable").asBoolean()).isTrue();
        assertThat(o.get("allowed").get("sendInApp").asBoolean()).isTrue();
        assertThat(o.get("allowed").get("copyLink").asBoolean()).isTrue();
        assertThat(o.get("allowed").get("addToStory").asBoolean()).isFalse();
        assertThat(o.get("maxRecipients").asInt()).isEqualTo(10);

        JsonNode link = body(mvc.perform(post("/api/v1/share/link").with(user(me)).contentType(MediaType.APPLICATION_JSON)
                .content("{\"contentType\":\"PROFILE\",\"contentId\":\"" + friend.getUsername() + "\"}")).andExpect(status().isOk()).andReturn());
        assertThat(link.get("url").asText()).isEqualTo("https://nibras.example/u/" + friend.getUsername());
        JsonNode tag = body(mvc.perform(post("/api/v1/share/link").with(user(me)).contentType(MediaType.APPLICATION_JSON)
                .content("{\"contentType\":\"TAG\",\"contentId\":\"fiqh\"}")).andReturn());
        assertThat(tag.get("url").asText()).endsWith("/tags/fiqh");

        JsonNode missing = body(mvc.perform(get("/api/v1/share/options").param("type", "POST").param("id", UUID.randomUUID().toString()).with(user(me))).andReturn());
        assertThat(missing.get("shareable").asBoolean()).isFalse();
        assertThat(missing.get("unavailableReason").asText()).isEqualTo("NOT_FOUND");
        assertThat(missing.get("allowed").get("sendInApp").asBoolean()).isFalse();
        mvc.perform(get("/api/v1/share/options").param("type", "NOPE").param("id", "x").with(user(me))).andExpect(status().isBadRequest());
        mvc.perform(post("/api/v1/share/link").with(user(me)).contentType(MediaType.APPLICATION_JSON)
                .content("{\"contentType\":\"POST\",\"contentId\":\"" + UUID.randomUUID() + "\"}")).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("SHARE_CONTENT_NOT_FOUND"));
    }

    @Test void shortLinksAreStableOneActivePerItemAndRevocable() {
        UUID creator = UUID.randomUUID(), content = UUID.randomUUID();
        var first = links.getOrCreate(ShareContentType.POST, content, creator);
        var second = links.getOrCreate(ShareContentType.POST, content, UUID.randomUUID());
        assertThat(first.created()).isTrue();
        assertThat(second.created()).isFalse();
        assertThat(second.link().token()).isEqualTo(first.link().token());
        assertThat(first.link().token()).hasSize(10).matches("[0-9A-Za-z]+");
        assertThat(links.urlOf(first.link())).isEqualTo("https://nibras.example/p/" + first.link().token());
        assertThat(links.getOrCreate(ShareContentType.REEL, content, creator).link().token()).as("another type, another link").isNotEqualTo(first.link().token());

        assertThat(links.findByToken(first.link().token()).orElseThrow().revoked()).isFalse();
        assertThat(links.revokeFor(ShareContentType.POST, content)).isEqualTo(1);
        assertThat(links.findByToken(first.link().token()).orElseThrow().revoked()).isTrue();
        assertThat(links.findActive(ShareContentType.POST, content)).isEmpty();
        var renewed = links.getOrCreate(ShareContentType.POST, content, creator);
        assertThat(renewed.created()).isTrue();
        assertThat(renewed.link().token()).as("a revoked token is never reused").isNotEqualTo(first.link().token());
        assertThat(links.findByToken("short")).isEmpty();
    }

    @Test void resolveAnswersNotFoundAndRevokedAndAvailableForAProfile_andIsLocalized() throws Exception {
        mvc.perform(get("/api/v1/links/zzzzzzzzzz")).andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("LINK_NOT_FOUND"));
        mvc.perform(get("/api/v1/links/zzzzzzzzzz").header("X-App-Language", "ar")).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.message").value("هذا المحتوى غير متاح."));
        UUID content = UUID.randomUUID();
        var l = links.getOrCreate(ShareContentType.POST, content, UUID.randomUUID()).link();
        mvc.perform(get("/api/v1/links/" + l.token())).andExpect(status().isNotFound());          // the post does not exist ⇒ not available
        links.revokeFor(ShareContentType.POST, content);
        mvc.perform(get("/api/v1/links/" + l.token())).andExpect(status().isGone()).andExpect(jsonPath("$.code").value("LINK_REVOKED"));
    }

    // ── share: send ────────────────────────────────────────────────────────

    private String send(String key, String... recipientIds) {
        StringBuilder r = new StringBuilder();
        for (String id : recipientIds) r.append(r.length() == 0 ? "" : ",").append("{\"type\":\"USER\",\"id\":\"").append(id).append("\"}");
        return key == null ? "{\"contentType\":\"PROFILE\",\"contentId\":\"%s\",\"recipients\":[%s]}"
                : "{\"contentType\":\"PROFILE\",\"contentId\":\"%s\",\"recipients\":[" + r + "],\"message\":\"Look\",\"idempotencyKey\":\"" + key + "\"}";
    }

    @Test void sendValidatesBeforeDoingAnything() throws Exception {
        User me = newUser("me"), item = newUser("item");
        String content = item.getUsername();
        mvc.perform(post("/api/v1/share/send").with(user(me)).contentType(MediaType.APPLICATION_JSON)
                .content(send("k-" + UUID.randomUUID()).formatted(content, ""))).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("SHARE_NO_RECIPIENTS"));
        mvc.perform(post("/api/v1/share/send").with(user(me)).contentType(MediaType.APPLICATION_JSON)
                .content("{\"contentType\":\"PROFILE\",\"contentId\":\"" + content + "\",\"recipients\":[{\"type\":\"USER\",\"id\":\"" + UUID.randomUUID() + "\"}]}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("SHARE_IDEMPOTENCY_KEY_REQUIRED"));
        String[] eleven = new String[11];
        for (int i = 0; i < 11; i++) eleven[i] = UUID.randomUUID().toString();
        mvc.perform(post("/api/v1/share/send").with(user(me)).contentType(MediaType.APPLICATION_JSON).content(send("k-" + UUID.randomUUID(), eleven).formatted(content, "")))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("SHARE_TOO_MANY_RECIPIENTS"));
        mvc.perform(post("/api/v1/share/send").with(user(me)).contentType(MediaType.APPLICATION_JSON)
                .content("{\"contentType\":\"POST\",\"contentId\":\"" + UUID.randomUUID() + "\",\"recipients\":[{\"type\":\"USER\",\"id\":\"" + UUID.randomUUID() + "\"}],\"idempotencyKey\":\"k-" + UUID.randomUUID() + "\"}"))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("SHARE_CONTENT_NOT_FOUND"));
        verifyNoInteractions(messages);
    }

    @Test void sendReportsPerRecipientIsIdempotentAndDedupesTheCount() throws Exception {
        User me = newUser("me"), item = newUser("item"), a = newUser("a"), b = newUser("b"), c = newUser("c");
        ConversationResponse conv = mock(ConversationResponse.class);
        when(conv.id()).thenReturn(UUID.randomUUID());
        when(conversations.createDirect(any(), any())).thenReturn(conv);
        MessageResponse sent = mock(MessageResponse.class);
        when(sent.messageId()).thenReturn(4242L);
        when(messages.send(any(), any(), any())).thenReturn(sent);
        when(permissions.authorizeDirectSend(any(), eq(a.getId()))).thenReturn(SendDecision.ALLOW);
        when(permissions.authorizeDirectSend(any(), eq(b.getId()))).thenReturn(SendDecision.ROUTE_TO_REQUEST);
        when(permissions.authorizeDirectSend(any(), eq(c.getId()))).thenReturn(SendDecision.DENY);

        String key = "k-" + UUID.randomUUID();
        String payload = send(key, a.getId().toString(), b.getId().toString(), c.getId().toString(), a.getId().toString(), me.getId().toString())
                .formatted(item.getUsername(), "");
        JsonNode r = body(mvc.perform(post("/api/v1/share/send").with(user(me)).contentType(MediaType.APPLICATION_JSON).content(payload)).andExpect(status().isOk()).andReturn());
        assertThat(r.get("replayed").asBoolean()).isFalse();
        assertThat(r.get("total").asInt()).as("the duplicate recipient is collapsed").isEqualTo(4);
        assertThat(r.get("sent").asInt()).isEqualTo(2);
        Map<String, String> status = new java.util.HashMap<>();
        r.get("results").forEach(x -> status.put(x.get("id").asText(), x.get("status").asText()));
        assertThat(status.get(a.getId().toString())).isEqualTo("SENT");
        assertThat(status.get(b.getId().toString())).as("a stranger's share arrives as a message request").isEqualTo("REQUEST");
        assertThat(status.get(c.getId().toString())).isEqualTo("NOT_ALLOWED");
        assertThat(status.get(me.getId().toString())).as("never to yourself").isEqualTo("NOT_ALLOWED");
        verify(messages, times(2)).send(any(), eq(me.getId()), any());
        verify(notifications, times(2)).deliverAsync(any(CassandraNotificationService.DeliverRequest.class));   // one share.received each

        // the same key again: stored result, nothing is sent twice
        JsonNode again = body(mvc.perform(post("/api/v1/share/send").with(user(me)).contentType(MediaType.APPLICATION_JSON).content(payload)).andExpect(status().isOk()).andReturn());
        assertThat(again.get("replayed").asBoolean()).isTrue();
        assertThat(again.get("sent").asInt()).isEqualTo(2);
        assertThat(again.get("shareId").asText()).isEqualTo(r.get("shareId").asText());
        verify(messages, times(2)).send(any(), any(), any());

        // a NEW key to the same people inside the window is sent, but not counted again
        mvc.perform(post("/api/v1/share/send").with(user(me)).contentType(MediaType.APPLICATION_JSON)
                .content(send("k-" + UUID.randomUUID(), a.getId().toString()).formatted(item.getUsername(), ""))).andExpect(status().isOk());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM share_deliveries WHERE sender_id = :s AND counted", Map.of("s", me.getId()), Integer.class)).as("a and b, first time").isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM share_deliveries WHERE sender_id = :s AND NOT counted", Map.of("s", me.getId()), Integer.class)).as("a again inside the window").isEqualTo(1);
    }

    @Test void aBlockedRecipientIsExcludedSilently() throws Exception {
        User me = newUser("me"), item = newUser("item"), ok = newUser("ok"), blocked = newUser("blocked");
        jdbc.update("INSERT INTO user_blocks (blocker_id, blocked_id, blocked_at, created_at, updated_at) VALUES (:b,:x,now(),now(),now())",
                Map.of("b", blocked.getId(), "x", me.getId()));                          // they blocked me
        ConversationResponse conv = mock(ConversationResponse.class);
        when(conv.id()).thenReturn(UUID.randomUUID());
        when(conversations.createDirect(any(), any())).thenReturn(conv);
        MessageResponse sent = mock(MessageResponse.class);
        when(messages.send(any(), any(), any())).thenReturn(sent);
        when(permissions.authorizeDirectSend(any(), any())).thenReturn(SendDecision.ALLOW);
        JsonNode r = body(mvc.perform(post("/api/v1/share/send").with(user(me)).contentType(MediaType.APPLICATION_JSON)
                .content(send("k-" + UUID.randomUUID(), ok.getId().toString(), blocked.getId().toString()).formatted(item.getUsername(), ""))).andReturn());
        assertThat(r.get("sent").asInt()).isEqualTo(1);
        assertThat(r.get("total").asInt()).isEqualTo(2);
        Map<String, String> status = new java.util.HashMap<>();
        r.get("results").forEach(x -> status.put(x.get("id").asText(), x.get("status").asText()));
        assertThat(status.get(blocked.getId().toString())).isEqualTo("BLOCKED");
        verify(messages, times(1)).send(any(), any(), any());
    }

    @Test void suggestionsExcludeBlockedPeopleAndCarryTheKind() throws Exception {
        User me = newUser("me"), item = newUser("item", "Zed", "Needle"), blocked = newUser("blocked", "Zed", "Hidden");
        jdbc.update("INSERT INTO user_blocks (blocker_id, blocked_id, blocked_at, created_at, updated_at) VALUES (:b,:x,now(),now(),now())",
                Map.of("b", me.getId(), "x", blocked.getId()));
        when(permissions.authorizeDirectSend(any(), any())).thenReturn(SendDecision.ALLOW);
        JsonNode s = body(mvc.perform(get("/api/v1/share/suggestions").param("type", "PROFILE").param("id", item.getUsername()).param("q", "Zed").with(user(me)))
                .andExpect(status().isOk()).andReturn());
        assertThat(s.get("people").toString()).contains(item.getUsername()).doesNotContain(blocked.getUsername());
        assertThat(s.get("people").get(0).get("kind").asText()).isEqualTo("SEARCH");
        assertThat(s.get("groups").isArray()).isTrue();
    }

    @Test void eventsAreAcceptedAndNeverChangeCounts() throws Exception {
        User me = newUser("me");
        mvc.perform(post("/api/v1/share/events").with(user(me)).contentType(MediaType.APPLICATION_JSON)
                .content("{\"event\":\"share_link_copied\",\"contentType\":\"POST\",\"contentId\":\"x\",\"channel\":\"LINK_COPY\",\"source\":\"app\"}")).andExpect(status().isNoContent());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM share_events WHERE user_id = :u", Map.of("u", me.getId()), Integer.class)).isEqualTo(1);
        verifyNoInteractions(postShares);
    }

    // ── public web side ────────────────────────────────────────────────────

    @Test void verificationFilesLandingPagesAndPreviewAreServedPublicly() throws Exception {
        mvc.perform(get("/.well-known/apple-app-site-association")).andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON)).andExpect(jsonPath("$.applinks.details[0].appIDs[0]").value("TEAMID0000.com.ika.mobile"));
        mvc.perform(get("/.well-known/assetlinks.json")).andExpect(status().isOk())
                .andExpect(jsonPath("$[0].target.package_name").value("com.ika.mobile"));
        MvcResult nf = mvc.perform(get("/p/zzzzzzzzzz")).andExpect(status().isNotFound()).andReturn();
        assertThat(nf.getResponse().getContentAsString()).contains("noindex").doesNotContain("og:title");
        MvcResult png = mvc.perform(get("/share-preview/brand.png")).andExpect(status().isOk()).andExpect(content().contentTypeCompatibleWith(MediaType.IMAGE_PNG)).andReturn();
        var img = ImageIO.read(new ByteArrayInputStream(png.getResponse().getContentAsByteArray()));
        assertThat(img.getWidth()).isEqualTo(1200);
        assertThat(img.getHeight()).isEqualTo(630);
        assertThat(mvc.perform(get("/share-preview/zzzzzzzzzz.png")).andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray())
                .as("an unknown token gets the brand card, never an error image").isEqualTo(png.getResponse().getContentAsByteArray());
    }

    @Test void aPublicProfilePageHasOpenGraphAndEscapesUserText() throws Exception {
        User evil = newUser("evil", "<script>alert(1)</script>", "O'Brien & \"Co\"");
        String html = mvc.perform(get("/u/{u}", evil.getUsername())).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(html).contains("property=\"og:type\" content=\"profile\"").contains("share-preview/u/" + evil.getUsername() + ".png")
                .contains("ikamobileapp://users/" + evil.getId()).doesNotContain("<script>alert").contains("&lt;script&gt;");
        mvc.perform(get("/u/nobody-" + UUID.randomUUID().toString().substring(0, 8))).andExpect(status().isNotFound());
        assertThat(mvc.perform(get("/share-preview/u/{u}.png", evil.getUsername())).andExpect(status().isOk()).andReturn().getResponse().getContentType()).contains("image/png");
    }
}
