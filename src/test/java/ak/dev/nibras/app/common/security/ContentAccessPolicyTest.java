package ak.dev.nibras.app.common.security;

import ak.dev.nibras.app.common.exception.BadRequestException;
import ak.dev.nibras.app.common.exception.ForbiddenException;
import ak.dev.nibras.app.user.entity.User;
import ak.dev.nibras.app.user.enums.Role;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * The RBAC verb × actor matrix (docs/security/RBAC.md). Actors: the author, another member, an ADMIN, anonymous.
 * Whatever the content type, the policy is the same: only the author edits; an ADMIN moderates but never edits.
 */
class ContentAccessPolicyTest {

    final UUID authorId = UUID.randomUUID();
    final User author = user(authorId, Role.USER);
    final User other = user(UUID.randomUUID(), Role.USER);
    final User admin = user(UUID.randomUUID(), Role.ADMIN);

    static User user(UUID id, Role role) {
        User u = new User();
        u.setId(id);
        u.setRole(role);
        return u;
    }

    @Test void createIsOpenToEveryMemberIncludingPlainUsers() {
        assertThat(ContentAccessPolicy.canCreate(author)).isTrue();
        assertThat(ContentAccessPolicy.canCreate(other)).isTrue();
        assertThat(ContentAccessPolicy.canCreate(admin)).isTrue();
        assertThat(ContentAccessPolicy.canCreate(null)).isFalse();
    }

    @Test void editIsTheAuthorOnly_notEvenAnAdmin() {
        assertThat(ContentAccessPolicy.canEdit(author.getId(), authorId)).isTrue();
        assertThat(ContentAccessPolicy.canEdit(other.getId(), authorId)).isFalse();
        assertThat(ContentAccessPolicy.canEdit(admin.getId(), authorId)).as("ADMIN must not edit other people's content").isFalse();
        assertThat(ContentAccessPolicy.canEdit(null, authorId)).isFalse();
        assertThat(ContentAccessPolicy.canEdit(authorId, null)).isFalse();
    }

    @Test void requireEditThrowsForbiddenWithAStableCode() {
        ContentAccessPolicy.requireEdit(authorId, authorId);
        for (UUID actor : new UUID[]{other.getId(), admin.getId(), null}) {
            ForbiddenException e = assertThrows(ForbiddenException.class, () -> ContentAccessPolicy.requireEdit(actor, authorId));
            assertThat(e.getErrorCode()).isEqualTo("CONTENT_EDIT_FORBIDDEN");
        }
    }

    @Test void deleteIsTheAuthor_andAnAdminUsesTheModerationTakedownInstead() {
        assertThat(ContentAccessPolicy.canDelete(authorId, authorId)).isTrue();
        assertThat(ContentAccessPolicy.canDelete(admin.getId(), authorId)).isFalse();
        assertThat(ContentAccessPolicy.canModerate(admin)).isTrue();
        assertThat(ContentAccessPolicy.canModerate(author)).isFalse();
        assertThat(ContentAccessPolicy.canModerate(other)).isFalse();
        assertThat(ContentAccessPolicy.canModerate(null)).isFalse();
    }

    @Test void moderationRequiresAnAdminActor() {
        ContentAccessPolicy.requireModerator(admin);
        for (User u : new User[]{author, other, null}) {
            ForbiddenException e = assertThrows(ForbiddenException.class, () -> ContentAccessPolicy.requireModerator(u));
            assertThat(e.getErrorCode()).isEqualTo("MODERATION_ADMIN_ONLY");
        }
    }

    @ParameterizedTest @ValueSource(strings = {"", "  ", "abc", "four"})
    void aTakedownWithoutAProperReasonIsRefused(String reason) {
        BadRequestException e = assertThrows(BadRequestException.class, () -> ContentAccessPolicy.requireTakedownReason(reason));
        assertThat(e.getErrorCode()).isEqualTo("TAKEDOWN_REASON_REQUIRED");
    }

    @Test void aProperReasonIsReturnedTrimmed() {
        assertThat(ContentAccessPolicy.requireTakedownReason("  spam link farm  ")).isEqualTo("spam link farm");
        assertThrows(BadRequestException.class, () -> ContentAccessPolicy.requireTakedownReason(null));
    }

    @Test void capabilitiesMatchTheMatrix() {
        var forAuthor = ContentAccessPolicy.capabilities(author, authorId);
        assertThat(forAuthor).isEqualTo(new ContentAccessPolicy.Capabilities(true, true, false));
        var forOther = ContentAccessPolicy.capabilities(other, authorId);
        assertThat(forOther).isEqualTo(new ContentAccessPolicy.Capabilities(false, false, false));
        var forAdmin = ContentAccessPolicy.capabilities(admin, authorId);
        assertThat(forAdmin).isEqualTo(new ContentAccessPolicy.Capabilities(false, false, true));
        assertThat(ContentAccessPolicy.capabilities((User) null, authorId)).isEqualTo(ContentAccessPolicy.Capabilities.NONE);
    }

    /** An admin who authored something themselves edits and deletes it like anyone else (and can moderate others'). */
    @Test void anAdminIsAnOrdinaryAuthorOfTheirOwnContent() {
        var caps = ContentAccessPolicy.capabilities(admin, admin.getId());
        assertThat(caps).isEqualTo(new ContentAccessPolicy.Capabilities(true, true, true));
    }
}
