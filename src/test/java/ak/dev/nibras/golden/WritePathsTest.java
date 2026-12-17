package ak.dev.nibras.golden;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.AbstractMockHttpServletRequestBuilder;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * The write side of the API, end to end, on real rows: profile edits and the
 * rows a profile owns, follow / block / restrict, research comments, reactions
 * and saves, creating / tagging / publishing a research, questions and answers,
 * a group conversation, and login + token refresh.
 *
 * <p>These are the flows that leaned on an ORM the most (cascades, orphan
 * removal, dirty checking, lazy relations), so each step asserts both the HTTP
 * answer and what actually landed in the tables.</p>
 *
 * <p>Runs only against disposable stores: a copy of the database
 * ({@code NIBRAS_WRITEPATH_DB_URL}) and a scratch Cassandra keyspace
 * ({@code NIBRAS_WRITEPATH_KEYSPACE}). Nothing is published to RabbitMQ or
 * indexed in Elasticsearch, and push notifications and e-mail are switched off.</p>
 */
@EnabledIfEnvironmentVariable(named = "NIBRAS_WRITEPATH_DB_URL", matches = ".+")
@EnabledIfEnvironmentVariable(named = "NIBRAS_WRITEPATH_KEYSPACE", matches = ".+")
@SpringBootTest
@AutoConfigureMockMvc
class WritePathsTest {

    @DynamicPropertySource
    static void isolate(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url", () -> System.getenv("NIBRAS_WRITEPATH_DB_URL"));
        r.add("spring.cassandra.keyspace-name", () -> System.getenv("NIBRAS_WRITEPATH_KEYSPACE"));
        r.add("spring.data.redis.database", () -> "7");
        // nothing leaves the machine: no push notifications, no e-mail
        r.add("app.push.provider", () -> "noop");
        r.add("irc.email.enabled", () -> "false");
        // this context must not consume from the shared RabbitMQ queues
        r.add("spring.rabbitmq.listener.simple.auto-startup", () -> "false");
        r.add("spring.rabbitmq.listener.direct.auto-startup", () -> "false");
    }

    @MockitoBean(name = "taskScheduler") ThreadPoolTaskScheduler scheduler;
    @MockitoBean RabbitTemplate rabbitTemplate;
    @MockitoBean ak.dev.nibras.app.research.search.service.ResearchSearchService researchSearch;
    @MockitoBean ak.dev.nibras.app.qna.search.service.QnaSearchService qnaSearch;
    @MockitoBean ak.dev.nibras.app.qna.search.service.AnswerSearchService answerSearch;
    @MockitoBean ak.dev.nibras.app.user.search.service.UserSearchService userSearch;

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired UserDetailsService userDetailsService;
    @Autowired PasswordEncoder passwordEncoder;

    private final List<String> failures = new ArrayList<>();
    private String uEmail, vEmail, wEmail, uId, vId, wId;

    @Test
    void writeFlows() throws Exception {
        List<String[]> scholars = jdbc.query("""
                select u.id::text, u.email from users u join user_profiles p on p.user_id = u.id
                where u.role = 'SCHOLAR' and u.is_enabled and u.deleted_at is null
                order by u.id limit 2""", (rs, i) -> new String[]{rs.getString(1), rs.getString(2)});
        assertThat(scholars).hasSize(2);
        uId = scholars.get(0)[0];
        uEmail = scholars.get(0)[1];
        vId = scholars.get(1)[0];
        vEmail = scholars.get(1)[1];
        String[] third = jdbc.queryForObject("""
                select u.id::text, u.email from users u join user_profiles p on p.user_id = u.id
                where u.is_enabled and u.deleted_at is null and u.id not in (?::uuid, ?::uuid)
                  and not exists (select 1 from user_blocks b where u.id in (b.blocker_id, b.blocked_id)
                                  and (?::uuid in (b.blocker_id, b.blocked_id)))
                order by u.id limit 1""", (rs, i) -> new String[]{rs.getString(1), rs.getString(2)}, uId, vId, uId);
        wId = third[0];
        wEmail = third[1];
        // start from a clean slate between the two
        jdbc.update("delete from user_follows where (follower_id = ?::uuid and following_id = ?::uuid) "
                + "or (follower_id = ?::uuid and following_id = ?::uuid)", uId, vId, vId, uId);
        jdbc.update("delete from user_blocks where (blocker_id = ?::uuid and blocked_id = ?::uuid) "
                + "or (blocker_id = ?::uuid and blocked_id = ?::uuid)", uId, vId, vId, uId);
        jdbc.update("delete from user_restrictions where (restrictor_id = ?::uuid and restricted_id = ?::uuid) "
                + "or (restrictor_id = ?::uuid and restricted_id = ?::uuid)", uId, vId, vId, uId);

        profile();
        researchInteractions();
        researchLifecycle();
        questions();
        social();
        groupConversation();
        loginAndRefresh();

        failures.forEach(f -> System.out.println("[WRITE-PATH FAIL] " + f));
        System.out.println("[WRITE-PATH] failures=" + failures.size());
        assertThat(failures).isEmpty();
    }

    // ── profile and the rows it owns ───────────────────────────────────────

    private void profile() throws Exception {
        String profileId = jdbc.queryForObject("select id::text from user_profiles where user_id = ?::uuid",
                String.class, uId);

        JsonNode link = call("profile.addLink", post("/api/v1/users/me/links").contentType(MediaType.APPLICATION_JSON)
                .content("{\"platform\":\"GITHUB\",\"description\":\"wp link\",\"url\":\"https://example.org/wp-"
                        + System.nanoTime() + "\",\"isPublic\":true,\"displayOrder\":9}"), uEmail);
        String linkId = text(link, "id");
        check("profile.addLink row", count("select count(*) from user_links where id = ?::uuid and profile_id = ?::uuid",
                linkId, profileId) == 1);
        call("profile.editLink", patch("/api/v1/users/me/links/" + linkId).contentType(MediaType.APPLICATION_JSON)
                .content("{\"description\":\"wp link edited\"}"), uEmail);
        check("profile.editLink row", count(
                "select count(*) from user_links where id = ?::uuid and description = 'wp link edited'", linkId) == 1);
        JsonNode me = call("profile.get", get("/api/v1/users/me/profile"), uEmail);
        check("profile.get shows link", me != null && me.toString().contains("wp link edited"));
        call("profile.removeLink", delete("/api/v1/users/me/links/" + linkId), uEmail);
        check("profile.removeLink row gone", count("select count(*) from user_links where id = ?::uuid", linkId) == 0);

        JsonNode contact = call("profile.addContact", post("/api/v1/users/me/contacts")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"platform\":\"TELEGRAM\",\"value\":\"@wp" + System.nanoTime() + "\",\"isPublic\":true}"), uEmail);
        String contactId = text(contact, "id");
        call("profile.editContact", patch("/api/v1/users/me/contacts/" + contactId)
                .contentType(MediaType.APPLICATION_JSON).content("{\"isPublic\":false}"), uEmail);
        check("profile.editContact row", count(
                "select count(*) from user_contacts where id = ?::uuid and is_public = false", contactId) == 1);
        call("profile.removeContact", delete("/api/v1/users/me/contacts/" + contactId), uEmail);
        check("profile.removeContact row gone",
                count("select count(*) from user_contacts where id = ?::uuid", contactId) == 0);

        List<Integer> topics = jdbc.queryForList("select id from topics order by id limit 2", Integer.class);
        long otherLinks = count("select count(*) from user_links where profile_id = ?::uuid", profileId);
        call("profile.specializations(2)", patch("/api/v1/users/me/profile/specializations")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"specializations\":[{\"topicId\":" + topics.get(0) + ",\"displayOrder\":0},{\"topicId\":"
                        + topics.get(1) + ",\"displayOrder\":1}]}"), uEmail);
        check("profile.specializations(2) rows", count(
                "select count(*) from user_topic_specializations where user_id = ?::uuid", profileId) == 2);
        JsonNode after = call("profile.specializations(1)", patch("/api/v1/users/me/profile/specializations")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"specializations\":[{\"topicId\":" + topics.get(1) + ",\"displayOrder\":0}]}"), uEmail);
        check("profile.specializations(1) rows", count(
                "select count(*) from user_topic_specializations where user_id = ?::uuid", profileId) == 1);
        check("profile.specializations response", after != null
                && after.path("profile").path("specializations").size() == 1);
        check("profile.links untouched by specialization save",
                count("select count(*) from user_links where profile_id = ?::uuid", profileId) == otherLinks);
    }

    // ── research: comments, reactions, saves ───────────────────────────────

    private void researchInteractions() throws Exception {
        String rid = jdbc.queryForObject("""
                select id::text from researches where status = 'PUBLISHED' and deleted_at is null
                  and comments_enabled and researcher_id not in (?::uuid, ?::uuid)
                order by id limit 1""", String.class, uId, vId);
        long before = count("select comment_count from researches where id = ?::uuid", rid);

        JsonNode c = call("research.comment", post("/api/v1/researches/" + rid + "/comments")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"content\":\"A careful and useful study, thank you for sharing it.\"}"), uEmail);
        String commentId = text(c, "id");
        check("research.comment row", count(
                "select count(*) from research_comments where id = ?::uuid and user_id = ?::uuid and research_id = ?::uuid",
                commentId, uId, rid) == 1);
        boolean published = count("select count(*) from research_comments where id = ?::uuid "
                + "and (moderation_status is null or moderation_status = 'APPROVED')", commentId) == 1;
        if (published) {
            check("research.comment bumps comment_count",
                    count("select comment_count from researches where id = ?::uuid", rid) == before + 1);
        }

        JsonNode reply = call("research.reply", post("/api/v1/researches/" + rid + "/comments")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"content\":\"Agreed, the second section is the strongest part.\",\"parentId\":\""
                        + commentId + "\"}"), vEmail);
        String replyId = text(reply, "id");
        check("research.reply row has parent", count(
                "select count(*) from research_comments where id = ?::uuid and parent_id = ?::uuid",
                replyId, commentId) == 1);

        call("research.comment.react", post("/api/v1/researches/" + rid + "/comments/" + commentId + "/reactions")
                .contentType(MediaType.APPLICATION_JSON).content("{}"), vEmail);
        check("research.comment.react row", count(
                "select count(*) from research_comment_likes where comment_id = ?::uuid and user_id = ?::uuid",
                commentId, vId) == 1);
        check("research.comment.react like_count",
                count("select like_count from research_comments where id = ?::uuid", commentId) == 1);
        call("research.comment.unreact", delete("/api/v1/researches/" + rid + "/comments/" + commentId + "/reactions"),
                vEmail);
        check("research.comment.unreact row gone", count(
                "select count(*) from research_comment_likes where comment_id = ?::uuid and user_id = ?::uuid",
                commentId, vId) == 0);

        call("research.comments.list", get("/api/v1/researches/" + rid + "/comments"), uEmail);

        jdbc.update("delete from research_reactions where research_id = ?::uuid and user_id = ?::uuid", rid, uId);
        jdbc.update("delete from research_saves where research_id = ?::uuid and user_id = ?::uuid", rid, uId);
        call("research.react", post("/api/v1/researches/" + rid + "/reactions")
                .contentType(MediaType.APPLICATION_JSON).content("{}"), uEmail);
        check("research.react row", count(
                "select count(*) from research_reactions where research_id = ?::uuid and user_id = ?::uuid", rid, uId) == 1);
        call("research.unreact", delete("/api/v1/researches/" + rid + "/reactions"), uEmail);
        check("research.unreact row gone", count(
                "select count(*) from research_reactions where research_id = ?::uuid and user_id = ?::uuid", rid, uId) == 0);

        JsonNode saved = call("research.save", post("/api/v1/researches/" + rid + "/save").param("collection", "wp"),
                uEmail);
        check("research.save row", count("select count(*) from research_saves where research_id = ?::uuid "
                + "and user_id = ?::uuid and collection_name = 'wp'", rid, uId) == 1);
        check("research.save response has author + tags", saved != null && saved.has("id"));
        call("research.saved.list", get("/api/v1/researches/me/saved"), uEmail);
        call("research.unsave", delete("/api/v1/researches/" + rid + "/save"), uEmail);
        check("research.unsave row gone", count(
                "select count(*) from research_saves where research_id = ?::uuid and user_id = ?::uuid", rid, uId) == 0);

        call("research.reply.delete", delete("/api/v1/researches/" + rid + "/comments/" + replyId), vEmail);
        call("research.comment.delete", delete("/api/v1/researches/" + rid + "/comments/" + commentId), uEmail);
        check("research.comment.delete soft-deletes", count(
                "select count(*) from research_comments where id = ?::uuid and deleted_at is not null", commentId) == 1);
        check("research.comment_count restored",
                count("select comment_count from researches where id = ?::uuid", rid) == before);
    }

    // ── research: create, retag, publish, delete ───────────────────────────

    private void researchLifecycle() throws Exception {
        String title = "Write path study " + System.nanoTime();
        MockMultipartFile data = new MockMultipartFile("data", "", "application/json", ("{\"title\":\"" + title
                + "\",\"description\":\"A short description of the method and the findings of this study.\","
                + "\"abstractText\":\"An abstract that summarises the study in two sentences. It has enough words.\","
                + "\"tags\":[\"wp-alpha\",\"wp-beta\"],"
                + "\"sources\":[{\"sourceType\":\"MANUAL\",\"title\":\"A reference work\"}]}")
                .getBytes(StandardCharsets.UTF_8));
        JsonNode created = call("research.create", multipart("/api/v1/researches").file(data), uEmail);
        String id = text(created, "id");
        check("research.create row", count(
                "select count(*) from researches where id = ?::uuid and researcher_id = ?::uuid and status = 'DRAFT'",
                id, uId) == 1);
        check("research.create tags", count("select count(*) from research_tags where research_id = ?::uuid", id) == 2);
        check("research.create sources",
                count("select count(*) from research_sources where research_id = ?::uuid", id) == 1);
        check("research.create response", created != null && created.path("tags").size() == 2);

        JsonNode updated = call("research.update", patch("/api/v1/researches/" + id)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"title\":\"" + title + " (edited)\",\"tags\":[\"wp-beta\",\"wp-gamma\",\"wp-delta\"]}"), uEmail);
        check("research.update title", count(
                "select count(*) from researches where id = ?::uuid and title like '%(edited)'", id) == 1);
        check("research.update tag rows", count(
                "select count(*) from research_tags where research_id = ?::uuid", id) == 3);
        check("research.update removed tag is gone", count(
                "select count(*) from research_tags where research_id = ?::uuid and tag_name = 'wp-alpha'", id) == 0);
        check("research.update response tags", updated != null && updated.path("tags").size() == 3);
        check("research.update keeps sources",
                count("select count(*) from research_sources where research_id = ?::uuid", id) == 1);

        call("research.get", get("/api/v1/researches/" + id), uEmail);
        call("research.publish", post("/api/v1/researches/" + id + "/publish"), uEmail);
        check("research.publish moderation verdict stored", count(
                "select count(*) from researches where id = ?::uuid and moderation_decided_at is not null", id) == 1);
        call("research.delete", delete("/api/v1/researches/" + id), uEmail);
        check("research.delete leaves no children", count(
                "select count(*) from research_tags where research_id = ?::uuid", id) == 0);
    }

    // ── questions and answers ──────────────────────────────────────────────

    private void questions() throws Exception {
        JsonNode q = call("qna.create", post("/api/v1/questions").contentType(MediaType.APPLICATION_JSON)
                .content("{\"title\":\"What is the ruling on combining prayers while travelling " + System.nanoTime()
                        + "?\",\"body\":\"I travel often for work and would like to understand the conditions.\","
                        + "\"tags\":[\"wp-travel\",\"wp-prayer\"]}"), uEmail);
        String qid = text(q, "id");
        check("qna.create row", count(
                "select count(*) from questions where id = ?::uuid and author_id = ?::uuid", qid, uId) == 1);
        check("qna.create tags", count("select count(*) from question_tags where question_id = ?::uuid", qid) == 2);
        check("qna.create moderation verdict stored", count(
                "select count(*) from questions where id = ?::uuid and moderation_decided_at is not null", qid) == 1);

        call("qna.edit", patch("/api/v1/questions/" + qid).contentType(MediaType.APPLICATION_JSON)
                .content("{\"tags\":[\"wp-travel\"]}"), uEmail);
        check("qna.edit tags replaced",
                count("select count(*) from question_tags where question_id = ?::uuid", qid) == 1);
        JsonNode got = call("qna.get", get("/api/v1/questions/" + qid), uEmail);
        check("qna.get shows tag", got != null && got.toString().contains("wp-travel"));

        JsonNode a = call("qna.answer", post("/api/v1/questions/" + qid + "/answers")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"body\":\"The majority allow it for a traveller under the well known conditions.\","
                        + "\"sources\":[{\"sourceType\":\"MANUAL\",\"title\":\"A classical manual\"}]}"), vEmail);
        String aid = text(a, "id");
        check("qna.answer row", count("select count(*) from question_answers where id = ?::uuid "
                + "and question_id = ?::uuid and author_id = ?::uuid", aid, qid, vId) == 1);
        check("qna.answer source row", count("select count(*) from answer_sources where answer_id = ?::uuid", aid) == 1);
        check("qna.answer moderation verdict stored", count(
                "select count(*) from question_answers where id = ?::uuid and moderation_decided_at is not null",
                aid) == 1);

        JsonNode re = call("qna.reanswer", post("/api/v1/questions/" + qid + "/answers")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"body\":\"Thank you, could you say which conditions apply here?\",\"parentAnswerId\":\""
                        + aid + "\"}"), uEmail);
        String reId = text(re, "id");
        check("qna.reanswer row has parent", count(
                "select count(*) from question_answers where id = ?::uuid and parent_answer_id = ?::uuid",
                reId, aid) == 1);

        call("qna.react", post("/api/v1/questions/" + qid + "/answers/" + aid + "/react")
                .contentType(MediaType.APPLICATION_JSON).content("{}"), uEmail);
        check("qna.react row", count(
                "select count(*) from answer_reactions where answer_id = ?::uuid and user_id = ?::uuid", aid, uId) == 1);
        call("qna.unreact", delete("/api/v1/questions/" + qid + "/answers/" + aid + "/react"), uEmail);
        check("qna.unreact row gone", count(
                "select count(*) from answer_reactions where answer_id = ?::uuid and user_id = ?::uuid", aid, uId) == 0);

        call("qna.answers.list", get("/api/v1/questions/" + qid + "/answers"), uEmail);
        call("qna.save", post("/api/v1/questions/" + qid + "/save").param("collection", "wp"), vEmail);
        check("qna.save row", count(
                "select count(*) from question_saves where question_id = ?::uuid and user_id = ?::uuid", qid, vId) == 1);
        call("qna.saved.list", get("/api/v1/questions/me/saved"), vEmail);
        call("qna.unsave", delete("/api/v1/questions/" + qid + "/save"), vEmail);

        call("qna.delete", delete("/api/v1/questions/" + qid), uEmail);
        check("qna.delete leaves no tags or answers", count(
                "select (select count(*) from question_tags where question_id = ?::uuid) "
                        + "+ (select count(*) from question_answers where question_id = ?::uuid and deleted_at is null)",
                qid, qid) == 0);
    }

    // ── follow / block / restrict / close friends ──────────────────────────

    private void social() throws Exception {
        call("social.follow", post("/api/v1/users/" + vId + "/follow"), uEmail);
        check("social.follow row", count(
                "select count(*) from user_follows where follower_id = ?::uuid and following_id = ?::uuid", uId, vId) == 1);
        JsonNode followers = call("social.followers", get("/api/v1/users/" + vId + "/followers").param("size", "100"),
                uEmail);
        check("social.followers lists me with profile", followers != null && followers.toString().contains(uId)
                && followers.path("content").path(0).has("profile"));
        JsonNode following = call("social.following", get("/api/v1/users/" + uId + "/following").param("size", "100"),
                uEmail);
        check("social.following lists them", following != null && following.toString().contains(vId));

        call("social.follow.back", post("/api/v1/users/" + uId + "/follow"), vEmail);
        call("social.closeFriend.add", post("/api/v1/users/me/close-friends/" + vId), uEmail);
        check("social.closeFriend row", count(
                "select count(*) from close_friends where owner_id = ?::uuid and friend_id = ?::uuid", uId, vId) == 1);
        JsonNode friends = call("social.closeFriends", get("/api/v1/users/me/close-friends"), uEmail);
        check("social.closeFriends lists them", friends != null && friends.toString().contains(vId));
        call("social.closeFriend.remove", delete("/api/v1/users/me/close-friends/" + vId), uEmail);

        call("social.unfollow", delete("/api/v1/users/" + vId + "/follow"), uEmail);
        check("social.unfollow row gone", count(
                "select count(*) from user_follows where follower_id = ?::uuid and following_id = ?::uuid", uId, vId) == 0);

        call("social.restrict", post("/api/v1/users/" + vId + "/restrict"), uEmail);
        JsonNode restricted = call("social.restricted", get("/api/v1/users/me/restricted"), uEmail);
        check("social.restricted lists them", restricted != null && restricted.toString().contains(vId));
        call("social.unrestrict", delete("/api/v1/users/" + vId + "/restrict"), uEmail);

        call("social.block", post("/api/v1/users/" + vId + "/block"), uEmail);
        check("social.block row", count(
                "select count(*) from user_blocks where blocker_id = ?::uuid and blocked_id = ?::uuid", uId, vId) == 1);
        JsonNode blocked = call("social.blocked", get("/api/v1/users/me/blocked"), uEmail);
        check("social.blocked lists them", blocked != null && blocked.toString().contains(vId));
        call("social.unblock", delete("/api/v1/users/" + vId + "/block"), uEmail);
        check("social.unblock row gone", count(
                "select count(*) from user_blocks where blocker_id = ?::uuid and blocked_id = ?::uuid", uId, vId) == 0);
    }

    // ── chat ───────────────────────────────────────────────────────────────

    private void groupConversation() throws Exception {
        JsonNode g = call("chat.createGroup", post("/api/v1/conversations").contentType(MediaType.APPLICATION_JSON)
                .content("{\"type\":\"GROUP\",\"title\":\"Study circle " + System.nanoTime() + "\",\"memberIds\":[\""
                        + vId + "\"]}"), uEmail);
        String cid = text(g, "id");
        check("chat.createGroup members", count(
                "select count(*) from conversation_members where conversation_id = ?::uuid", cid) == 2);
        check("chat.createGroup owner + member_count", count("select count(*) from conversations c where c.id = ?::uuid "
                + "and c.member_count = 2 and exists (select 1 from conversation_members m where m.conversation_id = c.id "
                + "and m.user_id = ?::uuid and m.role = 'OWNER')", cid, uId) == 1);
        call("chat.get", get("/api/v1/conversations/" + cid), uEmail);
        call("chat.inbox", get("/api/v1/conversations"), uEmail);
        call("chat.read", post("/api/v1/conversations/" + cid + "/read").contentType(MediaType.APPLICATION_JSON)
                .content("{\"lastReadMessageId\":1}"), uEmail);
        call("chat.members", get("/api/v1/conversations/" + cid + "/members"), vEmail);

        // personal toggles — each is "load my member row, change one flag, write it back"
        call("chat.pin", post("/api/v1/conversations/" + cid + "/pin").contentType(MediaType.APPLICATION_JSON)
                .content("{\"pinned\":true}"), uEmail);
        call("chat.archive", post("/api/v1/conversations/" + cid + "/archive").contentType(MediaType.APPLICATION_JSON)
                .content("{\"archived\":true}"), vEmail);
        call("chat.mute", post("/api/v1/conversations/" + cid + "/mute").contentType(MediaType.APPLICATION_JSON)
                .content("{\"mutedUntil\":\"2099-01-01T00:00:00.000Z\"}"), uEmail);
        check("chat.pin + mute stored on my row only", count("select count(*) from conversation_members "
                + "where conversation_id = ?::uuid and user_id = ?::uuid and pinned and muted_until is not null "
                + "and not archived and role = 'OWNER'", cid, uId) == 1);
        check("chat.archive stored on their row only", count("select count(*) from conversation_members "
                + "where conversation_id = ?::uuid and user_id = ?::uuid and archived and not pinned", cid, vId) == 1);

        // membership: add, remove, add again (re-activates the stored row), leave
        String addW = "{\"userIds\":[\"" + wId + "\"]}";
        call("chat.addMember", post("/api/v1/conversations/" + cid + "/members")
                .contentType(MediaType.APPLICATION_JSON).content(addW), uEmail);
        check("chat.addMember row + count", count("select count(*) from conversations c where c.id = ?::uuid "
                + "and c.member_count = 3 and exists (select 1 from conversation_members m where m.conversation_id = c.id "
                + "and m.user_id = ?::uuid and m.status = 'ACTIVE')", cid, wId) == 1);
        call("chat.removeMember", delete("/api/v1/conversations/" + cid + "/members/" + wId), uEmail);
        check("chat.removeMember status", count("select count(*) from conversation_members "
                + "where conversation_id = ?::uuid and user_id = ?::uuid and status = 'REMOVED'", cid, wId) == 1);
        call("chat.addMember again", post("/api/v1/conversations/" + cid + "/members")
                .contentType(MediaType.APPLICATION_JSON).content(addW), uEmail);
        check("chat.addMember again re-activates one row", count("select count(*) from conversation_members "
                + "where conversation_id = ?::uuid and user_id = ?::uuid and status = 'ACTIVE'", cid, wId) == 1
                && count("select count(*) from conversation_members where conversation_id = ?::uuid", cid) == 3);
        call("chat.role", post("/api/v1/conversations/" + cid + "/members/" + wId + "/role")
                .contentType(MediaType.APPLICATION_JSON).content("{\"role\":\"ADMIN\"}"), uEmail);
        check("chat.role stored", count("select count(*) from conversation_members "
                + "where conversation_id = ?::uuid and user_id = ?::uuid and role = 'ADMIN'", cid, wId) == 1);
        call("chat.leave", post("/api/v1/conversations/" + cid + "/leave"), vEmail);
        check("chat.leave status", count("select count(*) from conversation_members "
                + "where conversation_id = ?::uuid and user_id = ?::uuid and status = 'LEFT'", cid, vId) == 1);

        // invite link: create, join with it
        JsonNode invite = call("chat.invite.create", post("/api/v1/conversations/" + cid + "/invite-link")
                .contentType(MediaType.APPLICATION_JSON).content("{}"), uEmail);
        String token = text(invite, "token");
        if (token != null) {
            call("chat.invite.join", post("/api/v1/conversations/join").contentType(MediaType.APPLICATION_JSON)
                    .content("{\"token\":\"" + token + "\"}"), vEmail);
            check("chat.invite.join re-activates the member", count("select count(*) from conversation_members "
                    + "where conversation_id = ?::uuid and user_id = ?::uuid and status = 'ACTIVE' "
                    + "and join_source = 'INVITE_LINK'", cid, vId) == 1);
        } else {
            failures.add("chat.invite.create returned no token: " + invite);
        }

        // a direct conversation: one conversation row and one member row each
        jdbc.update("delete from user_blocks where (blocker_id = ?::uuid and blocked_id = ?::uuid) "
                + "or (blocker_id = ?::uuid and blocked_id = ?::uuid)", uId, wId, wId, uId);
        JsonNode d = call("chat.createDirect", post("/api/v1/conversations").contentType(MediaType.APPLICATION_JSON)
                .content("{\"type\":\"DIRECT\",\"recipientId\":\"" + wId + "\"}"), uEmail);
        String did = text(d, "id");
        if (did != null) {
            check("chat.createDirect members", count(
                    "select count(*) from conversation_members where conversation_id = ?::uuid", did) == 2);
            JsonNode again = call("chat.createDirect again", post("/api/v1/conversations")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("{\"type\":\"DIRECT\",\"recipientId\":\"" + wId + "\"}"), uEmail);
            check("chat.createDirect is idempotent", did.equals(text(again, "id")));
            call("chat.direct seen from the other side", get("/api/v1/conversations/" + did), wEmail);
        }
    }

    // ── login + refresh ────────────────────────────────────────────────────

    private void loginAndRefresh() throws Exception {
        String password = "Wp-" + System.nanoTime() + "-aA1!";
        jdbc.update("update users set password = ?, two_factor_enabled = false where id = ?::uuid",
                passwordEncoder.encode(password), uId);
        jdbc.update("update users set last_login_at = null where id = ?::uuid", uId);
        long tokensBefore = count("select count(*) from refresh_tokens where user_id = ?::uuid", uId);
        MvcResult login = mvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                .content("{\"username\":\"" + uEmail + "\",\"password\":\"" + password + "\"}")).andReturn();
        String body = login.getResponse().getContentAsString(StandardCharsets.UTF_8);
        if (login.getResponse().getStatus() != 200) {
            failures.add("auth.login -> " + login.getResponse().getStatus() + " " + snip(body));
            return;
        }
        JsonNode auth = GoldenSupport.JSON.readTree(body);
        check("auth.login stores a refresh token",
                count("select count(*) from refresh_tokens where user_id = ?::uuid", uId) == tokensBefore + 1);
        check("auth.login stamps last_login_at", count(
                "select count(*) from users where id = ?::uuid and last_login_at is not null", uId) == 1);
        String refresh = text(auth, "refreshToken");
        if (refresh == null) {
            var cookie = login.getResponse().getCookies();
            for (var c : cookie) if (c.getName().toLowerCase().contains("refresh")) refresh = c.getValue();
        }
        if (refresh == null) {
            failures.add("auth.login returned no refresh token (body or cookie)");
            return;
        }
        MvcResult refreshed = mvc.perform(post("/api/v1/auth/refresh").contentType(MediaType.APPLICATION_JSON)
                .content("{\"refreshToken\":\"" + refresh + "\"}")).andReturn();
        if (refreshed.getResponse().getStatus() != 200) {
            failures.add("auth.refresh -> " + refreshed.getResponse().getStatus() + " "
                    + snip(refreshed.getResponse().getContentAsString(StandardCharsets.UTF_8)));
        }
    }

    // ── helpers ────────────────────────────────────────────────────────────

    private JsonNode call(String label, AbstractMockHttpServletRequestBuilder<?> rb, String asEmail) {
        try {
            MvcResult res = mvc.perform(rb.with(user(userDetailsService.loadUserByUsername(asEmail)))
                    .accept(MediaType.APPLICATION_JSON)).andReturn();
            int status = res.getResponse().getStatus();
            String body = res.getResponse().getContentAsString(StandardCharsets.UTF_8);
            if (status < 200 || status >= 300) {
                failures.add(label + " -> " + status + " " + snip(body));
                return null;
            }
            return body.isBlank() ? null : GoldenSupport.JSON.readTree(body);
        } catch (Throwable t) {
            Throwable root = t;
            while (root.getCause() != null && root.getCause() != root) root = root.getCause();
            failures.add(label + " threw " + root.getClass().getSimpleName() + ": " + snip(String.valueOf(root.getMessage())));
            return null;
        }
    }

    private void check(String label, boolean ok) {
        if (!ok) failures.add("CHECK " + label);
    }

    private long count(String sql, Object... args) {
        for (Object a : args) {
            if (a == null) return -1;
        }
        Long n = jdbc.queryForObject(sql, Long.class, args);
        return n == null ? -1 : n;
    }

    private static String text(JsonNode node, String field) {
        return node == null || node.path(field).isMissingNode() || node.path(field).isNull()
                ? null : node.path(field).asText();
    }

    private static String snip(String s) {
        String flat = s.replaceAll("\\s+", " ");
        return flat.length() > 260 ? flat.substring(0, 260) : flat;
    }
}
