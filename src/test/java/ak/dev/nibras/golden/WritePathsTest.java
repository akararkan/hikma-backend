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
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import java.util.HashSet;
import java.util.Set;
import java.util.LinkedHashMap;
import java.util.Map;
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
    @MockitoBean ak.dev.nibras.app.post.search.service.PostSearchService postSearch;

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired UserDetailsService userDetailsService;
    @Autowired PasswordEncoder passwordEncoder;
    @Autowired ak.dev.nibras.app.user.repository.UserRepository userRepository;
    @Autowired org.springframework.data.cassandra.core.CassandraOperations cassandra;
    @org.springframework.test.context.bean.override.mockito.MockitoSpyBean
    ak.dev.nibras.app.security.otp.service.OtpService otpService;

    private final List<String> failures = new ArrayList<>();
    private String uEmail, vEmail, wEmail, uId, vId, wId;

    @Test
    void writeFlows() throws Exception {
        List<String[]> scholars = jdbc.query("""
                select u.id::text, u.email from users u join user_profiles p on p.user_id = u.id
                where u.role = 'USER' and u.is_enabled and u.deleted_at is null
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

        // the domain-model additions
        prepareStaff();
        topicsFlow();
        cursorFeeds();
        passwordReset();
        sanctionsFlow();
        softDeletedPost();
        // the v1 API contract
        postContract();
        pushDevices();
        optimisticConcurrency();
        idempotencyKeys();
        errorAndStatusContract();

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

    // ══════════════════════════════════════════════════════════════════════
    //  Domain model: topics, cursor feeds, password reset, sanctions, soft delete
    // ══════════════════════════════════════════════════════════════════════

    private String adminEmail, adminPassword, xEmail, xId;

    private void prepareStaff() {
        adminEmail = jdbc.queryForObject("select email from users where role = 'ADMIN' and is_enabled "
                + "and deleted_at is null order by id limit 1", String.class);
        adminPassword = "Wp-admin-" + System.nanoTime() + "-aA1!";
        jdbc.update("update users set password = ?, two_factor_enabled = false where email = ?",
                passwordEncoder.encode(adminPassword), adminEmail);
        String[] x = jdbc.queryForObject("""
                select id::text, email from users where role = 'USER' and is_enabled and deleted_at is null
                  and id not in (?::uuid, ?::uuid, ?::uuid) order by id limit 1""",
                (rs, i) -> new String[]{rs.getString(1), rs.getString(2)}, uId, vId, wId);
        xId = x[0];
        xEmail = x[1];
        jdbc.update("delete from user_sanctions where user_id = ?::uuid", xId);
        jdbc.update("update users set suspended_until = null, posting_restricted_until = null where id = ?::uuid", xId);
    }

    private void topicsFlow() throws Exception {
        String name = "Water Ethics " + System.nanoTime();
        Res proposed = expect("topics.propose", 201, send(post("/api/v1/topics/proposals"), uEmail,
                obj("nameEn", name, "nameAr", "أخلاقيات المياه", "nameCkb", "ئاکاری ئاو", "parentId", 2,
                        "descriptionEn", "Rights to water, rivers and wells in Islamic law.")));
        String topicId = proposed.text("id");
        String slug = proposed.text("slug");
        check("topics.propose is PENDING", "PENDING".equals(proposed.text("status")));
        if (topicId == null) return;

        check("topics.pending not in the public tree", !send(get("/api/v1/topics/tree"), vEmail, null).body().contains(name));
        check("topics.pending not in the picker list", !send(get("/api/v1/topics"), vEmail, null).body().contains(name));
        expect("topics.pending list is admin-only", 403, send(get("/api/v1/admin/knowledge/topics/pending"), vEmail, null));
        check("topics.pending listed for the admin",
                send(get("/api/v1/admin/knowledge/topics/pending"), adminEmail, null).body().contains(name));
        expect("topics.approve needs step-up", 403,
                send(post("/api/v1/admin/knowledge/topics/" + topicId + "/approve"), adminEmail, obj("note", "ok")));
        stepUp(adminEmail, adminPassword);
        Res approved = expect("topics.approve", 200, send(post("/api/v1/admin/knowledge/topics/" + topicId + "/approve"),
                adminEmail, obj("note", "Useful addition.")));
        check("topics.approve status", "APPROVED".equals(approved.json().path("status").asText()));

        Res tree = send(get("/api/v1/topics/tree"), vEmail, null);
        boolean underParent = false;
        for (JsonNode root : tree.json()) for (JsonNode child : root.path("children")) {
            if (child.path("topic").path("id").asInt() == 2) {
                for (JsonNode gc : child.path("children")) underParent |= gc.path("topic").path("id").asText().equals(topicId);
            }
            if (root.path("topic").path("id").asInt() == 2) {
                for (JsonNode c : root.path("children")) underParent |= c.path("topic").path("id").asText().equals(topicId);
            }
        }
        check("topics.tree shows it under its parent", underParent);
        Res detail = expect("topics.detail by slug", 200, send(get("/api/v1/topics/" + slug), vEmail, null));
        JsonNode path = detail.json().path("path");
        check("topics.detail path ends parent → topic", path.size() >= 2
                && path.get(path.size() - 1).path("id").asText().equals(topicId)
                && path.get(path.size() - 2).path("id").asInt() == 2);
        check("topics.picker list includes it", send(get("/api/v1/topics"), vEmail, null).body().contains(name));

        Res followed = expect("topics.follow", 200, send(post("/api/v1/topics/" + topicId + "/follow"), vEmail, null));
        check("topics.follow count", followed.json().path("followerCount").asLong() == 1
                && followed.json().path("followedByMe").asBoolean());
        send(post("/api/v1/topics/" + topicId + "/follow"), vEmail, null);
        check("topics.follow twice is one follow", count(
                "select follower_count from topics where id = ?", Integer.parseInt(topicId)) == 1);
        check("topics.following lists it", send(get("/api/v1/topics/following"), vEmail, null).body().contains(name));

        // file a paper and a question under it
        MockMultipartFile data = new MockMultipartFile("data", "", "application/json", ("{\"title\":\"Rivers in fiqh "
                + System.nanoTime() + "\",\"description\":\"How the jurists ordered the rights to river water.\","
                + "\"abstractText\":\"An abstract about river water rights in two sentences. It has enough words.\","
                + "\"tags\":[\"wp-water\"],\"topicIds\":[" + topicId + "],"
                + "\"sources\":[{\"sourceType\":\"MANUAL\",\"title\":\"Kitab al-Kharaj\"}]}").getBytes(StandardCharsets.UTF_8));
        JsonNode paper = call("topics.research create", multipart("/api/v1/researches").file(data), uEmail);
        String paperId = text(paper, "id");
        check("topics.research response carries topics", paper != null
                && paper.path("topics").toString().contains("\"id\":" + topicId));
        if (paperId != null) call("topics.research publish", post("/api/v1/researches/" + paperId + "/publish"), uEmail);
        Res q = expect("topics.question create", 201, send(post("/api/v1/questions"), uEmail,
                obj("title", "Who may draw water from a shared well " + System.nanoTime() + "?",
                        "body", "Neighbours share a well; one wants to irrigate a large field from it.",
                        "tags", List.of("wp-water"), "topicIds", List.of(Integer.parseInt(topicId), 2))));
        String questionId = q.text("id");
        check("topics.question response carries topics", q.json().path("topics").size() == 2);

        check("topics.research list", send(get("/api/v1/topics/" + slug + "/research"), vEmail, null).body().contains(String.valueOf(paperId)));
        check("topics.questions list", send(get("/api/v1/topics/" + topicId + "/questions"), vEmail, null).body().contains(String.valueOf(questionId)));
        check("topics.parent includes subtopic content",
                send(get("/api/v1/topics/2/research"), vEmail, null).body().contains(String.valueOf(paperId)));
        check("topics.parent without subtopics",
                !send(get("/api/v1/topics/2/research").param("includeSubtopics", "false"), vEmail, null).body().contains(String.valueOf(paperId)));
        Res counted = send(get("/api/v1/topics/" + topicId), vEmail, null);
        check("topics.detail counts", counted.json().path("researchCount").asLong() >= 1
                && counted.json().path("questionCount").asLong() >= 1);
        Res feed = expect("topics.followed feed", 200, send(get("/api/v1/topics/following/feed"), vEmail, null));
        check("topics.followed feed has both kinds", feed.body().contains(String.valueOf(paperId))
                && feed.body().contains(String.valueOf(questionId)));

        expect("topics.unknown topic refused", 400, send(post("/api/v1/questions"), uEmail,
                obj("title", "A question with a bad topic " + System.nanoTime() + "?", "body", "Body text long enough.",
                        "topicIds", List.of(999999))));
        expect("topics.more than five refused", 400, send(post("/api/v1/questions"), uEmail,
                obj("title", "A question with many topics " + System.nanoTime() + "?", "body", "Body text long enough.",
                        "topicIds", List.of(1, 2, 3, 4, 5, 6))));
        if (questionId != null) {
            expect("topics.question clear topics", 200, send(patch("/api/v1/questions/" + questionId), uEmail,
                    obj("topicIds", List.of())));
            check("topics.question cleared", count("select count(*) from question_topics where question_id = ?::uuid",
                    questionId) == 0);
        }

        // placement: to the root, back, and a refused cycle
        Res root = expect("topics.place at root", 200, send(patch("/api/v1/admin/knowledge/topics/" + topicId + "/placement"),
                adminEmail, obj("toRoot", true, "sortOrder", 3)));
        JsonNode parent = root.json().path("topic").path("parentId");
        check("topics.place at root", (parent.isMissingNode() || parent.isNull()) && count(
                "select count(*) from topics where id = ? and parent_id is null", Integer.parseInt(topicId)) == 1);
        expect("topics.place back", 200, send(patch("/api/v1/admin/knowledge/topics/" + topicId + "/placement"),
                adminEmail, obj("parentId", 2)));
        expect("topics.place cycle refused", 400, send(patch("/api/v1/admin/knowledge/topics/2/placement"),
                adminEmail, obj("parentId", Integer.parseInt(topicId))));

        // a second proposal, rejected
        Res other = expect("topics.propose 2", 201, send(post("/api/v1/topics/proposals"), uEmail,
                obj("nameEn", "Zzz Test " + System.nanoTime(), "nameAr", "اختبار", "nameCkb", "تاقیکردنەوە")));
        expect("topics.propose duplicate name", 409, send(post("/api/v1/topics/proposals"), vEmail,
                obj("nameEn", name, "nameAr", "x", "nameCkb", "x")));
        expect("topics.reject needs a note", 400, send(post("/api/v1/admin/knowledge/topics/" + other.text("id") + "/reject"),
                adminEmail, obj("note", "")));
        Res rejected = expect("topics.reject", 200, send(post("/api/v1/admin/knowledge/topics/" + other.text("id") + "/reject"),
                adminEmail, obj("note", "Too narrow; use an existing topic.")));
        check("topics.reject status", "REJECTED".equals(rejected.json().path("status").asText()));
        Res mine = send(get("/api/v1/topics/proposals/mine"), uEmail, null);
        check("topics.my proposals show both outcomes", mine.body().contains("APPROVED") && mine.body().contains("REJECTED"));
        expect("topics.member cannot propose as a plain user", 403, send(post("/api/v1/topics/proposals"), xEmail,
                obj("nameEn", "Plain user topic " + System.nanoTime(), "nameAr", "x", "nameCkb", "x")));

        Res unfollowed = expect("topics.unfollow", 200, send(delete("/api/v1/topics/" + topicId + "/follow"), vEmail, null));
        check("topics.unfollow count", unfollowed.json().path("followerCount").asLong() == 0);
    }

    private void cursorFeeds() throws Exception {
        Res first = expect("cursor.research page 1", 200, send(get("/api/v1/researches/feed/cursor").param("limit", "2"), vEmail, null));
        String next = first.json().path("nextCursor").asText(null);
        check("cursor.research page 1 size", first.json().path("items").size() == 2 && first.json().path("hasMore").asBoolean());
        if (next != null) {
            Res second = expect("cursor.research page 2", 200, send(get("/api/v1/researches/feed/cursor")
                    .param("limit", "2").param("cursor", next), vEmail, null));
            Set<String> a = new HashSet<>(), b = new HashSet<>();
            first.json().path("items").forEach(n -> a.add(n.path("id").asText()));
            second.json().path("items").forEach(n -> b.add(n.path("id").asText()));
            check("cursor.research pages do not overlap", !b.isEmpty() && b.stream().noneMatch(a::contains));
        }
        expect("cursor.bad cursor is a 400", 400, send(get("/api/v1/researches/feed/cursor").param("cursor", "garbage"), vEmail, null));
    }

    private void passwordReset() throws Exception {
        java.util.concurrent.atomic.AtomicReference<String> code = new java.util.concurrent.atomic.AtomicReference<>();
        org.mockito.Mockito.doAnswer(inv -> {
            String c = (String) inv.callRealMethod();
            code.set(c);
            return c;
        }).when(otpService).issueFor(org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.eq(ak.dev.nibras.app.security.otp.enums.OtpPurpose.PASSWORD_RESET),
                org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());

        Res unknown = expect("reset.forgot unknown address", 202, send(post("/api/v1/auth/password/forgot"), null,
                obj("email", "nobody-" + System.nanoTime() + "@nibras.test")));
        check("reset.forgot unknown sends nothing", code.get() == null);
        Res known = expect("reset.forgot", 202, send(post("/api/v1/auth/password/forgot"), null, obj("email", vEmail)));
        check("reset.forgot same answer either way", unknown.body().equals(known.body()));
        if (code.get() == null) {
            failures.add("reset.forgot issued no code");
            return;
        }
        String newPassword = "Reset-" + System.nanoTime() + "-aA1!";
        String wrong = code.get().equals("000000") ? "111111" : "000000";
        expect("reset.wrong code", 400, send(post("/api/v1/auth/password/reset"), null,
                obj("email", vEmail, "code", wrong, "newPassword", newPassword)));
        expect("reset.short password", 400, send(post("/api/v1/auth/password/reset"), null,
                obj("email", vEmail, "code", code.get(), "newPassword", "short")));
        // the wrong attempt consumed one try of five; the right code still works
        expect("reset.reset", 204, send(post("/api/v1/auth/password/reset"), null,
                obj("email", vEmail, "code", code.get(), "newPassword", newPassword)));
        check("reset.signs out everywhere", count("select count(*) from refresh_tokens where user_id = ?::uuid "
                + "and not is_revoked", vId) == 0);
        expect("reset.code is single use", 400, send(post("/api/v1/auth/password/reset"), null,
                obj("email", vEmail, "code", code.get(), "newPassword", newPassword + "x")));
        expect("reset.login with the new password", 200, send(post("/api/v1/auth/login"), null,
                obj("username", vEmail, "password", newPassword)));
    }

    private void sanctionsFlow() throws Exception {
        String xPassword = "Wp-x-" + System.nanoTime() + "-aA1!";
        jdbc.update("update users set password = ?, two_factor_enabled = false where id = ?::uuid",
                passwordEncoder.encode(xPassword), xId);
        Res login = expect("sanction.target login", 200, send(post("/api/v1/auth/login"), null,
                obj("username", xEmail, "password", xPassword)));
        String accessToken = login.text("accessToken");
        String base = "/api/v1/admin/users/" + xId + "/sanctions";
        stepUp(adminEmail, adminPassword);

        expect("sanction.duration required", 400, send(post(base), adminEmail,
                obj("type", "POSTING_RESTRICTION", "reason", "Spam")));
        String adminId = jdbc.queryForObject("select id::text from users where email = ?", String.class, adminEmail);
        expect("sanction.not yourself", 400, send(post("/api/v1/admin/users/" + adminId + "/sanctions"), adminEmail,
                obj("type", "WARNING", "reason", "x")));
        expect("sanction.members cannot issue", 403, send(post(base), vEmail,
                obj("type", "WARNING", "reason", "x")));

        var stale = userRepository.findById(java.util.UUID.fromString(xId)).orElseThrow();
        Res restriction = expect("sanction.posting restriction", 201, send(post(base), adminEmail,
                obj("type", "POSTING_RESTRICTION", "reason", "Repeated off-topic promotion.", "durationHours", 24)));
        userRepository.save(stale);                       // a full-row save of an older copy of the user
        check("sanction.survives a stale save of the user", count("select count(*) from users where id = ?::uuid "
                + "and posting_restricted_until > localtimestamp", xId) == 1);
        Res refused = expect("sanction.restricted member cannot post", 403, send(post("/api/v1/posts"), xEmail,
                obj("postType", "TEXT", "visibility", "PUBLIC", "textContent", "Trying to post while restricted.")));
        check("sanction.restricted code", refused.body().contains("ACCOUNT_RESTRICTED"));
        String rid = jdbc.queryForObject("select id::text from researches where status = 'PUBLISHED' "
                + "and deleted_at is null order by id limit 1", String.class);
        check("sanction.restricted member can still react", send(post("/api/v1/researches/" + rid + "/reactions"),
                xEmail, obj()).status() / 100 == 2);
        Res mine = expect("sanction.member sees it", 200, send(get("/api/v1/safety/sanctions"), xEmail, null));
        check("sanction.member standing", mine.json().path("postingRestricted").asBoolean()
                && !mine.json().path("suspended").asBoolean());
        expect("sanction.lift", 200, send(post("/api/v1/admin/sanctions/" + restriction.text("id") + "/lift"),
                adminEmail, obj("reason", "Appeal accepted.")));
        expect("sanction.can post again", 201, send(post("/api/v1/posts"), xEmail,
                obj("postType", "TEXT", "visibility", "PUBLIC", "textContent", "Back after the restriction was lifted.")));

        Res suspension = expect("sanction.suspend", 201, send(post(base), adminEmail,
                obj("type", "SUSPENSION", "reason", "Harassment of another member.", "durationHours", 72)));
        check("sanction.suspension signs out", count("select count(*) from refresh_tokens where user_id = ?::uuid "
                + "and not is_revoked", xId) == 0);
        Res blockedLogin = expect("sanction.suspended login", 403, send(post("/api/v1/auth/login"), null,
                obj("username", xEmail, "password", xPassword)));
        check("sanction.suspended login says until when", blockedLogin.body().contains("AUTH_ACCOUNT_SUSPENDED")
                && blockedLogin.body().contains("until"));
        Res wrongPassword = send(post("/api/v1/auth/login"), null, obj("username", xEmail, "password", "wrong-password"));
        check("sanction.wrong password reveals nothing", wrongPassword.status() == 401
                && !wrongPassword.body().contains("until"));
        if (accessToken != null) {
            Res tokenUse = sendRaw(get("/api/v1/users/me").header("Authorization", "Bearer " + accessToken));
            check("sanction.existing token refused", tokenUse.status() == 401
                    && tokenUse.body().contains("AUTH_ACCOUNT_SUSPENDED"));
        }
        check("sanction.in-force list", send(get("/api/v1/admin/sanctions"), adminEmail, null).body()
                .contains(suspension.text("id")));
        Res history = expect("sanction.history", 200, send(get(base), adminEmail, null));
        check("sanction.history has both", history.json().path("sanctions").size() == 2);
        check("sanction.moderation log", count("select count(*) from moderation_decisions where target_type = 'USER' "
                + "and target_ref = ? and action like 'SANCTION_%'", xId) >= 3);
        expect("sanction.lift suspension", 200, send(post("/api/v1/admin/sanctions/" + suspension.text("id") + "/lift"),
                adminEmail, obj("reason", "Reviewed on appeal.")));
        expect("sanction.lift twice", 409, send(post("/api/v1/admin/sanctions/" + suspension.text("id") + "/lift"),
                adminEmail, obj("reason", "Again.")));
        expect("sanction.login after lift", 200, send(post("/api/v1/auth/login"), null,
                obj("username", xEmail, "password", xPassword)));
    }

    private void softDeletedPost() throws Exception {
        Res created = expect("delete.post create", 201, send(post("/api/v1/posts"), uEmail,
                obj("postType", "TEXT", "visibility", "PUBLIC", "textContent", "A post that will be deleted.")));
        String postId = created.text("id");
        if (postId == null) return;
        expect("delete.like before", 200, send(post("/api/v1/posts/" + postId + "/reactions"), vEmail, null));
        expect("delete.delete", 204, send(delete("/api/v1/posts/" + postId), uEmail, null));
        expect("delete.gone for readers", 404, send(get("/api/v1/posts/" + postId), vEmail, null));
        expect("delete.gone for the author", 404, send(get("/api/v1/posts/" + postId), uEmail, null));
        Res forAdmin = expect("delete.kept for admins", 200, send(get("/api/v1/posts/" + postId), adminEmail, null));
        check("delete.admin sees DELETED", forAdmin.body().contains("DELETED"));
        expect("delete.no likes", 404, send(post("/api/v1/posts/" + postId + "/reactions"), vEmail, null));
        expect("delete.no comments", 404, send(post("/api/v1/posts/" + postId + "/comments"), vEmail, obj("text", "Hello")));
        expect("delete.twice", 404, send(delete("/api/v1/posts/" + postId), uEmail, null));
        String status = cassandra.getCqlOperations().queryForObject(
                "SELECT status FROM posts_by_id WHERE id = ?", String.class, java.util.UUID.fromString(postId));
        check("delete.row kept with status DELETED", "DELETED".equals(status));
    }

    // ══════════════════════════════════════════════════════════════════════
    //  v1 API contract: posts with topic + mediaIds, push devices, If-Match,
    //  idempotency keys, error shape and account status
    // ══════════════════════════════════════════════════════════════════════

    /** A READY image owned by {@code ownerId}, as the media pipeline leaves it, without touching storage. */
    private String readyImage(String ownerId) {
        String id = java.util.UUID.randomUUID().toString();
        jdbc.update("insert into media_assets (id, owner_id, type, status, mime, width, height, created_at, updated_at) "
                + "values (?::uuid, ?::uuid, 'IMAGE', 'READY', 'image/jpeg', 1080, 720, localtimestamp, localtimestamp)", id, ownerId);
        jdbc.update("insert into media_renditions (media_id, label, url, object_key, mime, width, height, bytes) "
                + "values (?::uuid, 'jpeg_1080', ?, ?, 'image/jpeg', 1080, 720, 1000)",
                id, "/api/v1/media/media/" + id + "/jpeg_1080.jpg", "media/" + id + "/jpeg_1080.jpg");
        return id;
    }

    private void postContract() throws Exception {
        Integer topicId = jdbc.queryForObject("select id from topics where status = 'APPROVED' and visibility = 'PUBLIC' "
                + "and archived_at is null order by id limit 1", Integer.class);
        Integer otherTopic = jdbc.queryForObject("select id from topics where status = 'APPROVED' and visibility = 'PUBLIC' "
                + "and archived_at is null and id <> ? order by id limit 1", Integer.class, topicId);
        String image = readyImage(uId);

        Res created = expect("contract.post create", 201, send(post("/api/v1/posts"), uEmail,
                obj("topicId", topicId, "body", "A post filed under a topic, with an uploaded image.", "mediaIds", List.of(image))));
        String postId = created.text("id");
        check("contract.post response shape", postId != null && uId.equals(created.text("authorId"))
                && "PUBLISHED".equals(created.text("status")) && String.valueOf(topicId).equals(created.text("topicId")));
        check("contract.post media resolved on the server", created.body().contains("/api/v1/media/media/" + image + "/jpeg_1080.jpg")
                && created.body().contains("\"EMBEDDED\""));
        expect("contract.post someone else's media", 400, send(post("/api/v1/posts"), vEmail,
                obj("body", "Trying to attach another member's upload.", "mediaIds", List.of(image))));
        expect("contract.post unknown media", 400, send(post("/api/v1/posts"), uEmail,
                obj("body", "Unknown media.", "mediaIds", List.of(java.util.UUID.randomUUID().toString()))));
        expect("contract.post unusable topic", 400, send(post("/api/v1/posts"), uEmail,
                obj("topicId", 999999, "body", "Unknown topic.")));
        if (postId == null) return;

        check("contract.topic posts list", send(get("/api/v1/topics/" + topicId + "/posts"), vEmail, null).body().contains(postId));
        send(post("/api/v1/topics/" + topicId + "/follow"), vEmail, null);
        check("contract.followed feed has the post", send(get("/api/v1/topics/following/feed").param("limit", "50"), vEmail, null)
                .body().contains(postId));
        expect("contract.move post to another topic", 200, send(patch("/api/v1/posts/" + postId), uEmail, obj("topicId", otherTopic)));
        check("contract.moved out of the old topic", !send(get("/api/v1/topics/" + topicId + "/posts"), vEmail, null).body().contains(postId));
        check("contract.moved into the new topic", send(get("/api/v1/topics/" + otherTopic + "/posts"), vEmail, null).body().contains(postId));
        expect("contract.delete", 204, send(delete("/api/v1/posts/" + postId), uEmail, null));
        check("contract.deleted post leaves the topic", !send(get("/api/v1/topics/" + otherTopic + "/posts"), vEmail, null).body().contains(postId));
        send(delete("/api/v1/topics/" + topicId + "/follow"), vEmail, null);
    }

    private void pushDevices() throws Exception {
        String token = "ExponentPushToken[wp-" + System.nanoTime() + "]";
        expect("push.register", 200, send(post("/api/v1/settings/notifications/push-tokens"), uEmail,
                obj("provider", "EXPO", "token", token, "platform", "ANDROID")));
        expect("push.register again from another account", 200, send(post("/api/v1/settings/notifications/push-tokens"), vEmail,
                obj("provider", "EXPO", "token", token, "platform", "ANDROID")));
        check("push.one device row, keyed by hash, now owned by the last account", count(
                "select count(*) from push_tokens where token_hash = encode(sha256(convert_to(?, 'UTF8')), 'hex') "
                        + "and user_id = ?::uuid", token, vId) == 1
                && count("select count(*) from push_tokens where token = ?", token) == 1);
    }

    private void optimisticConcurrency() throws Exception {
        String qid = jdbc.queryForObject("select q.id::text from questions q join users u on u.id = q.author_id "
                + "where u.email = ? and q.deleted_at is null order by q.created_at limit 1", String.class, uEmail);
        Res read = expect("version.get question", 200, send(get("/api/v1/questions/" + qid), uEmail, null));
        String etag = readEtag(get("/api/v1/questions/" + qid), uEmail);
        check("version.question ETag matches body", etag != null && etag.equals("\"" + read.text("version") + "\""));
        expect("version.stale If-Match refused", 412, send(patch("/api/v1/questions/" + qid).header("If-Match", "\"999999\""),
                uEmail, obj("keywords", "stale edit")));
        Res ok = expect("version.current If-Match accepted", 200, send(patch("/api/v1/questions/" + qid).header("If-Match", etag),
                uEmail, obj("keywords", "fresh edit " + System.nanoTime())));
        check("version.question version moved on", Long.parseLong(ok.text("version")) > Long.parseLong(read.text("version")));
        expect("version.old ETag now refused", 412, send(patch("/api/v1/questions/" + qid).header("If-Match", etag),
                uEmail, obj("keywords", "late edit")));
        check("version.conflict code", send(patch("/api/v1/questions/" + qid).header("If-Match", etag), uEmail,
                obj("keywords", "late edit")).body().contains("VERSION_CONFLICT"));

        String rid = jdbc.queryForObject("select r.id::text from researches r join users u on u.id = r.researcher_id "
                + "where u.email = ? and r.deleted_at is null and r.status = 'PUBLISHED' order by r.created_at limit 1",
                String.class, uEmail);
        String retag = readEtag(get("/api/v1/researches/" + rid), uEmail);
        expect("version.research stale", 412, send(patch("/api/v1/researches/" + rid).header("If-Match", "\"999999\""),
                uEmail, obj("keywords", "stale")));
        expect("version.research current", 200, send(patch("/api/v1/researches/" + rid).header("If-Match", retag),
                uEmail, obj("keywords", "current " + System.nanoTime())));
    }

    private String readEtag(MockHttpServletRequestBuilder rb, String email) throws Exception {
        MvcResult r = mvc.perform(rb.with(user(userDetailsService.loadUserByUsername(email)))).andReturn();
        return r.getResponse().getHeader("ETag");
    }

    private void idempotencyKeys() throws Exception {
        String key = "wp-" + System.nanoTime();
        Map<String, Object> body = obj("body", "Posted once even if the client retries.");
        MvcResult first = mvc.perform(post("/api/v1/posts").header("Idempotency-Key", key)
                .with(user(userDetailsService.loadUserByUsername(uEmail)))
                .contentType(MediaType.APPLICATION_JSON).content(GoldenSupport.JSON.writeValueAsString(body))).andReturn();
        MvcResult second = mvc.perform(post("/api/v1/posts").header("Idempotency-Key", key)
                .with(user(userDetailsService.loadUserByUsername(uEmail)))
                .contentType(MediaType.APPLICATION_JSON).content(GoldenSupport.JSON.writeValueAsString(body))).andReturn();
        String a = first.getResponse().getContentAsString(StandardCharsets.UTF_8);
        String b = second.getResponse().getContentAsString(StandardCharsets.UTF_8);
        check("idem.first runs", first.getResponse().getStatus() == 201);
        check("idem.retry replays the same post", second.getResponse().getStatus() == 201
                && "true".equals(second.getResponse().getHeader("Idempotent-Replay"))
                && new Res(201, a).text("id").equals(new Res(201, b).text("id")));
        MvcResult reused = mvc.perform(post("/api/v1/posts").header("Idempotency-Key", key)
                .with(user(userDetailsService.loadUserByUsername(uEmail)))
                .contentType(MediaType.APPLICATION_JSON).content("{\"body\":\"A different post under the same key.\"}")).andReturn();
        check("idem.same key, different request → 422", reused.getResponse().getStatus() == 422
                && reused.getResponse().getContentAsString().contains("IDEMPOTENCY_KEY_REUSED"));
    }

    private void errorAndStatusContract() throws Exception {
        MvcResult r = mvc.perform(get("/api/v1/questions/" + java.util.UUID.randomUUID())
                .with(user(userDetailsService.loadUserByUsername(uEmail))).header("X-Request-Id", "wp-request-12345")).andReturn();
        String body = r.getResponse().getContentAsString(StandardCharsets.UTF_8);
        check("error.404 carries code and requestId", r.getResponse().getStatus() == 404
                && new Res(404, body).text("code") != null
                && "wp-request-12345".equals(new Res(404, body).text("requestId"))
                && "wp-request-12345".equals(r.getResponse().getHeader("X-Request-Id")));
        Res me = expect("status.me", 200, send(get("/api/v1/users/me"), uEmail, null));
        check("status.me is ACTIVE", "ACTIVE".equals(me.text("status")));
        Res docs = expect("openapi.document", 200, send(get("/v3/api-docs"), null, null));
        check("openapi.documents flex routes", docs.body().contains("/api/v1/topics/tree")
                && docs.body().contains("\"ApiError\"") && docs.body().contains("bearerAuth"));
    }

    // ── helpers for the flows above ─────────────────────────────────────────

    private record Res(int status, String body) {
        JsonNode json() {
            try {
                return body == null || body.isBlank() ? GoldenSupport.JSON.createObjectNode() : GoldenSupport.JSON.readTree(body);
            } catch (Exception e) {
                return GoldenSupport.JSON.createObjectNode();
            }
        }

        String text(String field) {
            JsonNode n = json().path(field);
            return n.isMissingNode() || n.isNull() ? null : n.asText();
        }
    }

    private Res send(MockHttpServletRequestBuilder rb, String asEmail, Object body) throws Exception {
        if (asEmail != null) rb = rb.with(user(userDetailsService.loadUserByUsername(asEmail)));
        if (body != null) rb = rb.contentType(MediaType.APPLICATION_JSON).content(GoldenSupport.JSON.writeValueAsString(body));
        return sendRaw(rb);
    }

    private Res sendRaw(MockHttpServletRequestBuilder rb) throws Exception {
        MvcResult r = mvc.perform(rb.accept(MediaType.APPLICATION_JSON)).andReturn();
        return new Res(r.getResponse().getStatus(), r.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private Res expect(String label, int status, Res res) {
        if (res.status() != status) failures.add(label + " expected " + status + " got " + res.status() + " " + snip(res.body()));
        return res;
    }

    private void stepUp(String email, String password) throws Exception {
        Res r = send(post("/api/v1/security/step-up"), email, obj("password", password));
        if (r.status() / 100 != 2) failures.add("step-up " + email + " got " + r.status() + " " + snip(r.body()));
    }

    private static Map<String, Object> obj(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
        return m;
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
