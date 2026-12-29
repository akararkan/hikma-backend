package ak.dev.nibras.app.chat.group;

import ak.dev.nibras.app.chat.cassandra.entity.MessageByConversationEntity;
import ak.dev.nibras.app.chat.cassandra.repository.MessageByConversationRepository;
import ak.dev.nibras.app.chat.dto.response.MessagePage;
import ak.dev.nibras.app.chat.dto.response.MessageResponse;
import ak.dev.nibras.app.chat.entity.Conversation;
import ak.dev.nibras.app.chat.entity.ConversationMember;
import ak.dev.nibras.app.chat.enums.ConversationType;
import ak.dev.nibras.app.chat.enums.MemberRole;
import ak.dev.nibras.app.chat.mapper.ChatMapper;
import ak.dev.nibras.app.chat.repository.ConversationMemberRepository;
import ak.dev.nibras.app.chat.repository.ConversationRepository;
import ak.dev.nibras.app.chat.service.MessageQueryService;
import ak.dev.nibras.app.chat.util.SnowflakeIdGenerator;
import ak.dev.nibras.app.common.exception.BadRequestException;
import ak.dev.nibras.app.common.exception.ForbiddenException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Constructor;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The chat-info gallery: Media / Voice / Files / Links / Locations as type filters over the message log. */
class GalleryTabsTest {

    final Map<Class<?>, Object> mocks = new HashMap<>();
    MessageQueryService svc;
    final UUID cid = UUID.randomUUID(), me = UUID.randomUUID(), other = UUID.randomUUID();
    final long base = ((System.currentTimeMillis() - SnowflakeIdGenerator.CUSTOM_EPOCH) << 22);
    int nextOffset = 0;

    @SuppressWarnings("unchecked") <T> T m(Class<T> t) { return (T) mocks.get(t); }

    @BeforeEach
    void setUp() throws Exception {
        Constructor<?> c = MessageQueryService.class.getDeclaredConstructors()[0];
        Object[] args = new Object[c.getParameterCount()];
        Class<?>[] types = c.getParameterTypes();
        for (int i = 0; i < types.length; i++) {
            // BF1: the media-state resolver is pure pass-through for pages without attachment ids — use the real one.
            args[i] = types[i] == ak.dev.nibras.app.chat.attachments.ChatMediaStateResolver.class
                    ? new ak.dev.nibras.app.chat.attachments.ChatMediaStateResolver(
                            mock(ak.dev.nibras.app.chat.attachments.ChatAttachmentStore.class),
                            mock(ak.dev.nibras.app.chat.attachments.ViewOnceService.class))
                    : mock(types[i]);
            mocks.put(types[i], args[i]);
        }
        c.setAccessible(true);
        svc = (MessageQueryService) c.newInstance(args);

        Conversation convo = Conversation.builder().id(cid).type(ConversationType.GROUP).lastMessageId(base + 1_000).build();
        when(m(ConversationRepository.class).findById(cid)).thenReturn(Optional.of(convo));
        ConversationMember mem = ConversationMember.of(convo, me, MemberRole.MEMBER);
        mem.setJoinedAt(java.time.LocalDateTime.now().minusDays(1));
        when(m(ConversationMemberRepository.class).findMember(cid, me)).thenReturn(Optional.of(mem));
        when(m(ChatMapper.class).toMessage(any(MessageByConversationEntity.class), any(), any(), any(), anyBoolean(), any(), any()))
                .thenAnswer(inv -> {
                    MessageByConversationEntity e = inv.getArgument(0);
                    return new MessageResponse(e.getMessageId(), cid, e.getSenderId(), null, null, e.getType(), e.getBody(), List.of(), null, null,
                            null, null, List.of(), null, false, null, Instant.now(), false, null, null, null);
                });
    }

    MessageByConversationEntity row(String type, String body, boolean deleted, String moderation) {
        return MessageByConversationEntity.builder().conversationId(cid).bucket(1).messageId(base + 1_000 - (nextOffset++)).senderId(other)
                .type(type).body(body).deleted(deleted).moderationStatus(moderation).createdAt(Instant.now()).build();
    }

    void log(MessageByConversationEntity... rows) {
        when(m(MessageByConversationRepository.class).firstPage(eq(cid), anyInt(), anyInt())).thenReturn(new ArrayList<>(List.of(rows)))
                .thenReturn(List.of());
    }

    List<String> ids(MessagePage<MessageResponse> p) { return p.items().stream().map(MessageResponse::type).toList(); }

    MessageByConversationEntity[] mixed() {
        return new MessageByConversationEntity[]{
                row("IMAGE", null, false, null), row("TEXT", "plain words", false, null), row("VOICE", null, false, null),
                row("VIDEO", null, false, null), row("FILE", null, false, null), row("TEXT", "read https://example.org/x now", false, null),
                row("LOCATION", null, false, null), row("GIF", null, false, null), row("AUDIO_FILE", null, false, null),
                row("LIVE_LOCATION", null, false, null), row("IMAGE", null, true, null)          // deleted: never listed
        };
    }

    @Test
    void mediaTabListsPhotosVideosGifsOnly() {
        log(mixed());
        assertThat(ids(svc.galleryByType(cid, me, "media", null, 30))).containsExactly("IMAGE", "VIDEO", "GIF");
    }

    @Test
    void voiceFilesLinksAndLocationsEachGetTheirOwnTab() {
        log(mixed());
        assertThat(ids(svc.galleryByType(cid, me, "voice", null, 30))).containsExactly("VOICE");
        log(mixed());
        assertThat(ids(svc.galleryByType(cid, me, "files", null, 30))).containsExactly("FILE", "AUDIO_FILE");
        log(mixed());
        assertThat(ids(svc.galleryByType(cid, me, "links", null, 30))).containsExactly("TEXT");           // the one with a URL
        log(mixed());
        assertThat(ids(svc.galleryByType(cid, me, "locations", null, 30))).containsExactly("LOCATION", "LIVE_LOCATION");
    }

    @Test
    void deletedAndModerationHeldMessagesNeverAppear() {
        log(row("IMAGE", null, true, null), row("IMAGE", null, false, "HELD"), row("IMAGE", null, false, null));
        assertThat(svc.galleryByType(cid, me, "media", null, 30).items()).hasSize(1);
    }

    @Test
    void theTabNameIsCaseInsensitiveAndAnUnknownOneIsRefused() {
        log(mixed());
        assertThat(svc.galleryByType(cid, me, "MEDIA", null, 30).items()).hasSize(3);
        assertThatThrownBy(() -> svc.galleryByType(cid, me, "stickers", null, 30)).isInstanceOf(BadRequestException.class);
        assertThatThrownBy(() -> svc.galleryByType(cid, me, null, null, 30)).isInstanceOf(BadRequestException.class);
    }

    @Test
    void thePageSizeIsHonouredAndClamped() {
        MessageByConversationEntity[] many = new MessageByConversationEntity[80];
        for (int i = 0; i < many.length; i++) many[i] = row("IMAGE", null, false, null);
        log(many);
        MessagePage<MessageResponse> page = svc.galleryByType(cid, me, "media", null, 10);
        assertThat(page.items()).hasSize(10);
        assertThat(page.hasMore()).isTrue();
        assertThat(page.nextCursor()).isNotNull();
        log(many);
        assertThat(svc.galleryByType(cid, me, "media", null, 5_000).items()).hasSize(50);                // clamped to 50
    }

    @Test
    void nonMembersCannotReadTheGallery() {
        log(mixed());
        assertThatThrownBy(() -> svc.galleryByType(cid, UUID.randomUUID(), "media", null, 30)).isInstanceOf(ForbiddenException.class);
    }

    @Test
    void anEmptyChatEndsPaging() {
        when(m(MessageByConversationRepository.class).firstPage(eq(cid), anyInt(), anyInt())).thenReturn(List.of());
        MessagePage<MessageResponse> page = svc.galleryByType(cid, me, "media", null, 30);
        assertThat(page.items()).isEmpty();
        assertThat(page.hasMore()).isFalse();
        assertThat(page.nextCursor()).isNull();
    }
}
