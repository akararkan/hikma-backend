package ak.dev.nibras.app.moderation.text;

import ak.dev.nibras.app.chat.attachments.ChatMediaProperties;
import ak.dev.nibras.app.chat.cassandra.entity.MessageByConversationEntity;
import ak.dev.nibras.app.chat.cassandra.entity.MessageByIdEntity;
import ak.dev.nibras.app.chat.dto.response.MessageResponse;
import ak.dev.nibras.app.chat.mapper.ChatMapper;
import ak.dev.nibras.app.common.messages.PostMessages;
import ak.dev.nibras.app.media.service.MediaSignedUrlService;
import ak.dev.nibras.app.moderation.safety.MediaHoldService;
import ak.dev.nibras.app.post.cassandra.entity.PostByIdEntity;
import ak.dev.nibras.app.post.cassandra.repository.PostByIdRepository;
import ak.dev.nibras.app.post.cassandra.repository.StoryLookupRepository;
import ak.dev.nibras.app.research.service.S3StorageService;
import ak.dev.nibras.app.sharing.ShareContentType;
import ak.dev.nibras.app.sharing.ShareableContent;
import ak.dev.nibras.app.sharing.ShareableContentService;
import ak.dev.nibras.app.feed.reels.viewer.ReelMetaStore;
import ak.dev.nibras.app.user.entity.User;
import ak.dev.nibras.app.user.repository.UserFollowRepository;
import ak.dev.nibras.app.user.repository.UserRepository;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A LIMITED text never travels outward (text moderation v2, wave B): not to share cards and server-rendered pages, not to a quoted reply, not to a
 * notification, and an old client's JSON keeps its exact shape. The rest of the outputs (guest API, search, previews) are held by a tripwire that
 * fails when one of the files that builds them stops reading the flag.
 */
@SuppressWarnings("unchecked")
class LimitedNeverShownTest {

    private static final String CAPTION = "uniquecaption words that must not leave the post";

    // ───────────── share cards, OG tags, server-rendered pages ─────────────

    private ShareableContent shareOf(Boolean limited, UUID viewer) {
        PostByIdRepository posts = mock(PostByIdRepository.class);
        UserRepository users = mock(UserRepository.class);
        ReelMetaStore reelMeta = mock(ReelMetaStore.class);
        ObjectProvider<ak.dev.nibras.app.user.privacy.PrivateAccounts> priv = mock(ObjectProvider.class);
        ObjectProvider<MediaHoldService> holds = mock(ObjectProvider.class);
        UUID postId = UUID.randomUUID(), authorId = UUID.randomUUID();
        User author = User.builder().id(authorId).username("aryan").fname("Aryan").lname("K").build();
        when(users.findActiveById(authorId)).thenReturn(Optional.of(author));
        when(reelMeta.one(any())).thenReturn(Optional.empty());
        when(posts.findById(postId)).thenReturn(Optional.of(PostByIdEntity.builder().id(postId).authorId(authorId).postType("TEXT").status("PUBLISHED")
                .visibility("PUBLIC").textContent(CAPTION).thumbnailUrl("https://cdn.example/thumb.jpg").limited(limited).build()));
        ShareableContentService svc = new ShareableContentService(posts, mock(StoryLookupRepository.class), reelMeta, users,
                mock(ak.dev.nibras.app.user.repository.UserBlockRepository.class), mock(UserFollowRepository.class), mock(NamedParameterJdbcTemplate.class),
                new ObjectMapper(), priv, holds);
        return svc.resolve(ShareContentType.POST, postId, viewer);
    }

    @Test
    void aLimitedCaptionIsNotInAShareCardForAnyoneAndItsPageIsNotPublicSafe() {
        ShareableContent plain = shareOf(null, null);
        assertThat(plain.caption()).as("sanity: an unlimited caption is shown").contains("uniquecaption");
        assertThat(plain.publicToAnyone()).isTrue();
        for (UUID viewer : new UUID[]{null, UUID.randomUUID()}) {
            ShareableContent limited = shareOf(Boolean.TRUE, viewer);
            assertThat(limited.caption()).isNull();
            assertThat(limited.thumbnailUrl()).isNull();
            assertThat(limited.approved()).isFalse();
            assertThat(limited.publicToAnyone()).isFalse();
        }
        assertThat(shareOf(Boolean.FALSE, null).caption()).as("false = not limited").contains("uniquecaption");
    }

    // ───────────── chat ─────────────

    private final ChatMapper mapper = new ChatMapper(mock(S3StorageService.class), new ObjectMapper(), mock(MediaSignedUrlService.class), new ChatMediaProperties());

    @Test
    void aQuotedLimitedMessageHasNoSnippetAndAnUnlimitedOneStillHasIt() {
        MessageByIdEntity src = MessageByIdEntity.builder().messageId(5L).conversationId(UUID.randomUUID()).senderId(UUID.randomUUID()).type("TEXT").body("quoted words")
                .deleted(false).build();
        assertThat(mapper.toReplyPreview(src).snippet()).isEqualTo("quoted words");
        src.setLimited(Boolean.TRUE);
        assertThat(mapper.toReplyPreview(src).snippet()).isNull();
    }

    @Test
    void aLimitedMessageCarriesTheFlagToEveryoneAndTheNoteToItsAuthorOnly() {
        UUID sender = UUID.randomUUID(), other = UUID.randomUUID();
        MessageByConversationEntity e = MessageByConversationEntity.builder().conversationId(UUID.randomUUID()).bucket(1).messageId(7L).senderId(sender).type("TEXT")
                .body("hello").deleted(false).limited(Boolean.TRUE).build();
        MessageResponse toAuthor = mapper.toMessage(e, Map.of(), List.of(), null, false, null, sender);
        MessageResponse toOther = mapper.toMessage(e, Map.of(), List.of(), null, false, null, other);
        assertThat(toAuthor.limited()).isTrue();
        assertThat(toAuthor.limitedNote()).isTrue();
        assertThat(toOther.limited()).isTrue();
        assertThat(toOther.limitedNote()).isNull();
    }

    @Test
    void anOldClientsJsonHasNoNewKeysWhenNothingIsLimited() throws IOException {
        ObjectMapper om = new ObjectMapper().setSerializationInclusion(JsonInclude.Include.NON_NULL);
        UUID sender = UUID.randomUUID();
        MessageByConversationEntity e = MessageByConversationEntity.builder().conversationId(UUID.randomUUID()).bucket(1).messageId(7L).senderId(sender).type("TEXT")
                .body("hello").deleted(false).build();
        String json = om.writeValueAsString(mapper.toMessage(e, Map.of(), List.of(), null, false, null, sender));
        assertThat(json).doesNotContain("limited").doesNotContain("limitedNote");
        e.setLimited(Boolean.FALSE);
        assertThat(om.writeValueAsString(mapper.toMessage(e, Map.of(), List.of(), null, false, null, sender))).as("false is the same as not limited").doesNotContain("limited");
    }

    // ───────────── notifications ─────────────

    @Test
    void theWordingOfANotificationAboutALimitedTextHasNoPlaceForTheText() {
        assertThat(PostMessages.NOTIF_POST_COMMENTED_BODY_GENERIC.formatted("@someone")).isEqualTo("@someone commented on your post").doesNotContain("\"");
        assertThat(PostMessages.NOTIF_POST_COMMENT_REPLIED_BODY_GENERIC.formatted("@someone")).isEqualTo("@someone replied to your comment").doesNotContain("\"");
    }

    // ───────────── the tripwire ─────────────

    private static final Path MAIN = Paths.get("src/main/java/ak/dev/nibras/app");

    /** Every file that builds an outward text surface must read the flag (guest, share, search, hydration, notification, chat, profile). */
    @Test
    void everyFileThatBuildsAnOutwardTextReadsTheLimitedFlag() throws IOException {
        Map<String, String> mustMention = new java.util.LinkedHashMap<>();
        mustMention.put("guest/project/GuestProjector.java", "getLimited");
        mustMention.put("guest/api/GuestPublicService.java", "getLimited");
        mustMention.put("guest/api/GuestQueries.java", "bio_limited");
        mustMention.put("sharing/ShareableContentService.java", "getLimited");
        mustMention.put("search/index/SearchIndexer.java", "getLimited");
        mustMention.put("post/search/service/PostSearchService.java", "getLimited");
        mustMention.put("chat/search/service/ChatSearchService.java", "getLimited");
        mustMention.put("post/cassandra/service/PostHydrator.java", "getLimited");
        mustMention.put("post/cassandra/service/CassandraPostService.java", "getLimited");
        mustMention.put("post/cassandra/service/CassandraCommentService.java", "_BODY_GENERIC");
        mustMention.put("chat/service/MessageService.java", "limited");
        mustMention.put("chat/mapper/ChatMapper.java", "getLimited");
        mustMention.put("user/mapper/UserMapper.java", "getBioLimited");
        mustMention.put("user/search/service/UserSearchService.java", "getBioLimited");
        mustMention.put("search/api/SearchService.java", "limitedQuery");
        mustMention.put("search/api/SuggestionService.java", "textGate");
        for (var en : mustMention.entrySet()) {
            Path p = MAIN.resolve(en.getKey());
            assertThat(p).as(en.getKey()).exists();
            assertThat(Files.readString(p)).as(en.getKey() + " must read the limited flag").contains(en.getValue());
        }
    }

    /** The decision rows and the review table never get text from the new call sites: no new log or metric line carries it either (TextModLogScrubTest scans the text package). */
    @Test
    void theNewEffectsLogNothingButAClassName() throws IOException {
        Path dir = MAIN.resolve("moderation/text/effect");
        try (var s = Files.walk(dir)) {
            for (Path p : s.filter(x -> x.toString().endsWith(".java")).toList()) {
                String src = Files.readString(p);
                assertThat(src).as(p.toString()).doesNotContain("System.out").doesNotContain("printStackTrace");
                java.util.regex.Matcher m = java.util.regex.Pattern.compile("log\\.(?:trace|debug|info|warn|error)\\(([^;]*)\\);").matcher(src);
                while (m.find()) assertThat(m.group(1)).as(p + " log call").doesNotContain("getMessage").doesNotContain("text").doesNotContain("body");
            }
        }
    }
}
