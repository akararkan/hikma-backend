package ak.dev.nibras.app.chat.group;

import ak.dev.nibras.app.chat.dto.GroupSettings;
import ak.dev.nibras.app.chat.entity.Conversation;
import ak.dev.nibras.app.chat.entity.ConversationMember;
import ak.dev.nibras.app.chat.enums.ConversationType;
import ak.dev.nibras.app.chat.enums.MemberRole;
import ak.dev.nibras.app.chat.enums.MemberScope;
import ak.dev.nibras.app.chat.enums.MemberStatus;
import ak.dev.nibras.app.common.cache.RateLimiter;
import ak.dev.nibras.app.common.exception.ForbiddenException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

class GroupSendPolicyTest {

    GroupProperties props = new GroupProperties();
    RateLimiter limiter = mock(RateLimiter.class);
    GroupSendPolicy policy;
    final UUID cid = UUID.randomUUID(), user = UUID.randomUUID();

    @BeforeEach
    void setUp() { policy = new GroupSendPolicy(props, limiter); }

    Conversation group(GroupSettings s) { return Conversation.builder().id(cid).type(ConversationType.GROUP).groupSettings(s).build(); }
    Conversation direct() { return Conversation.builder().id(cid).type(ConversationType.DIRECT).build(); }
    ConversationMember member(MemberRole r) {
        ConversationMember m = ConversationMember.of(group(GroupSettings.defaults()), user, r);
        m.setStatus(MemberStatus.ACTIVE);
        m.setJoinedAt(LocalDateTime.now().minusDays(30));
        return m;
    }

    @Test
    void denialsCarryAStableCodeTheClientCanLocalize() {
        GroupSettings s = GroupSettings.defaults();
        s.setWhoCanSendMedia(MemberScope.ADMINS_ONLY);
        assertThatThrownBy(() -> policy.authorize(group(s), member(MemberRole.MEMBER), "VOICE", null, false))
                .isInstanceOfSatisfying(ForbiddenException.class, e -> assertThat(e.getErrorCode()).isEqualTo("MEDIA_ADMINS_ONLY"));
        s.setWhoCanCreatePolls(MemberScope.ADMINS_ONLY);
        assertThatThrownBy(() -> policy.authorize(group(s), member(MemberRole.MEMBER), "TEXT", null, true))
                .isInstanceOfSatisfying(ForbiddenException.class, e -> assertThat(e.getErrorCode()).isEqualTo("POLLS_ADMINS_ONLY"));
        s.setWhoCanSendLinks(MemberScope.ADMINS_ONLY);
        assertThatThrownBy(() -> policy.authorize(group(s), member(MemberRole.MEMBER), "TEXT", "see https://x.example", false))
                .isInstanceOfSatisfying(ForbiddenException.class, e -> assertThat(e.getErrorCode()).isEqualTo("LINKS_ADMINS_ONLY"));
    }

    @Test
    void adminsPassEveryGate() {
        GroupSettings s = GroupSettings.defaults();
        s.setWhoCanSendMedia(MemberScope.ADMINS_ONLY); s.setWhoCanSendLinks(MemberScope.ADMINS_ONLY); s.setWhoCanCreatePolls(MemberScope.ADMINS_ONLY);
        assertThatCode(() -> policy.authorize(group(s), member(MemberRole.ADMIN), "VOICE", "see https://x.example", true)).doesNotThrowAnyException();
    }

    @Test
    void everyoneMentionIsAdminsOnlyAndRateLimited() {
        assertThatThrownBy(() -> policy.authorize(group(GroupSettings.defaults()), member(MemberRole.MEMBER), "TEXT", "hey @everyone", false))
                .isInstanceOfSatisfying(ForbiddenException.class, e -> assertThat(e.getErrorCode()).isEqualTo("EVERYONE_ADMINS_ONLY"));
        policy.authorize(group(GroupSettings.defaults()), member(MemberRole.ADMIN), "TEXT", "hey @everyone", false);
        verify(limiter).check(eq("chat-everyone-" + cid), eq(user), eq(3), eq(Duration.ofHours(1)));
    }

    @Test
    void ordinaryMessagesAreNotRateLimitedByTheEveryoneRule() {
        policy.authorize(group(GroupSettings.defaults()), member(MemberRole.ADMIN), "TEXT", "hello", false);
        verify(limiter, never()).check(any(), any(), org.mockito.ArgumentMatchers.anyInt(), any());
    }

    @Test
    void directChatsAndTheFlagAreUntouched() {
        GroupSettings s = GroupSettings.defaults();
        s.setWhoCanSendMedia(MemberScope.ADMINS_ONLY);
        assertThatCode(() -> policy.authorize(direct(), member(MemberRole.MEMBER), "VOICE", "@everyone https://x.example", true)).doesNotThrowAnyException();
        props.setEnabled(false);
        assertThatCode(() -> policy.authorize(group(s), member(MemberRole.MEMBER), "VOICE", "@everyone", false)).doesNotThrowAnyException();
    }
}
